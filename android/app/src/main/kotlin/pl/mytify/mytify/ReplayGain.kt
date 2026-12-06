package pl.mytify.mytify

import android.content.Context
import androidx.media3.common.Metadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import kotlin.math.pow

enum class ReplayGainMode(val wire: String) {
    OFF("off"), TRACK("track"), ALBUM("album");
    companion object {
        fun parse(value: String?) = entries.firstOrNull { it.wire == value } ?: OFF
    }
}

/** Persistent playback setting; separate from user volume and EQ. */
object ReplayGain {
    @Volatile var mode = ReplayGainMode.OFF
        private set
    fun load(context: Context) {
        mode = ReplayGainMode.parse(context.getSharedPreferences("player", 0).getString("replayGain", "off"))
    }
    fun set(value: String?, context: Context?) {
        mode = ReplayGainMode.parse(value)
        context?.getSharedPreferences("player", 0)?.edit()?.putString("replayGain", mode.wire)?.apply()
    }
}

/** Immutable tags associated with the decoder's output format, never the UI's current item. */
data class ReplayGainTags(
    val trackGain: Float? = null, val trackPeak: Float? = null,
    val albumGain: Float? = null, val albumPeak: Float? = null,
) {
    fun factor(mode: ReplayGainMode): Float {
        if (mode == ReplayGainMode.OFF) return 1f
        val album = mode == ReplayGainMode.ALBUM && albumGain != null
        val gain = (if (album) albumGain else trackGain) ?: return 1f
        val peak = if (album) albumPeak else trackPeak
        return minOf(10.0.pow(gain / 20.0).toFloat(), if (peak != null) 1f / peak else 1f)
    }
    companion object {
        fun fromPairs(pairs: Iterable<Pair<String, String>>): ReplayGainTags {
            val values = mutableMapOf<String, Float>()
            for ((rawKey, rawValue) in pairs) {
                val key = rawKey.trim().lowercase(java.util.Locale.ROOT).removePrefix("txxx:")
                val peak = key == "replaygain_track_peak" || key == "replaygain_album_peak"
                if (!peak && key != "replaygain_track_gain" && key != "replaygain_album_gain") continue
                val value = rawValue.trim().lowercase(java.util.Locale.ROOT).removeSuffix("db").trim().toFloatOrNull() ?: continue
                if (!value.isFinite() || (if (peak) value <= 0f || value > 64f else value !in -60f..30f)) continue
                values[key] = value
            }
            return ReplayGainTags(values["replaygain_track_gain"], values["replaygain_track_peak"],
                values["replaygain_album_gain"], values["replaygain_album_peak"])
        }

        @UnstableApi
        fun fromMetadata(metadata: Metadata?): ReplayGainTags {
            if (metadata == null) return ReplayGainTags()
            val pairs = mutableListOf<Pair<String, String>>()
            for (i in 0 until metadata.length()) {
                when (val entry = metadata.get(i)) {
                    is VorbisComment -> pairs.add(entry.key to entry.value)
                    is TextInformationFrame -> if (entry.id == "TXXX") {
                        val key = entry.description
                        val value = entry.values.firstOrNull()
                        if (key != null && value != null) pairs.add(key to value)
                    }
                }
            }
            return fromPairs(pairs)
        }
    }
}
