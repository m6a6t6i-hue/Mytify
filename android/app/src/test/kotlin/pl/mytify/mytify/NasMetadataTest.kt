package pl.mytify.mytify

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
class NasMetadataTest {
    @Test fun failedScanIsRepairedFromRealTagsWithoutTouchingCover() {
        val broken = obj("title" to "01 - Welcome to the Jungle", "fileName" to "01 - Welcome to the Jungle.mp3", "artist" to "", "album" to "", "cover" to "folder-cover")
        assertTrue(NasMetadata.needsRepair(broken))
        val real = obj("title" to "Welcome to the Jungle", "artist" to "Guns N' Roses", "album" to "Greatest Hits", "albumArtist" to "Guns N' Roses", "trackNumber" to 1, "cover" to "embedded")
        assertTrue(NasMetadata.mergeMissing(broken, real))
        assertEquals("Guns N' Roses", broken.getString("artist"))
        assertEquals("Greatest Hits", broken.getString("album"))
        assertEquals("Welcome to the Jungle", broken.getString("title"))
        assertEquals(1, broken.getInt("trackNumber"))
        assertEquals("folder-cover", broken.getString("cover"))
        assertFalse(NasMetadata.needsRepair(broken))
        assertFalse(NasMetadata.mergeMissing(broken, real))
    }
    @Test fun goodMetadataNeverReplacedByFailedRetry() {
        val good = obj("artist" to "Artist", "album" to "Album", "title" to "Title")
        assertFalse(NasMetadata.needsRepair(good))
        assertFalse(NasMetadata.mergeMissing(good, obj("artist" to "", "album" to "", "title" to "")))
        assertEquals("Artist", good.getString("artist"))
    }
}
