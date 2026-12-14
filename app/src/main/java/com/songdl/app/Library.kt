package com.songdl.app

import org.json.JSONObject
import java.io.File

/** What we know about one song. [album] is blank when unknown. */
data class Meta(val artist: String, val title: String, val album: String = "")

/**
 * Where a song goes and what it is called.
 *
 *   Music/songdl/<Artist>/<Album or Playlist>/<Song Title> - <Artist>.mp3
 *   Music/songdl/<Playlist>/<Song Title> - <Artist>.mp3        (playlist or album with several artists)
 *   Music/songdl/<Artist>/Singles/...                          (a single song with no known album)
 *
 * A small JSON index ([Index]) remembers what was saved so the same song is never saved twice.
 */
object Library {
    const val UNKNOWN_ARTIST = "Unknown Artist"
    const val SINGLES = "Singles"

    private val badChars = Regex("""[:*?"<>|\u0000-\u001f]""")
    private val slashes = Regex("""[\\/]""")
    private val spaces = Regex("""\s+""")
    private val artistSplit = Regex("""\s*[,;]\s*|\s+(?:feat\.?|ft\.?|featuring)\s+""", RegexOption.IGNORE_CASE)
    private val featBracket = Regex("""(?i)[(\[]\s*(?:feat\.?|ft\.?|featuring)\b[^)\]]*[)\]]""")
    private val featTail = Regex("""(?i)\s+(?:feat\.?|ft\.?|featuring)\s.*$""")
    private val noiseBracket = Regex(
        """(?i)\s*[(\[][^)\]]*\b(?:official|video|audio|lyrics?|visualizer|mv|hd|hq|4k|remaster(?:ed)?)\b[^)\]]*[)\]]""",
    )
    private val topicTail = Regex("""(?i)\s*-\s*topic$""")
    private val vevoTail = Regex("""(?i)\s*(?:vevo|official)$""")
    private val idTail = Regex(""" \[[A-Za-z0-9_-]{11}]$""")

    /** One safe folder or file-name piece: no slashes or characters Android's storage rejects. */
    fun clean(s: String, max: Int = 80): String =
        s.replace(slashes, "-")
            .replace(badChars, "")
            .replace(spaces, " ")
            .trim()
            .take(max)
            .trim('.', ' ')

    /** yt-dlp prints "NA" for a missing field. */
    fun na(s: String): String? = s.trim().takeUnless { it.isEmpty() || it == "NA" || it == "None" }

    /** "A, B" or "A feat. B" -> "A". (A "&" is kept: "Simon & Garfunkel" is one act.) */
    fun primaryArtist(artists: String): String =
        artists.split(artistSplit).map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()

    private fun artistKey(artists: String) = Matcher.norm(primaryArtist(artists)).removePrefix("the ")

    fun artistDir(artists: String): String = clean(primaryArtist(artists)).ifBlank { UNKNOWN_ARTIST }

    /** "Song Title - Artist Name.ext" */
    fun fileName(m: Meta, ext: String): String {
        val title = clean(m.title, 90).ifBlank { "Untitled" }
        val artist = clean(m.artist, 60)
        val base = if (artist.isBlank()) title else "$title - $artist"
        return "$base.$ext"
    }

    /** Same song = same title (without "feat.") + same main artist + same format. */
    fun key(m: Meta, ext: String): String {
        val title = m.title.replace(featBracket, " ").replace(featTail, "")
        return Matcher.norm(title) + "|" + artistKey(m.artist) + "." + ext.lowercase()
    }

    /** A single song: Artist/Album, or Artist/Singles when the album isn't known. */
    fun dirForSingle(m: Meta): String = artistDir(m.artist) + "/" + clean(m.album).ifBlank { SINGLES }

    /** A playlist or album: Artist/List when every song has the same main artist, otherwise just List. */
    fun dirForList(listName: String, songs: List<Meta>): String {
        val name = clean(listName).ifBlank { "Playlist" }
        val keys = songs.map { artistKey(it.artist) }
        val oneArtist = songs.isNotEmpty() && keys.none { it.isEmpty() } && keys.toSet().size == 1
        return if (oneArtist) artistDir(songs.first().artist) + "/" + name else name
    }

    // ------------------------------------------------------- reading yt-dlp metadata

    fun cleanTitle(t: String): String =
        t.substringBefore(" | ").replace(noiseBracket, "").replace(spaces, " ").trim()

    private fun channelArtist(c: String): String = c.replace(topicTail, "").replace(vevoTail, "").trim()

    /**
     * Artist, title and album for a YouTube download. YouTube Music uploads carry real artist/track/
     * album fields; for ordinary videos we read "Artist - Title" from the video title, and fall back
     * to the channel name.
     */
    fun fromYoutube(artist: String, track: String, album: String, title: String, channel: String): Meta {
        val a = na(artist)
        val tr = na(track)
        val al = na(album).orEmpty()
        val ti = na(title).orEmpty()
        val ch = na(channel).orEmpty()
        if (a != null) return Meta(a, cleanTitle(tr ?: ti), al)
        if (tr != null) return Meta(channelArtist(ch), cleanTitle(tr), al)
        val t = cleanTitle(ti)
        val dash = t.indexOf(" - ")
        if (dash in 1..60 && dash + 3 < t.length) {
            return Meta(t.substring(0, dash).trim(), t.substring(dash + 3).trim(), al)
        }
        return Meta(channelArtist(ch), t, al)
    }

    /** Last resort, from a temporary file name like "Artist - Title [abcdefghijk].mp3". */
    fun fromFileName(fileName: String): Meta {
        val base = fileName.substringBeforeLast('.').replace(idTail, "").trim()
        val dash = base.indexOf(" - ")
        if (dash in 1..60 && dash + 3 < base.length) {
            return Meta(base.substring(0, dash).trim(), base.substring(dash + 3).trim())
        }
        return Meta("", base)
    }

    // ------------------------------------------------------------- the JSON index

    class Entry(val dir: String, val file: String, val title: String, val artist: String, val album: String)

    /**
     * What has been saved, keyed by [key]. Kept in the app's private folder as library.json, so it
     * only ever says what *this app* saved. Pass null for [store] to keep it in memory only.
     */
    class Index(private val store: File?) {
        private val map = LinkedHashMap<String, Entry>()

        init {
            val f = store
            if (f != null && f.exists()) {
                try {
                    val songs = JSONObject(f.readText()).optJSONObject("songs")
                    if (songs != null) {
                        val keys = songs.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val o = songs.optJSONObject(k) ?: continue
                            map[k] = Entry(
                                o.optString("dir"), o.optString("file"),
                                o.optString("title"), o.optString("artist"), o.optString("album"),
                            )
                        }
                    }
                } catch (e: Exception) {
                    // A damaged index is not worth failing for: keep a copy and start fresh.
                    runCatching { f.renameTo(File(f.path + ".bad")) }
                    map.clear()
                }
            }
        }

        @Synchronized fun get(key: String): Entry? = map[key]

        @Synchronized fun size(): Int = map.size

        @Synchronized fun remove(key: String) {
            if (map.remove(key) != null) save()
        }

        @Synchronized fun put(key: String, e: Entry) {
            map[key] = e
            save()
        }

        private fun save() {
            val f = store ?: return
            try {
                val songs = JSONObject()
                for ((k, e) in map) {
                    val o = JSONObject()
                    o.put("dir", e.dir)
                    o.put("file", e.file)
                    o.put("title", e.title)
                    o.put("artist", e.artist)
                    o.put("album", e.album)
                    songs.put(k, o)
                }
                val root = JSONObject()
                root.put("version", 1)
                root.put("songs", songs)
                val tmp = File(f.path + ".tmp")
                tmp.writeText(root.toString(1))
                if (!tmp.renameTo(f)) {
                    f.writeText(tmp.readText())
                    tmp.delete()
                }
            } catch (e: Exception) {
                // The index only speeds up duplicate checks; the file check in Storage still protects.
            }
        }
    }
}
