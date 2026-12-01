package pl.mytify.mytify

import org.json.JSONObject

/** Re-read actual file tags; never overwrite good tags or user edits. */
internal object NasMetadata {
    private val artistMissing = setOf("", "<unknown>", "unknown artist", "nieznany artysta", "unknown")
    private val albumMissing = setOf("", "<unknown>", "unknown album", "nieznany album", "unknown")
    private fun missing(raw: JSONObject, field: String): Boolean =
        raw.isNull(field) || raw.optString(field).trim().lowercase(java.util.Locale.ROOT) in
            (if (field == "album") albumMissing else artistMissing)

    fun needsRepair(raw: JSONObject): Boolean = missing(raw, "artist") || missing(raw, "album")

    fun mergeMissing(raw: JSONObject, read: JSONObject): Boolean {
        var changed = false
        fun put(key: String, value: Any) { raw.put(key, value); changed = true }
        for (field in listOf("artist", "album", "albumArtist")) {
            if (missing(raw, field) && !missing(read, field)) put(field, read.getString(field))
        }
        val stem = raw.optString("fileName").substringBeforeLast('.')
        val title = raw.optString("title")
        val better = read.optString("title").trim()
        if ((title.isBlank() || title == stem) && better.isNotBlank() && better != title && better != stem) put("title", better)
        for (field in listOf("durationMs", "trackNumber", "discNumber", "sampleRate", "bitDepth")) {
            if (raw.optLong(field) <= 0 && read.optLong(field) > 0) put(field, read.optLong(field))
        }
        if (raw.isNull("cover") || raw.optString("cover").isBlank()) {
            val cover = read.optString("cover")
            if (!read.isNull("cover") && cover.isNotBlank()) put("cover", cover)
        }
        return changed
    }
}
