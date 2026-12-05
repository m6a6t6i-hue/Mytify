package pl.mytify.mytify

import android.content.Context
import kotlin.math.PI
import kotlin.math.exp

object HeadphoneCrossfeed {
    @Volatile var mode = 0
        private set
    fun load(context: Context) {
        mode = context.getSharedPreferences("player", 0).getInt("crossfeed", 0).coerceIn(0, 3)
    }
    fun set(value: Int, context: Context?) {
        mode = value.coerceIn(0, 3)
        context?.getSharedPreferences("player", 0)?.edit()?.putInt("crossfeed", mode)?.apply()
    }
}
class CrossfeedFilter(rate: Int) {
    private val a = 1.0 - exp(-2.0 * PI * 700.0 / rate.coerceAtLeast(1))
    private val step = 1.0 / (0.020 * rate.coerceAtLeast(1))
    private var lowL = 0.0
    private var lowR = 0.0
    private var mix = 0.0
    private var target = 0.0
    var leftDouble = 0.0
        private set
    var rightDouble = 0.0
        private set
    val left get() = leftDouble.toFloat()
    val right get() = rightDouble.toFloat()
    val active get() = target != 0.0 || mix != 0.0
    fun set(mode: Int) { target = when(mode) { 1 -> .12; 2 -> .22; 3 -> .32; else -> 0.0 } }
    fun reset() { lowL = 0.0; lowR = 0.0; mix = 0.0 }
    fun process(l: Float, r: Float) = processDouble(l.toDouble(), r.toDouble())
    fun processDouble(l: Double, r: Double) {
        if (!active) { leftDouble=l;rightDouble=r;return }
        mix += (target-mix).coerceIn(-step,step)
        lowL += a*(l-lowL);lowR += a*(r-lowR)
        if (mix == 0.0) { lowL=0.0;lowR=0.0;leftDouble=l;rightDouble=r;return }
        leftDouble = l*(1.0-mix)+lowR*mix
        rightDouble = r*(1.0-mix)+lowL*mix
    }
}
