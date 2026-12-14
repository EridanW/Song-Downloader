package com.songdl.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

sealed class UpdateState {
    object Idle : UpdateState()
    object Checking : UpdateState()
    object UpToDate : UpdateState()
    data class Available(val version: String, val notes: String, val url: String, val sizeMb: Int) : UpdateState()
    data class Downloading(val version: String, val progress: Float) : UpdateState()
    data class Ready(val version: String, val path: String) : UpdateState()
    data class Failed(val message: String) : UpdateState()
}

/**
 * Updates the app itself from the newest GitHub Release of your repository.
 *
 * Publish a release (tag like v1.0.1) and the build attaches the APKs to it. The app finds the newest
 * release, downloads the APK that fits the phone, and hands it to Android's installer. Android only
 * accepts it if it is signed with the same key as the installed app, which it is.
 *
 * The repository must be public (the app doesn't carry any GitHub login).
 */
object Updater {
    /** Change this if the repository is ever renamed or moved. */
    const val REPO = "EridanW/Song-Downloader"
    private const val UA = "songdl-android-updater"
    private const val CHECK_EVERY_MS = 6L * 60 * 60 * 1000

    var state by mutableStateOf<UpdateState>(UpdateState.Idle)
        private set

    /** A short hint shown with the update box (for example, "allow installs, then press Install"). */
    var note by mutableStateOf("")
        private set

    fun installedVersion(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "0"

    // ---------------------------------------------------------- pure helpers (unit-tested)

    private fun numbers(version: String): List<Int> =
        Regex("""\d+""").findAll(version.substringBefore("-")).mapNotNull { it.value.toIntOrNull() }.toList()

    /** "v1.2.0" is newer than "1.1.9"; "1.0.0-dev" counts as 1.0.0. */
    fun isNewer(remote: String, local: String): Boolean {
        val a = numbers(remote)
        val b = numbers(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Index of the APK that fits this phone: its own CPU type first, then the "universal" one. */
    fun pickAsset(names: List<String>, abis: List<String>): Int? {
        val apks = names.indices.filter { names[it].endsWith(".apk", ignoreCase = true) }
        for (abi in abis) {
            val hit = apks.firstOrNull { names[it].contains(abi, ignoreCase = true) }
            if (hit != null) return hit
        }
        return apks.firstOrNull { names[it].contains("universal", ignoreCase = true) } ?: apks.firstOrNull()
    }

    // -------------------------------------------------------------------- checking

    /** Checks at most every few hours, and says nothing unless there really is an update. */
    fun autoCheck(ctx: Context) {
        val prefs = ctx.applicationContext.getSharedPreferences("songdl", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("lastAppCheck", 0L) < CHECK_EVERY_MS) return
        check(ctx, manual = false)
    }

    fun check(ctx: Context, manual: Boolean) {
        if (state is UpdateState.Checking || state is UpdateState.Downloading) return
        val app = ctx.applicationContext
        if (manual || state is UpdateState.Idle) state = UpdateState.Checking
        note = ""
        Thread {
            val result: UpdateState = try {
                fetch(app)
            } catch (e: Exception) {
                UpdateState.Failed("Couldn't check for updates: " + (e.message ?: "no connection"))
            }
            app.getSharedPreferences("songdl", Context.MODE_PRIVATE).edit()
                .putLong("lastAppCheck", System.currentTimeMillis()).apply()
            // A quiet background check only speaks up when there is something to install.
            state = if (!manual && (result is UpdateState.UpToDate || result is UpdateState.Failed)) {
                UpdateState.Idle
            } else {
                result
            }
        }.start()
    }

    private fun fetch(ctx: Context): UpdateState {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        val code: Int
        val text: String
        try {
            c.connectTimeout = 15000
            c.readTimeout = 20000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept", "application/vnd.github+json")
            code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        } finally {
            c.disconnect()
        }
        if (code == 404) {
            return UpdateState.Failed("No release has been published on GitHub yet (or the repository is private).")
        }
        if (code !in 200..299) return UpdateState.Failed("GitHub answered with error $code.")

        val json = JSONObject(text)
        val tag = json.optString("tag_name")
        if (tag.isBlank()) return UpdateState.Failed("GitHub's answer had no version number.")
        if (!isNewer(tag, installedVersion(ctx))) return UpdateState.UpToDate

        val assets = json.optJSONArray("assets")
        val names = ArrayList<String>()
        val urls = ArrayList<String>()
        val sizes = ArrayList<Long>()
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                names.add(a.optString("name"))
                urls.add(a.optString("browser_download_url"))
                sizes.add(a.optLong("size", 0L))
            }
        }
        val abis = Build.SUPPORTED_ABIS.toList()
        val index = pickAsset(names, abis)
            ?: return UpdateState.Failed(
                "Version $tag is published but has no APK attached yet. " +
                    "If its build is still running, try again in a few minutes.",
            )
        return UpdateState.Available(
            version = tag.trimStart('v', 'V'),
            notes = json.optString("body").trim().take(400),
            url = urls[index],
            sizeMb = (sizes[index] / 1_000_000L).toInt(),
        )
    }

    // ------------------------------------------------------------- download + install

    fun download(ctx: Context) {
        val available = state as? UpdateState.Available ?: return
        val app = ctx.applicationContext
        state = UpdateState.Downloading(available.version, 0f)
        note = ""
        Thread {
            try {
                val dir = File(app.cacheDir, "updates")
                dir.deleteRecursively()
                dir.mkdirs()
                val out = File(dir, "songdl-" + available.version + ".apk")

                val c = URL(available.url).openConnection() as HttpURLConnection
                try {
                    c.connectTimeout = 20000
                    c.readTimeout = 30000
                    c.instanceFollowRedirects = true
                    c.setRequestProperty("User-Agent", UA)
                    val code = c.responseCode
                    if (code !in 200..299) throw IOException("GitHub answered with error $code")
                    val total = c.contentLengthLong
                    var done = 0L
                    var lastPercent = -1
                    c.inputStream.use { input ->
                        out.outputStream().use { sink ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                sink.write(buffer, 0, n)
                                done += n
                                if (total > 0) {
                                    val percent = (done * 100 / total).toInt()
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        state = UpdateState.Downloading(available.version, percent / 100f)
                                    }
                                }
                            }
                        }
                    }
                    if (total > 0 && done != total) throw IOException("the file was cut short, please try again")
                } finally {
                    c.disconnect()
                }
                state = UpdateState.Ready(available.version, out.path)
            } catch (e: Exception) {
                state = UpdateState.Failed("Download failed: " + (e.message ?: "unknown error"))
            }
        }.start()
    }

    /** Opens Android's installer for the downloaded APK. */
    fun install(ctx: Context) {
        val ready = state as? UpdateState.Ready ?: return
        val file = File(ready.path)
        if (!file.exists()) {
            state = UpdateState.Failed("The downloaded file is gone. Please download it again.")
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            note = "Android needs your OK first: switch on \"Allow from this source\" for songdl, " +
                "then come back and press Install again."
            val settings = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + ctx.packageName),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(settings)
            return
        }
        note = ""
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    }

    fun dismiss() {
        state = UpdateState.Idle
        note = ""
    }
}
