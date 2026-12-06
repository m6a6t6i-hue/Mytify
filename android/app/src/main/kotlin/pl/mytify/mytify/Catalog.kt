package pl.mytify.mytify

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract as DC
import android.provider.OpenableColumns
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

internal fun obj(vararg fields: Pair<String, Any?>) =
    JSONObject().apply { fields.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } }

internal fun sha(bytes: ByteArray) =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun JSONArray.strings() = (0 until length()).map { getString(it) }

internal fun readLimited(stream: java.io.InputStream, limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16384)
    while (true) {
        val n = stream.read(buffer)
        if (n < 0) break
        require(out.size() + n <= limit) { "Plik jest za duży" }
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

private val offlineOwnershipLock = Any()

class Catalog(private val context: Context) :
    SQLiteOpenHelper(context, "catalog-android.sqlite3", null, 4) {
    val cancelled = AtomicBoolean(false)
    private val resolver = context.contentResolver
    private val covers = File(context.filesDir, "covers").apply { mkdirs() }
    private val extensions =
        setOf("mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "aif", "aiff", "ape", "wv")

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE tracks(id TEXT PRIMARY KEY,raw TEXT NOT NULL,patch TEXT NOT NULL DEFAULT '{}',liked INTEGER NOT NULL DEFAULT 0,added INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE sources(id TEXT PRIMARY KEY,uri TEXT NOT NULL,name TEXT NOT NULL,kind TEXT NOT NULL,state TEXT NOT NULL DEFAULT 'partial',scanned INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE locations(uri TEXT NOT NULL,source TEXT NOT NULL,track TEXT NOT NULL,name TEXT NOT NULL,available INTEGER NOT NULL DEFAULT 1,size INTEGER NOT NULL DEFAULT -1,modified INTEGER NOT NULL DEFAULT -1,PRIMARY KEY(uri,source))"
        )
        db.execSQL(
            "CREATE TABLE source_settings(source TEXT PRIMARY KEY,protocol TEXT NOT NULL,settings TEXT NOT NULL)"
        )
        createSyncTables(db)
        db.execSQL("CREATE INDEX location_track ON locations(track)")
        db.execSQL("CREATE TABLE ignored(uri TEXT PRIMARY KEY)")
        PlaylistStore.create(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) PlaylistStore.create(db)
        if (old < 3) {
            // 0.15: network sources. Additive only: existing tracks, likes and playlists stay.
            val columns =
                db.rawQuery("PRAGMA table_info(locations)", null).use { c ->
                    buildSet { while (c.moveToNext()) add(c.getString(1)) }
                }
            if ("size" !in columns) db.execSQL("ALTER TABLE locations ADD COLUMN size INTEGER NOT NULL DEFAULT -1")
            if ("modified" !in columns)
                db.execSQL("ALTER TABLE locations ADD COLUMN modified INTEGER NOT NULL DEFAULT -1")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS source_settings(source TEXT PRIMARY KEY,protocol TEXT NOT NULL,settings TEXT NOT NULL)"
            )
        }
        // 0.17: music servers (favourites and plays waiting to be sent, linked playlists).
        if (old < 4) createSyncTables(db)
    }

    private fun createSyncTables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS remote_art(source TEXT NOT NULL,art TEXT NOT NULL,cover TEXT NOT NULL,PRIMARY KEY(source,art))")
        db.execSQL("CREATE TABLE IF NOT EXISTS pending_sync(id INTEGER PRIMARY KEY AUTOINCREMENT,source TEXT NOT NULL,kind TEXT NOT NULL,item TEXT NOT NULL,value TEXT NOT NULL,created INTEGER NOT NULL)")
        Downloads.create(db)
        db.execSQL("CREATE TABLE IF NOT EXISTS remote_playlists(source TEXT NOT NULL,remote TEXT NOT NULL,local TEXT NOT NULL,server_hash TEXT NOT NULL,local_hash TEXT NOT NULL,PRIMARY KEY(source,remote))")
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
    }

    private val uiCatalogSession = java.util.UUID.randomUUID().toString()

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (db.isReadOnly) return
        db.execSQL("CREATE TABLE IF NOT EXISTS plex_user_state(source TEXT NOT NULL,item TEXT NOT NULL,rating REAL,view_count INTEGER,last_viewed_at INTEGER,PRIMARY KEY(source,item))")
        // Additive tables and triggers, no user data or schema version changed.
        val ready = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='trigger' AND name='ui_catalog_su'", null).use { it.moveToFirst() }
        if (ready) return
        db.beginTransaction()
        try {
            for (sql in listOf(
                "CREATE TABLE IF NOT EXISTS ui_catalog_revision(id INTEGER PRIMARY KEY CHECK(id=1),rev INTEGER NOT NULL,floor INTEGER NOT NULL)",
                "INSERT OR IGNORE INTO ui_catalog_revision VALUES(1,0,0)",
                "CREATE TABLE IF NOT EXISTS ui_catalog_dirty(id TEXT PRIMARY KEY,rev INTEGER NOT NULL)",
                "CREATE INDEX IF NOT EXISTS ui_catalog_dirty_rev ON ui_catalog_dirty(rev)",
                "CREATE TRIGGER IF NOT EXISTS ui_catalog_ti AFTER INSERT ON tracks BEGIN UPDATE ui_catalog_revision SET rev=rev+1 WHERE id=1; UPDATE ui_catalog_dirty SET rev=(SELECT rev FROM ui_catalog_revision WHERE id=1) WHERE id=NEW.id; INSERT INTO ui_catalog_dirty(id,rev) SELECT NEW.id,rev FROM ui_catalog_revision WHERE id=1 AND NOT EXISTS(SELECT 1 FROM ui_catalog_dirty WHERE id=NEW.id); END",
                "CREATE TRIGGER IF NOT EXISTS ui_catalog_tu AFTER UPDATE ON tracks BEGIN UPDATE ui_catalog_revision SET rev=rev+1 WHERE id=1; UPDATE ui_catalog_dirty SET rev=(SELECT rev FROM ui_catalog_revision WHERE id=1) WHERE id=NEW.id; INSERT INTO ui_catalog_dirty(id,rev) SELECT NEW.id,rev FROM ui_catalog_revision WHERE id=1 AND NOT EXISTS(SELECT 1 FROM ui_catalog_dirty WHERE id=NEW.id); END",
                "CREATE TRIGGER IF NOT EXISTS ui_catalog_td AFTER DELETE ON tracks BEGIN UPDATE ui_catalog_revision SET rev=rev+1 WHERE id=1; UPDATE ui_catalog_dirty SET rev=(SELECT rev FROM ui_catalog_revision WHERE id=1) WHERE id=OLD.id; INSERT INTO ui_catalog_dirty(id,rev) SELECT OLD.id,rev FROM ui_catalog_revision WHERE id=1 AND NOT EXISTS(SELECT 1 FROM ui_catalog_dirty WHERE id=OLD.id); END",
                "CREATE TRIGGER IF NOT EXISTS ui_catalog_li AFTER INSERT ON locations BEGIN UPDATE ui_catalog_revision SET rev=rev+1 WHERE id=1; UPDATE ui_catalog_dirty SET rev=(SELECT rev FROM ui_catalog_revision WHERE id=1) WHERE id=NEW.track; INSERT INTO ui_catalog_dirty(id,rev) SELECT NEW.track,rev FROM ui_catalog_revision WHERE id=1 AND NOT EXISTS(SELECT 1 FROM ui_catalog_dirty WHERE id=NEW.track); END",
                "CREATE TRIGGER IF NOT EXISTS ui_catalog_ld AFTER DELETE ON locations BEGIN UPDATE ui_catalog_revision SET rev=rev+1 WHERE id=1; UPDATE ui_catalog_dirty SET rev=(SELECT rev FROM ui_catalog_revision WHERE id=1) WHERE id=OLD.track; INSERT INTO ui_catalog_dirty(id,rev) SELECT OLD.track,rev FROM ui_catalog_revision WHERE id=1 AND NOT EXISTS(SELECT 1 FROM ui_catalog_dirty WHERE id=OLD.track); END",
                "CREATE TRIGGER IF NOT EXISTS ui_catalog_lu AFTER UPDATE ON locations WHEN OLD.track IS NOT NEW.track OR OLD.available IS NOT NEW.available OR OLD.source IS NOT NEW.source OR OLD.uri IS NOT NEW.uri BEGIN UPDATE ui_catalog_revision SET rev=rev+1 WHERE id=1; UPDATE ui_catalog_dirty SET rev=(SELECT rev FROM ui_catalog_revision WHERE id=1) WHERE id=OLD.track; INSERT INTO ui_catalog_dirty(id,rev) SELECT OLD.track,rev FROM ui_catalog_revision WHERE id=1 AND NOT EXISTS(SELECT 1 FROM ui_catalog_dirty WHERE id=OLD.track);UPDATE ui_catalog_revision SET rev=rev+1 WHERE id=1; UPDATE ui_catalog_dirty SET rev=(SELECT rev FROM ui_catalog_revision WHERE id=1) WHERE id=NEW.track; INSERT INTO ui_catalog_dirty(id,rev) SELECT NEW.track,rev FROM ui_catalog_revision WHERE id=1 AND NOT EXISTS(SELECT 1 FROM ui_catalog_dirty WHERE id=NEW.track); END",
                "CREATE TRIGGER IF NOT EXISTS ui_catalog_lr BEFORE INSERT ON locations WHEN (SELECT track FROM locations WHERE uri=NEW.uri AND source=NEW.source) IS NOT NULL AND (SELECT track FROM locations WHERE uri=NEW.uri AND source=NEW.source) IS NOT NEW.track BEGIN UPDATE ui_catalog_revision SET rev=rev+1 WHERE id=1; UPDATE ui_catalog_dirty SET rev=(SELECT rev FROM ui_catalog_revision WHERE id=1) WHERE id=(SELECT track FROM locations WHERE uri=NEW.uri AND source=NEW.source); INSERT INTO ui_catalog_dirty(id,rev) SELECT (SELECT track FROM locations WHERE uri=NEW.uri AND source=NEW.source),rev FROM ui_catalog_revision WHERE id=1 AND NOT EXISTS(SELECT 1 FROM ui_catalog_dirty WHERE id=(SELECT track FROM locations WHERE uri=NEW.uri AND source=NEW.source)); END",
                "CREATE TRIGGER IF NOT EXISTS ui_catalog_si AFTER INSERT ON sources BEGIN UPDATE ui_catalog_revision SET rev=rev+1,floor=rev+1 WHERE id=1; END",
                "CREATE TRIGGER IF NOT EXISTS ui_catalog_sd AFTER DELETE ON sources BEGIN UPDATE ui_catalog_revision SET rev=rev+1,floor=rev+1 WHERE id=1; END",
                "CREATE TRIGGER IF NOT EXISTS ui_catalog_su AFTER UPDATE ON sources WHEN OLD.kind IS NOT NEW.kind OR (OLD.state='offline') IS NOT (NEW.state='offline') BEGIN UPDATE ui_catalog_revision SET rev=rev+1,floor=rev+1 WHERE id=1; END",
            )) db.execSQL(sql)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun checkCancel() {
        if (cancelled.get()) throw CancellationException()
    }

    internal fun cv(vararg fields: Pair<String, Any?>) =
        ContentValues().apply {
            fields.forEach { (k, v) ->
                when (v) {
                    null -> putNull(k)
                    is Int -> put(k, v)
                    is Long -> put(k, v)
                    else -> put(k, v.toString())
                }
            }
        }

    fun sourceList(): JSONArray {
        val out = JSONArray()
        readableDatabase
            .rawQuery("SELECT id,uri,name,kind,state,scanned FROM sources ORDER BY name", null)
            .use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    readableDatabase
                        .rawQuery(
                            "SELECT COUNT(*),COALESCE(SUM(available),0) FROM locations WHERE source=?",
                            arrayOf(id),
                        )
                        .use { n ->
                            n.moveToFirst()
                            val kind = c.getString(3)
                            val network = if (kind == "smb" || kind == "webdav" || kind == "subsonic" || kind == "jellyfin" || kind == "plex") sourceSettings(id) else null
                            val address =
                                network?.let {
                                    when (kind) {
                                        "smb" -> SmbSettings.parse(it).address
                                        "webdav" -> DavSettings.parse(it).address
                                        "jellyfin" -> JellyfinSettings.parse(it).url
                                        "plex" -> PlexSettings.parse(it).url
                                        else -> ServerSettings.parse(it).url
                                    }
                                }
                            out.put(
                                obj(
                                    "id" to id,
                                    "protocol" to if (network != null) kind else "local",
                                    "address" to address,
                                    "capabilities" to
                                        JSONArray(
                                            if (kind == "subsonic")
                                                listOf("search", "tags", "artwork", "stream", "seek", "refresh", "syncLikes", "syncPlaylists", "scrobble")
                                            else if(kind=="jellyfin")listOf("search","tags","artwork","stream","seek","refresh","syncLikes")
                                            else if(kind=="plex")listOf("search","tags","artwork","stream","seek","refresh","syncLikes","scrobble")
                                            else if (kind == "smb" || kind == "webdav" || kind == "folder")
                                                listOf("browse", "scan", "tags", "artwork", "stream", "seek", "refresh")
                                            else listOf("tags", "artwork", "stream", "seek")
                                        ),
                                    "path" to
                                        if (address != null) address
                                        else if (kind == "folder") c.getString(1)
                                        else "Pliki wybrane w telefonie",
                                    "name" to c.getString(2),
                                    "kind" to c.getString(3),
                                    "state" to c.getString(4),
                                    "lastScan" to c.getLong(5),
                                    "files" to n.getInt(0),
                                    "availableFiles" to n.getInt(1),
                                )
                            )
                        }
                }
            }
        return out
    }

    fun load(id: String? = null, includeCover: Boolean = true): JSONArray {
        val out = JSONArray()
        val coverUris = HashMap<String, String?>()
        readableDatabase
            .rawQuery(
                "SELECT t.id,t.raw,t.patch,t.liked,t.added,COUNT(DISTINCT l.uri)," +
                    "COALESCE(MAX(CASE WHEN l.available=1 AND COALESCE(s.state,'online')<>'offline' THEN 1 ELSE 0 END),0)," +
                    "COALESCE(MAX(CASE WHEN l.source LIKE 'offline:%' AND l.available=1 THEN 1 ELSE 0 END),0)," +
                    "COALESCE(MAX(CASE WHEN l.uri LIKE 'smb:%' OR l.uri LIKE 'dav:%' OR l.uri LIKE 'subsonic:%' OR l.uri LIKE 'jellyfin:%' OR l.uri LIKE 'plex:%' THEN 1 ELSE 0 END),0) " +
                    "FROM tracks t LEFT JOIN locations l ON l.track=t.id LEFT JOIN sources s ON s.id=l.source " +
                    (if (id == null) "" else "WHERE t.id=? ") +
                    "GROUP BY t.id" + (if (id == null) " ORDER BY t.added DESC,t.id" else ""),
                id?.let { arrayOf(it) },
            )
            .use { c ->
                while (c.moveToNext()) {
                    val raw = JSONObject(c.getString(1))
                    val patch = JSONObject(c.getString(2))
                    patch.keys().forEach { raw.put(it, patch.get(it)) }
                    raw.put("id", c.getString(0))
                        .put("liked", c.getInt(3) != 0)
                        .put("addedAt", c.getLong(4))
                        .put("edited", patch.length() > 0)
                    raw.put("locationCount", c.getInt(5)).put("available", c.getInt(6) > 0)
                        .put("offline", c.getInt(7) > 0).put("remote", c.getInt(8) > 0)
                    val hash = raw.optString("cover")
                    raw.put(
                        "cover",
                        if (includeCover)
                            (if (coverUris.containsKey(hash)) coverUris[hash] else coverFile(hash)?.let { Uri.fromFile(it).toString() }.also { coverUris[hash] = it }) ?: JSONObject.NULL
                        else JSONObject.NULL,
                    )
                    out.put(raw)
                }
            }
        return out
    }

    fun loadDelta(token: String?): JSONObject {
        val db = writableDatabase
        // Use a single SQLite snapshot so the revision describes exactly
        // the rows returned, even while the ScanService writes concurrently.
        db.beginTransactionNonExclusive()
        try {
            val (rev, floor) = db.rawQuery("SELECT rev,floor FROM ui_catalog_revision WHERE id=1", null).use {
                check(it.moveToFirst())
                it.getLong(0) to it.getLong(1)
            }
            val known = token?.takeIf { it.startsWith("$uiCatalogSession:") }?.substringAfter(':')?.toLongOrNull()
            var full = known == null || known < floor || known > rev
            var changed = JSONArray()
            val removed = JSONArray()
            if (!full) {
                val ids = db.rawQuery("SELECT id FROM ui_catalog_dirty WHERE rev>? ORDER BY rev LIMIT 129", arrayOf(known.toString())).use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(0)) }
                }
                full = ids.size > 128
                if (!full) for (id in ids) {
                    val row = load(id)
                    if (row.length() == 0) removed.put(id) else changed.put(row.getJSONObject(0))
                }
            }
            if (full) changed = load()
            if (full || rev - floor > 50000) {
                db.execSQL("UPDATE ui_catalog_revision SET floor=MAX(floor,?) WHERE id=1", arrayOf(rev))
                db.execSQL("DELETE FROM ui_catalog_dirty WHERE rev<=?", arrayOf(rev))
            }
            db.setTransactionSuccessful()
            return obj("revision" to "$uiCatalogSession:$rev", "full" to full, "tracks" to changed, "removed" to removed)
        } finally {
            db.endTransaction()
        }
    }

    fun track(id: String): JSONObject =
        load(id, false).let {
            require(it.length() > 0) { "Nie znaleziono utworu" }
            it.getJSONObject(0)
        }

    internal fun localLyrics(id:String):JSONObject?{
        val locations=readableDatabase.rawQuery(
            "SELECT l.uri FROM locations l LEFT JOIN sources s ON s.id=l.source WHERE l.track=? AND l.available=1 AND COALESCE(s.kind,'local') NOT IN ('webdav','subsonic','jellyfin','plex') AND COALESCE(s.state,'online')<>'offline' ORDER BY CASE WHEN l.uri LIKE 'smb:%' THEN 1 ELSE 0 END,l.uri",
            arrayOf(id)).use { c->buildList { while(c.moveToNext())add(Uri.parse(c.getString(0))) } }
        for(uri in locations){
            val result=runCatching {
                if(uri.scheme=="smb"){
                    val source=uri.authority ?: return@runCatching null
                    val settings=SmbSettings.parse(sourceSettings(source) ?: return@runCatching null)
                    val parts=uri.pathSegments
                    if(parts.isEmpty() || parts.any{it=="." || it==".." || '/' in it || '\\' in it})return@runCatching null
                    val root=SmbSettings.segments(settings.inside())
                    if(parts.size<=root.size || !parts.take(root.size).zip(root).all{(x,y)->x.equals(y,true)})return@runCatching null
                    val path=parts.joinToString("/")
                    Smb.with(source,settings,Secrets.load(context,source) ?: "") { share ->
                        LocalLyrics.readSmb(share,path)
                    }
                }else if(uri.scheme in listOf("file","content"))LocalLyrics.read(context,uri) else null
            }.getOrNull()
            if(result!=null)return result
        }
        return null
    }

    /** Existing catalog only: actual hierarchy when document IDs are known paths. */
    fun folderLocations(source:String):JSONArray{
        val info=readableDatabase.rawQuery("SELECT uri,kind FROM sources WHERE id=?",arrayOf(source)).use{c->
            require(c.moveToFirst()){"Nie znaleziono źródła"}
            c.getString(0) to c.getString(1)
        }
        val root=Uri.parse(info.first)
        val smbRoot=if(info.second=="smb")runCatching{
            SmbSettings.segments(SmbSettings.parse(sourceSettings(source) ?: error("Brak źródła")).inside())
        }.getOrNull() else null
        val treeRoot=if(info.second=="folder" && root.authority=="com.android.externalstorage.documents" && DC.isTreeUri(root))
            runCatching{DC.getTreeDocumentId(root)}.getOrNull() else null
        val out=JSONArray()
        readableDatabase.rawQuery("SELECT track,uri,name,available FROM locations WHERE source=? ORDER BY uri",arrayOf(source)).use{c->
            while(c.moveToNext()){
                val uri=Uri.parse(c.getString(1))
                val folders=when{
                    smbRoot!=null && uri.scheme=="smb" && uri.authority==source->{
                        val parts=uri.pathSegments
                        if(parts.size>smbRoot.size && parts.take(smbRoot.size).zip(smbRoot).all{(x,y)->x.equals(y,true)})
                            parts.drop(smbRoot.size).dropLast(1) else emptyList()
                    }
                    treeRoot!=null && uri.authority==root.authority->{
                        val id=runCatching{DC.getDocumentId(uri)}.getOrDefault("")
                        val prefix=if(treeRoot.endsWith(":"))treeRoot else treeRoot.trimEnd('/')+"/"
                        if(id.startsWith(prefix))id.removePrefix(prefix).split('/').filter{it.isNotEmpty()}.dropLast(1) else emptyList()
                    }
                    else->emptyList()
                }.filter{it.isNotEmpty() && it!="." && it!=".." }
                val physical=when{
                    uri.scheme=="file"->uri.path
                    uri.scheme=="content" && uri.authority=="com.android.externalstorage.documents"->runCatching{
                        val id=DC.getDocumentId(uri)
                        val volume=id.substringBefore(':')
                        val rest=id.substringAfter(':',"")
                        if(rest.isEmpty() || rest.split('/').any{it=="."||it==".."})null
                        else if(volume=="primary")android.os.Environment.getExternalStorageDirectory().path+"/"+rest
                        else if(volume.matches(Regex("[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}")) )"/storage/"+volume+"/"+rest
                        else null
                    }.getOrNull()
                    else->null
                }
                out.put(obj("id" to c.getString(0),"folders" to JSONArray(folders),"name" to c.getString(2),"available" to (c.getInt(3)!=0),"physicalPath" to physical))
            }
        }
        return out
    }
    fun uri(id: String): Uri {
        readableDatabase
            .rawQuery(
                // Local copies first, the NAS last; a share known to be offline is skipped
                // at once, so Android Auto never waits for an unreachable server.
                "SELECT l.uri FROM locations l LEFT JOIN sources s ON s.id=l.source WHERE l.track=? AND l.available=1 AND COALESCE(s.state,'online')<>'offline' ORDER BY CASE WHEN l.source LIKE 'offline:%' THEN 0 WHEN l.uri LIKE 'smb:%' THEN 2 WHEN l.uri LIKE 'dav:%' OR l.uri LIKE 'subsonic:%' OR l.uri LIKE 'jellyfin:%' OR l.uri LIKE 'plex:%' THEN 3 ELSE 1 END,l.uri LIMIT 1",
                arrayOf(id),
            )
            .use { if (it.moveToFirst()) return Uri.parse(it.getString(0)) }
        error("Plik jest niedostępny. Wskaż źródło ponownie i wykonaj skan.")
    }

    /** The track is on a NAS or server that is marked offline right now (it may only be waking up). */
    fun waitsForNetwork(id: String): Boolean =
        readableDatabase
            .rawQuery(
                "SELECT COUNT(*) FROM locations l JOIN sources s ON s.id=l.source WHERE l.track=? AND l.available=1 AND s.state='offline' AND s.kind IN ('smb','webdav','subsonic','jellyfin','plex')",
                arrayOf(id),
            )
            .use { it.moveToFirst() && it.getInt(0) > 0 }

    fun liked(id: String): Boolean =
        readableDatabase.rawQuery("SELECT liked FROM tracks WHERE id=?", arrayOf(id)).use {
            it.moveToFirst() && it.getInt(0) != 0
        }

    fun like(id: String, value: Boolean) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.update("tracks", cv("liked" to if (value) 1 else 0), "id=?", arrayOf(id))
            // Music servers keep their own favourites: remember the change until it is sent.
            serverLocations(id).forEach { (source, song) ->
                db.delete("pending_sync", "source=? AND kind='star' AND item=?", arrayOf(source, song))
                db.insertOrThrow(
                    "pending_sync",
                    null,
                    cv("source" to source, "kind" to "star", "item" to song, "value" to if (value) "1" else "0", "created" to System.currentTimeMillis()),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** (source, song id) of a track on music servers. */
    fun serverLocations(id: String): List<Pair<String, String>> =
        readableDatabase.rawQuery("SELECT source,uri FROM locations WHERE track=? AND (uri LIKE 'subsonic:%' OR uri LIKE 'jellyfin:%' OR uri LIKE 'plex:%')", arrayOf(id)).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0) to Uri.parse(c.getString(1)).pathSegments.first()) }
        }

    /** A finished play: scrobbled now or when the server is reachable again. */
    fun played(id: String) {
        serverLocations(id).filter{sourceSettings(it.first)?.optString("protocol") in setOf("subsonic","plex")}.forEach { (source, song) ->
            writableDatabase.insertOrThrow(
                "pending_sync",
                null,
                cv("source" to source, "kind" to "scrobble", "item" to song, "value" to "", "created" to System.currentTimeMillis()),
            )
        }
    }

    fun server(id: String): SubsonicClient =
        SubsonicClient(
            ServerSettings.parse(sourceSettings(id) ?: throw SourceException("Źródło zostało usunięte.")),
            Secrets.load(context, id) ?: "",
        )

    /** Sends waiting favourites and plays; stops at the first network error and keeps the rest. */
    fun flushPending(source: String): Int {
        if(sourceSettings(source)?.optString("protocol")=="plex")return synchronized(PlexSyncLock){flushPlexLocked(source)}
        if(sourceSettings(source)?.optString("protocol")=="jellyfin"){
            return synchronized(JellyfinSyncLock){flushJellyfinLocked(source)}
        }
        val rows =
            readableDatabase.rawQuery("SELECT id,kind,item,value,created FROM pending_sync WHERE source=? ORDER BY id", arrayOf(source)).use { c ->
                buildList { while (c.moveToNext()) add(listOf(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4))) }
            }
        if (rows.isEmpty()) return 0
        val client = server(source)
        var sent = 0
        for ((row, kind, item, value, created) in rows) {
            try {
                when (kind) {
                    "star" -> client.star(item, value == "1")
                    "scrobble" -> client.scrobble(item, created.toLong())
                }
                sent++
            } catch (e: SourceException) {
                if (e.message != "Nie znaleziono na serwerze.") throw e
            }
            writableDatabase.delete("pending_sync", "id=?", arrayOf(row))
        }
        return sent
    }

    fun remove(id: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL(
                "INSERT OR IGNORE INTO ignored SELECT uri FROM locations WHERE track=?",
                arrayOf(id),
            )
            db.delete("locations", "track=?", arrayOf(id))
            db.delete("tracks", "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun forget(id: String) {
        if (sourceSettings(id) != null) {
            Secrets.delete(context, id)
            Smb.close(id)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("locations", "source=?", arrayOf(id))
            db.delete("source_settings", "source=?", arrayOf(id))
            for (t in listOf("pending_sync", "remote_playlists", "remote_art", "plex_user_state")) db.delete(t, "source=?", arrayOf(id))
            db.delete("sources", "id=?", arrayOf(id))
            db.execSQL("DELETE FROM tracks WHERE id NOT IN (SELECT track FROM locations)")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun edit(edits: JSONArray) {
        require(edits.length() in 1..5000)
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (i in 0 until edits.length()) {
                val e = edits.getJSONObject(i)
                val id = e.getString("id")
                val change = e.getJSONObject("patch")
                val patch =
                    db.rawQuery("SELECT patch FROM tracks WHERE id=?", arrayOf(id)).use {
                        require(it.moveToFirst())
                        JSONObject(it.getString(0))
                    }
                change.keys().forEach { k ->
                    require(
                        k in
                            setOf(
                                "title",
                                "artist",
                                "album",
                                "albumArtist",
                                "trackNumber",
                                "discNumber",
                                "cover",
                                "metadataSource",
                                "releaseId",
                            )
                    ) {
                        "Nieznane pole: $k"
                    }
                    val v = change.get(k)
                    if (k == "trackNumber" || k == "discNumber")
                        require(v is Number && v.toInt() in 0..9999)
                    else {
                        require(v is String && v.length <= 2048)
                        if (k == "cover" && v.isNotEmpty()) require(coverFile(v) != null)
                    }
                    patch.put(k, v)
                }
                db.update("tracks", cv("patch" to patch.toString()), "id=?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun reset(ids: List<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ids.forEach { db.update("tracks", cv("patch" to "{}"), "id=?", arrayOf(it)) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun coverFile(hash: String): File? =
        if (hash.matches(Regex("[a-f0-9]{64}"))) File(covers, hash).takeIf { it.isFile } else null

    fun storeCover(bytes: ByteArray): JSONObject {
        require(bytes.size <= 8 * 1024 * 1024) { "Okładka przekracza 8 MB" }
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
        require(b.outWidth in 1..30000 && b.outHeight in 1..30000) { "Nieprawidłowy obraz" }
        val options =
            BitmapFactory.Options().apply {
                inSampleSize = 1
                while (maxOf(b.outWidth, b.outHeight) / inSampleSize > 1200) inSampleSize *= 2
            }
        val bitmap =
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                ?: error("Nie można odczytać obrazu")
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
        bitmap.recycle()
        val data = out.toByteArray()
        val hash = sha(data)
        val target = File(covers, hash)
        if (!target.isFile) {
            val tmp = File(covers, "$hash.tmp")
            tmp.writeBytes(data)
            check(tmp.renameTo(target))
        }
        return obj("hash" to hash, "uri" to Uri.fromFile(target).toString())
    }

    fun artwork(id: String): Uri? {
        readableDatabase.rawQuery("SELECT raw,patch FROM tracks WHERE id=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) {
                val raw = JSONObject(c.getString(0))
                val patch = JSONObject(c.getString(1))
                return coverFile(patch.optString("cover", raw.optString("cover")))?.let {
                    Uri.fromFile(it)
                }
            }
        }
        return null
    }

    data class Doc(val uri: Uri, val name: String, val size: Long, val modified: Long = 0)

    private fun document(uri: Uri): Doc {
        if (uri.scheme == "file") {
            val f = File(uri.path!!).canonicalFile
            require(
                f.parentFile == File(context.filesDir, "offline-music").canonicalFile && f.isFile
            )
            return Doc(uri, f.name, f.length())
        }

        resolver
            .query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )
            ?.use { c ->
                require(c.moveToFirst()) { "Plik jest niedostępny" }
                return Doc(uri, c.getString(0) ?: "utwór", if (c.isNull(1)) 0 else c.getLong(1))
            }
        error("Źródło nie odpowiada")
    }

    private fun enumerate(tree: Uri): List<Doc> {
        val todo = ArrayDeque<String>()
        todo.add(DC.getTreeDocumentId(tree))
        val visited = HashSet<String>()
        val out = mutableListOf<Doc>()
        while (todo.isNotEmpty()) {
            checkCancel()
            val id = todo.removeFirst()
            if (!visited.add(id)) continue
            require(visited.size + out.size <= 100000) { "Wybierz mniejszy folder" }
            val cursor =
                resolver.query(
                    DC.buildChildDocumentsUriUsingTree(tree, id),
                    arrayOf(
                        DC.Document.COLUMN_DOCUMENT_ID,
                        DC.Document.COLUMN_DISPLAY_NAME,
                        DC.Document.COLUMN_MIME_TYPE,
                        DC.Document.COLUMN_SIZE,
                        DC.Document.COLUMN_LAST_MODIFIED,
                    ),
                    null,
                    null,
                    null,
                ) ?: error("Źródło nie odpowiada")
            cursor.use { c ->
                while (c.moveToNext()) {
                    checkCancel()
                    val child = c.getString(0)
                    val name = c.getString(1) ?: "utwór"
                    if (c.getString(2) == DC.Document.MIME_TYPE_DIR) todo.add(child)
                    else if (name.substringAfterLast('.').lowercase() in extensions)
                        out.add(
                            Doc(
                                DC.buildDocumentUriUsingTree(tree, child),
                                name,
                                if (c.isNull(3)) 0 else c.getLong(3),
                                if (c.isNull(4)) 0 else c.getLong(4),
                            )
                        )
                }
            }
        }
        return out
    }

    fun addSource(uris: List<Uri>, folder: Boolean, relink: String? = null): String {
        require(uris.isNotEmpty())
        val root =
            if (folder) uris.first().toString()
            else JSONArray(uris.map { it.toString() }.sorted()).toString()
        val id = relink ?: sha(root.toByteArray())
        val name =
            if (folder)
                DC.getTreeDocumentId(uris.first())
                    .substringAfterLast('/')
                    .substringAfter(':')
                    .ifEmpty { "Muzyka" }
            else "Wybrane pliki (${uris.size})"
        val db = writableDatabase
        if (relink != null)
            require(
                db.rawQuery("SELECT id FROM sources WHERE id=? AND kind='folder'", arrayOf(id))
                    .use { it.moveToFirst() }
            )
        db.insertWithOnConflict(
            "sources",
            null,
            cv(
                "id" to id,
                "uri" to root,
                "name" to name,
                "kind" to if (folder) "folder" else "files",
                "state" to "partial",
                "scanned" to 0,
            ),
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        return id
    }

    fun sourceSettings(id: String): JSONObject? =
        readableDatabase.rawQuery("SELECT settings FROM source_settings WHERE source=?", arrayOf(id)).use {
            if (it.moveToFirst()) JSONObject(it.getString(0)) else null
        }

    fun networkSourceIds(): List<String> =
        readableDatabase.rawQuery("SELECT id FROM sources WHERE kind IN ('smb','webdav','subsonic','jellyfin','plex')", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }

    /** Stores reachability. Returns true when the state changed. */
    fun setReachable(id: String, reachable: Boolean): Boolean {
        val db = writableDatabase
        val (state, scanned) =
            db.rawQuery("SELECT state,scanned FROM sources WHERE id=?", arrayOf(id)).use {
                if (!it.moveToFirst()) return false
                it.getString(0) to it.getLong(1)
            }
        val next =
            when {
                !reachable -> "offline"
                state == "offline" -> if (scanned > 0) "online" else "partial"
                else -> state
            }
        if (next == state) return false
        db.update("sources", cv("state" to next), "id=?", arrayOf(id))
        return true
    }

    /** Adds or edits an SMB share. The password goes to [Secrets], never to the catalog. */
    /** Adds or edits a network source of any supported protocol. */
    fun saveNetwork(existing: String?, config: JSONObject): String =
        when (config.optString("protocol")) {
            "webdav" -> saveDav(existing, config)
            "subsonic" -> saveServer(existing, config)
            "jellyfin" -> saveJellyfin(existing,config)
            "plex" -> savePlex(existing,config)
            else -> saveSmb(existing, config)
        }

    internal fun plex(id:String):PlexClient{
        val j=sourceSettings(id)?:error("Missing Plex settings")
        require(j.optString("protocol")=="plex")
        val settings=PlexSettings.parse(j)
        val client=settings.client(Secrets.load(context,id)?:error("Missing Plex token"),id)
        require(client.identity()==settings.machine){"Plex server identity changed"}
        return client
    }

    private fun savePlex(existing:String?,config:JSONObject):String{
        val prepared=preparePlex(context,this,existing,config)
        val id=prepared.id
        val s=prepared.settings
        val db=writableDatabase
        if(existing==null)require(sourceSettings(id)==null){"Ten serwer jest już dodany."}
        val previous=Secrets.load(context,id)
        try{
            Secrets.store(context,id,prepared.token)
            db.beginTransaction()
            try{
                if(existing==null)db.insertOrThrow("sources",null,cv("id" to id,"uri" to "plex://"+id,"name" to s.name,"kind" to "plex","state" to "partial","scanned" to 0))
                else db.update("sources",cv("name" to s.name),"id=?",arrayOf(id))
                db.insertWithOnConflict("source_settings",null,cv("source" to id,"protocol" to "plex","settings" to s.json().toString()),SQLiteDatabase.CONFLICT_REPLACE)
                db.setTransactionSuccessful()
            }finally{db.endTransaction()}
        }catch(e:Exception){
            if(previous==null)Secrets.delete(context,id) else Secrets.store(context,id,previous)
            throw e
        }
        return id
    }

    internal fun publishPlex(source:String,name:String,ids:List<String>):String{
        require(ids.size in 1..200&&ids.distinct().size==ids.size){"Invalid Plex playlist"}
        val known=readableDatabase.rawQuery("SELECT track,uri FROM locations WHERE source=? AND available=1",arrayOf(source)).use{c->
            buildMap{while(c.moveToNext()){
                val uri=Uri.parse(c.getString(1))
                if(uri.scheme=="plex"&&uri.authority==source)uri.pathSegments.singleOrNull()?.let{put(c.getString(0),it)}
            }}
        }
        val items=ids.map{known[it]?:error("Every track must belong to the selected Plex library")}
        return plex(source).createPlaylist(name,items)
    }
    internal fun publishJellyfin(source:String,name:String,ids:List<String>):String{
        require(ids.isNotEmpty()&&ids.size<=10000&&ids.distinct().size==ids.size){"Invalid playlist"}
        val known=readableDatabase.rawQuery("SELECT track,uri FROM locations WHERE source=? AND available=1",arrayOf(source)).use{c->
            buildMap{while(c.moveToNext()){
                val uri=Uri.parse(c.getString(1))
                if(uri.scheme=="jellyfin"&&uri.authority==source)uri.pathSegments.singleOrNull()?.let{put(c.getString(0),it)}
            }}
        }
        val items=ids.map{known[it]?:error("Every track must belong to the selected Jellyfin library")}
        return jellyfin(source).createPlaylist(name,items)
    }
    internal fun jellyfin(id:String):JellyfinClient{
        val settings=sourceSettings(id)?:error("Missing Jellyfin settings")
        require(settings.optString("protocol")=="jellyfin")
        return JellyfinSettings.parse(settings).client(Secrets.load(context,id)?:error("Missing Jellyfin token"),id)
    }
    private fun saveJellyfin(existing:String?,config:JSONObject):String{
        val prepared=prepareJellyfin(context,this,existing,config)
        val s=prepared.settings
        val id=existing?:sha(("jellyfin\u0000"+s.url+"|"+s.user).toByteArray())
        val db=writableDatabase
        val old=sourceSettings(id)
        if(existing==null)require(old==null){"Ten serwer jest już dodany."}
        else{
            require(old?.optString("protocol")=="jellyfin"){"Nie znaleziono źródła."}
            val before=JellyfinSettings.parse(old!!)
            require(before.url==s.url&&before.user==s.user){"Add a new Jellyfin source for a different server or account"}
        }
        val token=prepared.token
        try{
            prepared.client(id).ping()
            if(prepared.fresh||config.has("password")&&!config.isNull("password"))Secrets.store(context,id,token)
        }catch(e:Exception){
            if(prepared.fresh)runCatching{prepared.client(id).logout()}
            throw e
        }
        db.beginTransaction()
        try{
            if(existing==null)db.insertOrThrow("sources",null,cv("id" to id,"uri" to "jellyfin://"+id,"name" to s.name,"kind" to "jellyfin","state" to "partial","scanned" to 0))
            else db.update("sources",cv("name" to s.name),"id=?",arrayOf(id))
            db.insertWithOnConflict("source_settings",null,cv("source" to id,"protocol" to "jellyfin","settings" to s.json().toString()),SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
        return id
    }

    private fun flushJellyfinLocked(source:String):Int{
        val rows=readableDatabase.rawQuery("SELECT id,item,value FROM pending_sync WHERE source=? AND kind='star' ORDER BY id LIMIT 200",arrayOf(source)).use{cur->
            buildList{while(cur.moveToNext())add(Triple(cur.getString(0),cur.getString(1),cur.getString(2)))}
        }
        if(rows.isEmpty())return 0
        val client=jellyfin(source)
        var sent=0
        for((row,item,value) in rows){
            if(!readableDatabase.rawQuery("SELECT 1 FROM pending_sync WHERE id=?",arrayOf(row)).use{it.moveToFirst()})continue
            client.favorite(item,value=="1")
            writableDatabase.delete("pending_sync","id=?",arrayOf(row))
            sent++
        }
        return sent
    }
    private fun scanJellyfin(id:String,name:String,report:JSONObject,bump:(String)->Unit,progress:(Int,Int,String)->Unit)=
        synchronized(JellyfinSyncLock){scanJellyfinLocked(id,name,report,bump,progress)}
    private fun scanJellyfinLocked(id:String,name:String,report:JSONObject,bump:(String)->Unit,progress:(Int,Int,String)->Unit){
        val db=writableDatabase
        val errors=report.getJSONArray("errors")
        progress(0,0,name)
        val client=try{jellyfin(id).also{it.ping()}}catch(e:Exception){
            db.update("sources",cv("state" to "offline"),"id=?",arrayOf(id))
            bump("offlineSources");errors.put("$name: Jellyfin connection failed");return
        }
        db.update("sources",cv("state" to "scanning"),"id=?",arrayOf(id))
        runCatching{flushJellyfinLocked(id)}.onFailure{if(errors.length()<100)errors.put("$name: Jellyfin favorite sync incomplete")}
        val seen=HashSet<String>()
        val covers=HashMap<String,String>()
        var total:Int?=null
        var offset=0
        var complete=false
        try{
            while(true){
                checkCancel()
                val page=client.page(offset)
                require(total==null||total==page.total){"Jellyfin catalog changed during scan"}
                total=page.total
                require(page.tracks.size==page.rawCount&&offset+page.rawCount<=page.total){"Incomplete Jellyfin page"}
                if(page.rawCount==0){require(offset==page.total);break}
                for(song in page.tracks){
                    checkCancel()
                    val uri=Uri.Builder().scheme("jellyfin").authority(id).appendPath(song.id).build().toString()
                    require(seen.add(uri)){"Repeated Jellyfin item"}
                    val cover=song.artwork?.let{art->covers.getOrPut(art){
                        val cached=readableDatabase.rawQuery("SELECT cover FROM remote_art WHERE source=? AND art=?",arrayOf(id,art)).use{if(it.moveToFirst())it.getString(0) else null}
                        cached?.takeIf{it.isNotEmpty()}?:runCatching{
                            storeCover(client.artwork(art)).getString("hash").also{hash->
                                db.insertWithOnConflict("remote_art",null,cv("source" to id,"art" to art,"cover" to hash),SQLiteDatabase.CONFLICT_REPLACE)
                            }
                        }.getOrDefault("")
                    }}?:""
                    val track=sha(("mytify-remote-v1\u0000"+id+"\u0000"+song.id).toByteArray())
                    val suffix=when(song.format){"FLAC"->"flac";"ALAC"->"m4a";"MP3"->"mp3";"AAC"->"aac";"OPUS"->"opus";"OGG"->"ogg";"WAV"->"wav";"AIFF"->"aiff";else->"audio"}
                    val fileName=song.title.ifEmpty{song.id}+"."+suffix
                    val raw=obj("title" to song.title.ifEmpty{song.id},"artist" to song.artist,"album" to song.album,
                        "albumArtist" to song.albumArtist,"fileName" to fileName,"format" to song.format,"size" to song.size,
                        "durationMs" to song.durationMs,"trackNumber" to song.track,"discNumber" to song.disc,"sampleRate" to song.sampleRate,
                        "bitDepth" to song.bitDepth,"year" to song.year,"managed" to false,"metadataSource" to "","cover" to cover)
                    val version=raw.toString().hashCode().toLong()
                    val prior=readableDatabase.rawQuery("SELECT track,modified FROM locations WHERE uri=? AND source=?",arrayOf(uri,id)).use{
                        if(it.moveToFirst())it.getString(0) to it.getLong(1) else null
                    }
                    val exists=readableDatabase.rawQuery("SELECT id FROM tracks WHERE id=?",arrayOf(track)).use{it.moveToFirst()}
                    db.beginTransaction()
                    try{
                        if(exists){
                            if(cover.isEmpty()){
                                val before=db.rawQuery("SELECT raw FROM tracks WHERE id=?",arrayOf(track)).use{if(it.moveToFirst())JSONObject(it.getString(0)) else null}
                                raw.put("cover",before?.optString("cover").orEmpty())
                            }
                            db.update("tracks",cv("raw" to raw.toString()),"id=?",arrayOf(track))
                        }
                        record(id,uri,fileName,track,song.size,version,prior?.first,exists,raw)
                        if(song.favoriteKnown&&!db.rawQuery("SELECT 1 FROM pending_sync WHERE source=? AND kind='star' AND item=?",arrayOf(id,song.id)).use{it.moveToFirst()}){
                            db.update("tracks",cv("liked" to if(song.favorite)1 else 0),"id=?",arrayOf(track))
                        }
                        db.setTransactionSuccessful()
                    }finally{db.endTransaction()}
                    bump(if(prior==null)"added" else if(prior.second==version)"unchanged" else "updated")
                    progress(seen.size,page.total,song.title)
                }
                offset+=page.rawCount
                if(offset==page.total)break
            }
            checkCancel()
            complete=true
        }catch(e:CancellationException){
            throw e
        }catch(e:Exception){
            if(errors.length()<100)errors.put("$name: Jellyfin scan incomplete")
        }finally{
            db.beginTransaction()
            try{
                if(complete){
                    val missing=mutableListOf<String>()
                    db.rawQuery("SELECT uri FROM locations WHERE source=? AND available=1",arrayOf(id)).use{cur->
                        while(cur.moveToNext())if(cur.getString(0) !in seen)missing.add(cur.getString(0))
                    }
                    for(u in missing){db.update("locations",cv("available" to 0),"source=? AND uri=?",arrayOf(id,u));bump("missing")}
                }
                db.update("sources",cv("state" to if(complete)"online" else "partial","scanned" to System.currentTimeMillis()),"id=?",arrayOf(id))
                db.setTransactionSuccessful()
            }finally{db.endTransaction()}
        }
        if(complete)runCatching{importJellyfinPlaylists(id,client)}.onFailure{if(errors.length()<100)errors.put("$name: Jellyfin playlist import incomplete")}
        progress(seen.size,total?:seen.size,name)
    }

    private fun flushPlexLocked(source:String):Int{
        val rows=readableDatabase.rawQuery("SELECT id,kind,item,value,created FROM pending_sync WHERE source=? ORDER BY id LIMIT 200",arrayOf(source)).use{c->
            buildList{while(c.moveToNext())add(listOf(c.getString(0),c.getString(1),c.getString(2),c.getString(3),c.getString(4)))}
        }
        if(rows.isEmpty())return 0
        val client=plex(source);var sent=0
        for((row,kind,item,value,created) in rows){
            val db=writableDatabase
            if(!db.rawQuery("SELECT 1 FROM pending_sync WHERE id=?",arrayOf(row)).use{it.moveToFirst()})continue
            if(kind=="star"){
                val rating=client.favorite(item,value=="1")
                db.beginTransaction()
                try{
                    if(rating!=null){
                        db.execSQL("INSERT INTO plex_user_state(source,item,rating) VALUES(?,?,?) ON CONFLICT(source,item) DO UPDATE SET rating=excluded.rating",arrayOf<Any>(source,item,rating))
                    }
                    db.delete("pending_sync","id=?",arrayOf(row));db.setTransactionSuccessful();sent++
                }finally{db.endTransaction()}
            }else if(kind=="scrobble"){
                db.delete("pending_sync","id=?",arrayOf(row))
                if(System.currentTimeMillis()-created.toLong()<=600000){client.scrobble(item);sent++}
            }
        }
        return sent
    }
    private fun scanPlex(id:String,name:String,report:JSONObject,bump:(String)->Unit,progress:(Int,Int,String)->Unit)=
        synchronized(PlexSyncLock){scanPlexLocked(id,name,report,bump,progress)}
    private fun scanPlexLocked(id:String,name:String,report:JSONObject,bump:(String)->Unit,progress:(Int,Int,String)->Unit){
        val db=writableDatabase
        val errors=report.getJSONArray("errors")
        progress(0,0,name)
        val client=try{plex(id)}catch(e:Exception){
            db.update("sources",cv("state" to "offline"),"id=?",arrayOf(id))
            bump("offlineSources");if(errors.length()<100)errors.put("$name: Plex connection failed");return
        }
        db.update("sources",cv("state" to "scanning"),"id=?",arrayOf(id))
        runCatching{flushPlexLocked(id)}.onFailure{if(errors.length()<100)errors.put("$name: Plex sync incomplete")}
        val seen=HashSet<String>()
        val covers=HashMap<String,String>()
        var complete=false
        try{
            val sections=client.sections()
            require(sections.isNotEmpty()){"No accessible Plex music libraries"}
            for(section in sections){
                var total:Int?=null
                var offset=0
                while(true){
                    checkCancel()
                    val page=client.page(section.id,offset)
                    require(total==null||total==page.total){"Plex catalog changed during scan"}
                    total=page.total
                    require(page.tracks.size==page.rawCount&&offset+page.rawCount<=page.total){"Incomplete Plex page"}
                    if(page.rawCount==0){require(offset==page.total);break}
                for(song in page.tracks){
                    checkCancel()
                    val uri=Uri.Builder().scheme("plex").authority(id).appendPath(song.id).build().toString()
                    require(seen.add(uri)){"Repeated Plex item"}
                    val cover=song.artwork?.let{art->covers.getOrPut(art){
                        val cached=readableDatabase.rawQuery("SELECT cover FROM remote_art WHERE source=? AND art=?",arrayOf(id,art)).use{if(it.moveToFirst())it.getString(0) else null}
                        cached?.takeIf{it.isNotEmpty()}?:runCatching{
                            storeCover(client.artwork(art)).getString("hash").also{hash->
                                db.insertWithOnConflict("remote_art",null,cv("source" to id,"art" to art,"cover" to hash),SQLiteDatabase.CONFLICT_REPLACE)
                            }
                        }.getOrDefault("")
                    }}?:""
                    val track=sha(("mytify-remote-v1\u0000"+id+"\u0000"+song.id).toByteArray())
                    val suffix=when(song.format){"FLAC"->"flac";"ALAC"->"m4a";"MP3"->"mp3";"AAC"->"aac";"OPUS"->"opus";"OGG"->"ogg";"WAV"->"wav";"AIFF"->"aiff";else->"audio"}
                    val fileName=song.title.ifEmpty{song.id}+"."+suffix
                    val raw=obj("title" to song.title.ifEmpty{song.id},"artist" to song.artist,"album" to song.album,
                        "albumArtist" to song.albumArtist,"fileName" to fileName,"format" to song.format,"size" to song.size,
                        "durationMs" to song.durationMs,"trackNumber" to song.track,"discNumber" to song.disc,"sampleRate" to song.sampleRate,
                        "bitDepth" to song.bitDepth,"year" to song.year,"managed" to false,"metadataSource" to "","cover" to cover)
                    val version=raw.toString().hashCode().toLong()
                    val prior=readableDatabase.rawQuery("SELECT track,modified FROM locations WHERE uri=? AND source=?",arrayOf(uri,id)).use{
                        if(it.moveToFirst())it.getString(0) to it.getLong(1) else null
                    }
                    val exists=readableDatabase.rawQuery("SELECT id FROM tracks WHERE id=?",arrayOf(track)).use{it.moveToFirst()}
                    db.beginTransaction()
                    try{
                        if(exists){
                            if(cover.isEmpty()){
                                val before=db.rawQuery("SELECT raw FROM tracks WHERE id=?",arrayOf(track)).use{if(it.moveToFirst())JSONObject(it.getString(0)) else null}
                                raw.put("cover",before?.optString("cover").orEmpty())
                            }
                            db.update("tracks",cv("raw" to raw.toString()),"id=?",arrayOf(track))
                        }
                        record(id,uri,fileName,track,song.size,version,prior?.first,exists,raw)
                        val rating=song.userRating
                        val oldRating=db.rawQuery("SELECT rating FROM plex_user_state WHERE source=? AND item=?",arrayOf(id,song.id)).use{if(it.moveToFirst()&&!it.isNull(0))it.getDouble(0) else null}
                        if((rating==10.0&&oldRating!=10.0)||(rating==0.0&&oldRating==10.0)){
                            if(!db.rawQuery("SELECT 1 FROM pending_sync WHERE source=? AND kind='star' AND item=?",arrayOf(id,song.id)).use{it.moveToFirst()})
                                db.update("tracks",cv("liked" to if(rating==10.0)1 else 0),"id=?",arrayOf(track))
                        }
                        db.execSQL("INSERT INTO plex_user_state(source,item,rating,view_count,last_viewed_at) VALUES(?,?,?,?,?) ON CONFLICT(source,item) DO UPDATE SET rating=COALESCE(excluded.rating,plex_user_state.rating),view_count=COALESCE(excluded.view_count,plex_user_state.view_count),last_viewed_at=COALESCE(excluded.last_viewed_at,plex_user_state.last_viewed_at)",
                            arrayOf<Any?>(id,song.id,rating,song.viewCount,song.lastViewedAt))
                        db.setTransactionSuccessful()
                    }finally{db.endTransaction()}
                    bump(if(prior==null)"added" else if(prior.second==version)"unchanged" else "updated")
                    progress(seen.size,0,song.title)
                }

                    offset+=page.rawCount
                    if(offset==page.total)break
                }
            }
            checkCancel()
            require(client.sections().map{it.id}.toSet()==sections.map{it.id}.toSet()){"Plex libraries changed during scan"}
            complete=true
        }catch(e:CancellationException){
            throw e
        }catch(e:Exception){
            if(errors.length()<100)errors.put("$name: Plex scan incomplete")
        }finally{
            db.beginTransaction()
            try{
                if(complete){
                    val missing=mutableListOf<String>()
                    db.rawQuery("SELECT uri FROM locations WHERE source=? AND available=1",arrayOf(id)).use{cur->
                        while(cur.moveToNext())if(cur.getString(0) !in seen)missing.add(cur.getString(0))
                    }
                    for(u in missing){db.update("locations",cv("available" to 0),"source=? AND uri=?",arrayOf(id,u));bump("missing")}
                }
                db.update("sources",cv("state" to if(complete)"online" else "partial","scanned" to System.currentTimeMillis()),"id=?",arrayOf(id))
                db.setTransactionSuccessful()
            }finally{db.endTransaction()}
        }

        if(complete)runCatching{importPlaylistMirror(id,client.playlists())}.onFailure{if(errors.length()<100)errors.put("$name: Plex playlist import incomplete")}
        progress(seen.size,seen.size,name)
    }

    private fun saveServer(existing: String?, config: JSONObject): String {
        val s = ServerSettings.parse(config)
        val id = existing ?: sha("subsonic\u0000${s.url.lowercase()}|${s.user}".toByteArray())
        val db = writableDatabase
        val previous =
            db.rawQuery("SELECT kind FROM sources WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) it.getString(0) else null }
        if (existing == null) require(previous == null) { "Ten serwer jest już dodany." }
        else require(previous == "subsonic") { "Nie znaleziono źródła." }
        if (config.has("password") && !config.isNull("password")) Secrets.store(context, id, config.getString("password"))
        db.beginTransaction()
        try {
            if (previous == null)
                db.insertOrThrow(
                    "sources",
                    null,
                    cv("id" to id, "uri" to "subsonic://$id", "name" to s.name, "kind" to "subsonic", "state" to "partial", "scanned" to 0),
                )
            else db.update("sources", cv("name" to s.name), "id=?", arrayOf(id))
            db.insertWithOnConflict(
                "source_settings",
                null,
                cv("source" to id, "protocol" to "subsonic", "settings" to s.json().toString()),
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return id
    }

    /**
     * Imports the server's library through its API (no folder rescans): ids from source and
     * song id, tags and covers from the server, favourites reconciled with waiting changes.
     */
    private fun scanServer(id: String, name: String, report: JSONObject, bump: (String) -> Unit, progress: (Int, Int, String) -> Unit) {
        val errors = report.getJSONArray("errors")
        progress(0, 0, "Łączenie z $name…")
        val client =
            try {
                server(id).also { it.describe() }
            } catch (e: Exception) {
                writableDatabase.update("sources", cv("state" to "offline"), "id=?", arrayOf(id))
                bump("offlineSources")
                errors.put("$name: ${WebDav.friendly(e).message}")
                return
            }
        runCatching { flushPending(id) }.onFailure { errors.put("$name: ${it.message}") }
        val seen = HashSet<String>()
        val covers = HashMap<String, String>()
        var count = 0
        var complete = true
        val handle = { songs: List<SubsonicClient.Song> ->
            for (song in songs) {
                checkCancel()
                count++
                progress(count, 0, song.title)
                try {
                    val u = SubsonicClient.uri(id, song.id).toString()
                    seen.add(u)
                    val cover =
                        song.cover?.let { art ->
                            covers.getOrPut(art) {
                                readableDatabase.rawQuery("SELECT cover FROM remote_art WHERE source=? AND art=?", arrayOf(id, art)).use {
                                    if (it.moveToFirst()) it.getString(0) else null
                                }
                                    ?: (client.cover(art)?.let { runCatching { storeCover(it).getString("hash") }.getOrNull() } ?: "").also {
                                        writableDatabase.insertWithOnConflict(
                                            "remote_art", null, cv("source" to id, "art" to art, "cover" to it), SQLiteDatabase.CONFLICT_REPLACE,
                                        )
                                    }
                            }
                        } ?: ""
                    val track = sha("mytify-remote-v1\u0000$id\u0000${song.id}".toByteArray())
                    val raw =
                        obj(
                            "title" to song.title.ifEmpty { song.fileName.substringBeforeLast('.') },
                            "artist" to song.artist,
                            "album" to song.album,
                            "albumArtist" to song.albumArtist,
                            "fileName" to song.fileName,
                            "format" to song.format,
                            "size" to song.size,
                            "durationMs" to song.durationMs,
                            "trackNumber" to song.track,
                            "discNumber" to song.disc,
                            "sampleRate" to song.sampleRate,
                            "bitDepth" to song.pcmDepth,
                            "managed" to false,
                            "metadataSource" to "",
                            "cover" to cover,
                        )
                    val version = song.version.hashCode().toLong()
                    val prior =
                        readableDatabase.rawQuery("SELECT track,modified FROM locations WHERE uri=? AND source=?", arrayOf(u, id)).use {
                            if (it.moveToFirst()) it.getString(0) to it.getLong(1) else null
                        }
                    val exists = readableDatabase.rawQuery("SELECT id FROM tracks WHERE id=?", arrayOf(track)).use { it.moveToFirst() }
                    if (exists) writableDatabase.update("tracks", cv("raw" to raw.toString()), "id=?", arrayOf(track))
                    record(id, u, song.fileName, track, song.size, version, prior?.first, exists, raw)
                    bump(if (prior == null) "added" else if (prior.second == version) "unchanged" else "updated")
                    // The server's favourite wins unless a local change is still waiting.
                    val waiting =
                        readableDatabase.rawQuery("SELECT id FROM pending_sync WHERE source=? AND kind='star' AND item=?", arrayOf(id, song.id)).use {
                            it.moveToFirst()
                        }
                    if (!waiting) writableDatabase.update("tracks", cv("liked" to if (song.starred) 1 else 0), "id=?", arrayOf(track))
                } catch (x: CancellationException) {
                    throw x
                } catch (x: Exception) {
                    if (errors.length() < 100) errors.put("${song.title}: ${WebDav.friendly(x).message}")
                }
            }
        }
        try {
            var offset = 0
            while (true) {
                val page = client.songs(offset, 500)
                if (page.isEmpty()) break
                offset += page.size
                handle(page)
            }
            if (offset == 0) client.songsByAlbums { handle(it) }
        } catch (x: CancellationException) {
            throw x
        } catch (x: Exception) {
            complete = false
            errors.put("$name: ${WebDav.friendly(x).message}")
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (complete)
                db.rawQuery("SELECT uri,available FROM locations WHERE source=?", arrayOf(id)).use { c ->
                    while (c.moveToNext()) if (c.getString(0) !in seen) {
                        if (c.getInt(1) > 0) bump("missing")
                        db.update("locations", cv("available" to 0), "source=? AND uri=?", arrayOf(id, c.getString(0)))
                    }
                }
            db.update("sources", cv("state" to if (complete) "online" else "partial", "scanned" to System.currentTimeMillis()), "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (complete) runCatching { syncPlaylists(id, client) }.onFailure { errors.put("$name: playlisty: ${WebDav.friendly(it).message}") }
        progress(count, count, "Gotowe")
    }

    data class PlaylistSync(var imported: Int = 0, var updated: Int = 0, var sent: Int = 0, var conflicts: Int = 0)

    private fun importJellyfinPlaylists(source:String,client:JellyfinClient):PlaylistSync=importPlaylistMirror(source,client.playlists())
    private fun importPlaylistMirror(source:String,server:List<JellyfinClient.PlaylistSnapshot>):PlaylistSync{
        val known=readableDatabase.rawQuery("SELECT track FROM locations WHERE source=? AND available=1",arrayOf(source)).use{c->
            buildSet{while(c.moveToNext())add(c.getString(0))}
        }
        val result=PlaylistSync()
        val db=writableDatabase
        val store=PlaylistStore(this)
        for(p in server){
            val mapped=p.items.map{sha(("mytify-remote-v1\u0000"+source+"\u0000"+it).toByteArray())}
            if(mapped.any{it !in known})continue
            val ids=mapped.distinct()
            val name=p.name.trim().take(100).ifBlank{"Playlista"}
            val serverHash=fingerprint(p.name,p.items)
            db.beginTransaction()
            try{
                val link=db.rawQuery("SELECT local,server_hash,local_hash FROM remote_playlists WHERE source=? AND remote=?",arrayOf(source,p.id)).use{c->
                    if(c.moveToFirst())Triple(c.getString(0),c.getString(1),c.getString(2))else null
                }
                fun save(local:String,localHash:String){
                    db.insertWithOnConflict("remote_playlists",null,cv("source" to source,"remote" to p.id,"local" to local,"server_hash" to serverHash,"local_hash" to localHash),SQLiteDatabase.CONFLICT_REPLACE)
                }
                if(link==null){
                    val local=store.save(null,name,ids)
                    save(local,fingerprint(name,ids));result.imported++
                }else if(link.first.isNotEmpty()){
                    val local=link.first
                    val current=db.rawQuery("SELECT name FROM playlists WHERE id=?",arrayOf(local)).use{c->if(c.moveToFirst())c.getString(0)else null}
                    if(current==null){save("","")}
                    else if(link.second!=serverHash){
                        if(fingerprint(current,store.ids(local))==link.third){
                            store.save(local,name,ids)
                            save(local,fingerprint(name,ids));result.updated++
                        }else{
                            val copyName=name.take(87)+" (z serwera)"
                            val copy=store.save(null,copyName,ids)
                            save(copy,fingerprint(copyName,ids));result.conflicts++
                        }
                    }
                }
                db.setTransactionSuccessful()
            }finally{db.endTransaction()}
        }
        return result
    }

    private fun fingerprint(name: String, ids: List<String>) = sha((name + "\n" + ids.joinToString("\n")).toByteArray())

    /**
     * Server playlists appear as local ones and local edits go back. When both sides changed,
     * nothing is overwritten: the server version arrives as a separate copy. Same rules as PC.
     */
    fun syncPlaylists(source: String, client: SubsonicClient = server(source)): PlaylistSync {
        val result = PlaylistSync()
        val store = PlaylistStore(this)
        val server = client.playlists()
        val songOf = HashMap<String, String>()
        readableDatabase.rawQuery("SELECT track,uri FROM locations WHERE source=?", arrayOf(source)).use { c ->
            while (c.moveToNext()) songOf[c.getString(0)] = Uri.parse(c.getString(1)).pathSegments.first()
        }
        val links = HashMap<String, Triple<String, String, String>>()
        readableDatabase.rawQuery("SELECT remote,local,server_hash,local_hash FROM remote_playlists WHERE source=?", arrayOf(source)).use { c ->
            while (c.moveToNext()) links[c.getString(0)] = Triple(c.getString(1), c.getString(2), c.getString(3))
        }
        val locals = HashMap<String, Pair<String, List<String>>>()
        val list = store.list()
        for (i in 0 until list.length()) {
            val p = list.getJSONObject(i)
            val ids = p.getJSONArray("ids")
            locals[p.getString("id")] = p.getString("name") to (0 until ids.length()).map { ids.getString(it) }
        }
        fun save(remote: String, local: String, serverHash: String, localHash: String) =
            writableDatabase.insertWithOnConflict(
                "remote_playlists", null,
                cv("source" to source, "remote" to remote, "local" to local, "server_hash" to serverHash, "local_hash" to localHash),
                SQLiteDatabase.CONFLICT_REPLACE,
            )
        val seen = HashSet<String>()
        for (p in server) {
            seen.add(p.id)
            val ids = p.songs.map { sha("mytify-remote-v1\u0000$source\u0000${it.id}".toByteArray()) }.filter { it in songOf }.distinct()
            val serverHash = fingerprint(p.name, ids)
            val link = links.remove(p.id)
            when {
                link == null -> {
                    val local = store.save(null, p.name.take(100).ifBlank { "Playlista" }, ids)
                    save(p.id, local, serverHash, fingerprint(p.name.take(100).ifBlank { "Playlista" }, ids))
                    result.imported++
                }
                link.first.isEmpty() -> save(p.id, "", serverHash, "")
                else -> {
                    val (local, oldServer, oldLocal) = link
                    val current = locals[local]
                    if (current == null) {
                        // Deleted here on purpose: stays deleted, the server copy is not touched.
                        save(p.id, "", serverHash, "")
                        continue
                    }
                    val localHash = fingerprint(current.first, current.second)
                    val serverChanged = serverHash != oldServer
                    val localChanged = localHash != oldLocal
                    when {
                        !serverChanged && !localChanged -> {}
                        serverChanged && !localChanged -> {
                            store.save(local, p.name.take(100).ifBlank { "Playlista" }, ids)
                            save(p.id, local, serverHash, fingerprint(p.name.take(100).ifBlank { "Playlista" }, ids))
                            result.updated++
                        }
                        !serverChanged && localChanged -> {
                            val sent = current.second.filter { it in songOf }
                            client.savePlaylist(p.id, current.first, sent.map { songOf[it]!! })
                            save(p.id, local, fingerprint(current.first, sent), localHash)
                            result.sent++
                        }
                        else -> {
                            val name = "${p.name} (z serwera)".take(100)
                            val copy = store.save(null, name, ids)
                            save(p.id, copy, serverHash, fingerprint(name, ids))
                            result.conflicts++
                        }
                    }
                }
            }
        }
        for (remote in links.keys) if (remote !in seen) writableDatabase.delete("remote_playlists", "source=? AND remote=?", arrayOf(source, remote))
        return result
    }

    private fun saveDav(existing: String?, config: JSONObject): String {
        val s = DavSettings.parse(config)
        val root = s.root().toString().lowercase()
        val id = existing ?: sha("webdav\u0000$root".toByteArray())
        val db = writableDatabase
        val previous =
            db.rawQuery("SELECT kind FROM sources WHERE id=?", arrayOf(id)).use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        if (existing == null) require(previous == null) { "Ten folder WebDAV jest już dodany." }
        else require(previous == "webdav") { "Nie znaleziono źródła." }
        val old = sourceSettings(id)?.let { DavSettings.parse(it) }
        if (config.has("password") && !config.isNull("password"))
            Secrets.store(context, id, config.getString("password"))
        db.beginTransaction()
        try {
            if (previous == null)
                db.insertOrThrow(
                    "sources",
                    null,
                    cv("id" to id, "uri" to "dav://$id", "name" to s.name, "kind" to "webdav", "state" to "partial", "scanned" to 0),
                )
            else db.update("sources", cv("name" to s.name), "id=?", arrayOf(id))
            if (old != null && old.root() != s.root()) {
                // Another folder: old locations would only look like missing files.
                db.delete("locations", "source=?", arrayOf(id))
                db.update("sources", cv("state" to "partial", "scanned" to 0), "id=?", arrayOf(id))
            }
            db.insertWithOnConflict(
                "source_settings",
                null,
                cv("source" to id, "protocol" to "webdav", "settings" to s.json().toString()),
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return id
    }

    fun saveSmb(existing: String?, config: JSONObject): String {
        val s = SmbSettings.parse(config)
        val root = "${s.host}\\${s.share}\\${s.folder}".lowercase()
        val id = existing ?: sha("smb\u0000$root".toByteArray())
        val db = writableDatabase
        val previous =
            db.rawQuery("SELECT kind FROM sources WHERE id=?", arrayOf(id)).use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        if (existing == null) require(previous == null) { "Ten folder sieciowy jest już dodany." }
        else require(previous == "smb") { "Nie znaleziono źródła." }
        val old = sourceSettings(id)?.let { SmbSettings.parse(it) }
        if (config.has("password") && !config.isNull("password"))
            Secrets.store(context, id, config.getString("password"))
        db.beginTransaction()
        try {
            if (previous == null)
                db.insertOrThrow(
                    "sources",
                    null,
                    cv("id" to id, "uri" to "smb://$id", "name" to s.name, "kind" to "smb", "state" to "partial", "scanned" to 0),
                )
            else db.update("sources", cv("name" to s.name), "id=?", arrayOf(id))
            if (old != null && (old.host != s.host || old.share != s.share || old.folder != s.folder)) {
                // Another folder: old locations would only look like missing files. Tracks
                // (content hash), likes and playlists stay; the next scan links them again.
                db.delete("locations", "source=?", arrayOf(id))
                db.update("sources", cv("state" to "partial", "scanned" to 0), "id=?", arrayOf(id))
                Smb.close(id)
            }
            if (old != null && (old.user != s.user || old.domain != s.domain)) Smb.close(id)
            db.insertWithOnConflict(
                "source_settings",
                null,
                cv("source" to id, "protocol" to "smb", "settings" to s.json().toString()),
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return id
    }

    private fun isAudio(name: String) = name.substringAfterLast('.').lowercase() in extensions

    /** `Album/MP3/x.mp3` when `Album/x.flac` is in [flacs] (paths without extension, lower case). */
    private fun mp3Copy(path: String, flacs: Set<String>): Boolean {
        if (!path.endsWith(".mp3", true)) return false
        val dir = path.substringBeforeLast('/', "")
        if (!dir.substringAfterLast('/').equals("MP3", true)) return false
        val album = dir.substringBeforeLast('/', "")
        val stem = path.substringAfterLast('/').substringBeforeLast('.')
        return (if (album.isEmpty()) stem else "$album/$stem").lowercase() in flacs
    }

    /** Artist picture in an artist's folder; lower is preferred, -1 = none. */
    private fun artistRank(name: String): Int = listOf("artist.jpg", "artist.jpeg", "artist.png").indexOf(name.lowercase())

    /** Letters and digits only, for matching "AC_DC" (a folder) with "AC/DC" (a tag). */
    private fun loose(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()

    /** The app's artist key: whitespace folded, lower case (as in the Flutter library index). */
    private fun artistKey(s: String) = groupingPart(s)

    private fun ensureArtistPhotos(db: SQLiteDatabase) =
        db.execSQL("CREATE TABLE IF NOT EXISTS artist_photos(key TEXT PRIMARY KEY,name TEXT NOT NULL,cover TEXT NOT NULL)")

    /**
     * Artist photos from the music folders: `Artist/artist.jpg` next to `Artist/Album/...`
     * (or in the same folder for `Artist/song.mp3`). A folder counts only when its name is
     * the artist's. Nothing is written to the share.
     */
    private fun applyArtistPhotos(
        audio: List<String>,
        pictures: Map<String, Smb.Entry>,
        tracksAt: Map<String, Pair<String, JSONObject>>,
        hashOf: (Smb.Entry) -> String?,
    ) {
        if (pictures.isEmpty()) return
        val db = writableDatabase
        ensureArtistPhotos(db)
        val have = HashMap<String, String>()
        db.rawQuery("SELECT key,cover FROM artist_photos ORDER BY key", null).use { c -> while (c.moveToNext()) have[artistKey(c.getString(0))] = c.getString(1) }
        val done = HashSet<String>()
        for (path in audio) {
            checkCancel()
            val album = path.substringBeforeLast('/', "")
            val parent = album.substringBeforeLast('/', "")
            val candidates = listOfNotNull(
                album.takeIf { it.isNotEmpty() }?.let { d -> pictures[d]?.takeIf { artistRank(it.name) >= 0 }?.let { d to it } },
                parent.takeIf { it.isNotEmpty() || album.isNotEmpty() }?.let { d -> pictures[d]?.let { d to it } },
            )
            if (candidates.isEmpty()) continue
            val raw = tracksAt[path]?.second ?: continue
            val names = listOf(raw.optString("albumArtist"), raw.optString("artist")).filter { it.isNotBlank() }.distinct()
            for ((dir, picture) in candidates) {
                val folder = loose(dir.substringAfterLast('/'))
                if (folder.isEmpty()) continue
                for (name in names) {
                    val key = artistKey(name)
                    if (key in done || loose(name) != folder) continue
                    val hash = hashOf(picture) ?: continue
                    if (have[key] != hash) {
                        db.insertWithOnConflict("artist_photos", null, cv("key" to key, "name" to name, "cover" to hash), SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    done.add(key)
                }
            }
        }
    }

    /**
     * A picture on a share as a stored cover. Read over the network only when it is new or
     * changed (size and date), else the hash remembered from an earlier scan is used.
     */
    private fun pictureHash(source: String, e: Smb.Entry, read: (String) -> ByteArray): String? {
        val db = writableDatabase
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS picture_cache(source TEXT NOT NULL,path TEXT NOT NULL,size INTEGER NOT NULL,modified INTEGER NOT NULL,cover TEXT NOT NULL,PRIMARY KEY(source,path))",
        )
        db.rawQuery("SELECT size,modified,cover FROM picture_cache WHERE source=? AND path=?", arrayOf(source, e.path)).use { c ->
            if (c.moveToFirst() && c.getLong(0) == e.size && c.getLong(1) == e.modified && coverFile(c.getString(2)) != null) return c.getString(2)
        }
        val hash = runCatching { storeCover(read(e.path)).getString("hash") }.getOrNull() ?: return null
        db.insertWithOnConflict(
            "picture_cache", null,
            cv("source" to source, "path" to e.path, "size" to e.size, "modified" to e.modified, "cover" to hash),
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        return hash
    }

    /** Artist key to the photo's file address, for the library. */
    fun artistPhotos(): JSONObject {
        val out = JSONObject()
        val db = writableDatabase
        ensureArtistPhotos(db)
        db.rawQuery("SELECT key,cover FROM artist_photos ORDER BY key", null).use { c ->
            while (c.moveToNext()) coverFile(c.getString(1))?.let {
                val key = artistKey(c.getString(0))
                if (!out.has(key) || key == c.getString(0)) out.put(key, Uri.fromFile(it).toString())
            }
        }
        return out
    }

    /** Album picture next to the music (Plex, Jellyfin, Mytify on PC); lower is preferred, -1 = none. */
    private fun coverRank(name: String): Int =
        listOf("cover.jpg", "cover.jpeg", "cover.png", "folder.jpg", "folder.jpeg", "folder.png", "front.jpg", "front.png", "albumart.jpg")
            .indexOf(name.lowercase())

    /**
     * Tracks without an embedded picture take the album folder's cover.jpg / folder.jpg.
     * Nothing is written to the share.
     */
    private fun applyFolderCovers(
        audio: List<String>,
        covers: Map<String, Smb.Entry>,
        tracksAt: Map<String, Pair<String, JSONObject>>,
        hashOf: (Smb.Entry) -> String?,
    ) {
        for (path in audio) {
            checkCancel()
            val picture = covers[path.substringBeforeLast('/', "")] ?: continue
            val (track, raw) = tracksAt[path] ?: continue
            if (raw.optString("cover").isNotEmpty()) continue
            val hash = hashOf(picture) ?: continue
            raw.put("cover", hash)
            writableDatabase.update("tracks", cv("raw" to raw.toString()), "id=?", arrayOf(track))
        }
    }

    /**
     * Stores one scanned file. Shared by phone folders and network shares, so a track has one
     * identity (content hash) whatever its location.
     */
    private fun record(
        source: String,
        u: String,
        name: String,
        hash: String,
        size: Long,
        modified: Long,
        old: String?,
        exists: Boolean,
        raw: JSONObject?,
    ): String {
        val db = writableDatabase
        var repaired = false
        db.beginTransaction()
        try {
            if (raw != null && exists) {
                val existing = db.rawQuery("SELECT raw FROM tracks WHERE id=?", arrayOf(hash)).use { c ->
                    if (c.moveToFirst()) JSONObject(c.getString(0)) else null
                }
                if (existing != null && NasMetadata.needsRepair(existing) &&
                    NasMetadata.mergeMissing(existing, raw)) {
                    db.update("tracks", cv("raw" to existing.toString()), "id=?", arrayOf(hash))
                    repaired = true
                }
            }
            if (raw != null && !exists) {
                var patch = "{}"
                var liked = 0
                var added = System.currentTimeMillis()
                if (old != null)
                    db.rawQuery("SELECT patch,liked,added FROM tracks WHERE id=?", arrayOf(old)).use { c ->
                        if (c.moveToFirst()) {
                            patch = c.getString(0)
                            liked = c.getInt(1)
                            added = c.getLong(2)
                        }
                    }
                db.insertOrThrow(
                    "tracks",
                    null,
                    cv("id" to hash, "raw" to raw.toString(), "patch" to patch, "liked" to liked, "added" to added),
                )
            }
            db.insertWithOnConflict(
                "locations",
                null,
                cv(
                    "uri" to u,
                    "source" to source,
                    "track" to hash,
                    "name" to name,
                    "available" to 1,
                    "size" to size,
                    "modified" to modified,
                ),
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            if (old != null && old != hash) {
                // A recording may have been scanned before the final tags were
                // written. If the old content is no longer anywhere, move its
                // playlist references to the new content ID before removing it.
                val orphan = !db.rawQuery("SELECT 1 FROM locations WHERE track=? LIMIT 1", arrayOf(old)).use { it.moveToFirst() }
                if (orphan) {
                    db.execSQL("UPDATE OR IGNORE playlist_tracks SET track=? WHERE track=?", arrayOf(hash, old))
                    db.delete("playlist_tracks", "track=?", arrayOf(old))
                    db.execSQL("DELETE FROM tracks WHERE id=?", arrayOf(old))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return if (old == hash) { if (repaired) "updated" else "unchanged" } else if (old != null) "updated" else if (exists) "duplicates" else "added"
    }

    /** Tracks added before the year was stored get it once, from their tags; nothing else changes. */
    private fun fillYears(source: String, progress: (Int, Int, String) -> Unit, read: (Uri, String, Long) -> JSONObject) {
        class Row(val track: String, val uri: Uri, val name: String, val size: Long)
        val rows = ArrayList<Row>()
        readableDatabase.rawQuery("SELECT t.id,t.raw,MIN(l.uri),l.name,l.size FROM tracks t JOIN locations l ON l.track=t.id WHERE l.source=? AND l.available=1 GROUP BY t.id", arrayOf(source)).use { c ->
            while (c.moveToNext()) if (!JSONObject(c.getString(1)).has("year")) rows.add(Row(c.getString(0), Uri.parse(c.getString(2)), c.getString(3), c.getLong(4)))
        }
        var failed = 0
        for ((i, row) in rows.withIndex()) {
            checkCancel()
            progress(i, rows.size, "Rok wydania")
            val tags =
                try {
                    read(row.uri, row.name, row.size).also { failed = 0 }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The server went away: the rest waits for the next scan.
                    if (++failed >= 3) return
                    continue
                }
            // Nothing could be read at all: not the same as a file without a year.
            if (tags.optInt("year") == 0 && tags.optLong("durationMs") <= 0) continue
            val raw = rawNasTrack(row.track) ?: continue
            writableDatabase.update("tracks", cv("raw" to raw.put("year", tags.optInt("year")).toString()), "id=?", arrayOf(row.track))
        }
    }

    private fun rawNasTrack(id: String): JSONObject? =
        readableDatabase.rawQuery("SELECT raw FROM tracks WHERE id=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) JSONObject(c.getString(0)) else null
        }

    /** Retry only incomplete remote tags using a temporary local, seekable file. */
    private fun readSmbTags(
        d: Doc,
        file: com.hierynomus.smbj.share.File,
        prefix: ByteArray = ByteArray(0),
    ): JSONObject {
        val raw = readTags(d, SmbMediaDataSource(file, d.size, prefix))
        checkCancel()
        if (NasMetadata.needsRepair(raw) && d.size in 1..128L * 1024 * 1024 &&
            context.cacheDir.usableSpace > d.size + 32L * 1024 * 1024) {
            var temp: File? = null
            try {
                val suffix = d.name.substringAfterLast('.', "audio").filter { it.isLetterOrDigit() }.take(8)
                val local = File.createTempFile("mytify-tags-", ".$suffix", context.cacheDir)
                temp = local
                local.outputStream().use { out ->
                    val bytes = ByteArray(1024 * 1024)
                    var offset = 0L
                    while (offset < d.size) {
                        checkCancel()
                        val want = minOf(bytes.size.toLong(), d.size - offset).toInt()
                        val n = file.read(bytes, offset, 0, want)
                        check(n > 0) { "Niepełny odczyt metadanych z NAS" }
                        out.write(bytes, 0, n)
                        offset += n
                    }
                }
                checkCancel()
                NasMetadata.mergeMissing(raw, readTags(d.copy(uri = Uri.fromFile(local))))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Mytify", "NAS metadata retry failed for ${d.name}", e)
            } finally {
                temp?.delete()
            }
        }
        checkCancel()
        return raw
    }

    private fun scanSmb(
        id: String,
        name: String,
        report: JSONObject,
        bump: (String) -> Unit,
        progress: (Int, Int, String) -> Unit,
    ) {
        val errors = report.getJSONArray("errors")
        val s = SmbSettings.parse(sourceSettings(id) ?: error("Brak ustawień źródła"))
        val password = Secrets.load(context, id) ?: ""
        progress(0, 0, "Łączenie z ${s.host}…")
        val all =
            try {
                Smb.with(id, s, password) { share -> Smb.walk(share, s, { isAudio(it) || coverRank(it) >= 0 || artistRank(it) >= 0 }) { cancelled.get() } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Unreachable NAS: keep the collection, only the state changes.
                writableDatabase.update("sources", cv("state" to "offline"), "id=?", arrayOf(id))
                bump("offlineSources")
                errors.put("$name: ${Smb.friendly(e).message}")
                return
            }
        // MP3 copies Mytify makes next to FLAC (Album/MP3/01 - Title.mp3) are the same songs.
        val flacs = all.filter { it.name.endsWith(".flac", true) }.map { it.path.substringBeforeLast('.').lowercase() }.toHashSet()
        val entries = all.filter { isAudio(it.name) && !mp3Copy(it.path, flacs) }
        val copies = all.filter { isAudio(it.name) && mp3Copy(it.path, flacs) }.map { Smb.uri(id, it.path).toString() }.toHashSet()
        // cover.jpg / folder.jpg per album folder, for files without an embedded picture.
        val folderCovers =
            all.filter { coverRank(it.name) >= 0 && it.size in 1..8L * 1024 * 1024 }
                .groupBy { it.path.substringBeforeLast('/', "") }
                .mapValues { (_, v) -> v.minBy { coverRank(it.name) } }
        val seen = HashSet<String>()
        var complete = true
        // Compare the NAS listing with what the library knows (one query), and read only
        // new and changed files: an unchanged file is never opened over the network.
        progress(0, 0, "Porównywanie z biblioteką")
        val known = HashMap<String, Triple<String, Long, Long>>()
        val incomplete = HashSet<String>()
        readableDatabase.rawQuery("SELECT l.uri,l.track,l.size,l.modified,t.raw FROM locations l JOIN tracks t ON t.id=l.track WHERE l.source=?", arrayOf(id)).use { c ->
            while (c.moveToNext()) {
                known[c.getString(0)] = Triple(c.getString(1), c.getLong(2), c.getLong(3))
                if (NasMetadata.needsRepair(JSONObject(c.getString(4)))) incomplete.add(c.getString(1))
            }
        }
        val ignoredUris = HashSet<String>()
        readableDatabase.rawQuery("SELECT uri FROM ignored", null).use { c -> while (c.moveToNext()) ignoredUris.add(c.getString(0)) }
        val changed = ArrayList<Smb.Entry>()
        val same = ArrayList<String>()
        for (e in entries) {
            val u = Smb.uri(id, e.path).toString()
            seen.add(u)
            val prior = known[u]
            when {
                u in ignoredUris -> bump("ignored")
                prior != null && prior.second == e.size && prior.third == e.modified && prior.first !in incomplete -> {
                    same.add(u)
                    bump("unchanged")
                }
                else -> changed.add(e)
            }
        }
        if (same.isNotEmpty()) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                for (u in same) db.update("locations", cv("available" to 1), "uri=? AND source=?", arrayOf(u, id))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        // Reuse a single hash buffer for the scan; keep only the first 256 KiB
        // of each file for the subsequent tag parser. Full SHA-256 is unchanged.
        val hashBuffer = ByteArray(1024 * 1024)
        for ((i, e) in changed.withIndex()) {
            checkCancel()
            val u = Smb.uri(id, e.path).toString()
            progress(i, changed.size, e.name)
            try {
                val prior = known[u]
                val result =
                    Smb.with(id, s, password) { share ->
                        Smb.openFile(share, e.path).use { f ->
                            val digest = MessageDigest.getInstance("SHA-256")
                            val prefix = ByteArray(minOf(e.size, 256L * 1024).coerceAtLeast(0).toInt())
                            var offset = 0L
                            while (true) {
                                checkCancel()
                                val n = f.read(hashBuffer, offset, 0, hashBuffer.size)
                                if (n <= 0) break
                                if (offset < prefix.size) {
                                    val keep = minOf(n, prefix.size - offset.toInt())
                                    System.arraycopy(hashBuffer, 0, prefix, offset.toInt(), keep)
                                }
                                digest.update(hashBuffer, 0, n)
                                offset += n
                            }
                            require(offset == e.size) { "Plik zmienił się podczas skanowania. Spróbuj ponownie." }
                            val hash = digest.digest().joinToString("") { "%02x".format(it) }
                            val existing = rawNasTrack(hash)
                            val exists = existing != null
                            val raw =
                                if (existing == null || NasMetadata.needsRepair(existing))
                                    readSmbTags(Doc(Uri.parse(u), e.name, e.size), f, prefix)
                                else null
                            Triple(hash, exists, raw)
                        }
                    }
                bump(record(id, u, e.name, result.first, e.size, e.modified, prior?.first, result.second, result.third))
            } catch (x: CancellationException) {
                throw x
            } catch (x: Exception) {
                complete = false
                if (errors.length() < 100) errors.put("${e.name}: ${Smb.friendly(x).message}")
            }
        }
        // artist.jpg (or folder.jpg) in the artist's folder, as Plex, Jellyfin and Mytify on PC keep it.
        val artistPictures =
            all.filter { (artistRank(it.name) >= 0 || coverRank(it.name) >= 0) && it.size in 1..8L * 1024 * 1024 }
                .groupBy { it.path.substringBeforeLast('/', "") }
                .mapValues { (_, v) -> v.filter { artistRank(it.name) >= 0 || it.name.lowercase().startsWith("folder.") } }
                .filterValues { it.isNotEmpty() }
                .mapValues { (_, v) -> v.minBy { if (artistRank(it.name) >= 0) artistRank(it.name) else 10 } }
        if (folderCovers.isNotEmpty() || artistPictures.isNotEmpty()) {
            progress(changed.size, changed.size, "Okładki")
            try {
                // Tracks of this share by path inside it, in one query.
                val byUri = entries.associateBy { Smb.uri(id, it.path).toString() }
                val pathOf = HashMap<String, Pair<String, JSONObject>>()
                readableDatabase.rawQuery("SELECT l.uri,t.id,t.raw FROM locations l JOIN tracks t ON t.id=l.track WHERE l.source=?", arrayOf(id)).use { c ->
                    while (c.moveToNext()) byUri[c.getString(0)]?.let { e -> pathOf[e.path] = c.getString(1) to JSONObject(c.getString(2)) }
                }
                // A picture is read over the network only when new or changed.
                val hashOf = { e: Smb.Entry ->
                    pictureHash(id, e) { path ->
                        Smb.with(id, s, password) { share ->
                            Smb.openFile(share, path).use { f ->
                                val out = ByteArrayOutputStream()
                                val buffer = ByteArray(256 * 1024)
                                var offset = 0L
                                while (true) {
                                    val n = f.read(buffer, offset, 0, buffer.size)
                                    if (n <= 0) break
                                    out.write(buffer, 0, n)
                                    offset += n
                                    require(offset <= 8L * 1024 * 1024) { "Okładka przekracza 8 MB" }
                                }
                                out.toByteArray()
                            }
                        }
                    }
                }
                val paths = entries.map { it.path }
                applyFolderCovers(paths, folderCovers, pathOf, hashOf)
                applyArtistPhotos(paths, artistPictures, pathOf, hashOf)
            } catch (x: CancellationException) {
                throw x
            } catch (x: Exception) {
                if (errors.length() < 100) errors.put("$name: ${Smb.friendly(x).message}")
            }
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.rawQuery("SELECT uri,available FROM locations WHERE source=?", arrayOf(id)).use { c ->
                while (c.moveToNext()) if (c.getString(0) in copies) {
                    // An MP3 copy scanned before this rule: drop it, the FLAC is the song.
                    db.delete("locations", "source=? AND uri=?", arrayOf(id, c.getString(0)))
                } else if (c.getString(0) !in seen) {
                    if (c.getInt(1) > 0) bump("missing")
                    db.update("locations", cv("available" to 0), "source=? AND uri=?", arrayOf(id, c.getString(0)))
                }
            }
            if (copies.isNotEmpty()) db.execSQL("DELETE FROM tracks WHERE id NOT IN (SELECT track FROM locations)")
            db.update(
                "sources",
                cv("state" to if (complete) "online" else "partial", "scanned" to System.currentTimeMillis()),
                "id=?",
                arrayOf(id),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        fillYears(id, progress) { uri, title, size ->
            Smb.with(id, s, password) { share ->
                Smb.openFile(share, uri.pathSegments.joinToString("/")).use { readTags(Doc(uri, title, size), SmbMediaDataSource(it, size)) }
            }
        }
        progress(entries.size, entries.size, "Gotowe")
    }

    /**
     * WebDAV tracks get a stable id from source and server path (same rule as on the PC):
     * hashing every file over the internet would be too costly. Tags come through ranges.
     */
    private fun scanDav(
        id: String,
        name: String,
        report: JSONObject,
        bump: (String) -> Unit,
        progress: (Int, Int, String) -> Unit,
    ) {
        val errors = report.getJSONArray("errors")
        val s = DavSettings.parse(sourceSettings(id) ?: error("Brak ustawień źródła"))
        val password = Secrets.load(context, id) ?: ""
        progress(0, 0, "Łączenie z $name…")
        val files = mutableListOf<WebDav.Entry>()
        val todo = ArrayDeque<okhttp3.HttpUrl>().apply { add(s.root()) }
        var complete = true
        while (todo.isNotEmpty()) {
            checkCancel()
            val folder = todo.removeLast()
            val entries =
                try {
                    WebDav.list(s, password, folder)
                } catch (e: Exception) {
                    if (folder == s.root()) {
                        writableDatabase.update("sources", cv("state" to "offline"), "id=?", arrayOf(id))
                        bump("offlineSources")
                        errors.put("$name: ${WebDav.friendly(e).message}")
                        return
                    }
                    complete = false
                    if (errors.length() < 100) errors.put("${Uri.decode(folder.encodedPath)}: ${WebDav.friendly(e).message}")
                    continue
                }
            for (e in entries) {
                if (e.dir) {
                    if (!e.name.startsWith('.') && !e.name.startsWith('#') && e.name != "@eaDir")
                        todo.add(folder.resolve(if (e.href.endsWith("/")) e.href else e.href + "/")!!)
                } else if (isAudio(e.name)) files.add(e) else bump("ignored")
            }
            require(files.size <= 200000) { "Wybierz mniejszy folder" }
            progress(0, 0, "Przeglądam $name… (${files.size} plików)")
        }
        files.sortBy { it.href }
        val seen = HashSet<String>()
        for ((i, e) in files.withIndex()) {
            checkCancel()
            val u = WebDav.uri(id, e.href).toString()
            seen.add(u)
            progress(i, files.size, e.name)
            try {
                if (readableDatabase.rawQuery("SELECT uri FROM ignored WHERE uri=?", arrayOf(u)).use { it.moveToFirst() }) {
                    bump("ignored")
                    continue
                }
                val version = e.version.hashCode().toLong()
                val prior =
                    readableDatabase
                        .rawQuery("SELECT track,size,modified FROM locations WHERE uri=? AND source=?", arrayOf(u, id))
                        .use { if (it.moveToFirst()) Triple(it.getString(0), it.getLong(1), it.getLong(2)) else null }
                val sameVersion = prior != null && prior.second == e.size && prior.third == version && e.version.isNotEmpty()
                if (sameVersion && prior != null &&
                    rawNasTrack(prior.first)?.let { !NasMetadata.needsRepair(it) } == true) {
                    writableDatabase.update("locations", cv("available" to 1), "uri=? AND source=?", arrayOf(u, id))
                    bump("unchanged")
                    continue
                }
                val track = sha("mytify-remote-v1\u0000$id\u0000${e.href}".toByteArray())
                val cache = File(context.cacheDir, "dav-tags-${System.nanoTime()}")
                val raw =
                    DavMediaDataSource(s, password, WebDav.https(s, Uri.parse(u)), e.size, cache).use { src ->
                        readTags(Doc(Uri.parse(u), Uri.decode(e.name), e.size), src)
                    }
                val exists =
                    readableDatabase.rawQuery("SELECT id FROM tracks WHERE id=?", arrayOf(track)).use { it.moveToFirst() }
                var metadataChanged = false
                if (exists) {
                    // Retrying an unchanged file must not replace good metadata,
                    // nor report an update unless the retry actually found new tags.
                    val oldRaw = rawNasTrack(track)
                    if (oldRaw != null && (sameVersion || NasMetadata.needsRepair(raw))) {
                        metadataChanged = NasMetadata.mergeMissing(oldRaw, raw)
                        if (metadataChanged) {
                            writableDatabase.update("tracks", cv("raw" to oldRaw.toString()), "id=?", arrayOf(track))
                        }
                    } else {
                        metadataChanged = oldRaw?.toString() != raw.toString()
                        if (metadataChanged) {
                            writableDatabase.update("tracks", cv("raw" to raw.toString()), "id=?", arrayOf(track))
                        }
                    }
                }
                bump(record(id, u, Uri.decode(e.name), track, e.size, version, prior?.first, exists, raw).let {
                    if (it == "unchanged" && prior != null && (!sameVersion || metadataChanged)) "updated" else it
                })
            } catch (x: CancellationException) {
                throw x
            } catch (x: Exception) {
                complete = false
                if (errors.length() < 100) errors.put("${Uri.decode(e.name)}: ${WebDav.friendly(x).message}")
            }
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (complete)
                db.rawQuery("SELECT uri,available FROM locations WHERE source=?", arrayOf(id)).use { c ->
                    while (c.moveToNext()) if (c.getString(0) !in seen) {
                        if (c.getInt(1) > 0) bump("missing")
                        db.update("locations", cv("available" to 0), "source=? AND uri=?", arrayOf(id, c.getString(0)))
                    }
                }
            db.update(
                "sources",
                cv("state" to if (complete) "online" else "partial", "scanned" to System.currentTimeMillis()),
                "id=?",
                arrayOf(id),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        fillYears(id, progress) { uri, title, size ->
            DavMediaDataSource(s, password, WebDav.https(s, uri), size, File(context.cacheDir, "dav-tags-${System.nanoTime()}")).use {
                readTags(Doc(uri, title, size), it)
            }
        }
        progress(files.size, files.size, "Gotowe")
    }

    fun scan(
        sourceId: String?,
        explicit: Boolean = false,
        progress: (Int, Int, String) -> Unit,
    ): JSONObject {
        val report =
            obj(
                "added" to 0,
                "duplicates" to 0,
                "ignored" to 0,
                "updated" to 0,
                "unchanged" to 0,
                "missing" to 0,
                "offlineSources" to 0,
                "errors" to JSONArray(),
                "cancelled" to false,
            )
        fun bump(k: String) {
            report.put(k, report.getInt(k) + 1)
        }
        val sources = sourceList()
        try {
            for (s in 0 until sources.length()) {
                checkCancel()
                val source = sources.getJSONObject(s)
                val id = source.getString("id")
                if (sourceId != null && sourceId != id) continue
                // Offline copies are written and verified by Downloads, never scanned.
                if (source.getString("kind") == "downloads") continue
                val root =
                    readableDatabase
                        .rawQuery("SELECT uri FROM sources WHERE id=?", arrayOf(id))
                        .use {
                            it.moveToFirst()
                            it.getString(0)
                        }
                if (source.getString("kind") == "smb") {
                    scanSmb(id, source.getString("name"), report, ::bump, progress)
                    continue
                }
                if (source.getString("kind") == "webdav") {
                    scanDav(id, source.getString("name"), report, ::bump, progress)
                    continue
                }
                if(source.getString("kind")=="plex"){
                    scanPlex(id,source.getString("name"),report,::bump,progress)
                    continue
                }
                if(source.getString("kind")=="jellyfin"){
                    scanJellyfin(id,source.getString("name"),report,::bump,progress)
                    continue
                }
                if (source.getString("kind") == "subsonic") {
                    scanServer(id, source.getString("name"), report, ::bump, progress)
                    continue
                }
                writableDatabase.update("sources", cv("state" to "partial"), "id=?", arrayOf(id))
                val docs: List<Doc>
                try {
                    progress(0, 0, "Przeglądam ${source.getString("name")}…")
                    docs =
                        if (source.getString("kind") == "folder") enumerate(Uri.parse(root))
                        else
                            JSONArray(root)
                                .strings()
                                .mapNotNull { u ->
                                    try {
                                        document(Uri.parse(u))
                                    } catch (e: Exception) {
                                        if (report.getJSONArray("errors").length() < 100)
                                            report.getJSONArray("errors").put("Brak dostępu: $u")
                                        null
                                    }
                                }
                                .also { check(it.isNotEmpty()) { "Źródło jest niedostępne" } }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    writableDatabase.update(
                        "sources",
                        cv("state" to "offline"),
                        "id=?",
                        arrayOf(id),
                    )
                    writableDatabase.update(
                        "locations",
                        cv("available" to 0),
                        "source=?",
                        arrayOf(id),
                    )
                    bump("offlineSources")
                    report
                        .getJSONArray("errors")
                        .put("${source.getString("name")}: brak dostępu. Wskaż źródło ponownie.")
                    continue
                }
                val seen = HashSet<String>()
                // Same size and date as at the last scan: the file is not read again.
                val known = HashMap<String, Triple<String, Long, Long>>()
                readableDatabase.rawQuery("SELECT uri,track,size,modified FROM locations WHERE source=?", arrayOf(id)).use { c ->
                    while (c.moveToNext()) known[c.getString(0)] = Triple(c.getString(1), c.getLong(2), c.getLong(3))
                }
                for ((i, d) in docs.withIndex()) {
                    checkCancel()
                    val u = d.uri.toString()
                    seen.add(u)
                    progress(i, docs.size, d.name)
                    try {
                        if (explicit && source.getString("kind") == "files")
                            writableDatabase.delete("ignored", "uri=?", arrayOf(u))
                        if (
                            readableDatabase
                                .rawQuery("SELECT uri FROM ignored WHERE uri=?", arrayOf(u))
                                .use { it.moveToFirst() }
                        ) {
                            bump("ignored")
                            continue
                        }
                        val prior = known[u]
                        if (prior != null && d.modified > 0 && d.size > 0 && prior.second == d.size && prior.third == d.modified) {
                            writableDatabase.update("locations", cv("available" to 1), "uri=? AND source=?", arrayOf(u, id))
                            bump("unchanged")
                            continue
                        }
                        val digest = MessageDigest.getInstance("SHA-256")
                        var size = 0L
                        (resolver.openInputStream(d.uri) ?: error("Nie można otworzyć pliku"))
                            .use { input ->
                                val buffer = ByteArray(128 * 1024)
                                while (true) {
                                    checkCancel()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    digest.update(buffer, 0, n)
                                    size += n
                                }
                            }
                        val hash = digest.digest().joinToString("") { "%02x".format(it) }
                        val exists = rawNasTrack(hash) != null
                        val raw = if (!exists) readTags(d.copy(size = size)) else null
                        // Playlists, heart and date follow a song whose tags were edited elsewhere.
                        bump(record(id, u, d.name, hash, size, d.modified, prior?.first, exists, raw))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (report.getJSONArray("errors").length() < 100)
                            report
                                .getJSONArray("errors")
                                .put("${d.name}: ${e.message?:"błąd odczytu"}")
                        writableDatabase.update(
                            "locations",
                            cv("available" to 0),
                            "source=? AND uri=?",
                            arrayOf(id, u),
                        )
                    }
                }
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.rawQuery("SELECT uri,available FROM locations WHERE source=?", arrayOf(id))
                        .use { c ->
                            while (c.moveToNext()) if (c.getString(0) !in seen) {
                                if (c.getInt(1) > 0) bump("missing")
                                db.update(
                                    "locations",
                                    cv("available" to 0),
                                    "source=? AND uri=?",
                                    arrayOf(id, c.getString(0)),
                                )
                            }
                        }
                    db.update(
                        "sources",
                        cv("state" to "online", "scanned" to System.currentTimeMillis()),
                        "id=?",
                        arrayOf(id),
                    )
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                fillYears(id, progress) { uri, name, size -> readTags(Doc(uri, name, size)) }
                progress(docs.size, docs.size, "Gotowe")
            }
        } catch (e: CancellationException) {
            report.put("cancelled", true)
        }
        return report
    }

    private fun ownership(): JSONObject {
        val f = AtomicFile(File(context.filesDir, "offline-owned.json"))
        return if (f.baseFile.exists())
            JSONObject(f.openRead().use { it.readBytes().toString(Charsets.UTF_8) })
        else JSONObject()
    }

    private fun saveOwnership(j: JSONObject) {
        val f = AtomicFile(File(context.filesDir, "offline-owned.json"))
        val out = f.startWrite()
        try {
            out.write(j.toString().toByteArray())
            f.finishWrite(out)
        } catch (e: Exception) {
            f.failWrite(out)
            throw e
        }
    }

    private fun rememberOffline(peer: String, uri: String) {
        synchronized(offlineOwnershipLock) {
            val j = ownership()
            val set = j.optJSONArray(peer)?.strings()?.toMutableSet() ?: mutableSetOf()
            if (set.add(uri)) {
                j.put(peer, JSONArray(set.toList()))
                saveOwnership(j)
            }
        }
    }

    internal fun registerOffline(
        peer: String,
        name: String,
        item: JSONObject,
        file: File,
        cover: String?,
    ) {
        require(transferId(peer) && transferId(item.getString("id")))
        require(
            file.canonicalFile.parentFile ==
                File(context.filesDir, "offline-music").canonicalFile && file.isFile
        )
        val hash = item.getString("id")
        val source = "offline:$peer"
        val uri = Uri.fromFile(file).toString()
        val raw =
            obj(
                "title" to item.optString("title").take(512),
                "artist" to item.optString("artist").take(512),
                "album" to item.optString("album").take(512),
                "albumArtist" to item.optString("albumArtist").take(512),
                "fileName" to item.optString("fileName").take(256),
                "format" to item.optString("format").take(24),
                "size" to file.length(),
                "durationMs" to item.optLong("durationMs").coerceAtLeast(0),
                "sampleRate" to item.optInt("sampleRate").coerceAtLeast(0),
                "bitDepth" to item.optInt("bitDepth").coerceIn(0, 64),
                "trackNumber" to item.optInt("trackNumber").coerceIn(0, 9999),
                "discNumber" to item.optInt("discNumber").coerceIn(0, 9999),
                "managed" to true,
                "cover" to (cover ?: ""),
                "metadataSource" to "PC",
            )
        val base =
            readTags(Doc(Uri.fromFile(file), item.optString("fileName", file.name), file.length()))
                .put("managed", true)
        for (k in listOf("sampleRate", "bitDepth", "durationMs")) base.put(k, raw.get(k))
        val patch = obj("metadataSource" to "PC")
        for (k in
            listOf(
                "title",
                "artist",
                "album",
                "albumArtist",
                "trackNumber",
                "discNumber",
                "cover",
            )) patch.put(k, raw.get(k))
        rememberOffline(peer, uri)
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict(
                "tracks",
                null,
                cv(
                    "id" to hash,
                    "raw" to base.toString(),
                    "patch" to patch.toString(),
                    "liked" to if (item.optBoolean("liked")) 1 else 0,
                    "added" to System.currentTimeMillis(),
                ),
                SQLiteDatabase.CONFLICT_IGNORE,
            )
            db.insertWithOnConflict(
                "locations",
                null,
                cv(
                    "uri" to uri,
                    "source" to source,
                    "track" to hash,
                    "name" to file.name,
                    "available" to 1,
                ),
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            val uris = mutableListOf<String>()
            db.rawQuery("SELECT uri FROM locations WHERE source=?", arrayOf(source)).use { c ->
                while (c.moveToNext()) uris.add(c.getString(0))
            }
            db.insertWithOnConflict(
                "sources",
                null,
                cv(
                    "id" to source,
                    "uri" to JSONArray(uris).toString(),
                    "name" to "Offline · $name",
                    "kind" to "offline",
                    "state" to "online",
                    "scanned" to System.currentTimeMillis(),
                ),
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            db.delete("ignored", "uri=?", arrayOf(uri))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    internal fun importOfflinePlaylist(id: String, name: String, ids: List<String>) {
        val db = writableDatabase
        if (
            db.rawQuery("SELECT id FROM playlists WHERE id=?", arrayOf(id)).use { it.moveToFirst() }
        )
            return
        db.beginTransaction()
        try {
            db.insertOrThrow("playlists", null, cv("id" to id, "name" to name.take(100)))
            ids.distinct().forEachIndexed { n, t ->
                require(
                    db.rawQuery("SELECT id FROM tracks WHERE id=?", arrayOf(t)).use {
                        it.moveToFirst()
                    }
                )
                db.insertOrThrow(
                    "playlist_tracks",
                    null,
                    cv("playlist" to id, "track" to t, "position" to n),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    internal fun deleteOffline(peer: String) {
        require(transferId(peer))
        val id = "offline:$peer"
        val uris = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT uri FROM locations WHERE source=?", arrayOf(id)).use { c
            ->
            while (c.moveToNext()) uris.add(c.getString(0))
        }
        synchronized(offlineOwnershipLock) {
            val owned = ownership()
            uris.addAll(owned.optJSONArray(peer)?.strings() ?: emptyList())
            forget(id)
            owned.remove(peer)
            saveOwnership(owned)
            val retained =
                owned
                    .keys()
                    .asSequence()
                    .flatMap { owned.getJSONArray(it).strings().asSequence() }
                    .toSet()
            uris.removeAll(retained)
        }
        for (u in uris.distinct()) {
            if (
                readableDatabase.rawQuery("SELECT uri FROM locations WHERE uri=?", arrayOf(u)).use {
                    it.moveToFirst()
                }
            )
                continue
            val uri = Uri.parse(u)
            if (uri.scheme != "file") continue
            val f = File(uri.path!!).canonicalFile
            if (f.parentFile == File(context.filesDir, "offline-music").canonicalFile) f.delete()
        }
    }

    private fun readTags(d: Doc, source: android.media.MediaDataSource? = null): JSONObject {
        val raw =
            obj(
                "title" to d.name.substringBeforeLast('.'),
                "artist" to "",
                "album" to "",
                "albumArtist" to "",
                "fileName" to d.name,
                "format" to d.name.substringAfterLast('.').uppercase(),
                "size" to d.size,
                "durationMs" to 0,
                "year" to 0,
                "trackNumber" to 0,
                "discNumber" to 0,
                "sampleRate" to 0,
                "bitDepth" to 0,
                "managed" to false,
                "metadataSource" to "",
                "cover" to "",
            )
        val r = MediaMetadataRetriever()
        try {
            if (source != null) r.setDataSource(source)
            else if (d.uri.scheme == "file") r.setDataSource(d.uri.path ?: error("Brak ścieżki"))
            else r.setDataSource(context, d.uri)
            listOf(
                    "title" to MediaMetadataRetriever.METADATA_KEY_TITLE,
                    "artist" to MediaMetadataRetriever.METADATA_KEY_ARTIST,
                    "album" to MediaMetadataRetriever.METADATA_KEY_ALBUM,
                    "albumArtist" to MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST,
                )
                .forEach { (k, v) ->
                    r.extractMetadata(v)?.takeIf { it.isNotBlank() }?.let { raw.put(k, it) }
                }
            listOf(
                    "durationMs" to MediaMetadataRetriever.METADATA_KEY_DURATION,
                    "trackNumber" to MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER,
                    "discNumber" to MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER,
                    "sampleRate" to MediaMetadataRetriever.METADATA_KEY_SAMPLERATE,
                    "bitDepth" to MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE,
                )
                .forEach { (k, v) ->
                    raw.put(k, r.extractMetadata(v)?.substringBefore('/')?.toLongOrNull() ?: 0)
                }
            val year=(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)
                ?: r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE))
                ?.trim()?.take(4)?.toIntOrNull()?.takeIf{it in 1000..9999} ?: 0
            raw.put("year",year)
            r.embeddedPicture
                ?.takeIf { it.size <= 8 * 1024 * 1024 }
                ?.let { bytes ->
                    runCatching { raw.put("cover", storeCover(bytes).getString("hash")) }
                }
        } catch (_: Exception) {
            /* Unsupported tags keep filename fallback. */
        } finally {
            r.release()
        }
        return raw
    }
}
