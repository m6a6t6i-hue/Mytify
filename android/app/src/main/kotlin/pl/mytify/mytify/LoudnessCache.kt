package pl.mytify.mytify

import android.content.Context
import android.util.AtomicFile
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import org.json.JSONObject
import java.io.File

/** Only immutable in-memory entries are read on the rendering thread.
 * Local measurements are supplements; embedded tags always take precedence.
 */
internal class LoudnessCache(context: Context) {
    private val dir=File(context.filesDir,"loudness-v1")
    private data class Entry(val track:LoudnessResult?=null,val album:LoudnessResult?=null)
    @Volatile private var entries:Map<String,Entry> = emptyMap()
    private val idPattern=Regex("[a-fA-F0-9]{64}")
    private fun read(o:JSONObject):LoudnessResult? {
        val lufs=o.optDouble("lufs",Double.NaN)
        val peak=o.optDouble("samplePeak",Double.NaN)
        val gain=o.optDouble("gainDb",Double.NaN)
        if(!lufs.isFinite() || !peak.isFinite() || peak<=0 || peak>64 || !gain.isFinite() || gain !in -60.0..30.0)return null
        val tp=o.optDouble("truePeak",Double.NaN).takeIf{it.isFinite() && it>=peak && it<=64}
        return LoudnessResult(lufs,peak.toFloat(),gain.toFloat(),tp?.toFloat())
    }
    /** Called on a background worker; corrupt/missing files are ignored. */
    @Synchronized fun reload() {
        val next=HashMap<String,Entry>()
        for(file in dir.listFiles().orEmpty()){
            val album=file.name.endsWith(".album.json")
            val id=file.name.removeSuffix(if(album)".album.json" else ".json")
            if(!idPattern.matches(id) || file.length()>65536)continue
            val measurement=runCatching {
                val json=JSONObject(AtomicFile(file).readFully().toString(Charsets.UTF_8))
                if(album){
                    val members=json.getJSONArray("members")
                    if((0 until members.length()).none{members.optString(it)==id})null
                    else read(json.getJSONObject("measurement"))
                }else read(json)
            }.getOrNull() ?: continue
            val old=next[id] ?: Entry()
            next[id]=if(album)old.copy(album=measurement)else old.copy(track=measurement)
        }
        entries=next.toMap()
    }
    fun supplement(id:String?,tags:ReplayGainTags):ReplayGainTags {
        val entry=if(id==null)null else entries[id]
        return merge(tags,entry?.track,entry?.album)
    }
    companion object {
        fun merge(tags:ReplayGainTags,track:LoudnessResult?,album:LoudnessResult?):ReplayGainTags {
            var t=tags
            if(t.trackGain==null && track!=null)t=t.copy(trackGain=track.gainDb,trackPeak=track.truePeak ?: track.samplePeak)
            if(t.albumGain==null && album!=null)t=t.copy(albumGain=album.gainDb,albumPeak=album.truePeak ?: album.samplePeak)
            return t
        }
        /** Media3 provides a period/timeline pair for this sink configuration,
         * not the UI's currentMediaItem (which can advance while PCM is buffered).
         * Fail closed on missing or stale identities.
         */
        @UnstableApi
        fun sourceId(config:AudioSink.AudioSinkConfig):String? {
            val period=config.mediaPeriodId ?: return null
            val timeline=config.timeline
            val at=timeline.getIndexOfPeriod(period.periodUid)
            if(at<0 || at>=timeline.periodCount)return null
            val window=timeline.getPeriod(at,Timeline.Period()).windowIndex
            if(window<0 || window>=timeline.windowCount)return null
            val item=timeline.getWindow(window,Timeline.Window()).mediaItem
            val id=item.mediaId
            return id.takeIf{it.length==64 && it.all{c->c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'}}
        }
    }
}
