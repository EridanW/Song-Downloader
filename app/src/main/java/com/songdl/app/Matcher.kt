package com.songdl.app

import java.text.Normalizer
import kotlin.math.abs

/** One YouTube search result. */
data class Cand(val id: String, val title: String, val channel: String, val seconds: Int?)

/**
 * Decides whether a YouTube result really is the Spotify song we are looking for.
 *
 * Two passes: a strict one (title is the song plus at most the artist's name, length within 45 s)
 * and a loose one (extra words and longer music-video intros allowed, but the artist must still
 * match). A skipped song is listed as "not downloaded", which is better than quietly saving a
 * different song (a cover, a remix, a live version, or another artist's track).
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

    /** Versions that are a different recording, unless the Spotify title or artist says so too. */
    private val bad = listOf(
        "live", "remix", "cover", "karaoke", "instrumental", "sped up", "slowed", "reverb", "8d",
        "nightcore", "acoustic", "reprise", "mashup", "tribute", "lofi",
        "tutorial", "lesson", "reaction", "chords", "backing track", "type beat", "1 hour", "10 hours",
    )

    fun norm(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(marks, "")
            .lowercase()
            .replace(nonWord, " ")
            .trim()

    private fun tokens(s: String): List<String> = norm(s).split(' ').filter { it.isNotEmpty() }

    private fun containsPhrase(hay: String, phrase: String) = " $hay ".contains(" $phrase ")

    /** "Official Video | Hopeless Records" -> "Official Video": a label or channel tag after a bar. */
    private fun cut(title: String): String = title.substringBefore(" | ").substringBefore(" // ")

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

    private fun compact(s: String) = norm(s).replace(" ", "")

    /** Everything we need to know about the wanted song, worked out once. */
    private class Want(val track: SpTrack) {
        val core: Set<String>
        val keepNoise: Boolean
        val artistNames: List<String> = track.artist.split(",").map { norm(it) }.filter { it.isNotEmpty() }
        /** Artist words, with "the" dropped and the spelling without spaces (blink182) included. */
        val artistTokens: Set<String>
        val firstArtist: Set<String>
        val firstCompact: String
        val allCompact: List<String>
        val wantedText: String = norm(track.title) + " " + artistNames.joinToString(" ")
        val seconds: Int? = track.durationSec

        init {
            val (c, k) = coreOf(track.title)
            core = c
            keepNoise = k
            val words = artistNames.flatMap { it.split(' ') }.filter { it.isNotEmpty() && it !in stop }
            val comps = artistNames.map { it.replace(" ", "") }
            val noThe = artistNames.map { it.removePrefix("the ").replace(" ", "") }
            artistTokens = (words + comps + noThe).toSet()
            firstArtist = artistNames.firstOrNull()?.split(' ')?.filter { it.isNotEmpty() && it !in stop }?.toSet().orEmpty()
            firstCompact = artistNames.firstOrNull()?.removePrefix("the ")?.replace(" ", "").orEmpty()
            allCompact = noThe.filter { it.isNotEmpty() }
        }
    }

    /** Score if the result is acceptable, otherwise null with the reason in [why]. */
    private class Verdict(val score: Int?, val why: String)

    private fun judge(w: Want, c: Cand, rank: Int, loose: Boolean): Verdict {
        val title = cut(c.title)
        val full = norm(title)
        for (b in bad) {
            if (containsPhrase(full, b) && !containsPhrase(w.wantedText, b)) return Verdict(null, "a different version ($b)")
        }

        val rest = restOf(title, w.keepNoise)
        if (!rest.containsAll(w.core)) return Verdict(null, "the title doesn't contain the song name")
        val extra = rest - w.core - w.artistTokens
        if (!loose && extra.isNotEmpty()) return Verdict(null, "extra words in the title (${extra.take(3).joinToString(" ")})")
        if (loose && extra.size > 7) return Verdict(null, "too many extra words in the title")

        val hay = tokens(title).toSet() + tokens(c.channel)
        val hayCompact = compact(title) + compact(c.channel)
        val artistOk = (w.firstArtist.isNotEmpty() && hay.containsAll(w.firstArtist)) ||
            w.allCompact.any { it.length >= 3 && hayCompact.contains(it) }
        val got = c.seconds
        val diff = if (w.seconds != null && got != null) abs(w.seconds - got) else null

        val maxDiff = if (loose) 75 else 45
        if (diff != null && diff > maxDiff) return Verdict(null, "length is ${diff}s off")
        if (!artistOk && (diff == null || diff > 5)) return Verdict(null, "can't tell it's the right artist")
        // Extra words plus no artist match is how another artist's song of the same name looks.
        if (loose && extra.isNotEmpty() && !artistOk) return Verdict(null, "looks like another artist's song")

        var score = 100 - rank * 3
        if (extra.isEmpty()) score += 20
        if (artistOk) score += 40
        if (diff != null) {
            score += when {
                diff <= 3 -> 40
                diff <= 8 -> 20
                diff <= 20 -> 0
                else -> -30
            }
        }
        if (c.channel.lowercase().endsWith("topic")) score += 10
        return Verdict(score, "ok")
    }

    /**
     * @return the best result that is confidently the same song, or null.
     * @param loose second-chance rules, used only after the strict pass found nothing.
     */
    fun pick(track: SpTrack, cands: List<Cand>, loose: Boolean = false): Cand? {
        val w = Want(track)
        if (w.core.isEmpty()) return null
        var best: Cand? = null
        var bestScore = Int.MIN_VALUE
        for ((rank, c) in cands.withIndex()) {
            val v = judge(w, c, rank, loose)
            val s = v.score ?: continue
            if (s > bestScore) {
                best = c
                bestScore = s
            }
        }
        return best
    }

    /** Why this result was not accepted (for the log). */
    fun why(track: SpTrack, c: Cand): String {
        val w = Want(track)
        if (w.core.isEmpty()) return "the song title is empty"
        return judge(w, c, 0, true).why
    }
}
