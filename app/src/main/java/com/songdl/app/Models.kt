package com.songdl.app

enum class AudioFormat(
    val label: String,
    val ext: String,
    val lossless: Boolean,
    val embedArt: Boolean,
) {
    MP3("MP3", "mp3", false, true),
    M4A("M4A", "m4a", false, true),
    OPUS("Opus", "opus", false, false),
    FLAC("FLAC", "flac", true, false),
}

enum class Quality(val label: String, val kbps: Int) {
    BEST("Best", 320),
    HIGH("High", 256),
    MEDIUM("Medium", 192),
    LOW("Low", 128),
}

enum class LinkKind { SPOTIFY, YOUTUBE, SEARCH }

data class UiState(
    val ready: Boolean = false,
    val busyNote: String = "Preparing the downloader...",
    val updating: Boolean = false,
    val running: Boolean = false,
    val progress: Float = 0f,
    val indeterminate: Boolean = false,
    val status: String = "Ready. Paste a link above and press Download.",
    val now: String = "",
    val saved: Int = 0,
    val isError: Boolean = false,
    val log: List<String> = emptyList(),
    val version: String = "",
    /** Songs that were skipped or failed, so the screen can list them. */
    val failedSongs: List<String> = emptyList(),
    /** Stack trace of the last time the app crashed (empty if it didn't). */
    val lastCrash: String = "",
)

object Links {
    private val urlRe = Regex("""https?://[^\s<>"']+""")

    /**
     * Turns whatever the user pasted or shared into a clean list: one entry per link,
     * or one entry per line when a line is a plain song name.
     */
    fun parseInput(text: String): List<String> {
        val out = ArrayList<String>()
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val urls = urlRe.findAll(line).map { it.value.trimEnd(',', '.', ')', ']', ';') }.toList()
            if (urls.isNotEmpty()) out.addAll(urls) else out.add(line)
        }
        return out.distinct()
    }

    /**
     * For text that was shared or pasted from another app ("Check this out\nhttps://..."):
     * if it contains any links, keep only the links, not the chatter around them.
     */
    fun fromShared(text: String): List<String> {
        val urls = urlRe.findAll(text).map { it.value.trimEnd(',', '.', ')', ']', ';') }.toList().distinct()
        return if (urls.isNotEmpty()) urls else parseInput(text)
    }

    fun classify(item: String): LinkKind {
        val s = item.trim()
        if (s.startsWith("spotify:", ignoreCase = true)) return LinkKind.SPOTIFY
        if (s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)) {
            val host = runCatching { java.net.URI(s).host }.getOrNull()?.lowercase() ?: ""
            val isSpotify = host == "spotify.link" || host.endsWith("spotify.com") ||
                s.contains("open.spotify.com/", ignoreCase = true)
            return if (isSpotify) LinkKind.SPOTIFY else LinkKind.YOUTUBE
        }
        return LinkKind.SEARCH
    }

    /** Safe for use as a file or folder name on any Android storage. */
    fun sanitize(name: String): String {
        val cleaned = name
            .replace(Regex("""[\\/]"""), "-")
            .replace(Regex("""[:*?"<>|\u0000-\u001f]"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(100)
            .trimEnd('.', ' ')
        return cleaned.ifBlank { "track" }
    }
}
