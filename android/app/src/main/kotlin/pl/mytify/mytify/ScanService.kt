package pl.mytify.mytify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal data class ScanSnapshot(val done: Int, val total: Int, val name: String)
internal class ScanObserver(
    val progress: (Int, Int, String) -> Unit,
    val finished: (JSONObject?, Throwable?) -> Unit,
)

/** Main-thread observers can detach without affecting the native scan. */
internal class ScanJob(context: Context, val source: String?, val explicit: Boolean) {
    val catalog = Catalog(context.applicationContext)
    @Volatile var snapshot = ScanSnapshot(0, 0, "Przygotowanie…")
        private set
    private val observers = mutableSetOf<ScanObserver>()
    private var result: JSONObject? = null
    private var failure: Throwable? = null
    private var finished = false

    fun cancel() { catalog.cancelled.set(true) }
    fun observe(observer: ScanObserver) {
        if (finished) {
            observer.finished(result, failure)
            return
        }
        observers.add(observer)
        val p = snapshot
        observer.progress(p.done, p.total, p.name)
    }
    fun remove(observer: ScanObserver) { observers.remove(observer) }
    fun update(done: Int, total: Int, name: String) {
        snapshot = ScanSnapshot(done, total, name)
    }
    fun publish() {
        if (finished) return
        val p = snapshot
        observers.toList().forEach { it.progress(p.done, p.total, p.name) }
    }
    fun finish(report: JSONObject?, error: Throwable?) {
        if (finished) return
        result = report
        failure = error
        finished = true
        val copy = observers.toList()
        observers.clear()
        copy.forEach { runCatching { it.finished(report, error) } }
    }
}

/** User-started scan independent of Flutter, playback and the download queue. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ScanService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val started = AtomicBoolean(false)
    private var job: ScanJob? = null
    private var wake: PowerManager.WakeLock? = null
    private var lastUpdate = 0L
    private var destroyed = false
    private val notifications get() = getSystemService(NotificationManager::class.java)

    override fun onCreate() {
        super.onCreate()
        Lang.load(this)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, Lang.t("Skanowanie biblioteki"), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun openApp(result: Boolean = false): PendingIntent = PendingIntent.getActivity(
        this, if (result) RESULT_ID else ID,
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply { if (result) action = RESULT_ACTION },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun displayName(name: String): String {
        if (Lang.code != "en") return name
        return when {
            name.startsWith("Łączenie z ") -> "Connecting to " + name.removePrefix("Łączenie z ")
            name.startsWith("Przeglądam ") -> "Listing " + name.removePrefix("Przeglądam ").replace(" plików", " files")
            else -> Lang.t(name)
        }
    }

    private fun notification(current: ScanJob): Notification {
        val p = current.snapshot
        val cancelling = current.catalog.cancelled.get()
        val total = p.total.coerceAtLeast(0)
        val done = p.done.coerceIn(0, total)
        val name = if (cancelling) Lang.t("Przerywanie…") else displayName(p.name)
        val cancel = PendingIntent.getService(
            this, ID, Intent(this, ScanService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Mytify · " + Lang.t("Skanowanie biblioteki"))
            .setContentText(if (total > 0) "$done / $total · $name" else name)
            .setStyle(Notification.BigTextStyle().bigText(if (total > 0) "$done / $total · $name" else name))
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total, done, total == 0)
            .apply {
                if (!cancelling) addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, Lang.t("Przerwij"), cancel).build())
            }.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val current = active
        if (intent?.action == CANCEL) {
            current?.cancel()
            if (current != null) notifications.notify(ID, notification(current))
            else stopSelf()
            return START_NOT_STICKY
        }
        if (current == null) { stopSelf(); return START_NOT_STICKY }
        if (!started.compareAndSet(false, true)) return START_NOT_STICKY
        job = current
        try {
            startForeground(ID, notification(current))
            // Android 15 limits background dataSync services to six hours per 24h.
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Mytify:scan")
                .apply { acquire(6 * 60 * 60 * 1000L) }
        } catch (e: Exception) {
            complete(current, null, e)
            return START_NOT_STICKY
        }
        executor.execute {
            var report: JSONObject? = null
            var error: Throwable? = null
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                report = current.catalog.scan(current.source, current.explicit) { done, total, name ->
                    current.update(done, total, name)
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUpdate >= 400 || total > 0 && done == total) {
                        lastUpdate = now
                        main.post {
                            if (!destroyed && active === current) {
                                current.publish()
                                runCatching { notifications.notify(ID, notification(current)) }
                            }
                        }
                    }
                }
                if (current.catalog.cancelled.get()) report?.put("cancelled", true)
            } catch (e: Exception) {
                error = e
            } finally {
                main.post { complete(current, report, error) }
            }
        }
        return START_NOT_STICKY
    }

    private fun complete(current: ScanJob, report: JSONObject?, error: Throwable?) {
        if (active !== current) return
        active = null
        last = current
        started.set(false)
        job = null
        runCatching { current.catalog.close() }
        wake?.takeIf { it.isHeld }?.release()
        if (!destroyed) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        // Per-file commits already persist, even after cancellation. Reopen UI sees them.
        runCatching { LibraryChanges.changed() }
        runCatching { PlaybackService.instance?.libraryChanged() }
        current.finish(report, error)
        val added = report?.optInt("added") ?: 0
        val updated = report?.optInt("updated") ?: 0
        val issues = (report?.optJSONArray("errors")?.length() ?: 0)
        val cancelled = report?.optBoolean("cancelled") == true || current.catalog.cancelled.get()
        val title = when {
            error != null -> "Nie udało się zeskanować biblioteki"
            cancelled -> "Skanowanie przerwane"
            issues > 0 -> "Skanowanie zakończone z uwagami"
            else -> "Skanowanie zakończone"
        }
        val summary = Lang.t("Dodano") + ": $added · " + Lang.t("Zaktualizowano") + ": $updated" +
            (if (issues > 0) " · " + Lang.t("Uwagi") + ": $issues" else "")
        if (error != null || cancelled || added > 0 || updated > 0 || issues > 0 || current.explicit) {
            val result = report ?: obj("cancelled" to cancelled, "errors" to org.json.JSONArray().apply {
                error?.message?.let { put(it) }
            })
            getSharedPreferences("scan", MODE_PRIVATE).edit().putString("report", result.toString()).apply()
            runCatching {
                notifications.notify(RESULT_ID, Notification.Builder(this, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Mytify · " + Lang.t(title))
                    .setContentText(error?.message ?: summary)
                    .setContentIntent(openApp(result = true))
                    .setAutoCancel(true)
                    .build())
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        job?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        if (active === job) job?.cancel()
        wake?.takeIf { it.isHeld }?.release()
        executor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "mytify-scan"
        private const val ID = 213
        private const val RESULT_ID = 214
        private const val CANCEL = "pl.mytify.scan.CANCEL"
        internal const val RESULT_ACTION = "pl.mytify.scan.RESULT"
        @Volatile internal var active: ScanJob? = null
            private set
        internal var last: ScanJob? = null
            private set

        /** Only called on the activity's main thread while it is visible. */
        internal fun launch(context: Context, id: String?, explicit: Boolean): ScanJob {
            check(active == null) { Lang.t("Skanowanie już trwa") }
            val job = ScanJob(context, id, explicit)
            active = job
            try {
                context.startForegroundService(Intent(context, ScanService::class.java))
            } catch (e: Exception) {
                active = null
                job.catalog.close()
                throw e
            }
            return job
        }
    }
}
