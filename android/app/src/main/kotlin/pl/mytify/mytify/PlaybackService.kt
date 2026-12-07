package pl.mytify.mytify

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import org.json.JSONArray
import org.json.JSONObject

@UnstableApi
class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private lateinit var carCallback: CarSessionCallback
    private lateinit var catalog: Catalog
    private lateinit var loudness: LoudnessScan
    private lateinit var loudnessCache: LoudnessCache
    private val handler = Handler(Looper.getMainLooper())
    private val saver =
        object : Runnable {
            override fun run() {
                save()
                handler.postDelayed(this, 10000)
            }
        }

    companion object {
        var instance: PlaybackService? = null
            private set
        private val NETWORK_SCHEMES = setOf("smb", "dav", "subsonic", "jellyfin", "plex")
        /** Media3 input/output errors: the file or server could not be read. */
        private val IO_ERRORS = 2000..2999

        fun retryStation(played: Boolean, tries: Int, lostMs: Long) = if (played) lostMs < 5 * 60_000 else tries < 2

        fun streamed(item: MediaItem?): Boolean =
            item?.mediaId?.startsWith("radio:") == true ||
                item?.localConfiguration?.uri?.scheme.let { it in NETWORK_SCHEMES || it == "http" || it == "https" }
    }

    /** Level copy of the local speaker output; null for AirPlay and DLNA. */
    @Volatile var levels: LevelSink? = null
        private set

    /** Band levels of what this phone plays now, or null when there is nothing real to show. */
    fun waveform(): JSONObject? =
        if (networkTarget != null || airplay != null) null else levels?.waveform()
    fun levelBands(): DoubleArray? =
        if (networkTarget != null || airplay != null) null else levels?.bands()

    private var airplay: AirplaySession? = null
    private var networkTarget: NetworkTarget? = null
    private var castRoutes:CastRoutes?=null
    private var castRelay:CastRelay?=null
    private data class CastCheckpoint(val items:List<MediaItem>,val index:Int,val position:Long,val repeat:Int,val shuffle:Boolean)
    private var castCheckpoint:CastCheckpoint?=null
    private var pendingOutput:String?=null
    private var pendingCancel:(()->Unit)?=null
    private var airplayFailed=false
    private fun reportOutputFailure(message:String){
        if(errorMessage!=message){errorMessage=message;errorSerial++;revision++}
    }
    fun enableCast(){
        if(castRoutes!=null)return
        castRoutes=runCatching{CastRoutes(this,::startCast,::castEnded){message->errorMessage=message;errorSerial++;revision++}}.getOrNull()
    }
    fun castEntries()=castRoutes?.entries().orEmpty()
    private var usbDevice: android.media.AudioDeviceInfo? = null
    private var usbCapabilities: JSONObject? = null
    private lateinit var usbDirect: UsbDirect
    private var routes:AudioRouteMonitor?=null
    private val usbCallback = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>) {
            val selected = usbDevice ?: return
            if (removed.none { it.id == selected.id }) return
            val player = session?.player
            player?.pause()
            player?.stop()
            usbDirect.clear()
            (player as? ExoPlayer)?.setPreferredAudioDevice(null)
            usbDevice = null
            usbCapabilities = null
            errorMessage = "USB DAC disconnected. Playback paused."
            errorSerial++
            revision++
        }
    }
    private fun selectedOutputId() = networkTarget?.id ?: usbDevice?.let(UsbAudio::id) ?: "auto"
    private val networkSaver =
        object : Runnable {
            override fun run() {
                receiverLocks.hold(networkTarget?.kind in setOf("dlna", "cast") && session?.player?.playWhenReady == true)
                paceStation()
                if(usbDirect.armed)usbDirect.pollStartup(session?.player?.playWhenReady==true)
                airplay?.let { a ->
                    a.persist()
                    if (a.state() == 3 && !airplayFailed) {
                        airplayFailed=true
                        reportOutputFailure("AirPlay: ${a.text()}")
                        session?.player?.pause()
                        save()
                    }
                }
                handler.postDelayed(this, 1000)
            }
        }
    var errorMessage: String? = null
        private set

    var errorSerial = 0
        private set

    var revision = 0
        private set

    /** What the station says is on air (ICY StreamTitle) and its own name; never guessed. */
    @Volatile var radioTitle: String? = null
        private set
    @Volatile private var radioStation: String? = null
    @Volatile private var radioBitrate = 0
    private var lastTitle: String? = null
    private var radioRetries = 0
    private var radioLostAt = 0L
    private var radioPlayedId: String? = null
    private var skippedFiles = 0
    private val receiverLocks by lazy { StreamLocks(this) }
    /** A NAS file failed to open: the share is being reached again (the app shows a spinner). */
    @Volatile var reconnecting = false
        private set
    private var networkRetryId: String? = null
    private var networkDeadline = 0L
    private var radioRetryId: String? = null

    private fun onAir(p: Player) = p.currentMediaItem?.mediaId?.startsWith("radio:") == true

    override fun onCreate() {
        super.onCreate()
        instance = this
        catalog = Catalog(this)
        loudnessCache = LoudnessCache(applicationContext)
        loudness = LoudnessScan(applicationContext, loudnessCache)
        Thread({ loudnessCache.reload() }, "mytify-loudness-cache").start()
        usbDirect=UsbDirect(applicationContext) { message ->
            handler.post {
                session?.player?.pause()
                errorMessage=message;errorSerial++;revision++
            }
        }
        UsbAudio.manager(this).registerAudioDeviceCallback(usbCallback, handler)
        Equalizer.load(this)
        ReplayGain.load(this)
        HeadphoneCrossfeed.load(this)
        Lang.load(this)
        val p = createPlayer(null)
        val intent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        carCallback = CarSessionCallback(this, catalog, handler)
        session =
            MediaLibrarySession.Builder(this, p, carCallback).setSessionActivity(intent).build()
        restore(p)
        handler.postDelayed(saver, 10000)
        handler.postDelayed(networkSaver, 1000)
        watchNetwork()
    }

    private val prober = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    /** NAS reachability follows Wi-Fi changes, so offline shares fail fast and come back by themselves. */
    private fun watchNetwork() {
        val probe = {
            prober.execute {
                runCatching { NetworkSources.probe(applicationContext) }
                // Waiting downloads start when a suitable network appears (may need the app open).
                runCatching { Downloads.kick(applicationContext) }
            }
        }
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val callback =
            object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    probe()
                }

                override fun onLost(network: android.net.Network) {
                    probe()
                }
            }
        runCatching { cm.registerDefaultNetworkCallback(callback) }.onSuccess { networkCallback = callback }
        probe()
    }

    private var onMobileData = false

    /** Gathers a reserve for a station on mobile data, see [StationPace]. */
    private fun paceStation() {
        val p = session?.player as? ExoPlayer ?: return
        val hls = p.currentMediaItem?.localConfiguration?.mimeType == androidx.media3.common.MimeTypes.APPLICATION_M3U8
        val station = onAir(p) && !hls && airplay == null && !usbDirect.armed
        if (station && p.isPlaying) {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            // No network at all: keep what was decided before the signal was lost.
            runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()?.let {
                onMobileData = it.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
            }
        }
        val now = p.playbackParameters.speed
        val speed = if (station) StationPace.speed(now, onMobileData, p.totalBufferedDuration) else 1f
        if (speed != now) p.setPlaybackSpeed(speed)
    }

    private fun createPlayer(a: AirplaySession?): ExoPlayer {
        levels = null
        val routeMonitor=AudioRouteMonitor()
        routes=if(a==null)routeMonitor else null
        val factory =
            if (a == null)
                object : DefaultRenderersFactory(this) {
                        // Same sink as before, with a read-only copy of the sound for the level display.
                        override fun buildAudioSink(
                            context: Context,
                            enableFloatOutput: Boolean,
                            enableAudioOutputPlaybackParams: Boolean,
                        ): AudioSink? =
                            super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams)
                                ?.let {
                                    it.setAudioOutputProvider(UsbOutputProvider(context,usbDirect,routeMonitor))
                                    EqSink(LevelSink(it).also { sink -> levels = sink }, loudnessCache, usbDirect)
                                }
                    }
                    .setEnableAudioFloatOutput(true)
            else
                object : DefaultRenderersFactory(this) {
                    override fun buildAudioSink(
                        context: Context,
                        enableFloatOutput: Boolean,
                        enableAudioOutputPlaybackParams: Boolean,
                    ): AudioSink =
                        EqSink(
                            DefaultAudioSink.Builder(context)
                                .setEnableFloatOutput(false)
                                .setAudioProcessors(arrayOf<AudioProcessor>(AirplayProcessor(a)))
                                .build(), loudnessCache
                        )
                }
        return ExoPlayer.Builder(this, factory)
            // Files (phone, NAS, servers) and stations are read and buffered differently.
            .setMediaSourceFactory(MytifySources(this))
            .setLoadControl(StationLoadControl())
            .build()
            .apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            )
            setHandleAudioBecomingNoisy(true)
            setWakeMode(if (a == null) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
            volume = getSharedPreferences("player", 0).getFloat("volume", 0.8f)
            addListener(
                object : Player.Listener {
                    override fun onMetadata(metadata: androidx.media3.common.Metadata) {
                        for (i in 0 until metadata.length()) {
                            when (val e = metadata.get(i)) {
                                is androidx.media3.extractor.metadata.icy.IcyInfo ->
                                    radioTitle = e.title?.trim()?.trim('-', ' ')?.takeIf { it.isNotEmpty() }?.take(300)
                                is androidx.media3.extractor.metadata.icy.IcyHeaders -> {
                                    radioStation = e.name?.takeIf { it.isNotBlank() }
                                    if (e.bitrate > 0) radioBitrate = e.bitrate / 1000
                                }
                            }
                        }
                        if (radioTitle != lastTitle) {
                            lastTitle = radioTitle
                            revision++
                            Widget.update(this@PlaybackService)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        // Stations drop connections and hand out short-lived addresses: ask the
                        // directory for the current one and try again. A station that was playing
                        // lost the signal, so it is tried for minutes; one that never started, twice.
                        val id = currentMediaItem?.mediaId
                        if (id != null && onAir(this@apply)) {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (radioRetries == 0) radioLostAt = now
                            if (retryStation(radioPlayedId == id, radioRetries, now - radioLostAt)) {
                                val attempt = radioRetries++
                                reconnecting = true
                                revision++
                                val player = this@apply
                                Thread {
                                    val item = if (attempt % 5 == 0) runCatching { carCallback.library.playableStation(id) }.getOrNull() else null
                                    handler.postDelayed(
                                        {
                                            // Paused or changed meanwhile: leave it.
                                            if (player.currentMediaItem?.mediaId == id && player.playWhenReady && reconnecting) {
                                                if (item != null) player.replaceMediaItem(player.currentMediaItemIndex, item)
                                                player.seekToDefaultPosition()
                                                player.prepare()
                                            } else reconnecting = false
                                        },
                                        if (attempt == 0) 0L else 2_000L,
                                    )
                                }.start()
                                return
                            }
                        }
                        // A file on a NAS that does not open yet: reach the share again and retry
                        // for up to 15 s (NAS waking up, Wi-Fi not ready after the screen was off).
                        val uri = currentMediaItem?.localConfiguration?.uri
                        if (id != null && !onAir(this@apply) && uri?.scheme in NETWORK_SCHEMES && error.errorCode in IO_ERRORS) {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (networkRetryId != id) {
                                networkRetryId = id
                                networkDeadline = now + 15_000
                            }
                            if (now < networkDeadline) {
                                reconnecting = true
                                revision++
                                val player = this@apply
                                prober.execute {
                                    val started = android.os.SystemClock.elapsedRealtime()
                                    runCatching { NetworkSources.probe(this@PlaybackService) }
                                    val spent = android.os.SystemClock.elapsedRealtime() - started
                                    handler.postDelayed(
                                        {
                                            // Paused or moved on meanwhile: stop waiting.
                                            if (player.currentMediaItem?.mediaId == id && player.playWhenReady && reconnecting) {
                                                player.prepare()
                                                player.play()
                                            } else reconnecting = false
                                        },
                                        maxOf(0L, 1500 - spent),
                                    )
                                }
                                return
                            }
                        }
                        reconnecting = false
                        // One damaged or missing file must not end the music (least of all in the car).
                        // A server that does not answer would fail every track, so that one still stops.
                        val serverDown = uri?.scheme in NETWORK_SCHEMES && error.errorCode in IO_ERRORS
                        if (!onAir(this@apply) && !serverDown && !usbDirect.armed && hasNextMediaItem() && skippedFiles < minOf(mediaItemCount, 20)) {
                            skippedFiles++
                            errorMessage = "Pominięto plik, którego nie da się odtworzyć: ${mediaMetadata.title ?: ""}"
                            errorSerial++
                            revision++
                            seekToNextMediaItem()
                            prepare()
                            return
                        }
                        errorMessage =
                            if (onAir(this@apply))
                                Lang.t("Nie można odtworzyć stacji ({0}). Sprawdź internet lub wybierz inną stację.").replace("{0}", error.errorCodeName)
                            else
                            "Nie można odtworzyć pliku (${error.errorCodeName}). Sprawdź dostęp i format."
                        errorSerial++
                        revision++
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        val radio = mediaItem?.mediaId?.startsWith("radio:") == true
                        if (!radio && playbackParameters.speed != 1f) setPlaybackSpeed(1f)
                        // Streams need Wi-Fi awake with the screen off, files on the phone do not.
                        setWakeMode(if (a != null || streamed(mediaItem)) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL)
                        // Stations go round in a circle; the user's repeat setting comes back with music.
                        val saved = getSharedPreferences("player", 0)
                        if (radio && !saved.contains("repeatBeforeRadio")) {
                            saved.edit().putInt("repeatBeforeRadio", repeatMode).apply()
                            repeatMode = Player.REPEAT_MODE_ALL
                        } else if (!radio && mediaItem != null && saved.contains("repeatBeforeRadio")) {
                            repeatMode = saved.getInt("repeatBeforeRadio", Player.REPEAT_MODE_OFF)
                            saved.edit().remove("repeatBeforeRadio").apply()
                        }
                        if (radio) carCallback.library.station(mediaItem!!.mediaId)?.let { Radio.remember(this@PlaybackService, it) }
                        if (mediaItem?.mediaId != radioRetryId) radioRetries = 0
                        radioRetryId = mediaItem?.mediaId
                        radioTitle = null
                        radioStation = null
                        radioBitrate = 0
                        lastTitle = null
                        revision++
                        save()
                        refreshButtons()
                        Widget.update(this@PlaybackService)
                    }

                    override fun onVolumeChanged(volume: Float) {
                        if (a == null) {
                            usbDirect.volume(volume)
                            if (usbDirect.armed && volume != 1f) usbDirect.reject("USB direct stopped: volume changed")
                        }
                        a?.volume(volume)
                        save()
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying) {
                            radioRetries = 0
                            radioPlayedId = currentMediaItem?.mediaId?.takeIf { onAir(this@apply) }
                            skippedFiles = 0
                            reconnecting = false
                            networkRetryId = null
                        }
                        revision++
                        save()
                        Widget.update(this@PlaybackService)
                    }

                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        if (!playWhenReady) {
                            a?.flush()
                            reconnecting = false
                        }
                        // Radio is live: a paused station starts again from what airs then,
                        // instead of an old buffer or a connection the station dropped meanwhile.
                        if (!playWhenReady && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS && onAir(this@apply))
                            handler.post { if (!this@apply.playWhenReady && onAir(this@apply)) this@apply.stop() }
                    }

                    override fun onPositionDiscontinuity(
                        oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo,
                        reason: Int,
                    ) {
                        if (reason == Player.DISCONTINUITY_REASON_SEEK) a?.flush()
                    }

                    override fun onRepeatModeChanged(repeatMode: Int) {
                        save()
                    }

                    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                        save()
                        refreshButtons()
                    }
                }
            )
        }
    }

    private fun checkpoint(p:Player)=CastCheckpoint((0 until p.mediaItemCount).map{p.getMediaItemAt(it)},maxOf(0,p.currentMediaItemIndex),maxOf(0,p.currentPosition),p.repeatMode,p.shuffleModeEnabled)
    private fun restoreCheckpoint(player:Player,saved:CastCheckpoint){
        player.pause()
        if(saved.items.isNotEmpty()){
            player.setMediaItems(saved.items,saved.index.coerceIn(0,saved.items.lastIndex),saved.position)
            player.repeatMode=saved.repeat
            if(player.isCommandAvailable(Player.COMMAND_SET_SHUFFLE_MODE))player.shuffleModeEnabled=saved.shuffle
            player.prepare()
        }
    }
    private fun startCast(id:String,connected:com.google.android.gms.cast.framework.CastSession){
        val s=session?:error("No playback session")
        val old=s.player
        check(old !is IntegerUsbPlayer&&!usbDirect.armed){"Disable direct USB playback before casting"}
        val device=connected.castDevice?:error("Missing Cast device")
        val host=device.inetAddress?.hostAddress?:error("Missing Cast address")
        val saved=checkpoint(old)
        val relay=CastRelay(this,catalog,host,device.servicePort,device.friendlyName)
        val remote=androidx.media3.cast.RemoteCastPlayer.Builder(this).setMediaItemConverter(relay).build()
        try{
            check(remote.isCastSessionAvailable){"Cast session unavailable"}
            saved.items.forEach{relay.validate(it)}
            if(saved.items.isNotEmpty()){
                remote.setMediaItems(saved.items,saved.index,saved.position)
                remote.repeatMode=saved.repeat
                remote.shuffleModeEnabled=saved.shuffle
                remote.prepare()
            }
        }catch(e:Exception){remote.release();relay.close();throw e}
        val playing=old.playWhenReady
        old.pause()
        s.setPlayer(remote)
        networkTarget=NetworkTarget(id,device.friendlyName,host,device.servicePort,"cast")
        castRelay=relay;castCheckpoint=saved
        old.release();airplay?.close();airplay=null
        usbDevice=null;usbCapabilities=null
        if(playing&&saved.items.isNotEmpty())remote.play()
        clearError();revision++;save()
    }
    private fun castEnded(){
        if(networkTarget?.kind!="cast")return
        val s=session?:return
        val old=s.player
        val saved=runCatching{checkpoint(old)}.getOrNull()?.takeIf{it.items.isNotEmpty()&&it.items.all{item->item.mediaId.matches(Regex("[a-f0-9]{64}"))}}?:castCheckpoint
        val next=createPlayer(null)
        s.setPlayer(next)
        networkTarget=null;castCheckpoint=null
        old.release();castRelay?.close();castRelay=null
        if(saved!=null)restoreCheckpoint(next,saved)
        // Unexpected disconnect does not suddenly play through the phone speaker.
        next.pause();reportOutputFailure("Cast disconnected. Playback paused.");save()
    }
    fun selectDevice(id: String) {
        check(pendingOutput==null){"An output change is already in progress"}
        if (id == selectedOutputId()) return
        if(id.startsWith("cast:")){
            check(networkTarget?.kind!="cast"){"Disconnect the current Cast receiver first"}
            check(session?.player !is IntegerUsbPlayer&&!usbDirect.armed){"Disable direct USB playback before casting"}
            enableCast()
            (castRoutes?:error("Google Cast unavailable")).select(id)
            return
        }
        if(networkTarget?.kind=="cast"){
            castRoutes?.disconnect()
            castEnded()
            clearError()
            if(id=="auto")return
        }
        val nextUsb = if (UsbAudio.isId(id)) UsbAudio.find(this,id) ?: error("USB DAC unavailable") else null
        val nextCapabilities = nextUsb?.let { UsbAudio.capabilities(this,it) }
        val nextTarget =
            if (id == "auto" || nextUsb != null) null
            else
                NetworkDevices.targets[id]
                    ?: error("Odbiornik jest niedostępny. Odśwież urządzenia.")
        require(nextTarget?.auth != 1) {
            "Odbiornik wymaga hasła AirPlay. Wyłącz hasło lub wybierz DLNA; obsługa tego trybu nie jest dostępna w 0.8."
        }
        val s = session ?: error("Brak sesji")
        val old = s.player
        if(old is IntegerUsbPlayer && old.busy){old.stop();error("PCM32 output is stopping; retry device selection")}
        if(usbDirect.armed){old.pause();old.stop();usbDirect.clear()}
        if (networkTarget == null && nextTarget == null && old is ExoPlayer) {
            old.setPreferredAudioDevice(nextUsb)
            usbDevice = nextUsb
            usbCapabilities = nextCapabilities
            clearError()
            return
        }
        val list = (0 until old.mediaItemCount).map { old.getMediaItemAt(it) }
        val index = maxOf(0, old.currentMediaItemIndex)
        val pos = maxOf(0, old.currentPosition)
        val playing = old.playWhenReady
        val rep = old.repeatMode
        val shuffle = old.shuffleModeEnabled
        val previousAir = airplay
        val nextAir = if (nextTarget?.kind == "airplay") AirplaySession(this, nextTarget) else null
        val next =
            if (nextTarget?.kind == "dlna")
                DlnaPlayer(this, catalog, nextTarget) { message ->
                    errorMessage = message
                    errorSerial++
                }
            else createPlayer(nextAir)
        (next as? ExoPlayer)?.setPreferredAudioDevice(nextUsb)
        if(next is DlnaPlayer&&list.isNotEmpty()){
            old.pause()
            pendingOutput=id
            var finished=false
            lateinit var listener:Player.Listener
            lateinit var timeout:Runnable
            fun finish(ok:Boolean,message:String?=null){
                if(finished)return
                finished=true;handler.removeCallbacks(timeout);next.removeListener(listener)
                pendingOutput=null;pendingCancel=null
                if(ok&&session?.player===old){
                    s.setPlayer(next);airplay=null;airplayFailed=false
                    networkTarget=nextTarget;usbDevice=null;usbCapabilities=null
                    old.release();previousAir?.close()
                    if(playing)next.play()
                    clearError()
                }else{
                    next.release()
                    reportOutputFailure(message?:"Receiver connection cancelled. Playback paused.")
                }
                revision++;save()
            }
            listener=object:Player.Listener{
                override fun onPlaybackStateChanged(state:Int){if(state==Player.STATE_READY)finish(true)}
                override fun onPlayerError(error:PlaybackException){finish(false,error.message)}
            }
            timeout=Runnable{finish(false,"Receiver connection timed out. Playback paused.")}
            pendingCancel={finish(false)}
            next.addListener(listener)
            handler.postDelayed(timeout,20000)
            try{
                next.setMediaItems(list,index,pos)
                next.repeatMode=rep
                next.prepare()
            }catch(e:Exception){finish(false,e.message)}
            return
        }
        old.pause()
        s.setPlayer(next)
        airplay = nextAir
        airplayFailed=false
        networkTarget = nextTarget
        usbDevice = nextUsb
        usbCapabilities = nextCapabilities
        old.release()
        previousAir?.close()
        if (list.isNotEmpty()) {
            next.setMediaItems(list, index, pos)
            next.repeatMode = rep
            if(next.isCommandAvailable(Player.COMMAND_SET_SHUFFLE_MODE))next.shuffleModeEnabled = shuffle
            next.prepare()
            if (playing) next.play()
        }
        clearError()
        save()
    }

    fun cancelOutputChange(){pendingCancel?.invoke()}
    fun retryReceiver(){
        check(pendingOutput==null){"Output change in progress"}
        val target=networkTarget?:error("No receiver selected")
        val p=session?.player?:error("No playback session")
        val saved=checkpoint(p)
        p.pause()
        if(target.kind=="dlna"){restoreCheckpoint(p,saved)}
        else if(target.kind=="airplay"){
            selectDevice("auto");session?.player?.pause();selectDevice(target.id)
        }else error("Disconnect and select Cast again")
        revision++;save()
    }
    fun setUsbPcm32(enabled:Boolean){
        val s=session ?: error("No player")
        val old=s.player
        if(enabled==(old is IntegerUsbPlayer))return
        if(old is IntegerUsbPlayer && old.busy){old.stop();error("PCM32 output is stopping; retry disabling")}
        val items=(0 until old.mediaItemCount).map{old.getMediaItemAt(it)}
        val index=maxOf(0,old.currentMediaItemIndex)
        val pos=maxOf(0,old.currentPosition)
        val repeat=old.repeatMode
        val next=if(enabled){
            val device=usbDevice ?: error("Select a USB DAC")
            require(android.os.Build.VERSION.SDK_INT>=34)
            check(networkTarget==null && old.volume==1f && !Equalizer.enabled && ReplayGain.mode==ReplayGainMode.OFF && HeadphoneCrossfeed.mode==0){"PCM32 requires unity volume, EQ, ReplayGain and Crossfeed off"}
            check(!usbDirect.armed){"Disable ordinary USB Direct first"}
            IntegerUsbPlayer(this,catalog,device){message->errorMessage=message;errorSerial++;revision++}
        }else createPlayer(null).also{it.setPreferredAudioDevice(usbDevice)}
        old.pause();old.stop();old.release()
        s.setPlayer(next)
        if(items.isNotEmpty()){
            next.setMediaItems(items,index,pos);next.repeatMode=repeat;next.prepare()
        }
        clearError();save();refreshButtons()
    }

    fun setUsbDirect(enabled:Boolean) {
        val p=session?.player as? ExoPlayer ?: error("Local player required")
        val d=usbDevice ?: error("Select a USB DAC first")
        if(enabled && usbDirect.armed && usbDirect.state!="blocked")return
        if(!enabled && !usbDirect.armed)return
        // Explicit opt-in; do not resume playback automatically.
        p.pause()
        if(enabled){
            check(usbDirect.state=="off"){"Disable USB direct before retrying"}
            usbDirect.arm(d,p.volume)
        }
        val pos=maxOf(0,p.currentPosition)
        val index=maxOf(0,p.currentMediaItemIndex)
        p.stop()
        if(!enabled)usbDirect.clear()
        if(p.mediaItemCount>0){p.seekTo(index,pos);p.prepare()}
        clearError()
        revision++
    }

    fun setNetworkVolume(value: Float) {
        airplay?.volume(value)
    }

    fun submitPin(pin: String) {
        (airplay ?: error("Brak sesji AirPlay")).pin(pin)
    }

    fun wakeReceiver() {
        (session?.player as? DlnaPlayer ?: error("Wybierz Yamahę przez DLNA")).wake()
    }

    fun item(id: String): MediaItem = carCallback.library.playable(id)

    fun clearError() {
        errorMessage = null
        revision++
    }

    fun save() {
        val p = session?.player ?: return
        val state=if(networkTarget?.kind=="cast"&&p.mediaItemCount==0)castCheckpoint else null
        getSharedPreferences("player", 0)
            .edit()
            .putString(
                "queue",
                JSONArray(state?.items?.map{it.mediaId}?: (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId })
                    .toString(),
            )
            .putInt("index", state?.index?:maxOf(0, p.currentMediaItemIndex))
            .putLong("position", state?.position?:maxOf(0, p.currentPosition))
            .putFloat("volume", p.volume)
            .putBoolean("repeat", p.repeatMode == Player.REPEAT_MODE_ALL)
            .putBoolean("shuffle", p.shuffleModeEnabled)
            .apply()
    }

    private fun restore(p: Player) {
        val prefs = getSharedPreferences("player", 0)
        runCatching {
            val ids = JSONArray(prefs.getString("queue", "[]")).strings()
            val savedIndex = prefs.getInt("index", 0)
            val savedId = ids.getOrNull(savedIndex)
            val savedPosition = maxOf(0, prefs.getLong("position", 0))
            val savedRepeat = prefs.getBoolean("repeat", false)
            val savedShuffle = prefs.getBoolean("shuffle", false)
            val items = ids.mapNotNull { runCatching { item(it) }.getOrNull() }
            if (items.isNotEmpty()) {
                val current = items.indexOfFirst { it.mediaId == savedId }
                p.setMediaItems(
                    items,
                    if (current >= 0) current else 0,
                    if (current >= 0) savedPosition else 0,
                )
                p.repeatMode = if (savedRepeat) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
                p.shuffleModeEnabled = savedShuffle
            }
        }
    }

    // Nie filtrujemy tutaj. Legacy MediaBrowser (Android Auto) wiąże usługę z placeholderem
    // ControllerInfo (pakiet android.media.browse.MediaBrowserService, uid bez znaczenia),
    // więc allowed() zawsze odrzucało bind i AA kręciło kółkiem w nieskończoność.
    // Kontrola dostępu zostaje w CarSessionCallback.onConnectAsync z prawdziwym ControllerInfo.
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        session

    fun libraryChanged() {
        handler.post {
            val s = session ?: return@post
            carCallback.changed(s)
            // A like from the app changes the heart in the notification.
            carCallback.refreshButtons(s)
            Widget.update(this)
        }
    }

    fun refreshButtons() {
        handler.post { session?.let { carCallback.refreshButtons(it) } }
    }

    /** What the home screen widget shows: real track, artist, cover and play state. */
    fun widgetState(): Widget.State? {
        val p = session?.player ?: return null
        val item = p.currentMediaItem ?: return null
        val m = item.mediaMetadata
        if (onAir(p))
            return Widget.State(
                title = radioTitle ?: m.title?.toString() ?: "",
                artist = m.station?.toString() ?: "",
                artwork = null,
                playing = p.isPlaying,
                liked = false,
            )
        return Widget.State(
            title = m.title?.toString() ?: "",
            artist = m.artist?.toString() ?: "",
            artwork = m.artworkUri,
            playing = p.isPlaying,
            liked = runCatching { catalog.liked(item.mediaId) }.getOrDefault(false),
        )
    }


    override fun onTaskRemoved(rootIntent: Intent?) {
        save()
        val p = session?.player
        if (
            p?.playWhenReady != true ||
                p.playbackState == Player.STATE_IDLE ||
                p.playbackState == Player.STATE_ENDED
        )
            stopSelf()
    }

    fun analyzeLoudness(ids: List<String>? = null) {
        val current = session?.player?.currentMediaItem?.mediaId ?: error("No track selected")
        val members = ids ?: listOf(current)
        require(current in members && !current.startsWith("radio:")) { "Invalid album" }
        loudness.start(members)
    }
    fun cancelLoudness() = loudness.cancel()

    override fun onDestroy() {
        cancelOutputChange()
        castRoutes?.close();castRoutes=null
        castRelay?.close();castRelay=null
        loudness.cancel()
        usbDirect.clear()
        UsbAudio.manager(this).unregisterAudioDeviceCallback(usbCallback)
        networkCallback?.let { cb ->
            runCatching { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        prober.shutdown()
        handler.removeCallbacks(saver)
        handler.removeCallbacks(networkSaver)
        receiverLocks.close()
        save()
        session?.run {
            player.release()
            release()
        }
        session = null
        airplay?.close()
        airplay = null
        carCallback.close()
        catalog.close()
        instance = null
        super.onDestroy()
    }

    private val queueSession = java.util.UUID.randomUUID().toString()
    private var queueVersion = 0L
    private var cachedTimeline: androidx.media3.common.Timeline? = null
    private var cachedPlayer: Player? = null
    private var cachedQueue = JSONArray()

    fun snapshotCurrent(knownQueue: String? = null): JSONObject =
        snapshot(session?.player ?: error("Brak odtwarzacza"), knownQueue)

    fun snapshot(p: Player, knownQueue: String? = null): JSONObject {
        if(networkTarget?.kind=="cast"&&p===session?.player&&p.mediaItemCount>0){
            val state=checkpoint(p)
            if(state.items.all{it.mediaId.matches(Regex("[a-f0-9]{64}"))})castCheckpoint=state
        }
        val route=if(p is ExoPlayer && networkTarget==null && airplay==null)routes?.current() else null
        val f = (session?.player as? ExoPlayer)?.audioFormat
        // ExoPlayer publishes immutable timelines. Other output implementations
        // retain the full protocol until they expose the same guarantee.
        val local = p is ExoPlayer
        if (local && (cachedPlayer !== p || cachedTimeline !== p.currentTimeline)) {
            cachedPlayer = p
            cachedTimeline = p.currentTimeline
            cachedQueue = JSONArray((0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId })
            queueVersion++
        }
        val token = if (local) "$queueSession:$queueVersion" else null
        val ls = loudness.status
        val relevant = p.currentMediaItem?.mediaId in ls.members
        return obj(
            "available" to true,
            "playing" to p.isPlaying,
            "completed" to (p.playbackState == Player.STATE_ENDED),
            "buffering" to ((p.playbackState == Player.STATE_BUFFERING && p.playWhenReady) || reconnecting),
            "repeat" to (p.repeatMode == Player.REPEAT_MODE_ALL),
            "shuffled" to p.shuffleModeEnabled,
            "queueToken" to token,
            "queueIds" to if (local) cachedQueue else JSONArray((0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId }),
            "currentId" to p.currentMediaItem?.mediaId,
            "index" to maxOf(0, p.currentMediaItemIndex),
            "error" to errorMessage,
            "errorSerial" to errorSerial,
            "revision" to revision,
            "underrunFrames" to 0,
            "renderedFrames" to 0,
            "volume" to p.volume * 100.0,
            "positionMs" to maxOf(0, p.currentPosition),
            "durationMs" to maxOf(0, p.duration),
            "selectedDevice" to selectedOutputId(),
            "equalizer" to if (p is IntegerUsbPlayer || p is DlnaPlayer || networkTarget?.kind=="cast") null else Equalizer.json(),
            "replayGain" to if (p is DlnaPlayer || p is IntegerUsbPlayer || networkTarget?.kind=="cast") null else ReplayGain.mode.wire,
            "crossfeed" to if (p is DlnaPlayer || p is IntegerUsbPlayer || networkTarget?.kind=="cast") null else HeadphoneCrossfeed.mode,
            "loudnessBusy" to if (p is DlnaPlayer || networkTarget?.kind=="cast") null else ls.busy,
            "loudnessAlbum" to (ls.members.size > 1),
            "loudnessProgress" to if (ls.busy) JSONArray(listOf(ls.done,ls.members.size)) else null,
            "loudnessResult" to if (relevant) ls.result?.json() else null,
            "loudnessError" to if (relevant) ls.error else null,
            "radio" to
                p.currentMediaItem?.takeIf { onAir(p) }?.let { item ->
                    val s = carCallback.library.station(item.mediaId)
                    obj(
                        "id" to item.mediaId,
                        "name" to (s?.name ?: item.mediaMetadata.station?.toString() ?: ""),
                        "url" to (s?.url ?: item.localConfiguration?.uri?.toString() ?: ""),
                        "logo" to (s?.logo ?: ""),
                        "title" to radioTitle,
                        "station" to radioStation,
                        "codec" to (f?.sampleMimeType?.let { m ->
                            when {
                                m.contains("mpeg") && !m.contains("mpegurl") -> "MP3"
                                m.contains("mp4a") || m.contains("aac") -> "AAC"
                                m.contains("vorbis") || m.contains("opus") -> "OGG"
                                else -> ""
                            }
                        } ?: ""),
                        "bitrate" to radioBitrate,
                        "reconnecting" to reconnecting,
                    )
                },
            "pairingRequired" to (airplay?.state() == 2),
            "volumeAvailable" to (p !is IntegerUsbPlayer && ((session?.player as? DlnaPlayer)?.volumeKnown ?: true)),
            "source" to
                f?.let {
                    obj(
                        "sampleRate" to it.sampleRate,
                        "bitDepth" to 0,
                        "channels" to it.channelCount,
                        // Android may resample in the system mixer; Media3 source format does not prove output rate.
                        "resampled" to null,
                    )
                },
            "output" to
                obj(
                    "name" to (networkTarget?.name ?: route?.name ?: usbDevice?.let(UsbAudio::name) ?: "Wyjście systemowe Android"),
                    "physicalRouteName" to route?.name,
                    "physicalRouteKind" to route?.kind,
                    "physicalProfileId" to (if(usbDevice==null && !usbDirect.armed)route?.profileId else null),
                    "usbCapabilities" to usbCapabilities,
                    "usbPcm32" to (p is IntegerUsbPlayer),
                    "usbPcm32Phase" to (p as? IntegerUsbPlayer)?.pcmStatus?.phase,
                    "usbDirectState" to if (usbDevice != null) usbDirect.state else null,
                    "usbDirectRate" to usbDirect.requestedRate,
                    "usbDirectBits" to usbDirect.requestedBits,
                    "usbDirectRepacked24" to usbDirect.repacked24,
                    "usbDirectRouteVerified" to usbDirect.routeVerified,
                    "backend" to
                        (if (networkTarget?.kind == "airplay") "AirPlay · 16 bit / 44,1 kHz"
                        else if (networkTarget?.kind == "dlna") "DLNA · oryginalny plik"
                        else if(networkTarget?.kind=="cast") "Google Cast · original file / receiver decoding"
                        else if (p is IntegerUsbPlayer) "Native WAV32 / FLAC32 / AudioTrack · experimental"
                        else if (usbDevice != null) "Media3 / AudioTrack · USB preferred route"
                        else "Media3 / AudioTrack"),
                    "sampleRate" to (if (airplay != null) 44100 else (p as? IntegerUsbPlayer)?.pcmStatus?.rate ?: 0),
                    "sampleFormat" to
                        (if (airplay != null) "PCM16 / ALAC" else "System / format pliku"),
                    "channels" to (if (networkTarget != null && networkTarget?.kind!="cast") 2 else 0),
                    "testSink" to false,
                ),
        ).apply {
            if (token != null && token == knownQueue) remove("queueIds")
        }
    }
}
