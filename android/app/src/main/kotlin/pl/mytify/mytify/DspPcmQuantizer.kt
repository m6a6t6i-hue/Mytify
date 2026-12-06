package pl.mytify.mytify

import kotlin.math.abs
import kotlin.math.floor

/** Signed PCM full-scale convention, round to nearest (ties away from zero).
 * Optional TPDF for fractional 16-bit DSP results, never on exact grid or silence.
 */
internal class DspPcmQuantizer(seed: Int = 1) {
    private var state = if (seed == 0) 1 else seed
    private fun uniform(): Double {
        state = state xor (state shl 13)
        state = state xor (state ushr 17)
        state = state xor (state shl 5)
        return (state.toLong() and 0xffffffffL) / 4294967295.0
    }
    fun quantize(sample: Double, bits: Int, dither: Boolean = bits == 16): Int {
        require(bits == 16 || bits == 24 || bits == 32)
        if (!sample.isFinite() || sample == 0.0) return 0
        val scale = (1L shl (bits-1)).toDouble()
        val x = sample * scale
        val noise = if (dither && x != floor(x)) uniform() - uniform() else 0.0
        val v = x + noise
        val rounded = if (v < 0) -floor(abs(v)+0.5) else floor(v+0.5)
        return rounded.coerceIn(-scale, scale-1.0).toInt()
    }
}
