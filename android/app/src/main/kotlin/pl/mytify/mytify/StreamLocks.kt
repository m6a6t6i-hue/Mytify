package pl.mytify.mytify

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/** Keeps the processor and Wi-Fi on while a receiver plays files this phone serves. */
internal class StreamLocks(context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val cpu =
        context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Mytify:receiver")
            ?.apply { setReferenceCounted(false) }

    @Suppress("DEPRECATION")
    private val wifi =
        context.applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Mytify:receiver")
            ?.apply { setReferenceCounted(false) }
    private val release = Runnable { close() }
    var held = false
        private set

    /** Between tracks the receiver stops for a moment: the locks stay for a few seconds. */
    fun hold(on: Boolean) {
        if (on) {
            handler.removeCallbacks(release)
            if (!held) {
                held = true
                runCatching { cpu?.acquire(12 * 60 * 60 * 1000L) }
                runCatching { wifi?.acquire() }
            }
        } else if (held && !handler.hasCallbacks(release)) handler.postDelayed(release, 10_000)
    }

    fun close() {
        handler.removeCallbacks(release)
        held = false
        runCatching { cpu?.takeIf { it.isHeld }?.release() }
        runCatching { wifi?.takeIf { it.isHeld }?.release() }
    }
}
