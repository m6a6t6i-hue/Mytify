package pl.mytify.mytify

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.Handler
import android.os.Looper
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/** Opt-in WAV32/FLAC32 player for the existing MediaLibrarySession.
 * No silent conversion/fallback, no automatic switch to regular output.
 * All playlist state lives on the main looper; the session owns its audio worker.
 */
@UnstableApi
internal class IntegerUsbPlayer(
    context:Context, private val catalog:Catalog, private val device:AudioDeviceInfo,
    private val report:(String)->Unit
):SimpleBasePlayer(Looper.getMainLooper()){
    private val main=Handler(Looper.getMainLooper())
    private val pcm=IntegerUsbSession(context)
    private var items=emptyList<MediaItemData>()
    private var index=0
    private var position=0L
    private var prepared=false
    private var wants=false
    private var ended=false
    private var repeat=Player.REPEAT_MODE_OFF
    private var pending=false
    private var started=false
    private var closed=false
    private var failure:PlaybackException?=null
    private var volume=1f
    val busy get()=pcm.busy
    val pcmStatus get()=pcm.status

    private val tick=object:Runnable{
        override fun run(){
            if(closed)return
            if(pending && !pcm.busy){
                pending=false
                if(wants)begin()
            }else if(started){
                val s=pcm.status
                if(s.rate>0)position=s.positionFrames*1000/s.rate
                if(!pcm.busy){
                    started=false
                    when(s.phase){
                        "completed"->{
                            if(wants && (index+1<items.size || repeat==Player.REPEAT_MODE_ALL || repeat==Player.REPEAT_MODE_ONE)){
                                index=if(repeat==Player.REPEAT_MODE_ONE)index else (index+1)%items.size
                                position=0
                                begin()
                            }else{wants=false;ended=true}
                        }
                        "error"->fail(s.error ?: "PCM32 output failed")
                        else->wants=false
                    }
                }
            }
            invalidateState()
            main.postDelayed(this,200)
        }
    }
    init{main.post(tick)}
    private fun fail(message:String){
        wants=false;pending=false;prepared=false;started=false
        failure=PlaybackException(message,null,PlaybackException.ERROR_CODE_UNSPECIFIED)
        report(message)
    }
    private fun begin(){
        if(!wants || items.isEmpty() || closed)return
        if(pcm.busy){pending=true;return}
        try{
            check(volume==1f && !Equalizer.enabled && ReplayGain.mode==ReplayGainMode.OFF){"PCM32 requires unity volume and DSP off"}
            val item=items[index].mediaItem
            check(!item.mediaId.startsWith("radio:")){"PCM32 mode supports local integer WAV or FLAC only"}
            val uri=item.localConfiguration?.uri ?: error("No local PCM32 URI")
            pcm.start(uri,device,position,consented=true)
            started=true;prepared=true;ended=false;failure=null
        }catch(e:Exception){fail(e.message ?: "PCM32 open failed")}
    }
    private fun interrupt(){
        if(pcm.busy)pcm.stop()
        started=false;pending=false
    }
    private fun restart(){
        interrupt()
        if(wants){
            if(pcm.busy)pending=true else begin()
        }
    }
    private fun changed():ListenableFuture<*>{
        invalidateState()
        return Futures.immediateFuture(null)
    }
    private fun itemData(item:MediaItem):MediaItemData{
        // Metadata may not include duration on every source; the native status
        // supplies the exact decoded duration once a PCM32 source has opened.
        val duration=runCatching{catalog.track(item.mediaId).optLong("durationMs")}.getOrDefault(0L)
        return MediaItemData.Builder(java.util.UUID.randomUUID().toString())
            .setMediaItem(item).setIsSeekable(!item.mediaId.startsWith("radio:"))
            .setDurationUs(if(duration>0)duration*1000 else C.TIME_UNSET).build()
    }
    override fun getState():State{
        val commands=Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE,Player.COMMAND_PREPARE,Player.COMMAND_STOP,
            Player.COMMAND_SET_MEDIA_ITEM,Player.COMMAND_CHANGE_MEDIA_ITEMS,
            Player.COMMAND_GET_TIMELINE,Player.COMMAND_GET_CURRENT_MEDIA_ITEM,Player.COMMAND_GET_METADATA,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_GET_VOLUME,Player.COMMAND_SET_REPEAT_MODE
        ).build()
        val state=when{
            failure!=null || items.isEmpty() || !prepared->Player.STATE_IDLE
            ended->Player.STATE_ENDED
            pending || (wants && started && pcm.status.phase=="opening")->Player.STATE_BUFFERING
            else->Player.STATE_READY
        }
        // While a session is opening, do not report the old track's hardware clock.
        val playlist=if(started && pcm.status.rate>0 && index in items.indices){
            items.toMutableList().also{list->
                list[index]=list[index].buildUpon().setDurationUs(pcm.status.totalFrames*1000000/pcm.status.rate).build()
            }
        }else items
        return State.Builder().setAvailableCommands(commands).setPlaylist(playlist)
            .setCurrentMediaItemIndex(if(items.isEmpty())C.INDEX_UNSET else index)
            .setContentPositionMs(position)
            .setPlayWhenReady(wants,Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(state).setVolume(volume).setRepeatMode(repeat)
            .setPlayerError(failure).build()
    }
    override fun handleSetMediaItems(mediaItems:List<MediaItem>,startIndex:Int,startPositionMs:Long):ListenableFuture<*>{
        require(mediaItems.size<=10000)
        interrupt();wants=false;prepared=false;ended=false;failure=null
        items=mediaItems.map(::itemData)
        index=startIndex.coerceIn(0,maxOf(0,items.lastIndex));position=maxOf(0,startPositionMs)
        return changed()
    }
    override fun handlePrepare():ListenableFuture<*>{
        if(items.isNotEmpty()){prepared=true;failure=null;if(wants && !started)begin()}
        return changed()
    }
    override fun handleSetPlayWhenReady(playWhenReady:Boolean):ListenableFuture<*>{
        wants=playWhenReady && items.isNotEmpty()
        if(wants){
            if(ended){position=0;ended=false}
            prepared=true;failure=null
            if(started && pcm.busy)pcm.resume() else if(pcm.busy)pending=true else begin()
        }else{
            pending=false
            if(started)pcm.pause()
        }
        return changed()
    }
    override fun handleSeek(mediaItemIndex:Int,positionMs:Long,seekCommand:Int):ListenableFuture<*>{
        if(items.isNotEmpty()){
            index=mediaItemIndex.coerceIn(0,items.lastIndex)
            position=maxOf(0,positionMs);ended=false;failure=null;prepared=true
            restart()
        }
        return changed()
    }
    override fun handleSetRepeatMode(repeatMode:Int):ListenableFuture<*>{
        repeat=repeatMode;return changed()
    }
    override fun handleStop():ListenableFuture<*>{
        interrupt();wants=false;prepared=false;ended=false;failure=null
        return changed()
    }
    override fun handleAddMediaItems(index:Int,mediaItems:List<MediaItem>):ListenableFuture<*>{
        require(items.size+mediaItems.size<=10000)
        val at=index.coerceIn(0,items.size)
        val wasEmpty=items.isEmpty()
        items=items.toMutableList().also{it.addAll(at,mediaItems.map(::itemData))}
        if(wasEmpty)this.index=0 else if(at<=this.index)this.index+=mediaItems.size
        return changed()
    }
    override fun handleRemoveMediaItems(fromIndex:Int,toIndex:Int):ListenableFuture<*>{
        val from=fromIndex.coerceIn(0,items.size);val to=toIndex.coerceIn(from,items.size)
        if(from==to)return changed()
        val currentRemoved=index in from until to
        items=items.toMutableList().also{it.subList(from,to).clear()}
        if(items.isEmpty()){interrupt();wants=false;prepared=false;ended=false;index=0;position=0}
        else if(currentRemoved){index=from.coerceAtMost(items.lastIndex);position=0;restart()}
        else if(index>=to)index-=to-from
        return changed()
    }
    override fun handleMoveMediaItems(fromIndex:Int,toIndex:Int,newIndex:Int):ListenableFuture<*>{
        val current=items.getOrNull(index)
        val next=items.toMutableList()
        val moved=next.subList(fromIndex,toIndex).toList()
        next.subList(fromIndex,toIndex).clear();next.addAll(newIndex.coerceIn(0,next.size),moved)
        items=next;index=maxOf(0,items.indexOf(current))
        return changed()
    }
    override fun handleRelease():ListenableFuture<*>{
        closed=true;interrupt();main.removeCallbacks(tick)
        return Futures.immediateFuture(null)
    }
}
