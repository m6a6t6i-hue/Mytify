package pl.mytify.mytify

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

data class EqBand(val kind: String = "peak", val hz: Float = 1000f, val db: Float = 0f, val q: Float = 1f, val enabled: Boolean = true) {
    fun clean() = copy(
        kind = kind.takeIf { it in listOf("peak", "lowShelf", "highShelf", "lowPass", "highPass", "notch") } ?: "peak",
        hz = hz.takeIf { it.isFinite() }?.coerceIn(20f, 20000f) ?: 1000f,
        db = db.takeIf { it.isFinite() }?.coerceIn(-24f, 24f) ?: 0f,
        q = q.takeIf { it.isFinite() }?.coerceIn(.1f, 18f) ?: 1f,
    )
    fun json() = JSONObject().put("kind", kind).put("hz", hz.toDouble()).put("db", db.toDouble()).put("q", q.toDouble()).put("enabled", enabled)
    companion object {
        fun fromMap(m: Map<*, *>) = EqBand(m["kind"] as? String ?: "peak", (m["hz"] as? Number)?.toFloat() ?: 1000f, (m["db"] as? Number)?.toFloat() ?: 0f, (m["q"] as? Number)?.toFloat() ?: 1f, m["enabled"] != false).clean()
        fun fromJson(o: JSONObject) = EqBand(o.optString("kind", "peak"), o.optDouble("hz", 1000.0).toFloat(), o.optDouble("db", 0.0).toFloat(), o.optDouble("q", 1.0).toFloat(), o.optBoolean("enabled", true)).clean()
    }
}
data class ParametricEq(val bands: List<EqBand>, val preampDb: Float) {
    fun clean() = ParametricEq(bands.take(20).map { it.clean() }, preampDb.takeIf { it.isFinite() }?.coerceIn(-60f, 0f) ?: 0f)
    fun json() = JSONObject().put("bands", JSONArray(bands.map { it.json() })).put("preampDb", preampDb.toDouble())
    companion object {
        fun fromJson(o: JSONObject): ParametricEq {
            val a = o.optJSONArray("bands") ?: JSONArray()
            return ParametricEq((0 until minOf(a.length(), 20)).mapNotNull { a.optJSONObject(it)?.let(EqBand::fromJson) }, o.optDouble("preampDb", 0.0).toFloat()).clean()
        }
    }
}

/** Graphic/parametric equalizer, same filter model as the PC engine. */
object Equalizer {
    val BANDS = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
    const val MAX_DB = 12f

    @Volatile var enabled = false
        private set
    @Volatile var gains = FloatArray(10)
        private set
    @Volatile var parametric: ParametricEq? = null
        private set
    @Volatile var version = 0L
        private set

    fun load(context: Context) {
        val p = context.getSharedPreferences("player", 0)
        val list = p.getString("eqGains", null)?.split(',')?.mapNotNull { it.toFloatOrNull() }.orEmpty()
        val saved = p.getString("eqParametric", null)?.let { runCatching { ParametricEq.fromJson(JSONObject(it)) }.getOrNull() }
        set(p.getBoolean("eqEnabled", false), list, null, saved)
    }

    @Synchronized fun set(on: Boolean, values: List<Float>, context: Context?, advanced: ParametricEq? = null) {
        val g = FloatArray(10) { i -> values.getOrNull(i)?.takeIf { it.isFinite() }?.coerceIn(-MAX_DB, MAX_DB) ?: 0f }
        version++ // odd/even publication; readers never use a partially updated profile
        gains = g
        enabled = on
        parametric = advanced?.clean()
        version++
        context?.getSharedPreferences("player", 0)?.edit()
            ?.putBoolean("eqEnabled", on)
            ?.putString("eqGains", g.joinToString(","))
            ?.putString("eqParametric", parametric?.json()?.toString())
            ?.apply()
    }

    fun json(): JSONObject =
        JSONObject().put("enabled", enabled).put("gains", JSONArray(gains.map { it.toDouble() })).put("parametric", parametric?.json())
}

/** Fixed-size double-precision biquads; no allocation per PCM frame. */
private class EqCore(private val rate: Int, private val channels: Int) {
    var version = -1L
        private set
    var active = false
        private set
    private var preamp = 1.0
    private val on = BooleanArray(20)
    private val previous = arrayOfNulls<EqBand>(20)
    private val c = Array(20) { DoubleArray(5) }
    private val z = Array(20) { Array(max(1, channels)) { DoubleArray(2) } }

    fun update() {
        val v = Equalizer.version
        if (version == v || v % 2L != 0L) return
        val enabled = Equalizer.enabled
        val gains = Equalizer.gains
        val advanced = Equalizer.parametric
        if (Equalizer.version != v) return
        version = v
        val bands = advanced?.bands ?: Equalizer.BANDS.mapIndexed { i, f -> EqBand(hz = f, db = gains[i], q = 1.41f) }
        var peak = 0f
        var any = false
        var upstreamChanged = false
        for (i in 0 until 20) {
            val b = bands.getOrNull(i)
            val gainFilter = b?.kind in listOf("peak", "lowShelf", "highShelf")
            val use = enabled && b != null && b.enabled && b.hz < rate * .45f && (!gainFilter || abs(b.db) > .05f)
            if (use && b != null) {
                val a = 10.0.pow(b.db / 40.0)
                val w = 2 * PI * b.hz / rate
                val co = cos(w)
                val alpha = sin(w) / (2 * b.q)
                val beta = 2 * sqrt(a) * alpha
                val k = when (b.kind) {
                    "lowPass" -> doubleArrayOf((1-co)/2,1-co,(1-co)/2,1+alpha,-2*co,1-alpha)
                    "highPass" -> doubleArrayOf((1+co)/2,-(1+co),(1+co)/2,1+alpha,-2*co,1-alpha)
                    "notch" -> doubleArrayOf(1.0,-2*co,1.0,1+alpha,-2*co,1-alpha)
                    "lowShelf" -> doubleArrayOf(a*((a+1)-(a-1)*co+beta),2*a*((a-1)-(a+1)*co),a*((a+1)-(a-1)*co-beta),(a+1)+(a-1)*co+beta,-2*((a-1)+(a+1)*co),(a+1)+(a-1)*co-beta)
                    "highShelf" -> doubleArrayOf(a*((a+1)+(a-1)*co+beta),-2*a*((a-1)+(a+1)*co),a*((a+1)+(a-1)*co-beta),(a+1)-(a-1)*co+beta,2*((a-1)-(a+1)*co),(a+1)-(a-1)*co-beta)
                    else -> doubleArrayOf(1+alpha*a,-2*co,1-alpha*a,1+alpha/a,-2*co,1-alpha/a)
                }
                c[i][0] = k[0]/k[3]; c[i][1] = k[1]/k[3]; c[i][2] = k[2]/k[3]; c[i][3] = k[4]/k[3]; c[i][4] = k[5]/k[3]
                if (gainFilter) peak = if (advanced != null) peak + max(0f,b.db) else max(peak,b.db)
                any = true
            }
            if (on[i] != use || (use && previous[i] != b)) upstreamChanged = true
            if (!use || upstreamChanged) z[i].forEach { it.fill(0.0) }
            previous[i] = b
            on[i] = use
        }
        val attenuation = if (enabled) minOf(advanced?.preampDb ?: 0f, -peak) else 0f
        active = any || attenuation != 0f
        val nextPreamp = 10.0.pow(attenuation / 20.0)
        if (preamp != nextPreamp) reset()
        preamp = nextPreamp
    }

    fun copyStateFrom(other: EqCore) {
        version=other.version;active=other.active;preamp=other.preamp
        for(i in 0 until 20){
            on[i]=other.on[i];previous[i]=other.previous[i]
            other.c[i].copyInto(c[i])
            for(ch in z[i].indices)other.z[i][ch].copyInto(z[i][ch])
        }
    }

    fun sameResponse(other: EqCore): Boolean =
        active==other.active && preamp==other.preamp && on.contentEquals(other.on) &&
            (0 until 20).all { !on[it] || previous[it]==other.previous[it] }

    fun reset() = z.forEach { band -> band.forEach { it.fill(0.0) } }

    fun process(x: Float, ch: Int): Float = processDouble(x.toDouble(), ch).toFloat()

    fun processDouble(x: Double, ch: Int): Double {
        if (!active) return x
        var y = x * preamp
        for (i in 0 until 20) {
            if (!on[i]) continue
            val k = c[i]
            val s = z[i][ch]
            val out = k[0] * y + s[0]
            s[0] = k[1] * y - k[3] * out + s[1]
            s[1] = k[2] * y - k[4] * out
            y = out
        }
        return y
    }
}

/** Fixed storage for both stable cascades. Advance the blend once per frame. */
class EqFilter(rate: Int, private val channels: Int) {
    private val current=EqCore(rate,channels)
    private val old=EqCore(rate,channels)
    private val total=max(1,rate*30/1000)
    private var remaining=0
    val active get()=current.active || remaining>0
    fun update(){
        if(remaining>0 || current.version==Equalizer.version)return
        old.copyStateFrom(current)
        current.update()
        if(old.version>=0 && old.version!=current.version && !old.sameResponse(current))remaining=total
    }
    fun reset(){remaining=0;current.reset();old.reset()}
    fun process(x:Float,ch:Int):Float=processDouble(x.toDouble(),ch).toFloat()
    fun processDouble(x:Double,ch:Int):Double {
        val y=current.processDouble(x,ch)
        if(remaining==0)return y
        val z=old.processDouble(x,ch)
        val mix=(total-remaining).toDouble()/total
        if(ch==channels-1)remaining--
        return z*(1.0-mix)+y*mix
    }
}

/**
 * Applies the equalizer to the PCM the player hands to the sink, in any PCM encoding
 * (16, 24, 32 bit or float), so high resolution output keeps working. Media3 skips
 * custom audio processors on its float path, which is why this sits in the sink.
 */
@UnstableApi
internal class EqSink(sink: AudioSink, private val loudnessCache: LoudnessCache? = null, private val usbDirect: UsbDirect? = null) : ForwardingAudioSink(sink) {
    private var encoding = C.ENCODING_PCM_16BIT
    private var channels = 2
    private var filter: EqFilter? = null
    private var crossfeed: CrossfeedFilter? = null
    private val frame = DoubleArray(2)
    private val quantizer = DspPcmQuantizer()
    private var out: ByteBuffer? = null
    private var source: ByteBuffer? = null
    private var sourceStart = 0
    private var filtered = false
    private var replayTags = ReplayGainTags()
    private var replayTrack = 1f
    private var replayAlbum = 1f

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        val f = audioSinkConfig.format
        usbDirect?.configure(f)
        val embedded = ReplayGainTags.fromMetadata(f.metadata)
        replayTags = loudnessCache?.supplement(LoudnessCache.sourceId(audioSinkConfig), embedded) ?: embedded
        replayTrack = replayTags.factor(ReplayGainMode.TRACK)
        replayAlbum = replayTags.factor(ReplayGainMode.ALBUM)
        encoding = f.pcmEncoding
        channels = max(1, f.channelCount)
        filter = if (f.sampleRate > 0) EqFilter(f.sampleRate, channels) else null
        crossfeed = if (f.sampleRate > 0 && channels == 2 && usbDirect != null) CrossfeedFilter(f.sampleRate) else null
        source = null
        super.configure(audioSinkConfig)
    }

    override fun flush() {
        filter?.reset()
        crossfeed?.reset()
        source = null
        super.flush()
    }

    override fun reset() {
        replayTags = ReplayGainTags()
        replayTrack = 1f
        replayAlbum = 1f
        filter?.reset()
        crossfeed?.reset()
        source = null
        super.reset()
    }

    private fun bytes() =
        when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if(usbDirect?.allowBuffer()==false)return false
        // The player offers the same buffer again until the sink takes all of it, and the
        // sink rejects a different buffer while one is pending. So the filter on/off decision
        // is made once per buffer: switching presets mid-buffer must not swap buffers.
        if (source !== buffer) {
            source = buffer
            sourceStart = buffer.position()
            val f = filter
            val size = bytes()
            f?.update()
            crossfeed?.set(if (usbDirect?.armed == true) 0 else HeadphoneCrossfeed.mode)
            if (usbDirect?.armed == true) crossfeed?.reset()
            val factor = when (ReplayGain.mode) {
                ReplayGainMode.OFF -> 1f
                ReplayGainMode.TRACK -> replayTrack
                ReplayGainMode.ALBUM -> replayAlbum
            }
            filtered = usbDirect?.armed != true && f != null && size != 0 && (f.active || factor != 1f || crossfeed?.active == true)
            if (filtered) fill(buffer, f!!, size, factor)
        }
        if (!filtered) {
            val done = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            if (done) source = null
            return done
        }
        val o = out!!
        val done = super.handleBuffer(o, presentationTimeUs, encodedAccessUnitCount)
        // Mirror how much the sink took on the player's buffer.
        buffer.position(minOf(buffer.limit(), sourceStart + o.position()))
        if (done) {
            buffer.position(buffer.limit())
            source = null
        }
        return done
    }

    private fun writeSample(out: ByteBuffer, y: Double) {
        when (encoding) {
            C.ENCODING_PCM_16BIT -> out.putShort(quantizer.quantize(y,16).toShort())
            C.ENCODING_PCM_24BIT -> Pcm24.put(out, quantizer.quantize(y,24))
            C.ENCODING_PCM_32BIT -> out.putInt(quantizer.quantize(y,32))
            else -> out.putFloat(if (y.isFinite()) y.toFloat() else 0f)
        }
    }

    private fun fill(buffer: ByteBuffer, f: EqFilter, size: Int, factor: Float) {
        val n = buffer.remaining()
        var o = out
        if (o == null || o.capacity() < n) o = ByteBuffer.allocateDirect(max(n, 16384)).order(ByteOrder.nativeOrder())
        o!!.clear()
        val b = buffer.duplicate().order(ByteOrder.nativeOrder())
        val frames = n / (size * channels)
        var at = b.position()
        val cross = crossfeed
        for (fr in 0 until frames) {
            for (ch in 0 until channels) {
                val x = when (encoding) {
                    C.ENCODING_PCM_16BIT -> b.getShort(at) / 32768.0
                    C.ENCODING_PCM_24BIT -> ((b.get(at).toInt() and 0xff) or ((b.get(at+1).toInt() and 0xff) shl 8) or (b.get(at+2).toInt() shl 16)) / 8388608.0
                    C.ENCODING_PCM_32BIT -> b.getInt(at) / 2147483648.0
                    else -> b.getFloat(at).toDouble()
                }
                val y = f.processDouble(x * factor, ch)
                at += size
                if (channels == 2) frame[ch] = y else writeSample(o, y)
            }
            if (channels == 2) {
                if (cross?.active == true) {
                    cross.processDouble(frame[0], frame[1])
                    frame[0] = cross.leftDouble
                    frame[1] = cross.rightDouble
                }
                writeSample(o, frame[0])
                writeSample(o, frame[1])
            }
        }
        // A trailing partial frame (should not happen) passes unchanged.
        while (at < b.limit()) o.put(b.get(at++))
        o.flip()
        out = o
    }
}
