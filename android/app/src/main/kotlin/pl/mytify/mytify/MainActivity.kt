package pl.mytify.mytify

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

@UnstableApi
class MainActivity : FlutterActivity() {
    private lateinit var catalog: Catalog
    private lateinit var online: OnlineMetadata
    private val worker = Executors.newSingleThreadExecutor()
    private val networkWorker = Executors.newSingleThreadExecutor()
    private val audioWorker = Executors.newSingleThreadExecutor()
    /** Connection tests and folder browsing may wait for a slow NAS; never block the library. */
    private val sourceWorker = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private val uiExecutor = java.util.concurrent.Executor { main.post(it) }
    private var events: EventChannel.EventSink? = null
    private var picker: MethodChannel.Result? = null
    private var libraryNotify: (() -> Unit)? = null
    private var transferScanner: MethodChannel.Result? = null
    private var pickerKind = ""
    private var lyricExport:String?=null
    private var relinkId: String? = null
    private val importing = AtomicBoolean(false)
    private var libraryBridge: MethodChannel? = null
    private var scanJob: ScanJob? = null
    private var scanObserver: ScanObserver? = null
    private fun scanBusy() = importing.get() || ScanService.active != null

    private fun detachScan() {
        scanObserver?.let { scanJob?.remove(it) }
        scanJob = null
        scanObserver = null
    }

    private fun observeScan(job: ScanJob, r: MethodChannel.Result) {
        detachScan()
        val observer = ScanObserver(
            progress = { done, total, name -> progress(done, total, name) },
            finished = { report, error ->
                detachScan()
                if (!isDestroyed) {
                    if (error != null) r.error("mytify", error.message, null)
                    else complete(r, report)
                }
            },
        )
        scanJob = job
        scanObserver = observer
        job.observe(observer)
    }

    private fun startScan(id: String?, explicit: Boolean, r: MethodChannel.Result) {
        val job = ScanService.launch(applicationContext, id, explicit)
        // The job does not depend on the permission result; a denial only hides notifications.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            val prefs = getSharedPreferences("ui", MODE_PRIVATE)
            if (!prefs.getBoolean("scanNotificationAsked", false)) {
                prefs.edit().putBoolean("scanNotificationAsked", true).apply()
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 411)
            }
        }
        observeScan(job, r)
    }
    private var controller: MediaController? = null
    private var controllerFuture:
        com.google.common.util.concurrent.ListenableFuture<MediaController>? =
        null

    override fun configureFlutterEngine(engine: FlutterEngine) {
        super.configureFlutterEngine(engine)
        catalog = Catalog(applicationContext)
        online = OnlineMetadata(applicationContext, catalog)
        sourceWorker.execute {
            runCatching { NetworkSources.probe(applicationContext) }
            // Downloads interrupted by closing the app continue now.
            runCatching { Downloads(applicationContext, catalog).refreshKept() }
            runCatching { Downloads.kick(applicationContext) }
        }
        EventChannel(engine.dartExecutor.binaryMessenger, "pl.mytify/import")
            .setStreamHandler(
                object : EventChannel.StreamHandler {
                    override fun onListen(args: Any?, sink: EventChannel.EventSink) {
                        events = sink
                        ScanService.active?.let { job ->
                            val p = job.snapshot
                            progress(p.done, p.total, p.name)
                        }
                    }

                    override fun onCancel(args: Any?) {
                        events = null
                    }
                }
            )
        val bridge = MethodChannel(engine.dartExecutor.binaryMessenger, "pl.mytify/library")
        bridge.setMethodCallHandler(::handle)
        libraryBridge = bridge
        libraryNotify = { bridge.invokeMethod("libraryChanged", null) }
        LibraryChanges.listeners.add(libraryNotify!!)
        controllerFuture =
            MediaController.Builder(
                    this,
                    SessionToken(this, ComponentName(this, PlaybackService::class.java)),
                )
                .buildAsync()
                .also { f ->
                    f.addListener(
                        {
                            runCatching {
                                controller = f.get()
                                consumeVoiceSearch(intent)
                            }
                        },
                        uiExecutor,
                    )
                }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeVoiceSearch(intent)
        if (intent.action == ScanService.RESULT_ACTION) libraryBridge?.invokeMethod("scanResultOpened", null)
    }

    private fun consumeVoiceSearch(value: Intent?) {
        val player = controller ?: return
        val item = voiceSearchItem(value) ?: return
        setIntent(Intent(value).setAction(null))
        player.setMediaItem(item)
        player.prepare()
        player.play()
    }

    private fun complete(r: MethodChannel.Result, v: Any?) {
        if (!isDestroyed) r.success(v?.toString() ?: "null")
    }

    private fun background(
        r: MethodChannel.Result,
        executor: java.util.concurrent.Executor = worker,
        task: () -> Any?,
    ) {
        executor.execute {
            try {
                val v = task()
                main.post { complete(r, v) }
            } catch (e: Exception) {
                main.post {
                    if (!isDestroyed)
                        r.error("mytify", e.message ?: "Operacja nie powiodła się", null)
                }
            }
        }
    }

    /** The default web browser, or any browser when no default is set. */
    private fun browserPackage(): String? {
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.org/")).addCategory(Intent.CATEGORY_BROWSABLE)
        val pm = packageManager
        pm.resolveActivity(probe, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
            ?.takeIf { it != "android" }
            ?.let { return it }
        return pm.queryIntentActivities(probe, 0).firstOrNull()?.activityInfo?.packageName
    }

    private fun changed() {
        PlaybackService.instance?.libraryChanged()
    }

    private fun progress(done: Int, total: Int, name: String) {
        main.post {
            events?.success(obj("done" to done, "total" to total, "name" to name).toString())
        }
    }

    private fun handle(call: MethodCall, r: MethodChannel.Result) {
        try {
            when (call.method) {
                "localLyrics" -> background(r, networkWorker) { catalog.localLyrics(call.arguments as String) ?: JSONObject.NULL }
                "findLyrics" -> background(r, networkWorker) { LyricsLookup.find(JSONObject(call.arguments as String)) ?: JSONObject.NULL }
                "transfer" -> {
                    val args = JSONObject(call.arguments as String)
                    if (
                        args.optString("action") in listOf("startDownload", "resume") &&
                            android.os.Build.VERSION.SDK_INT >= 33 &&
                            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                                android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        requestPermissions(
                            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                            410,
                        )
                    }
                    if (args.optString("action") == "scan") {
                        check(transferScanner == null)
                        transferScanner = r
                        val options =
                            com.journeyapps.barcodescanner
                                .ScanOptions()
                                .setDesiredBarcodeFormats(
                                    com.journeyapps.barcodescanner.ScanOptions.QR_CODE
                                )
                                .setPrompt("Zeskanuj kod Mytify z komputera lub telefonu")
                                .setBeepEnabled(false)
                                .setOrientationLocked(false)
                        startActivityForResult(options.createScanIntent(this), 409)
                    } else
                        background(r, networkWorker) {
                            val m = TransferManager.get(this)
                            when (args.optString("action")) {
                                // This phone shares its own music with another phone.
                                "share" -> PhoneShare.get(this).command(args.getJSONObject("request"))
                                "pair" -> m.pair(args.getString("link"))
                                "manifest" -> m.manifest(args.getString("id"))
                                "startDownload" -> {
                                    m.prepare(
                                        args.getString("id"),
                                        args.getJSONArray("ids").strings(),
                                        args.optJSONArray("playlists")?.strings() ?: emptyList(),
                                    )
                                    main.post {
                                        try {
                                            TransferService.launch(this)
                                        } catch (e: Exception) {
                                            m.pause()
                                            m.release()
                                        }
                                    }
                                    m.status()
                                }
                                "resume" -> {
                                    m.reserveResume()
                                    main.post {
                                        try {
                                            TransferService.launch(this)
                                        } catch (e: Exception) {
                                            m.pause()
                                            m.release()
                                        }
                                    }
                                    m.status()
                                }
                                "pause" -> {
                                    m.pause()
                                    m.status()
                                }
                                "forget" -> {
                                    m.forget(args.getString("id"))
                                    m.status()
                                }
                                "discard" -> {
                                    m.discard()
                                    m.status()
                                }
                                "deleteCopies" -> {
                                    m.deleteCopies(args.getString("id"))
                                    m.status()
                                }
                                else -> m.status()
                            }
                        }
                }
                "takeScanReport" -> {
                    val opened = intent.action == ScanService.RESULT_ACTION
                    if (opened) setIntent(Intent(intent).setAction(null))
                    val saved = if (opened) getSharedPreferences("scan", MODE_PRIVATE).getString("report", null) else null
                    complete(r, saved?.let { JSONObject(it) } ?: JSONObject.NULL)
                }
                "scanRunning" -> complete(r, ScanService.active != null)
                "attachScan" -> {
                    val job = ScanService.active ?: ScanService.last
                    if (job != null) observeScan(job, r)
                    else complete(r, obj("cancelled" to true))
                }
                "cancel" -> {
                    ScanService.active?.cancel()
                    complete(r, JSONObject.NULL)
                }
                "import",
                "relink" -> {
                    check(!scanBusy() && picker == null) { "Poczekaj na zakończenie importu" }
                    pickerKind =
                        if (call.method == "relink" || call.argument<Boolean>("folder") == true)
                            "folder"
                        else "files"
                    relinkId = if (call.method == "relink") call.argument<String>("id") else null
                    openPicker(
                        r,
                        if (pickerKind == "folder") Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        else
                            Intent(Intent.ACTION_OPEN_DOCUMENT)
                                .setType("*/*")
                                .putExtra(
                                    Intent.EXTRA_MIME_TYPES,
                                    arrayOf("audio/*", "application/ogg"),
                                )
                                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true),
                    )
                }
                "publishJellyfin", "publishPlex" -> {
                    val args=JSONObject(call.arguments as String)
                    background(r,sourceWorker){
                        val raw=args.getJSONArray("ids")
                        require(raw.length() in 1..10000)
                        val ids=(0 until raw.length()).map{raw.getString(it)}
                        obj("id" to if(call.method=="publishPlex")catalog.publishPlex(args.getString("source"),args.getString("name"),ids) else catalog.publishJellyfin(args.getString("source"),args.getString("name"),ids))
                    }
                }
                "networkProtocols" -> r.success(JSONArray(NetworkSources.protocols).toString())
                "downloads" -> {
                    val args = JSONObject(call.arguments as String)
                    background(r, sourceWorker) {
                        val d = Downloads(applicationContext, catalog)
                        val ids = args.optJSONArray("ids")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
                        when (args.getString("action")) {
                            "status" -> d.status()
                            "estimate" -> d.estimate(ids)
                            "add" -> obj("queued" to d.add(ids, "user"))
                            "pause" -> obj("ok" to true).also { d.pause(args.optBoolean("paused")) }
                            "cancel" -> obj("ok" to true).also { d.cancel(ids) }
                            "remove" -> obj("ok" to true).also { d.remove(ids) }
                            "keep" -> obj("ok" to true).also { d.keep(args.getString("playlist"), args.optBoolean("keep")) }
                            "cellular" -> obj("ok" to true).also {
                                d.cellular = args.optBoolean("cellular")
                                Downloads.kick(applicationContext)
                            }
                            else -> error("Nieznana operacja.")
                        }
                    }
                }
                "played" -> {
                    val id = call.arguments as String
                    background(r, sourceWorker) {
                        catalog.played(id)
                        // Sent now if the server is reachable, otherwise kept for later.
                        catalog.serverLocations(id).map { it.first }.distinct().forEach { runCatching { catalog.flushPending(it) } }
                        obj("ok" to true)
                    }
                }
                "probeSources" ->
                    // Before playing from a NAS: reach the shares now (the app waits with a time limit).
                    background(r, sourceWorker) {
                        NetworkSources.probe(applicationContext)
                        obj("ok" to true)
                    }
                "plexAuth" -> {
                    val args=JSONObject(call.arguments as String)
                    background(r,sourceWorker){
                        if(args.optString("action")=="connect")check(!scanBusy()){"Zaczekaj na zakończenie skanowania."}
                        PlexCloud.action(applicationContext,catalog,args).also{if(args.optString("action")=="connect")changed()}
                    }
                }
                "testSource", "browseSource", "saveSource" -> {
                    val args = JSONObject(call.arguments as String)
                    // A new source comes with "id": null, which optString turns into the text "null".
                    val id = args.text("id")
                    val config = args.getJSONObject("config")
                    background(r, sourceWorker) {
                        when (call.method) {
                            "testSource" -> NetworkSources.test(applicationContext, id, config)
                            "browseSource" ->
                                NetworkSources.browse(applicationContext, id, config, args.optString("path"))
                            else -> {
                                check(!scanBusy() || id == null) { "Zaczekaj na zakończenie skanowania." }
                                obj("id" to catalog.saveNetwork(id, config)).also { changed() }
                            }
                        }
                    }
                }
                "shop" -> {
                    val args = call.arguments as Map<*, *>
                    background(r, sourceWorker) { Shop.search(args["query"] as? String ?: "", args["country"] as? String ?: "") }
                }
                "radio" -> {
                    val args = JSONObject(call.arguments as String)
                    background(r, sourceWorker) {
                        when (args.optString("action")) {
                            "search" ->
                                org.json.JSONArray(
                                    Radio.search(
                                        name = args.optString("name"),
                                        tag = args.optString("tag"),
                                        country = args.optString("country"),
                                        order = args.optString("order"),
                                        limit = args.optInt("limit", 40),
                                        offset = args.optInt("offset", 0),
                                        language = args.optString("language"),
                                        codec = args.optString("codec"),
                                        bitrateMin = args.optString("bitrateMin").toIntOrNull() ?: 0,
                                    ).map { it.json() }
                                )
                            "click" -> obj("url" to Radio.click(args.optString("id")))
                            "probe" -> Radio.probe(args.optString("url").trim())
                            "favorites" -> {
                                val a = args.optJSONArray("stations") ?: org.json.JSONArray()
                                Radio.setFavorites(applicationContext, (0 until a.length()).mapNotNull { Radio.Station.from(a.getJSONObject(it)) })
                                PlaybackService.instance?.libraryChanged()
                                obj("ok" to true)
                            }
                            else -> error("Nieznana operacja radia")
                        }
                    }
                }
                "sourceSettings" -> {
                    val id = call.arguments as String
                    background(r) {
                        (catalog.sourceSettings(id) ?: error("To źródło nie ma ustawień sieciowych."))
                            .put("hasPassword", !Secrets.load(applicationContext, id).isNullOrEmpty())
                    }
                }
                "openUrl" -> {
                    val url = call.argument<String>("url").orEmpty()
                    require(url.startsWith("https://") || url.startsWith("http://")) { "Nieprawidłowy adres" }
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    // Store apps (Bandcamp) claim their links and open on the home screen,
                    // losing the search: send these to the web browser instead.
                    if (call.argument<Boolean>("browser") == true) browserPackage()?.let { intent.setPackage(it) }
                    startActivity(intent)
                    r.success(null)
                }
                "pickM3u" -> {
                    check(picker==null && !scanBusy())
                    pickerKind="m3uOpen"
                    openPicker(r,Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"))
                }
                "saveM3u" -> {
                    check(picker==null && !scanBusy())
                    val args=JSONObject(call.arguments as String)
                    val ext=args.optString("extension")
                    val text=args.optString("text")
                    require(ext in listOf("m3u","m3u8") && text.isNotBlank() && text.toByteArray(Charsets.UTF_8).size<=524288 && '\u0000' !in text)
                    val title=args.optString("title").filter{!it.isISOControl() && it !in "\\/:*?\"<>|"}.take(80).trim(' ','.').ifEmpty{"playlist"}
                    pickerKind="m3uSave"
                    lyricExport=text
                    try{
                        openPicker(r,Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType("audio/x-mpegurl").putExtra(Intent.EXTRA_TITLE,title+"."+ext).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
                    }catch(e:Exception){lyricExport=null;throw e}
                }
                "pickLyrics" -> {
                    check(picker==null && !scanBusy())
                    pickerKind="lyricsOpen"
                    openPicker(r,Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"))
                }
                "exportLyrics" -> {
                    check(picker==null && !scanBusy())
                    val args=JSONObject(call.arguments as String)
                    val ext=args.optString("extension")
                    val text=args.optString("text")
                    require(ext in listOf("lrc","txt","ttml") && text.isNotBlank() && text.toByteArray(Charsets.UTF_8).size<=262144 && '\u0000' !in text)
                    val title=args.optString("title").filter{!it.isISOControl() && it !in "\\/:*?\"<>|"}.take(80).trim(' ','.').ifEmpty{"lyrics"}
                    pickerKind="lyricsSave"
                    lyricExport=text
                    try{
                        openPicker(r,Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType("text/plain").putExtra(Intent.EXTRA_TITLE,title+"."+ext).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
                    }catch(e:Exception){lyricExport=null;throw e}
                }
                "chooseCover" -> {
                    check(picker == null && !scanBusy())
                    pickerKind = "cover"
                    openPicker(r, Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*"))
                }
                "rescan" -> {
                    check(picker == null && !scanBusy()) { Lang.t("Skanowanie już trwa") }
                    startScan(call.argument<String>("id"), false, r)
                }
                "audioDevices" -> {
                    PlaybackService.instance?.enableCast()
                    background(r,networkWorker){
                        val devices=NetworkDevices.discover(this)
                        PlaybackService.instance?.castEntries()?.forEach{devices.put(it)}
                        devices
                    }
                }
                "audioState" -> withPlayer(r) {
                    PlaybackService.instance?.snapshotCurrent(call.argument<String>("queueToken"))
                        ?: error("Usługa odtwarzania jest niedostępna")
                }
                "audioWaveform" -> {
                    r.success((PlaybackService.instance?.waveform() ?: JSONObject.NULL).toString())
                }
                "audioLevels" -> {
                    val bands = PlaybackService.instance?.levelBands()
                    r.success(JSONObject().put("bands", bands?.let { JSONArray(it.toList()) } ?: JSONObject.NULL).toString())
                }
                "setLanguage" -> {
                    Lang.set(applicationContext, call.arguments as? String ?: "pl")
                    // Android Auto and the notification buttons follow at once.
                    PlaybackService.instance?.libraryChanged()
                    r.success(null)
                }
                "systemOutput" -> r.success(systemOutput())
                "openSystemOutputs" -> r.success(openSystemOutputs())
                "keepScreenOn" -> {
                    if (call.arguments == true) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    r.success(null)
                }
                "audioCommand" -> {
                    val args = call.arguments as Map<*, *>
                    if (args["action"] == "radio") {
                        val station =
                            Radio.Station.from(
                                JSONObject()
                                    .put("id", args["id"] as? String ?: "")
                                    .put("url", args["url"] as? String ?: "")
                                    .put("name", args["name"] as? String ?: "")
                                    .put("logo", args["logo"] as? String ?: "")
                                    .put("codec", args["codec"] as? String ?: "")
                                    .put("bitrate", (args["bitrate"] as? Number)?.toInt() ?: 0)
                                    .put("hls", args["hls"] == true)
                            ) ?: error(Lang.t("Nieprawidłowa stacja."))
                        // The list next/previous walk through (favourites first), built by the app.
                        val others =
                            (args["stations"] as? List<*>).orEmpty().mapNotNull { v ->
                                (v as? Map<*, *>)?.let { m -> Radio.Station.from(JSONObject(m.mapKeys { it.key.toString() })) }
                            }
                        audioWorker.execute {
                            try {
                                // If the playlist cannot be read now, the player opens it itself
                                // when the stream starts (and retries), so the tap is not lost.
                                val (url, hls) = runCatching { Radio.resolve(station.url) }.getOrElse { station.url to false }
                                val ready = station.copy(url = url, hls = hls || station.hls)
                                Radio.remember(applicationContext, ready)
                                val (list, at) =
                                    if (others.isEmpty()) Radio.queue(applicationContext, ready)
                                    else (others.map { if (it.id == ready.id) ready else it }.let { l -> if (l.any { it.id == ready.id }) l else listOf(ready) + l }).let { l -> l to l.indexOfFirst { it.id == ready.id } }
                                Radio.see(applicationContext, list)
                                val items = list.map { if (it.id == ready.id) Radio.item(ready) else Radio.item(it) }
                                main.post {
                                    withPlayer(r) { p ->
                                        PlaybackService.instance?.clearError()
                                        p.setMediaItems(items, at, androidx.media3.common.C.TIME_UNSET)
                                        p.prepare()
                                        p.play()
                                        snapshot(p)
                                    }
                                }
                            } catch (e: Exception) {
                                main.post { if (!isDestroyed) r.error("audio", e.message, null) }
                            }
                        }
                    } else if (args["action"] == "load") {
                        val ids = (args["ids"] as List<*>).map { it as String }
                        require(ids.isNotEmpty() && ids.size <= 10000)
                        audioWorker.execute {
                            try {
                                val items = reachingNetwork(ids) { ids.map { mediaItem(it) } }
                                main.post {
                                    withPlayer(r) { p ->
                                        p.setMediaItems(
                                            items,
                                            ((args["index"] as? Number)?.toInt() ?: 0).coerceIn(
                                                0,
                                                items.lastIndex,
                                            ),
                                            0,
                                        )
                                        PlaybackService.instance?.clearError()
                                        p.prepare()
                                        p.play()
                                        snapshot(p)
                                    }
                                }
                            } catch (e: Exception) {
                                main.post { if (!isDestroyed) r.error("audio", e.message, null) }
                            }
                        }
                    } else
                        withPlayer(r) { p ->
                            // A station has no queue and no timeline to move in.
                            val onAir = p.currentMediaItem?.mediaId?.startsWith("radio:") == true
                            if (onAir && args["action"] in setOf("seek", "shuffle", "jump")) return@withPlayer snapshot(p)
                            // On air, next and previous change the station (the list wraps around).
                            if (onAir && (args["action"] == "next" || args["action"] == "previous")) {
                                if (p.mediaItemCount > 1) {
                                    PlaybackService.instance?.clearError()
                                    if (args["action"] == "next") p.seekToNextMediaItem() else p.seekToPreviousMediaItem()
                                    if (p.playbackState == Player.STATE_IDLE) p.prepare()
                                    p.play()
                                }
                                return@withPlayer snapshot(p)
                            }
                            when (args["action"]) {
                                "play" -> {
                                    PlaybackService.instance?.clearError()
                                    if (
                                        p.playbackState == Player.STATE_IDLE ||
                                            p.playerError != null
                                    )
                                        p.prepare()
                                    if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
                                    p.play()
                                }
                                "pause" -> p.pause()
                                "stop" -> {
                                    p.stop()
                                    p.clearMediaItems()
                                }
                                "next" ->
                                    if (p.hasNextMediaItem()) {
                                        PlaybackService.instance?.clearError()
                                        p.seekToNextMediaItem()
                                        if (p.playbackState == Player.STATE_IDLE) p.prepare()
                                    } else {
                                        p.pause()
                                        p.seekTo(p.duration.coerceAtLeast(0))
                                    }
                                "previous" ->
                                    if (p.currentPosition > 3000) p.seekTo(0)
                                    else if (p.hasPreviousMediaItem()) {
                                        PlaybackService.instance?.clearError()
                                        p.seekToPreviousMediaItem()
                                        if (p.playbackState == Player.STATE_IDLE) p.prepare()
                                    } else p.seekTo(0)
                                "seek" ->
                                    p.seekTo(
                                        ((args["positionMs"] as? Number)?.toLong() ?: 0).coerceIn(
                                            0,
                                            p.duration.coerceAtLeast(0),
                                        )
                                    )
                                "volume" -> {
                                    val v =
                                        ((args["value"] as Number).toFloat() / 100f).coerceIn(
                                            0f,
                                            1f,
                                        )
                                    PlaybackService.instance?.setNetworkVolume(v)
                                    p.volume = v
                                }
                                "repeat" ->
                                    p.repeatMode =
                                        if (args["value"] == true) Player.REPEAT_MODE_ALL
                                        else Player.REPEAT_MODE_OFF
                                "shuffle" -> p.shuffleModeEnabled = args["value"] == true
                                "usbDirect" -> PlaybackService.instance?.setUsbDirect(args["enabled"] == true)
                                "usbPcm32" -> PlaybackService.instance?.setUsbPcm32(args["enabled"] == true)
                                "replayGain" -> ReplayGain.set(args["mode"] as? String, applicationContext)
                                "crossfeed" -> HeadphoneCrossfeed.set((args["mode"] as? Number)?.toInt() ?: 0, applicationContext)
                                "analyzeLoudness" -> PlaybackService.instance?.analyzeLoudness()
                                "analyzeAlbumLoudness" -> PlaybackService.instance?.analyzeLoudness((args["ids"] as? List<*>)?.map { it as String } ?: error("Invalid album"))
                                "cancelLoudness" -> PlaybackService.instance?.cancelLoudness()
                                "equalizer" ->
                                    Equalizer.set(
                                        args["enabled"] == true,
                                        (args["gains"] as? List<*>).orEmpty().map { (it as? Number)?.toFloat() ?: 0f },
                                        applicationContext,
                                    )
                                "parametricEqualizer" ->
                                    Equalizer.set(
                                        args["enabled"] == true, Equalizer.gains.toList(), applicationContext,
                                        ParametricEq((args["bands"] as? List<*>).orEmpty().take(20).mapNotNull { (it as? Map<*, *>)?.let(EqBand::fromMap) }, (args["preampDb"] as? Number)?.toFloat() ?: 0f),
                                    )
                                "jump" -> {
                                    val i =
                                        (0 until p.mediaItemCount).firstOrNull {
                                            p.getMediaItemAt(it).mediaId == args["id"]
                                        } ?: error("Utwór nie należy do kolejki")
                                    p.seekTo(i, 0)
                                    p.prepare()
                                    p.play()
                                }
                                "device" ->
                                    PlaybackService.instance?.selectDevice(args["id"] as String)
                                "retryReceiver" -> PlaybackService.instance?.retryReceiver()
                                "cancelOutputChange" -> PlaybackService.instance?.cancelOutputChange()
                                "pin" ->
                                    PlaybackService.instance?.submitPin(args["value"] as String)
                                "receiverPower" -> PlaybackService.instance?.wakeReceiver()
                                else -> error("Nieznane polecenie audio")
                            }
                            PlaybackService.instance?.save()
                            snapshot(p)
                        }
                }
                else ->
                    background(r) {
                        when (call.method) {
                            "load" -> catalog.load()
                            "loadDelta" -> catalog.loadDelta(call.argument<String>("revision"))
                            "artistPhotos" -> catalog.artistPhotos()
                            "sources" -> catalog.sourceList()
                            "folderLocations" -> catalog.folderLocations(call.arguments as String)
                            "uri" ->
                                JSONObject.quote(catalog.uri(call.arguments as String).toString())
                            "like" -> {
                                val liked = call.argument<String>("id")!!
                                catalog.like(liked, call.argument<Boolean>("value") == true)
                                // Music servers get the change now if reachable, otherwise later.
                                sourceWorker.execute {
                                    catalog.serverLocations(liked).map { it.first }.distinct().forEach {
                                        runCatching { catalog.flushPending(it) }
                                    }
                                }
                                changed()
                                JSONObject.NULL
                            }
                            "remove" -> {
                                check(!scanBusy()) { Lang.t("Skanowanie już trwa") }
                                catalog.remove(call.arguments as String)
                                changed()
                                JSONObject.NULL
                            }
                            "forget" -> {
                                check(!scanBusy()) { Lang.t("Skanowanie już trwa") }
                                catalog.forget(call.arguments as String)
                                changed()
                                JSONObject.NULL
                            }
                            "edit" -> {
                                catalog.edit(JSONArray(call.arguments as String))
                                changed()
                                JSONObject.NULL
                            }
                            "reset" -> {
                                catalog.reset((call.arguments as List<*>).map { it as String })
                                changed()
                                JSONObject.NULL
                            }
                            "playlists" -> PlaylistStore(catalog).list()
                            "savePlaylist" -> {
                                val id =
                                    PlaylistStore(catalog)
                                        .save(
                                            call.argument<String>("id"),
                                            call.argument<String>("name")!!,
                                            call.argument<List<String>>("ids")!!,
                                        )
                                // A playlist kept offline downloads what was added to it.
                                sourceWorker.execute { runCatching { Downloads(applicationContext, catalog).refreshKept() } }
                                changed()
                                JSONObject.quote(id)
                            }
                            "deletePlaylist" -> {
                                PlaylistStore(catalog).delete(call.arguments as String)
                                changed()
                                JSONObject.NULL
                            }
                            "findReleases" ->
                                online.search(
                                    call.argument<String>("album") ?: "",
                                    call.argument<String>("artist") ?: "",
                                )
                            "releaseDetails" -> online.details(call.arguments as String)
                            "downloadCover" -> online.cover(call.arguments as String)
                            else -> error("Nieznana operacja")
                        }
                    }
            }
        } catch (e: Exception) {
            r.error("mytify", e.message, null)
        }
    }

    /**
     * Builds the queue; when its NAS was marked offline (often it is only waking up or the
     * Wi-Fi is not ready yet), reaches it again for up to 15 s before giving up. The app's
     * play button spins meanwhile. Runs on a worker thread.
     */
    private fun <T> reachingNetwork(ids: List<String>, build: () -> T): T {
        val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
        while (true) {
            try {
                return build()
            } catch (e: Exception) {
                val waiting = ids.take(100).any { runCatching { catalog.waitsForNetwork(it) }.getOrDefault(false) }
                if (!waiting) throw e
                if (android.os.SystemClock.elapsedRealtime() > deadline)
                    throw IllegalStateException(Lang.t("Serwer z muzyką nie odpowiada. Sprawdź, czy NAS jest włączony i w tej samej sieci."))
                val started = android.os.SystemClock.elapsedRealtime()
                runCatching { NetworkSources.probe(applicationContext) }
                val spent = android.os.SystemClock.elapsedRealtime() - started
                if (spent < 1500) Thread.sleep(1500 - spent)
            }
        }
    }

    private fun mediaItem(id: String): MediaItem {
        val t = catalog.track(id)
        return MediaItem.Builder()
            .setMediaId(id)
            .setUri(catalog.uri(id))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(t.optString("title"))
                    .setArtist(t.optString("artist"))
                    .setAlbumTitle(t.optString("album"))
                    .setArtworkUri(catalog.artwork(id))
                    .build()
            )
            .build()
    }

    private fun withPlayer(r: MethodChannel.Result, task: (MediaController) -> JSONObject) {
        if (isDestroyed) return
        val p = controller
        if (p == null || !p.isConnected) {
            val f = controllerFuture
            if (f == null) {
                r.error("audio", "Brak usługi odtwarzania", null)
                return
            }
            f.addListener(
                {
                    if (!isDestroyed)
                        try {
                            val ready = f.get()
                            controller = ready
                            check(ready.isConnected)
                            complete(r, task(ready))
                        } catch (e: Exception) {
                            r.error("audio", "Nie można połączyć z odtwarzaczem", null)
                        }
                },
                uiExecutor,
            )
            return
        }
        try {
            complete(r, task(p))
        } catch (e: Exception) {
            r.error("audio", e.message, null)
        }
    }

    private fun snapshot(p: Player): JSONObject =
        PlaybackService.instance?.snapshotCurrent() ?: error("Usługa odtwarzania jest niedostępna")

    private fun openPicker(r: MethodChannel.Result, intent: Intent) {
        picker = r
        try {
            startActivityForResult(
                intent.addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                ),
                407,
            )
        } catch (e: Exception) {
            picker = null
            throw e
        }
    }

    @Deprecated("SAF activity result retained for FlutterActivity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 409) {
            val r = transferScanner
            transferScanner = null
            if (r != null)
                complete(
                    r,
                    if (resultCode == RESULT_OK)
                        org.json.JSONObject.quote(data?.getStringExtra("SCAN_RESULT"))
                    else JSONObject.NULL,
                )
            return
        }
        if (requestCode != 407) return
        val r = picker ?: return
        picker = null
        if (resultCode != RESULT_OK || data == null) {
            lyricExport=null
            complete(r, when(pickerKind){
                "cover","lyricsOpen","m3uOpen" -> JSONObject.NULL
                "lyricsSave","m3uSave" -> false
                else -> obj("cancelled" to true)
            })
            return
        }
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        if (uris.isEmpty()) {
            r.error("picker", "Nie wybrano plików", null)
            return
        }
        val kind = pickerKind
        if(kind=="m3uOpen"){
            background(r){
                val uri=uris.first()
                val text=contentResolver.openInputStream(uri)?.use{LocalLyrics.text(readLimited(it,524288))}
                    ?: error("Nieprawidłowa playlista UTF-8/UTF-16")
                val name=contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use{c->
                    if(c.moveToFirst())c.getString(0).substringBeforeLast('.') else "Playlist"
                } ?: "Playlist"
                val base=if(uri.authority=="com.android.externalstorage.documents")runCatching{
                    val id=android.provider.DocumentsContract.getDocumentId(uri)
                    val volume=id.substringBefore(':')
                    val rest=id.substringAfter(':',"")
                    val root=if(volume=="primary")android.os.Environment.getExternalStorageDirectory().path
                    else if(volume.matches(Regex("[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}")))"/storage/"+volume else ""
                    if(root.isEmpty()||rest.isEmpty()||rest.split('/').any{it=="."||it==".."})""
                    else root+"/"+rest.substringBeforeLast('/',"")
                }.getOrDefault("") else ""
                obj("text" to text,"name" to name,"base" to base)
            }
            return
        }
        if(kind=="lyricsOpen"){
            background(r){
                val text=contentResolver.openInputStream(uris.first())?.use{LocalLyrics.text(readLimited(it,262144))}
                    ?: error("Nieprawidłowy plik tekstu")
                JSONObject.quote(text)
            }
            return
        }
        if(kind=="lyricsSave" || kind=="m3uSave"){
            val text=lyricExport
            lyricExport=null
            if(text==null){r.error("picker","Brak tekstu",null);return}
            background(r){
                val stream=contentResolver.openOutputStream(uris.first(),"w") ?: error("Nie można zapisać tekstu")
                stream.use{it.write(text.toByteArray(Charsets.UTF_8))}
                true
            }
            return
        }
        val relink = relinkId
        if (kind == "cover") {
            background(r) {
                (contentResolver.openInputStream(uris.first())
                        ?: error("Nie można otworzyć obrazu"))
                    .use { catalog.storeCover(readLimited(it, 8 * 1024 * 1024)) }
            }
            return
        }
        importing.set(true)
        worker.execute {
            try {
                uris.distinct().forEach { uri ->
                    try {
                        contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    } catch (e: SecurityException) {
                        error(
                            "Dostawca nie pozwala zapamiętać dostępu. Wybierz pliki w pamięci telefonu lub folder Muzyka."
                        )
                    }
                }
                val id = catalog.addSource(uris.distinct(), kind == "folder", relink)
                main.post {
                    importing.set(false)
                    if (!isDestroyed) {
                        try {
                            startScan(id, true, r)
                        } catch (e: Exception) {
                            r.error("mytify", e.message, null)
                        }
                    }
                }
            } catch (e: Exception) {
                main.post {
                    importing.set(false)
                    if (!isDestroyed) r.error("mytify", e.message, null)
                }
            }
        }
    }

    override fun onDestroy() {
        libraryNotify?.let { LibraryChanges.listeners.remove(it) }
        libraryNotify = null
        transferScanner?.error("cancelled", "Skanowanie przerwane", null)
        transferScanner = null
        if(pickerKind in listOf("lyricsOpen","lyricsSave","m3uOpen","m3uSave")){
            picker?.error("cancelled","Wybór pliku przerwany",null)
            picker=null
            lyricExport=null
        }
        detachScan()
        libraryBridge = null
        worker.shutdown()
        audioWorker.shutdown()
        networkWorker.shutdown()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        events = null
        super.onDestroy()
    }

    /** Where Android sends media right now (when Mytify plays on "this phone"). */
    private fun systemOutput(): Map<String, Any> {
        val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
        val routed =
            if (android.os.Build.VERSION.SDK_INT >= 33)
                runCatching {
                        am.getAudioDevicesForAttributes(
                            android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .build()
                        )
                    }
                    .getOrDefault(emptyList())
            else emptyList()
        val pool = routed.ifEmpty { am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).toList() }
        fun kind(d: android.media.AudioDeviceInfo) =
            when (d.type) {
                android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                26, // TYPE_BLE_HEADSET
                27, // TYPE_BLE_SPEAKER
                30 -> "bluetooth" // TYPE_BLE_BROADCAST
                android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
                android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> "usb"
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired"
                android.media.AudioDeviceInfo.TYPE_HDMI -> "hdmi"
                android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
                else -> ""
            }
        val rank = listOf("bluetooth", "usb", "wired", "hdmi", "speaker")
        val d = pool.filter { kind(it).isNotEmpty() }.minByOrNull { rank.indexOf(kind(it)) }
            ?: return mapOf("kind" to "speaker", "name" to "")
        val k = kind(d)
        val name = if (k == "bluetooth" || k == "usb") d.productName?.toString() ?: "" else ""
        return mapOf("kind" to k, "name" to name)
    }

    /** The system picker for Bluetooth and other outputs, the same one other players open. */
    private fun openSystemOutputs(): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 34 &&
            runCatching { android.media.MediaRouter2.getInstance(this).showSystemOutputSwitcher() }
                .getOrDefault(false)
        ) return true
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val i = Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG")
                .setPackage("com.android.systemui")
                .putExtra("package_name", packageName)
            if (packageManager.queryBroadcastReceivers(i, 0).isNotEmpty()) {
                sendBroadcast(i)
                return true
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 30 &&
            runCatching {
                    startActivity(
                        Intent("com.android.settings.panel.action.MEDIA_OUTPUT")
                            .putExtra("com.android.settings.panel.extra.PACKAGE_NAME", packageName)
                    )
                }
                .isSuccess
        ) return true
        return runCatching { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }.isSuccess
    }
}
