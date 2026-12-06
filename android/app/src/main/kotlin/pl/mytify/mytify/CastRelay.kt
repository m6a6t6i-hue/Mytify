package pl.mytify.mytify

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.cast.MediaItemConverter
import androidx.media3.cast.DefaultMediaItemConverter
import com.google.android.gms.cast.MediaQueueItem

/** A session-owned converter. A receiver sees only the ephemeral local media URL and
 * public display metadata, not content:// URIs, source addresses, source credentials
 * or arbitrary MediaItem extras. Do not retain it after disconnecting the receiver.
 */
@UnstableApi
internal class CastRelay(
    context:Context,
    private val catalog:Catalog,
    host:String,
    port:Int,
    name:String,
):MediaItemConverter,AutoCloseable{
    private val target=NetworkTarget("cast:session",name,host,port,"cast")
    private val server=NetworkFileServer(context,catalog,target)
    private val delegate=DefaultMediaItemConverter()
    private val issued=mutableMapOf<String,MediaItem>()
    fun validate(mediaItem:MediaItem){
        val id=mediaItem.mediaId
        require(id.matches(Regex("[a-f0-9]{64}"))){"Only library tracks can be sent to Cast"}
        val track=catalog.track(id)
        val uri=catalog.uri(id)
        require(uri.scheme in setOf("file","content","smb","dav","plex","jellyfin")){"This source is not yet supported by Cast"}
        val type=NetworkDevices.mime(track.optString("format"))
        require(type!="application/octet-stream"){"Unknown Cast audio format"}
    }
    override fun toMediaQueueItem(mediaItem:MediaItem):MediaQueueItem{
        validate(mediaItem)
        val id=mediaItem.mediaId
        val track=catalog.track(id)
        val type=NetworkDevices.mime(track.optString("format"))
        val address=server.uri(id)
        val metadata=MediaMetadata.Builder()
            .setTitle(track.optString("title")).setArtist(track.optString("artist"))
            .setAlbumTitle(track.optString("album")).setAlbumArtist(track.optString("albumArtist"))
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()
        val safe=MediaItem.Builder().setMediaId(id).setUri(address).setMimeType(type)
            .setMediaMetadata(metadata).build()
        issued[id]=mediaItem
        return delegate.toMediaQueueItem(safe)
    }

    override fun toMediaItem(mediaQueueItem:MediaQueueItem):MediaItem{
        // Never hand foreign receiver URLs or credentials to a local player.
        val remote=runCatching{delegate.toMediaItem(mediaQueueItem)}.getOrNull()
        return remote?.mediaId?.let{issued[it]}?:MediaItem.EMPTY
    }
    override fun close(){
        issued.clear()
        server.close()
    }
}
