package pl.mytify.mytify

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Explicit per-track lookup. No background requests or file uploads. */
internal object LyricsLookup {
    private val client=OkHttpClient.Builder().callTimeout(12,TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    fun find(track:JSONObject):JSONObject?{
        val title=track.optString("title").trim()
        val artist=track.optString("artist").trim()
        val album=track.optString("album").trim()
        val ms=track.optLong("durationMs")
        require(title.isNotEmpty() && artist.isNotEmpty() && listOf(title,artist,album).all{it.length<=1024} && ms in 1000L..86400000L){"Incomplete track metadata"}
        val url="https://lrclib.net/api/get".toHttpUrl().newBuilder()
            .addQueryParameter("track_name",title).addQueryParameter("artist_name",artist)
            .addQueryParameter("album_name",album).addQueryParameter("duration",kotlin.math.round(ms/1000.0).toLong().toString()).build()
        val request=Request.Builder().url(url).header("User-Agent","Mytify/0.30 (+https://github.com/m6a6t6i-hue/Mytify)").build()
        client.newCall(request).execute().use{response->
            if(response.code==404)return null
            check(response.isSuccessful){"LRCLIB HTTP "+response.code}
            val body=response.body ?: return null
            val v=JSONObject(String(readLimited(body.byteStream(),1048576),Charsets.UTF_8))
            if(!v.optString("trackName").trim().equals(title,true) || !v.optString("artistName").trim().equals(artist,true) ||
                (album.isNotEmpty() && !v.optString("albumName").trim().equals(album,true)))return null
            val duration=v.optDouble("duration",Double.NaN)
            if(!duration.isFinite() || kotlin.math.abs(duration-ms/1000.0)>3.0)return null
            for(key in listOf("syncedLyrics","plainLyrics")){
                if(v.isNull(key))continue
                val text=v.optString(key)
                if(text.isNotBlank() && text.length<=262144)return obj("text" to text,"source" to "lrclib")
            }
            return null
        }
    }
}
