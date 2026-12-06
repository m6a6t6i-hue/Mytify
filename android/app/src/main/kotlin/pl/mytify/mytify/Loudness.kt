package pl.mytify.mytify

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.AtomicFile
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.*

/** BS.1770 K weighting and gated integrated loudness for mono/stereo PCM.
 * Music normalization target -18 LUFS. Native sample peak, not true peak.
 */
internal data class LoudnessResult(val lufs: Double, val samplePeak: Float, val gainDb: Float, val truePeak: Float?=null) {
    fun json() = obj("lufs" to lufs, "samplePeak" to samplePeak, "gainDb" to gainDb, "truePeak" to truePeak)
}
internal class LoudnessMeter(private val rate: Int, private val channels: Int) {
    init { require(rate in 8000..384000 && channels in 1..2) }
    private class Biquad(val b0:Double,val b1:Double,val b2:Double,val a1:Double,val a2:Double) {
        private var z1=0.0
        private var z2=0.0
        fun run(x:Double):Double {
            val y=b0*x+z1
            z1=b1*x-a1*y+z2; z2=b2*x-a2*y
            return y
        }
    }
    // Analog prototype reconstruction of the standard 48 kHz response (De Man).
    private fun shelf():Biquad {
        val k=tan(PI*1681.974450955533/rate)
        val q=0.7071752369554196
        val vh=10.0.pow(3.999843853973347/20)
        val vb=vh.pow(0.4996667741545416)
        val a=1+k/q+k*k
        return Biquad((vh+vb*k/q+k*k)/a,2*(k*k-vh)/a,(vh-vb*k/q+k*k)/a,2*(k*k-1)/a,(1-k/q+k*k)/a)
    }
    private fun highpass():Biquad {
        val k=tan(PI*38.13547087602444/rate)
        val q=0.5003270373238773
        val a=1+k/q+k*k
        return Biquad(1.0,-2.0,1.0,2*(k*k-1)/a,(1-k/q+k*k)/a)
    }
    private val tp=OfflineTruePeak(channels)
    private val stage1=Array(channels){shelf()}
    private val stage2=Array(channels){highpass()}
    private val hop=(rate/10.0).roundToInt()
    private val hops=DoubleArray(4)
    private var count=0
    private var hopCount=0
    private var energy=0.0
    val blocks=ArrayList<Double>()
    var peak=0f
        private set
    fun push(left:Float,right:Float=left){
        require(left.isFinite() && right.isFinite()){"Invalid PCM"}
        tp.push(left,right)
        for(ch in 0 until channels){
            val x=if(ch==0)left else right
            val y=stage2[ch].run(stage1[ch].run(x.toDouble()))
            energy+=y*y
            peak=max(peak,abs(x))
        }
        count++
        if(count==hop){
            hops[hopCount%4]=energy/hop;hopCount++
            if(hopCount>=4)blocks.add(hops.sum()/4)
            count=0;energy=0.0
        }
    }
    fun truePeak()=max(peak,tp.finish())
    fun result()=integrated(blocks,peak).copy(truePeak=truePeak())
    companion object {
        fun integrated(blocks:List<Double>,peak:Float):LoudnessResult {
            fun mean(threshold:Double):Double {
                var sum=0.0;var n=0
                for(e in blocks)if(e>threshold){sum+=e;n++}
                check(n>0){"No audible complete 400 ms block"}
                return sum/n
            }
            val absGate=10.0.pow((-70+0.691)/10)
            val first=mean(absGate)
            val lufs=-0.691+10*log10(mean(max(absGate,first/10)))
            check(lufs.isFinite() && peak.isFinite() && peak>0 && peak<=64){"Invalid loudness measurement"}
            return LoudnessResult(lufs,peak,(-18-lufs).coerceIn(-60.0,30.0).toFloat())
        }
    }
}
internal object LoudnessDecoder {
    fun analyze(context:Context,uri:Uri,cancel:AtomicBoolean):LoudnessMeter {
        require(uri.scheme=="content" || uri.scheme=="file"){"Analysis requires a local file"}
        val extractor=MediaExtractor()
        var decoder:MediaCodec?=null
        try {
            extractor.setDataSource(context,uri,null)
            val track=(0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true
            } ?: error("No audio track")
            extractor.selectTrack(track)
            val input=extractor.getTrackFormat(track)
            val mime=input.getString(MediaFormat.KEY_MIME) ?: error("Missing audio codec")
            val codec=MediaCodec.createDecoderByType(mime)
            decoder=codec
            codec.configure(input,null,null,0)
            codec.start()
            val info=MediaCodec.BufferInfo()
            var meter:LoudnessMeter?=null
            var rate=0;var channels=0;var encoding=AudioFormat.ENCODING_PCM_16BIT
            var frames=0L
            var inputEnded=false;var outputEnded=false
            var lastProgress=android.os.SystemClock.elapsedRealtime()
            while(!outputEnded){
                check(!cancel.get()){"Analysis cancelled"}
                if(!inputEnded){
                    val index=codec.dequeueInputBuffer(10000)
                    if(index>=0){
                        val buffer=codec.getInputBuffer(index) ?: error("Missing input buffer")
                        buffer.clear()
                        val size=extractor.readSampleData(buffer,0)
                        if(size<0){codec.queueInputBuffer(index,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);inputEnded=true}
                        else{
                            check(extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0){"Encrypted audio"}
                            codec.queueInputBuffer(index,0,size,extractor.sampleTime,0)
                            extractor.advance()
                        }
                        lastProgress=android.os.SystemClock.elapsedRealtime()
                    }
                }
                val output=codec.dequeueOutputBuffer(info,10000)
                if(output==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                    val format=codec.outputFormat
                    val nextRate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    val nextChannels=format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    check(meter==null || (rate==nextRate && channels==nextChannels)){"Changing PCM format"}
                    rate=nextRate;channels=nextChannels
                    encoding=if(format.containsKey(MediaFormat.KEY_PCM_ENCODING))format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    if(meter==null)meter=LoudnessMeter(rate,channels)
                    lastProgress=android.os.SystemClock.elapsedRealtime()
                }else if(output>=0){
                    try{
                        if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0){
                            val m=meter ?: error("No PCM format")
                            val buffer=codec.getOutputBuffer(output) ?: error("Missing PCM buffer")
                            buffer.order(ByteOrder.nativeOrder())
                            buffer.position(info.offset);buffer.limit(info.offset+info.size)
                            val bytes=when(encoding){
                                AudioFormat.ENCODING_PCM_16BIT->2
                                AudioFormat.ENCODING_PCM_FLOAT,AudioFormat.ENCODING_PCM_32BIT->4
                                AudioFormat.ENCODING_PCM_24BIT_PACKED->3
                                else->error("Unsupported PCM encoding: $encoding")
                            }
                            check(info.size%(bytes*channels)==0){"Incomplete PCM frame"}
                            fun sample():Float=when(encoding){
                                AudioFormat.ENCODING_PCM_16BIT->buffer.short/32768f
                                AudioFormat.ENCODING_PCM_FLOAT->buffer.float
                                AudioFormat.ENCODING_PCM_32BIT->buffer.int/2147483648f
                                else->{
                                    val v=(buffer.get().toInt() and 255) or ((buffer.get().toInt() and 255) shl 8) or (buffer.get().toInt() shl 16)
                                    v/8388608f
                                }
                            }
                            while(buffer.remaining()>=bytes*channels){
                                val left=sample();m.push(left,if(channels==2)sample() else left)
                                frames++
                                check(frames<=rate.toLong()*3600*12){"Track exceeds 12 hour analysis limit"}
                                if(frames%4096L==0L)check(!cancel.get()){"Analysis cancelled"}
                            }
                        }
                        outputEnded=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0
                    }finally{codec.releaseOutputBuffer(output,false)}
                    lastProgress=android.os.SystemClock.elapsedRealtime()
                }
                check(android.os.SystemClock.elapsedRealtime()-lastProgress<15000){"Audio decoder stalled"}
            }
            return meter ?: error("No decoded PCM")
        }finally{
            decoder?.let { runCatching { it.stop() }; runCatching { it.release() } }
            extractor.release()
        }
    }
}

/** Dedicated scan worker; state is immutable and published atomically. */
internal class LoudnessScan(private val context:Context, private val cache:LoudnessCache) {
    data class Status(val busy:Boolean=false,val members:List<String> = emptyList(),val done:Int=0,
        val result:LoudnessResult?=null,val error:String?=null)
    @Volatile var status=Status()
        private set
    @Volatile private var cancel=AtomicBoolean(false)
    fun cancel(){cancel.set(true)}
    @Synchronized fun start(ids:List<String>){
        check(!status.busy){"Analysis already running"}
        require(ids.size in 1..500 && ids.distinct().size==ids.size && ids.all { it.matches(Regex("[a-fA-F0-9]{64}")) }){"Invalid track list"}
        val stop=AtomicBoolean(false);cancel=stop
        status=Status(true,ids)
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            try{
                val catalog=Catalog(context)
                try{
                    val blocks=ArrayList<Double>()
                    var peak=0f
                    var truePeak=0f
                    val tracks=ArrayList<Pair<String,LoudnessResult>>()
                    for((i,id) in ids.withIndex()){
                        check(!stop.get()){"Analysis cancelled"}
                        val meter=LoudnessDecoder.analyze(context,catalog.uri(id),stop)
                        val result=runCatching{meter.result()}.getOrNull()
                        if(result!=null)tracks.add(id to result)
                        check(blocks.size+meter.blocks.size<=432000){"Album exceeds analysis limit"}
                        blocks.addAll(meter.blocks);peak=max(peak,meter.peak);truePeak=max(truePeak,meter.truePeak())
                        status=Status(true,ids,i+1)
                    }
                    val result=LoudnessMeter.integrated(blocks,peak).copy(truePeak=max(peak,truePeak))
                    check(!stop.get()){"Analysis cancelled"}
                    val dir=File(context.filesDir,"loudness-v1").also{it.mkdirs()}
                    fun write(name:String, data:ByteArray){
                        val file=AtomicFile(File(dir,name))
                        val stream=file.startWrite()
                        try{stream.write(data);file.finishWrite(stream)}catch(e:Exception){file.failWrite(stream);throw e}
                    }
                    for((id,m) in tracks)write("$id.json",m.json().toString().toByteArray())
                    if(ids.size>1){
                        val data=obj("members" to org.json.JSONArray(ids),"measurement" to result.json()).toString().toByteArray()
                        for(id in ids)write("$id.album.json",data)
                    }
                    cache.reload()
                    status=Status(false,ids,ids.size,result)
                }finally{catalog.close()}
            }catch(e:Exception){status=Status(false,ids,error=e.message ?: "Analysis failed")}
        },"mytify-loudness").start()
    }
}
