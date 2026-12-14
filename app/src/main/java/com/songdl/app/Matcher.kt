package com.songdl.app

import java.text.Normalizer
import kotlin.math.abs

/** One YouTube search result. */
data class Cand(val id: String, val title: String, val channel: String, val seconds: Int?)

/**
 * Decides whether a YouTube result really is the Spotify song we are looking for.
 * It is deliberately strict: a skipped song is listed as "not downloaded", which is better than
 * quietly saving a different song (a cover, a remix, a live version, or another artist's track).
 */
object Matcher {
    private val brackets = Regex("""\([^)]*\)|\[[^\]]*]""")
    private val featSplit = Regex("""(?i)\s+(?:feat\.?|ft\.?|featuring)\s+""")
    private val marks = Regex("""\p{Mn}+""")
    private val nonWord = Regex("""[^\p{L}\p{N}]+""")

    private val stop = setOf("and", "the", "a", "an", "of")
    private val noise = setOf(
        "official", "audio", "video", "lyrics", "lyric", "music", "hd", "hq", "4k", "topic", "visualizer",
        "mv", "explicit", "remastered", "remaster", "feat", "ft", "featuring", "full", "song", "clip", "version",
    )

    /** Versions that are a different recording, unless the Spotify title says so too. */
    private val bad = listOf(
        "live", "remix", "cover", "karaoke", "instrumental", "sped up", "slowed", "reverb", "8d",
        "nightcore", "acoustic", "reprise", "mashup", "tribute", "lofi",
    )

    fun norm(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(marks, "")
            .lowercase()
            .replace(nonWord, " ")
            .trim()

    private fun tokens(s: String): List<String> = norm(s).split(' ').filter { it.isNotEmpty() }

    private fun containsPhrase(hay: String, phrase: String) = " $hay ".contains(" $phrase ")

    /** The words that identify the song title, without "(feat. X)", "- Remastered 2011", etc. */
    private fun coreOf(title: String): Pair<Set<String>, Boolean> {
        var t = title.replace(brackets, " ")
        t = t.split(featSplit)[0]
        t = t.substringBefore(" - ")
        val cleaned = tokens(t).filter { it !in stop && it !in noise }.toSet()
        if (cleaned.isNotEmpty()) return Pair(cleaned, false)
        // A title made only of filler words (the song "Music", "Video Games" minus a word...): keep them.
        return Pair(tokens(title).filter { it !in stop }.toSet(), true)
    }

    private fun restOf(title: String, keepNoise: Boolean): Set<String> =
        tokens(title.replace(brackets, " ")).filter { it !in stop && (keepNoise || it !in noise) }.toSet()

    /** @return the best result that is confidently the same song, or null. */
    fun pick(track: SpTrack, cands: List<Cand>): Cand? {
        val (core, keepNoise) = coreOf(track.title)
        if (core.isEmpty()) return null
        val artistNames = track.artist.split(",").map { norm(it) }.filter { it.isNotEmpty() }
        val artistTokens = artistNames.flatMap { it.split(' ') }.toSet()
        val firstArtist = artistNames.firstOrNull()?.split(' ')?.toSet().orEmpty()
        val fullTitle = norm(track.title)
        val wanted = track.durationSec

        var best: Cand? = null
        var bestScore = Int.MIN_VALUE
        for ((rank, c) in cands.withIndex()) {
            val full = norm(c.title)
            if (bad.any { containsPhrase(full, it) && !containsPhrase(fullTitle, it) }) continue

            // The title must be the song's title, plus at most the artist names.
            val rest = restOf(c.title, keepNoise)
            if (!rest.containsAll(core)) continue
            if (!artistTokens.containsAll(rest - core)) continue

            val seen = tokens(c.title).toSet() + tokens(c.channel)
            val artistOk = firstArtist.isNotEmpty() && seen.containsAll(firstArtist)
            val got = c.seconds
            val diff = if (wanted != null && got != null) abs(wanted - got) else null

            if (diff != null && diff > 45) continue            // loops, long mixes, other edits
            if (!artistOk && (diff == null || diff > 5)) continue // can't tell it's the right artist

            var score = 100 - rank * 3
            if (rest == core) score += 20
            if (artistOk) score += 40
            if (diff != null) {
                score += when {
                    diff <= 3 -> 40
                    diff <= 8 -> 20
                    diff <= 20 -> 0
                    else -> -30
                }
            }
            if (score > bestScore) {
                best = c
                bestScore = score
            }
        }
        return best
    }
}
