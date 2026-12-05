package pl.mytify.mytify

import org.junit.Assert.*
import org.junit.Test

class ReplayGainTest {
    @Test fun parsesTagsAndProtectsSamplePeaks() {
        val tags = ReplayGainTags.fromPairs(listOf(
            "REPLAYGAIN_TRACK_GAIN" to "+6.0 dB",
            "replaygain_track_peak" to "0.8",
            "replaygain_album_gain" to "-6.0 dB",
            "replaygain_album_peak" to "1.1",
        ))
        assertEquals(1f, tags.factor(ReplayGainMode.OFF), 0f)
        assertEquals(1.25f, tags.factor(ReplayGainMode.TRACK), .0001f)
        assertEquals(.501187f, tags.factor(ReplayGainMode.ALBUM), .0001f)
    }

    @Test fun absentOrMalformedTagsDoNotBoost() {
        val tags = ReplayGainTags.fromPairs(listOf("replaygain_track_gain" to "+6 dB", "replaygain_track_peak" to "NaN"))
        assertEquals(1f, tags.factor(ReplayGainMode.TRACK), 0f)
        assertEquals(1f, tags.factor(ReplayGainMode.ALBUM), 0f)
        assertEquals(1f, ReplayGainTags().factor(ReplayGainMode.ALBUM), 0f)
    }

    @Test fun albumFallsBackToTrackAndDifferentFormatsRemainIndependent() {
        val first = ReplayGainTags.fromPairs(listOf("TXXX:REPLAYGAIN_TRACK_GAIN" to "-6 dB"))
        val next = ReplayGainTags()
        assertEquals(.501187f, first.factor(ReplayGainMode.ALBUM), .0001f)
        assertEquals(1f, next.factor(ReplayGainMode.ALBUM), 0f)
    }
}
