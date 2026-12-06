package pl.mytify.mytify

import android.content.Context
import android.net.Uri
import com.hierynomus.smbj.share.File as SmbFile
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Network sources on the phone. Protocol code only delivers bytes and folder lists;
 * identity, tags and playback stay in [Catalog] and the existing player.
 */
object NetworkSources {
    /** Only protocols that really work in this build. The UI offers nothing else. */
    val protocols = listOf("smb", "webdav", "subsonic", "jellyfin", "plex")

    @Volatile internal var shared: Catalog? = null

    private fun catalog(context: Context): Catalog =
        shared ?: synchronized(this) { shared ?: Catalog(context.applicationContext).also { shared = it } }

    fun server(context: Context, id: String): SubsonicClient = catalog(context).server(id)
    internal fun jellyfin(context:Context,id:String):JellyfinClient=catalog(context).jellyfin(id)

    internal fun plex(context:Context,id:String):PlexClient=catalog(context).plex(id)

    fun catalogOf(context: Context): Catalog = catalog(context)

    fun dav(context: Context, id: String): DavSettings =
        catalog(context).sourceSettings(id)?.let { DavSettings.parse(it) }
            ?: throw SourceException("Źródło zostało usunięte.")

    fun settings(context: Context, id: String): SmbSettings =
        catalog(context).sourceSettings(id)?.let { SmbSettings.parse(it) }
            ?: throw SourceException("Źródło zostało usunięte.")

    private fun password(context: Context, id: String?, config: JSONObject): String =
        if (config.has("password") && !config.isNull("password")) config.getString("password")
        else id?.let { Secrets.load(context, it) } ?: ""

    /** Logs in and lists the chosen folder. Nothing is saved. */
    fun test(context: Context, id: String?, config: JSONObject): JSONObject {
        if(config.optString("protocol")=="plex"){
            val prepared=preparePlex(context,catalog(context),id,config)
            val sections=prepared.settings.client(prepared.token,prepared.id).sections()
            return obj("ok" to true,"folders" to JSONArray(),"message" to "Plex: "+sections.size+" music libraries")
        }
        if(config.optString("protocol")=="jellyfin"){
            val prepared=prepareJellyfin(context,catalog(context),id,config)
            val key=id?:sha(("jellyfin\u0000"+prepared.settings.url+"|"+prepared.settings.user).toByteArray())
            val client=prepared.client(key)
            try{client.ping()}finally{if(prepared.fresh)runCatching{client.logout()}}
            return obj("ok" to true,"folders" to JSONArray(),"message" to "Połączono z Jellyfin.")
        }
        if (config.optString("protocol") == "subsonic") {
            val message = SubsonicClient(ServerSettings.parse(config), password(context, id, config)).describe()
            return obj("ok" to true, "folders" to JSONArray(), "message" to message)
        }
        if (config.optString("protocol") == "webdav") {
            val s = DavSettings.parse(config)
            val folders = WebDav.list(s, password(context, id, config), s.root()).filter { it.dir }.map { Uri.decode(it.name) }
            return obj("ok" to true, "folders" to JSONArray(folders.sortedBy { it.lowercase() }))
        }
        val s = SmbSettings.parse(config)
        val key = "test:" + sha("${s.host}\u0000${s.share}\u0000${s.user}".toByteArray())
        try {
            val folders = Smb.with(key, s, password(context, id, config)) { Smb.folders(it, s, "") }
            return obj("ok" to true, "folders" to JSONArray(folders))
        } finally {
            Smb.close(key)
        }
    }

    fun browse(context: Context, id: String?, config: JSONObject, path: String): JSONObject {
        if (config.optString("protocol") == "webdav") {
            val s = DavSettings.parse(config).copy(folder = "")
            val folders =
                WebDav.list(s, password(context, id, config), s.root(path))
                    .filter { it.dir && !it.name.startsWith('.') && !it.name.startsWith('#') && it.name != "@eaDir" }
                    .map { Uri.decode(it.name) }
            return obj("folders" to JSONArray(folders.sortedBy { it.lowercase() }))
        }
        val s = SmbSettings.parse(config).copy(folder = "")
        val key = "browse:" + sha("${s.host}\u0000${s.share}\u0000${s.user}".toByteArray())
        val relative = SmbSettings.segments(path).joinToString("/")
        try {
            val folders = Smb.with(key, s, password(context, id, config)) { Smb.folders(it, s, relative) }
            return obj("folders" to JSONArray(folders))
        } finally {
            Smb.close(key)
        }
    }

    /** Opens a track location for reading. Used by playback, tags and DLNA streaming. */
    fun open(context: Context, uri: Uri): Pair<SmbFile, Long> {
        val id = uri.authority ?: throw SourceException("Nieprawidłowy adres pliku.")
        val s = settings(context, id)
        // Locations keep the full path inside the share.
        val path = uri.pathSegments.joinToString("/")
        return Smb.with(id, s, Secrets.load(context, id) ?: "") { share ->
            val f = Smb.openFile(share, path)
            f to f.fileInformation.standardInformation.endOfFile
        }
    }

    /** Resolve authenticated original media locally. Neither server URLs nor tokens
     * are exported to a renderer; the initial range probe determines the exact length.
     */
    internal data class OriginalRelay(val source:OriginalAudioSource,val item:String,val length:Long){
        fun input(offset:Long)=source.originalInput(item,length,offset)
    }
    internal fun originalRelay(context:Context,uri:Uri,expected:Long=0):OriginalRelay{
        val source=uri.authority?:throw SourceException("Invalid music server source")
        val item=uri.pathSegments.singleOrNull()?:throw SourceException("Invalid music server item")
        return when(uri.scheme){
            "plex"->{
                val client=plex(context,source)
                val song=client.track(item)
                require(expected<=0||song.size==0L||expected==song.size){"Plex file changed; rescan the library"}
                val total=client.size(song.part,if(expected>0)expected else song.size)
                OriginalRelay(client,song.part,total)
            }
            "jellyfin"->{
                val client=jellyfin(context,source)
                OriginalRelay(client,item,client.size(item,expected.coerceAtLeast(0)))
            }
            else->throw SourceException("Unsupported original audio source")
        }
    }

    /** Sequential stream from [offset], for serving a NAS track to a DLNA renderer. */
    fun stream(context: Context, uri: Uri, offset: Long): InputStream {
        if(uri.scheme=="jellyfin"||uri.scheme=="plex"){
            return originalRelay(context,uri).input(offset)
        }
        if (uri.scheme == "subsonic") {
            val id = uri.authority ?: throw SourceException("Nieprawidłowy adres pliku.")
            val url = catalog(context).server(id).streamUrl(context, uri.pathSegments.first())
            val r = WebDav.client.newCall(okhttp3.Request.Builder().url(url).header("Range", "bytes=$offset-").build()).execute()
            if (!r.isSuccessful) {
                r.close()
                throw SourceException("Serwer nie udostępnił utworu.")
            }
            val input = r.body!!.byteStream()
            if (r.code == 200 && offset > 0) input.skip(offset)
            return input
        }
        if (uri.scheme == "dav") {
            val id = uri.authority ?: throw SourceException("Nieprawidłowy adres pliku.")
            val s = dav(context, id)
            return WebDav.stream(s, Secrets.load(context, id) ?: "", WebDav.https(s, uri), offset)
        }
        val (file, size) = open(context, uri)
        return object : InputStream() {
            var position = offset
            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (position >= size) return -1
                val n = file.read(b, position, off, minOf(len.toLong(), size - position).toInt())
                if (n <= 0) return -1
                position += n
                return n
            }

            override fun close() {
                file.close()
            }
        }
    }

    /** Checks every share and stores online/offline, without touching the collection. */
    fun probe(context: Context) {
        val c = catalog(context)
        var changed = false
        for (id in c.networkSourceIds()) {
            val ok =
                runCatching {
                        if(c.sourceSettings(id)?.optString("protocol")=="plex"){
                            c.plex(id).sections()
                            runCatching{c.flushPending(id)}
                            true
                        }else if(c.sourceSettings(id)?.optString("protocol")=="jellyfin"){
                            c.jellyfin(id).ping()
                            runCatching{c.flushPending(id)}
                            true
                        }else if (c.sourceSettings(id)?.optString("protocol") == "subsonic") {
                            c.server(id).describe()
                            runCatching { c.flushPending(id) }
                            true
                        } else if (c.sourceSettings(id)?.optString("protocol") == "webdav") {
                            val s = dav(context, id)
                            WebDav.list(s, Secrets.load(context, id) ?: "", s.root())
                            true
                        } else {
                            val s = settings(context, id)
                            Smb.with(id, s, Secrets.load(context, id) ?: "") { it.folderExists(s.inside()) || s.folder.isEmpty() }
                        }
                    }
                    .getOrDefault(false)
            changed = c.setReachable(id, ok) || changed
        }
        if (changed) LibraryChanges.changed()
    }
}
