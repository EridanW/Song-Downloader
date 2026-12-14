package com.songdl.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Runs the downloads. One job at a time. The screen and the notification both just read [ui].
 *
 * How a song gets from a link to your Music folder:
 *   1. yt-dlp (bundled) downloads the audio into a temporary folder and converts it with ffmpeg.
 *   2. Each finished file is named "Title - Artist", sorted into Music/songdl/<Artist>/<Album or Playlist>
 *      (see Library for the rules and Storage for saving) and the temporary copy deleted.
 * Spotify links are first turned into a list of "Artist - Title", and each one is searched on
 * YouTube Music (the same idea spotDL uses).
 */
object Engine {
    var ui by mutableStateOf(UiState())
        private set

    private val lock = Any()
    private fun update(block: (UiState) -> UiState) {
        synchronized(lock) { ui = block(ui) }
    }

    fun say(message: String, error: Boolean = false) = update { it.copy(status = message, isError = error) }

    // ------------------------------------------------------------ errors and reports

    private fun crashFile(ctx: Context) = File(ctx.filesDir, "crash.txt")

    /** Called from the app-wide crash handler, so the error survives the app closing. */
    fun recordCrash(ctx: Context, e: Throwable) {
        runCatching { crashFile(ctx).writeText(e.stackTraceToString().take(8000)) }
    }

    fun dismissCrash(ctx: Context) {
        runCatching { crashFile(ctx).delete() }
        update { it.copy(lastCrash = "") }
    }

    /** Everything useful for a bug report, as plain text for the clipboard. */
    fun report(ctx: Context): String {
        val s = ui
        val appVersion = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }
            .getOrNull() ?: "?"
        return buildString {
            appendLine("songdl $appVersion")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("yt-dlp: " + s.version.ifBlank { "unknown" })
            appendLine("Status: " + s.status)
            appendLine("Songs saved: " + s.saved)
            if (s.failedSongs.isNotEmpty()) {
                appendLine()
                appendLine("Not downloaded (${s.failedSongs.size}):")
                for (song in s.failedSongs) appendLine(" - $song")
            }
            if (s.lastCrash.isNotBlank()) {
                appendLine()
                appendLine("Last app crash:")
                appendLine(s.lastCrash)
            }
            appendLine()
            appendLine("---- log ----")
            for (line in s.log) appendLine(line)
        }
    }

    // ---------------------------------------------------------------- start-up

    fun init(app: Application) {
        val crash = runCatching { crashFile(app).takeIf { it.exists() }?.readText() }.getOrNull().orEmpty()
        if (crash.isNotBlank()) update { it.copy(lastCrash = crash) }
        Thread {
            try {
                YoutubeDL.init(app)
                FFmpeg.init(app)
            } catch (t: Throwable) {
                update { it.copy(busyNote = "Couldn't start the downloader: ${t.message}", isError = true) }
                return@Thread
            }
            val version = runCatching { YoutubeDL.version(app) }.getOrNull().orEmpty()
            update { it.copy(ready = true, busyNote = "", version = version) }
            maybeAutoUpdate(app)
        }.start()
    }

    private fun prefs(app: Context) = app.getSharedPreferences("songdl", Context.MODE_PRIVATE)

    /** YouTube changes often, so refresh yt-dlp about once a day. */
    private fun maybeAutoUpdate(app: Application) {
        val last = prefs(app).getLong("lastUpdate", 0L)
        if (System.currentTimeMillis() - last < 24L * 60 * 60 * 1000) return
        updateDownloader(app, auto = true)
    }

    fun updateDownloader(app: Application, auto: Boolean = false) {
        val cur = ui
        if (!cur.ready || cur.running || cur.updating) return
        update { it.copy(updating = true, busyNote = "Updating the downloader...") }
        Thread {
            val message = try {
                YoutubeDL.updateYoutubeDL(app)
                prefs(app).edit().putLong("lastUpdate", System.currentTimeMillis()).apply()
                val version = runCatching { YoutubeDL.version(app) }.getOrNull().orEmpty()
                update { it.copy(version = version) }
                "Downloader is up to date ($version)."
            } catch (t: Throwable) {
                "Couldn't update the downloader: ${t.message}"
            }
            update { it.copy(updating = false, busyNote = "", status = if (auto) it.status else message) }
            log(message)
        }.start()
    }

    // --------------------------------------------------------------- job state

    private val worker = Executors.newSingleThreadExecutor()

    @Volatile private var cancelled = false
    @Volatile private var currentProcess: String? = null
    private val logBuf = ArrayDeque<String>()

    private lateinit var app: Application
    private lateinit var jobDir: File
    private lateinit var fmt: AudioFormat
    private lateinit var qual: Quality

    @Volatile private var totalUnits = 1.0
    @Volatile private var unitsDone = 0.0
    @Volatile private var curItem = 0
    @Volatile private var curTot = 0
    @Volatile private var curPct = 0f
    @Volatile private var saved = 0
    @Volatile private var skipped = 0
    @Volatile private var hadErrors = false
    private val failedSongs = ArrayList<String>()

    /** A finished download waiting in the temporary folder, and what we know about the song. */
    private class Rec(val file: File, val meta: Meta, val playlist: String?)

    private val records = ArrayList<Rec>()
    @Volatile private var spotifyMeta: Meta? = null
    private lateinit var index: Library.Index

    fun start(application: Application, text: String, format: AudioFormat, quality: Quality) {
        val cur = ui
        if (cur.running || !cur.ready || cur.updating) return
        val items = Links.parseInput(text)
        if (items.isEmpty()) {
            say("Paste at least one link or song name first.", true)
            return
        }
        app = application
        fmt = format
        qual = quality
        cancelled = false
        saved = 0
        skipped = 0
        hadErrors = false
        synchronized(records) { records.clear() }
        spotifyMeta = null
        index = Library.Index(File(application.filesDir, "library.json"))
        synchronized(logBuf) { logBuf.clear() }
        synchronized(failedSongs) { failedSongs.clear() }
        update {
            it.copy(
                running = true, indeterminate = true, progress = 0f, status = "Starting...",
                now = "", isError = false, saved = 0, log = emptyList(), failedSongs = emptyList(),
            )
        }
        ContextCompat.startForegroundService(application, Intent(application, DownloadService::class.java))
        worker.execute { runJob(items) }
    }

    fun cancel() {
        if (!ui.running) return
        cancelled = true
        update { it.copy(status = "Cancelling...") }
        val pid = currentProcess
        if (pid != null) {
            Thread { runCatching { YoutubeDL.destroyProcessById(pid) } }.start()
        }
    }

    // ------------------------------------------------------------------ the job

    private fun runJob(items: List<String>) {
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "songdl:download")
        wakeLock.setReferenceCounted(false)
        wakeLock.acquire(6L * 60 * 60 * 1000)
        jobDir = File(app.cacheDir, "job-" + System.currentTimeMillis())
        jobDir.mkdirs()
        try {
            totalUnits = items.size.toDouble()
            unitsDone = 0.0
            for (item in items) {
                if (cancelled) break
                when (Links.classify(item)) {
                    LinkKind.SPOTIFY -> doSpotify(item)
                    LinkKind.YOUTUBE -> {
                        doYoutube(item)
                        unitsDone += 1.0
                    }
                    LinkKind.SEARCH -> {
                        doSearch(item)
                        unitsDone += 1.0
                    }
                }
            }
        } catch (t: Throwable) {
            hadErrors = true
            log("Unexpected error: ${t.message}")
        } finally {
            runCatching { jobDir.deleteRecursively() }
            if (wakeLock.isHeld) wakeLock.release()
            finishJob()
        }
    }

    private fun doYoutube(url: String) {
        update { it.copy(status = "Fetching info...", indeterminate = true, now = url) }
        resetCurrent()
        val template = jobDir.path + "/%(artist,uploader).60s - %(title).100s [%(id)s].%(ext)s"
        // A YouTube "Mix" (list=RD...) never ends, so for those only take the one video.
        val oneVideoOnly = Regex("[?&]list=RD").containsMatchIn(url) && url.contains("v=")
        val recs = download(listOf(url), template, single = false, noPlaylist = oneVideoOnly)
        placeYoutube(recs, single = false)
        if (recs.isEmpty() && !cancelled) {
            hadErrors = true
            log("Nothing could be downloaded from: $url")
        }
    }

    private fun doSearch(query: String) {
        update { it.copy(status = "Searching YouTube Music...", indeterminate = true, now = query) }
        resetCurrent()
        val template = jobDir.path + "/%(artist,uploader).60s - %(title).100s [%(id)s].%(ext)s"
        val recs = download(searchTargets(query), template, single = true, noPlaylist = false)
        placeYoutube(recs, single = true)
        if (recs.isEmpty() && !cancelled) {
            hadErrors = true
            log("No result for: $query")
        }
    }

    private fun doSpotify(link: String) {
        update { it.copy(status = "Reading the Spotify link...", indeterminate = true, now = link) }
        val p = prefs(app)
        val list = try {
            Spotify.resolve(link, p.getString("sp_id", "").orEmpty(), p.getString("sp_secret", "").orEmpty())
        } catch (t: Throwable) {
            hadErrors = true
            log("Spotify: ${t.message}")
            unitsDone += 1.0
            return
        }
        if (list.tracks.isEmpty()) {
            hadErrors = true
            log("That Spotify link has no songs.")
            unitsDone += 1.0
            return
        }
        totalUnits += (list.tracks.size - 1).toDouble()
        val total = list.tracks.size
        val metas = list.tracks.map { Meta(it.artist, it.title, it.album) }
        // One artist -> Artist/Playlist. Several artists -> Playlist. A single song -> Artist/Album.
        val listDir = if (list.isList) Library.dirForList(list.name, metas) else null
        val template = jobDir.path + "/%(id)s.%(ext)s"

        for ((i, t) in list.tracks.withIndex()) {
            if (cancelled) return
            val label = if (t.artist.isBlank()) t.title else t.title + " - " + t.artist
            update { it.copy(now = "Song ${i + 1} of $total: $label") }
            resetCurrent()
            pushProgress()

            val meta = metas[i]
            val dir = listDir ?: Library.dirForSingle(meta)

            // Already saved earlier (anywhere in the library)? Then skip the search and download.
            if (alreadyHave(meta, dir)) {
                skipped++
                log("Already in your library: $label")
                unitsDone += 1.0
                pushProgress()
                continue
            }

            val match = matchOnYoutube(t, label)
            if (cancelled) return
            if (match == null) {
                failSong(label, "no confident match on YouTube, skipped so a wrong song isn't saved")
            } else {
                val url = "https://www.youtube.com/watch?v=" + match.id
                spotifyMeta = meta
                val recs = try {
                    download(listOf(url), template, single = false, noPlaylist = true)
                } finally {
                    spotifyMeta = null
                }
                for (r in recs) place(r, dir)
                if (recs.isEmpty() && !cancelled) failSong(label, "the download failed")
            }
            unitsDone += 1.0
            pushProgress()
        }
    }

    // ------------------------------------------------------- naming and sorting

    /** True if this song is already in Music/songdl, either per the JSON index or at its exact path. */
    private fun alreadyHave(meta: Meta, dir: String): Boolean {
        val ext = fmt.ext
        val key = Library.key(meta, ext)
        val old = index.get(key)
        if (old != null) {
            if (Storage.exists(app, old.dir, old.file)) return true
            index.remove(key) // the file was deleted since, so download it again
        }
        return Storage.exists(app, dir, Library.fileName(meta, ext))
    }

    /**
     * Saves one finished song as Music/songdl/[dir]/Title - Artist.ext and notes it in the index.
     * A song that is already in the library is not saved a second time.
     */
    private fun place(r: Rec, dir: String) {
        val ext = r.file.extension.lowercase()
        val name = Library.fileName(r.meta, ext)
        val key = Library.key(r.meta, ext)
        try {
            if (r.meta.title.isNotBlank() && alreadyHave(r.meta, dir)) {
                skipped++
                log("Already in your library: $name")
                return
            }
            val isNew = Storage.saveToMusic(app, r.file, dir, name)
            index.put(key, Library.Entry(dir, name, r.meta.title, r.meta.artist, r.meta.album))
            if (isNew) {
                saved++
                val count = saved
                update { it.copy(saved = count, now = "Saved: $dir/$name") }
            } else {
                skipped++
            }
        } catch (t: Throwable) {
            hadErrors = true
            log("Couldn't save $name: ${t.message}")
        } finally {
            r.file.delete()
        }
    }

    /**
     * Sorts finished YouTube downloads: a playlist goes to Artist/Playlist (one artist) or Playlist
     * (several artists); a single video goes to Artist/Album (or Artist/Singles).
     * A playlist is sorted once it has finished, because the artists must all be known first.
     */
    private fun placeYoutube(recs: List<Rec>, single: Boolean) {
        if (recs.isEmpty()) return
        val lists = if (single) emptyMap() else recs.filter { it.playlist != null }.groupBy { it.playlist.orEmpty() }
        for ((name, group) in lists) {
            val dir = Library.dirForList(name, group.map { it.meta })
            for (r in group) place(r, dir)
        }
        for (r in recs) {
            if (single || r.playlist == null) place(r, Library.dirForSingle(r.meta))
        }
    }

    private fun failSong(label: String, why: String) {
        hadErrors = true
        synchronized(failedSongs) { failedSongs.add(label) }
        val snapshot = synchronized(failedSongs) { failedSongs.toList() }
        update { it.copy(failedSongs = snapshot) }
        log("NOT DOWNLOADED: $label ($why)")
    }

    /**
     * Finds the YouTube video that really is this Spotify song. Tries a few searches, and only
     * accepts a result whose title, artist and length fit (see Matcher). Returns null otherwise.
     */
    private fun matchOnYoutube(t: SpTrack, label: String): Cand? {
        val base = (t.artist + " " + t.title).trim()
        val queries = listOf("$base topic", "$base official audio", base)
        val seen = LinkedHashMap<String, Cand>()
        for (q in queries) {
            if (cancelled) return null
            val cands = searchCandidates(q)
            for (c in cands) seen.putIfAbsent(c.id, c)
            val picked = Matcher.pick(t, cands)
            if (picked != null) return picked
        }
        // Second chance: looser rules over everything the searches found.
        val all = seen.values.toList()
        val loose = Matcher.pick(t, all, loose = true)
        if (loose != null) {
            log("Loose match: $label -> ${loose.title} (${loose.channel})")
            return loose
        }
        // Say what was seen and why each result was refused, so the copied log explains the skip.
        if (all.isEmpty()) {
            log("  YouTube search returned nothing for: $label")
        } else {
            for (c in all.take(4)) {
                log("  saw: ${c.title} | ${c.channel} | ${c.seconds ?: "?"}s -> ${Matcher.why(t, c)}")
            }
        }
        return null
    }

    /** Lists the top 5 YouTube results for a search without downloading anything. */
    private fun searchCandidates(query: String): List<Cand> {
        val found = java.util.Collections.synchronizedList(ArrayList<Cand>())
        val pid = "songdl-s-" + System.nanoTime()
        currentProcess = pid
        val req = YoutubeDLRequest("ytsearch5:$query")
        req.addOption("--flat-playlist")
        req.addOption("--no-warnings")
        req.addOption("--print", "SONGDL_C\t%(id)s\t%(title)s\t%(channel,uploader)s\t%(duration)s")
        try {
            YoutubeDL.execute(req, pid) { _, _, line ->
                val clean = line.trimEnd('\r', '\n')
                if (clean.startsWith("SONGDL_C\t")) {
                    val p = clean.split("\t")
                    if (p.size >= 5 && p[1].isNotBlank()) {
                        val channel = if (p[3] == "NA") "" else p[3]
                        val secs = p[4].trim().toDoubleOrNull()?.toInt()
                        found.add(Cand(p[1], p[2], channel, secs))
                    }
                }
            }
        } catch (t: Throwable) {
            if (!cancelled) log("search failed: " + lastLines(t.message))
        }
        currentProcess = null
        return found.toList()
    }

    private fun searchTargets(q: String) = listOf(
        "https://music.youtube.com/search?q=" + URLEncoder.encode(q, "UTF-8") + "#songs",
        "ytsearch1:$q audio",
    )

    private fun resetCurrent() {
        curItem = 0
        curTot = 0
        curPct = 0f
    }

    /**
     * Runs yt-dlp on the first target that works.
     * @return the finished songs, still in the temporary folder, waiting to be sorted into Music.
     */
    private fun download(targets: List<String>, template: String, single: Boolean, noPlaylist: Boolean): List<Rec> {
        for (target in targets) {
            if (cancelled) return emptyList()
            synchronized(records) { records.clear() }
            val pid = "songdl-" + System.nanoTime()
            currentProcess = pid

            val req = YoutubeDLRequest(target)
            req.addOption("-o", template)
            req.addOption("-f", "bestaudio/best")
            req.addOption("-x")
            req.addOption("--audio-format", fmt.ext)
            if (!fmt.lossless) req.addOption("--audio-quality", qual.kbps.toString() + "K")
            req.addOption("--embed-metadata")
            if (fmt.embedArt) {
                req.addOption("--embed-thumbnail")
                req.addOption("--convert-thumbnails", "jpg")
            }
            req.addOption("--windows-filenames")
            req.addOption("--no-mtime")
            req.addOption("--ignore-errors")
            req.addOption("--retries", "5")
            req.addOption("--fragment-retries", "5")
            req.addOption("--newline")
            req.addOption("--no-quiet")
            req.addOption("--no-simulate")
            // Printed once each song is completely finished: where the file is, and what YouTube says it is
            // (artist, track, album, video title, channel, playlist). Tab-separated; "NA" means missing.
            req.addOption(
                "--print",
                "after_move:SONGDL_DONE\t%(filepath)s\t%(artist)s\t%(track)s\t%(album)s\t%(title)s\t%(channel,uploader)s\t%(playlist_title)s",
            )
            if (single) req.addOption("--playlist-items", "1")
            if (noPlaylist) req.addOption("--no-playlist")

            var failedRun = false
            try {
                YoutubeDL.execute(req, pid) { _, _, line -> onLine(line) }
            } catch (t: Throwable) {
                failedRun = true
                if (!cancelled) log("yt-dlp: " + lastLines(t.message))
            }
            currentProcess = null

            val recs = takeRecords()
            if (cancelled) return recs
            if (failedRun && recs.isNotEmpty()) hadErrors = true
            if (recs.isNotEmpty()) return recs
        }
        return emptyList()
    }

    /** The finished songs of the last yt-dlp run, plus any file whose "done" line never reached us. */
    private fun takeRecords(): List<Rec> {
        val list = synchronized(records) { records.toList().also { records.clear() } }.toMutableList()
        val known = list.map { it.file.path }.toSet()
        val strays = jobDir.walkTopDown()
            .filter { it.isFile && it.extension.equals(fmt.ext, ignoreCase = true) && !it.name.contains(".temp.") }
            .filter { it.path !in known }
            .toList()
        for (f in strays) list.add(Rec(f, spotifyMeta ?: Library.fromFileName(f.name), null))
        return list
    }

    private fun lastLines(message: String?): String {
        if (message.isNullOrBlank()) return "failed"
        return message.lines().filter { it.isNotBlank() }.takeLast(2).joinToString(" | ").take(300)
    }

    // -------------------------------------------------------- reading yt-dlp output

    private val pctRe = Regex("""^\[download\]\s+(\d+(?:\.\d+)?)%""")
    private val itemRe = Regex("""^\[download\] Downloading (?:item|video) (\d+) of (\d+)""")

    private fun onLine(raw: String) {
        val line = raw.trim()
        if (line.isEmpty()) return

        val pct = pctRe.find(line)
        if (pct != null) {
            curPct = (pct.groupValues[1].toFloatOrNull() ?: 0f) / 100f
            pushProgress()
            return // progress lines would flood the details box
        }
        if (line.startsWith("SONGDL_DONE\t")) {
            recordDone(line)
            return
        }
        val item = itemRe.find(line)
        if (item != null) {
            curItem = item.groupValues[1].toIntOrNull() ?: 0
            curTot = item.groupValues[2].toIntOrNull() ?: 0
            curPct = 0f
            pushProgress()
        }
        if (line.startsWith("[download] Destination:")) {
            val name = File(line.substringAfter(":").trim()).nameWithoutExtension.replace(Regex("""\.f\d+$"""), "")
            update { it.copy(now = "Downloading: $name") }
        }
        log(line)
    }

    private fun pushProgress() {
        val within = if (curTot > 0) ((curItem - 1).coerceAtLeast(0) + curPct) / curTot else curPct
        val fraction = ((unitsDone + within) / totalUnits).toFloat().coerceIn(0f, 1f)
        val parts = ArrayList<String>()
        if (curTot > 1) parts.add("Song $curItem of $curTot")
        if (curPct > 0f) parts.add((curPct * 100).toInt().toString() + "%")
        val text = if (parts.isEmpty()) "Downloading..." else "Downloading - " + parts.joinToString(" - ")
        update { it.copy(progress = fraction, indeterminate = false, status = text) }
    }

    /** Reads one "SONGDL_DONE" line (see [download]) and remembers the finished file. */
    private fun recordDone(line: String) {
        val p = line.split("\t")
        if (p.size < 8) return
        val f = File(p[1])
        if (!f.isFile) return
        val meta = spotifyMeta ?: Library.fromYoutube(p[2], p[3], p[4], p[5], p[6])
        synchronized(records) { records.add(Rec(f, meta, Library.na(p[7]))) }
        update { it.copy(now = "Downloaded: " + meta.title) }
    }

    private fun finishJob() {
        val failedNow = synchronized(failedSongs) { failedSongs.toList() }
        if (failedNow.isNotEmpty()) {
            log("---- ${failedNow.size} song(s) not downloaded ----")
            for (s in failedNow) log(" - $s")
        }
        val (message, error) = when {
            cancelled -> Pair("Cancelled. Songs that already finished are kept in Music > songdl.", false)
            saved > 0 && !hadErrors -> Pair("All done! $saved song(s) saved to Music > songdl.", false)
            saved > 0 && failedNow.isNotEmpty() ->
                Pair("Done: $saved saved, ${failedNow.size} not downloaded (listed below). Nothing else was added.", true)
            saved > 0 -> Pair("Done: $saved saved, but some items failed. Open 'Show details' to see which.", true)
            skipped > 0 && !hadErrors -> Pair("Nothing new. Those songs are already in Music > songdl.", false)
            else -> Pair("Nothing was downloaded. Check the link and your connection, then see 'Show details'.", true)
        }
        val complete = !cancelled && (saved > 0 || skipped > 0)
        update {
            it.copy(
                running = false,
                indeterminate = false,
                progress = if (complete) 1f else it.progress,
                status = message,
                isError = error,
                now = "",
            )
        }
    }

    private fun log(line: String) {
        synchronized(logBuf) {
            logBuf.addLast(line.take(400))
            while (logBuf.size > 300) logBuf.removeFirst()
            val snapshot = logBuf.toList()
            update { it.copy(log = snapshot) }
        }
    }
}
