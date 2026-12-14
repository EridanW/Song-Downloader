package com.songdl.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class SpTrack(val artist: String, val title: String, val durationSec: Int? = null, val album: String = "")

data class SpList(val name: String, val tracks: List<SpTrack>, val isList: Boolean)

/**
 * Spotify never lets apps download its audio. Like spotDL, songdl only reads the *list of
 * songs* from a Spotify link, then finds each one on YouTube Music (see Engine).
 *
 * Two ways to read the list:
 *  1. With free Spotify developer keys (Client ID + secret): official API, any playlist size.
 *  2. Without keys: the public "embed" page, which shows roughly the first 100 songs.
 */
object Spotify {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    private val linkRe = Regex(
        """(?:open\.spotify\.com/(?:intl-[a-zA-Z-]+/)?(?:embed/)?|spotify:)(track|album|playlist|artist)[/:]([A-Za-z0-9]{10,30})""",
    )

    fun resolve(rawLink: String, clientId: String, clientSecret: String): SpList {
        var link = rawLink.trim()
        if (link.contains("spotify.link")) link = followRedirect(link)
        val m = linkRe.find(link)
            ?: throw IOException("Couldn't read this Spotify link. Use the full open.spotify.com link.")
        val type = m.groupValues[1]
        val id = m.groupValues[2]
        if (type == "artist") {
            throw IOException("Artist links aren't supported. Use a song, album or playlist link.")
        }

        var apiProblem: String? = null
        if (clientId.isNotBlank() && clientSecret.isNotBlank()) {
            try {
                return viaApi(type, id, clientId.trim(), clientSecret.trim())
            } catch (e: Exception) {
                apiProblem = e.message
            }
        }
        try {
            return viaEmbed(type, id)
        } catch (e: Exception) {
            val extra = if (apiProblem != null) " (Spotify keys didn't work: $apiProblem)" else ""
            throw IOException(
                (e.message ?: "Couldn't read the Spotify page") + extra +
                    ". Try adding free Spotify keys under 'Spotify setup'.",
            )
        }
    }

    // ------------------------------------------------------------------ HTTP

    private fun http(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
    ): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15000
            c.readTimeout = 25000
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", UA)
            for ((k, v) in headers) c.setRequestProperty(k, v)
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("HTTP $code " + text.take(160))
            return text
        } finally {
            c.disconnect()
        }
    }

    private fun followRedirect(link: String): String {
        val c = URL(link).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = true
            c.connectTimeout = 15000
            c.readTimeout = 15000
            c.setRequestProperty("User-Agent", UA)
            c.responseCode
            return c.url.toString()
        } finally {
            c.disconnect()
        }
    }

    // ------------------------------------------------------------ official API

    private fun token(id: String, secret: String): String {
        val basic = Base64.encodeToString("$id:$secret".toByteArray(), Base64.NO_WRAP)
        val r = http(
            "https://accounts.spotify.com/api/token",
            "POST",
            mapOf("Authorization" to "Basic $basic", "Content-Type" to "application/x-www-form-urlencoded"),
            "grant_type=client_credentials",
        )
        return JSONObject(r).getString("access_token")
    }

    private fun artistsOf(t: JSONObject): String {
        val arr = t.optJSONArray("artists") ?: return ""
        val names = ArrayList<String>()
        for (i in 0 until arr.length()) names.add(arr.getJSONObject(i).optString("name"))
        return names.filter { it.isNotBlank() }.joinToString(", ")
    }

    /** Spotify gives milliseconds; the embed page may give either. Anything odd is ignored. */
    private fun secondsFrom(raw: Long): Int? {
        if (raw <= 0L) return null
        val seconds = if (raw >= 10_000L) raw / 1000L else raw
        return if (seconds in 20L..3600L) seconds.toInt() else null
    }

    private fun trackOf(t: JSONObject, albumName: String? = null): SpTrack =
        SpTrack(
            artistsOf(t), t.optString("name"), secondsFrom(t.optLong("duration_ms", 0L)),
            albumName ?: t.optJSONObject("album")?.optString("name").orEmpty(),
        )

    private fun viaApi(type: String, id: String, clientId: String, clientSecret: String): SpList {
        val headers = mapOf("Authorization" to "Bearer " + token(clientId, clientSecret))
        fun get(url: String) = JSONObject(http(url, headers = headers))

        return when (type) {
            "track" -> {
                val t = get("https://api.spotify.com/v1/tracks/$id")
                SpList(t.optString("name"), listOf(trackOf(t)), false)
            }
            "album" -> {
                val a = get("https://api.spotify.com/v1/albums/$id")
                val out = ArrayList<SpTrack>()
                var page: JSONObject? = a.getJSONObject("tracks")
                while (page != null) {
                    val items = page.getJSONArray("items")
                    for (i in 0 until items.length()) out.add(trackOf(items.getJSONObject(i), a.optString("name")))
                    page = if (page.isNull("next")) null else get(page.getString("next"))
                }
                SpList(a.optString("name"), out, true)
            }
            else -> {
                val name = get("https://api.spotify.com/v1/playlists/$id?fields=name").optString("name")
                val out = ArrayList<SpTrack>()
                var page: JSONObject? = get("https://api.spotify.com/v1/playlists/$id/tracks?limit=100")
                while (page != null) {
                    val items = page.getJSONArray("items")
                    for (i in 0 until items.length()) {
                        val item = items.getJSONObject(i)
                        if (item.isNull("track")) continue
                        val t = item.getJSONObject("track")
                        if (t.optString("name").isNotBlank()) out.add(trackOf(t))
                    }
                    page = if (page.isNull("next")) null else get(page.getString("next"))
                }
                SpList(name, out, true)
            }
        }
    }

    // --------------------------------------------------------------- embed page

    private fun viaEmbed(type: String, id: String): SpList {
        val html = http("https://open.spotify.com/embed/$type/$id", headers = mapOf("Accept-Language" to "en"))
        val m = Regex("""<script id="__NEXT_DATA__" type="application/json">(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .find(html) ?: throw IOException("Spotify didn't return the song list")
        val root = JSONObject(m.groupValues[1])

        val holder = findObjectWithKey(root, "trackList")
        if (holder != null) {
            val list = holder.getJSONArray("trackList")
            val tracks = ArrayList<SpTrack>()
            for (i in 0 until list.length()) {
                val t = list.optJSONObject(i) ?: continue
                val title = t.optString("title")
                if (title.isBlank()) continue
                val artist = t.optString("subtitle").replace(' ', ' ').trim()
                tracks.add(SpTrack(artist, title, secondsFrom(t.optLong("duration", 0L))))
            }
            val name = holder.optString("name").ifBlank { holder.optString("title") }
            if (tracks.isEmpty()) throw IOException("The Spotify list was empty")
            return SpList(name.ifBlank { "Spotify playlist" }, tracks, type != "track")
        }

        // A single song
        val entity = root.optJSONObject("props")?.optJSONObject("pageProps")
            ?.optJSONObject("state")?.optJSONObject("data")?.optJSONObject("entity")
            ?: findObjectWithKey(root, "artists")
            ?: throw IOException("Couldn't find the song in Spotify's page")
        val title = entity.optString("name").ifBlank { entity.optString("title") }
        var artist = artistsOf(entity)
        if (artist.isBlank()) artist = entity.optString("subtitle").replace(' ', ' ').trim()
        if (title.isBlank()) throw IOException("Couldn't read the song name")
        val album = entity.optJSONObject("album")?.optString("name").orEmpty()
        return SpList(title, listOf(SpTrack(artist, title, null, album)), false)
    }

    /** Depth-first search for the first JSON object that has [key]. */
    private fun findObjectWithKey(node: Any?, key: String): JSONObject? {
        when (node) {
            is JSONObject -> {
                if (node.has(key)) return node
                val keys = node.keys()
                while (keys.hasNext()) {
                    val found = findObjectWithKey(node.opt(keys.next()), key)
                    if (found != null) return found
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val found = findObjectWithKey(node.opt(i), key)
                    if (found != null) return found
                }
            }
        }
        return null
    }
}
