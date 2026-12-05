package pl.mytify.mytify

import kotlin.math.*

/** Offline 4x intersample estimate using 16-tap Hann-windowed sinc. */
internal class OfflineTruePeak(private val channels:Int){
    init { require(channels in 1..2) }
    private val n=16
    private val ring=Array(channels){DoubleArray(n)}
    private var next=0
    private var peak=0.0
    private var finished=false
    private val weights=Array(3){p->
        val w=DoubleArray(n){i->
            val d=i-7.0-(p+1)/4.0
            val x=PI*d
            if(abs(d)>=8.0)0.0 else sin(x)/x*(.5+.5*cos(x/8))
        }
        val sum=w.sum()
        for(i in w.indices)w[i]/=sum
        w
    }
    fun push(left:Float,right:Float){
        check(!finished)
        for(ch in 0 until channels){
            val x=(if(ch==0)left else right).toDouble()
            ring[ch][next]=x;peak=max(peak,abs(x))
        }
        next=(next+1)%n
        for(ch in 0 until channels)for(w in weights){
            var y=0.0
            for(i in 0 until n)y+=w[i]*ring[ch][(next+i)%n]
            peak=max(peak,abs(y))
        }
    }
    fun finish():Float{
        if(!finished){repeat(8){push(0f,0f)};finished=true}
        return peak.toFloat()
    }
}
