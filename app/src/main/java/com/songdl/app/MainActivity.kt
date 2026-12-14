@file:OptIn(ExperimentalMaterial3Api::class)

package com.songdl.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {
    private val shared = mutableStateOf<String?>(null)
    private var pendingStart: (() -> Unit)? = null

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val storagePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = pendingStart
            pendingStart = null
            if (granted) action?.invoke() else Engine.say("Allow storage access so songdl can save your songs.", true)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        takeSharedText(intent)
        setContent {
            SongdlTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Screen(
                        shared = shared.value,
                        onSharedUsed = { shared.value = null },
                        onDownload = { text, fmt, quality -> startDownload(text, fmt, quality) },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeSharedText(intent)
    }

    private fun takeSharedText(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let { shared.value = it }
        }
    }

    private fun startDownload(text: String, fmt: AudioFormat, quality: Quality) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingStart = { Engine.start(application, text, fmt, quality) }
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        Engine.start(application, text, fmt, quality)
    }
}

@Composable
fun SongdlTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun Screen(
    shared: String?,
    onSharedUsed: () -> Unit,
    onDownload: (String, AudioFormat, Quality) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("songdl", Context.MODE_PRIVATE) }
    val ui = Engine.ui

    var links by rememberSaveable { mutableStateOf("") }
    var fmtName by rememberSaveable { mutableStateOf(prefs.getString("fmt", AudioFormat.MP3.name) ?: AudioFormat.MP3.name) }
    var qualityName by rememberSaveable { mutableStateOf(prefs.getString("q", Quality.BEST.name) ?: Quality.BEST.name) }
    var showLog by rememberSaveable { mutableStateOf(false) }
    var showSpotify by remember { mutableStateOf(false) }

    val fmt = runCatching { AudioFormat.valueOf(fmtName) }.getOrDefault(AudioFormat.MP3)
    val quality = runCatching { Quality.valueOf(qualityName) }.getOrDefault(Quality.BEST)

    fun addLinks(text: String) {
        val add = Links.fromShared(text).joinToString("\n")
        if (add.isNotBlank()) links = if (links.isBlank()) add else links.trimEnd() + "\n" + add
    }

    // A link shared from Spotify / YouTube Music lands here.
    LaunchedEffect(shared) {
        if (shared != null) {
            addLinks(shared)
            onSharedUsed()
        }
    }
    // If something failed, open the details so the reason is visible.
    LaunchedEffect(ui.running) {
        if (!ui.running && ui.isError && ui.log.isNotEmpty()) showLog = true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("songdl", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(
            "Download songs and playlists from YouTube Music, YouTube and Spotify",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // ---- 1. links
        SectionTitle("1.  Paste your links")
        OutlinedTextField(
            value = links,
            onValueChange = { links = it },
            modifier = Modifier.fillMaxWidth(),
            minLines = 4,
            maxLines = 8,
            enabled = !ui.running,
            placeholder = { Text("One link per line, or a song name like:  Artist - Title") },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = !ui.running,
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cm.primaryClip
                    val text = if (clip != null && clip.itemCount > 0) {
                        clip.getItemAt(0).coerceToText(context).toString()
                    } else {
                        ""
                    }
                    addLinks(text)
                },
            ) { Text("Paste") }
            TextButton(enabled = !ui.running, onClick = { links = "" }) { Text("Clear") }
        }
        Text(
            "Tip: in Spotify or YouTube Music, tap Share and choose songdl.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // ---- 2. format and quality
        SectionTitle("2.  Choose format and quality")
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (f in AudioFormat.values()) {
                FilterChip(
                    selected = fmt == f,
                    onClick = { fmtName = f.name },
                    enabled = !ui.running,
                    label = { Text(f.label) },
                )
            }
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (q in Quality.values()) {
                FilterChip(
                    selected = quality == q,
                    onClick = { qualityName = q.name },
                    enabled = !ui.running && !fmt.lossless,
                    label = { Text(q.label + " " + q.kbps) },
                )
            }
        }
        Text(
            if (fmt.lossless) {
                "FLAC is lossless: it keeps the full quality of the source, so there is no quality setting."
            } else {
                "Numbers are kbps. YouTube's own audio is about 128-256 kbps, so higher settings make bigger files, not extra detail."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "Songs are saved in your Music folder, inside \"songdl\".",
            style = MaterialTheme.typography.bodyMedium,
        )

        // ---- 3. download
        SectionTitle("3.  Download")
        if (ui.running) {
            OutlinedButton(
                onClick = { Engine.cancel() },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) { Text("Cancel") }
        } else {
            Button(
                enabled = ui.ready && !ui.updating && links.isNotBlank(),
                onClick = {
                    prefs.edit().putString("fmt", fmt.name).putString("q", quality.name).apply()
                    onDownload(links, fmt, quality)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) { Text("Download", fontSize = 16.sp) }
        }

        if (ui.busyNote.isNotBlank()) {
            Text(
                ui.busyNote,
                style = MaterialTheme.typography.bodyMedium,
                color = if (!ui.ready && ui.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (ui.running || ui.updating) {
            if (ui.indeterminate || ui.updating) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(progress = { ui.progress }, modifier = Modifier.fillMaxWidth())
            }
        }
        Text(
            ui.status,
            style = MaterialTheme.typography.bodyLarge,
            color = if (ui.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        if (ui.now.isNotBlank()) {
            Text(
                ui.now,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (ui.running && ui.saved > 0) {
            Text("${ui.saved} song(s) saved so far", style = MaterialTheme.typography.bodySmall)
        }

        // ---- details
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = showLog, onCheckedChange = { showLog = it })
            Text("Show details")
        }
        if (showLog) {
            Surface(
                tonalElevation = 2.dp,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    ui.log.takeLast(120).joinToString("\n").ifBlank { "Nothing yet." },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(10.dp),
                )
            }
        }

        // ---- tools
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { showSpotify = true }) { Text("Spotify setup") }
            TextButton(
                enabled = ui.ready && !ui.running && !ui.updating,
                onClick = { Engine.updateDownloader(context.applicationContext as android.app.Application) },
            ) { Text("Update downloader") }
        }
        if (ui.version.isNotBlank()) {
            Text(
                "yt-dlp version ${ui.version}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            "Only download music you have the right to download. Downloading copyrighted songs may break " +
                "YouTube's or Spotify's terms or the law where you live.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (showSpotify) {
        SpotifyDialog(
            initialId = prefs.getString("sp_id", "").orEmpty(),
            initialSecret = prefs.getString("sp_secret", "").orEmpty(),
            onSave = { id, secret ->
                prefs.edit().putString("sp_id", id.trim()).putString("sp_secret", secret.trim()).apply()
                showSpotify = false
            },
            onDismiss = { showSpotify = false },
        )
    }
}

@Composable
private fun SpotifyDialog(
    initialId: String,
    initialSecret: String,
    onSave: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var id by remember { mutableStateOf(initialId) }
    var secret by remember { mutableStateOf(initialSecret) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Spotify setup (optional)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Spotify links work without this, but only the first ~100 songs of a playlist are read. " +
                        "For bigger playlists, make a free app at developer.spotify.com/dashboard and paste its " +
                        "Client ID and Client secret here. They stay on your phone.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = id,
                    onValueChange = { id = it },
                    label = { Text("Client ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = { Text("Client secret") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(id, secret) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
