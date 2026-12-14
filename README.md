# songdl for Android

Download songs, albums and playlists from YouTube Music, YouTube and Spotify straight to your phone's
Music folder. This is the Android version of the songdl desktop app.

- **YouTube / YouTube Music links** are downloaded with yt-dlp and converted with ffmpeg, both bundled in the app
  (using the [youtubedl-android](https://github.com/JunkFood02/youtubedl-android) library, the same one the
  open-source [Seal](https://github.com/JunkFood02/Seal) app uses).
- **Spotify links** work the way spotDL does: Spotify never lets apps download its audio, so the app reads the
  *list of songs* from the link and finds each one on YouTube Music. The audio comes from YouTube, not Spotify.
- **Plain song names** (`Artist - Title`) are searched on YouTube Music.

Only download music you have the right to download. It may break YouTube's and Spotify's terms or the law
where you live.

## Get the APK (no Android Studio needed)

1. Create a new repository on GitHub and upload everything in this folder (keep the folder structure,
   including the hidden `.github` folder).
2. Open the repository's **Actions** tab. The **Build Android APK** workflow starts by itself on every push
   (or press **Run workflow**). The first build takes about 5 to 10 minutes.
3. When it turns green, open the run and download **songdl-apks** from the **Artifacts** section at the bottom.
   Unzip it. You'll see:
   - `app-arm64-v8a-release.apk` - **use this one for almost every phone made since about 2017**
   - `app-armeabi-v7a-release.apk` - older 32-bit phones
   - `app-x86_64-release.apk`, `app-x86-release.apk` - emulators and a few tablets
   - `app-universal-release.apk` - works anywhere, but is much bigger
4. Copy the APK to your phone and open it. Android will ask you to allow installing from that source
   (Settings > Apps > Special access > Install unknown apps). That is normal for apps outside the Play Store.

**Want a permanent download link?** Push a tag such as `v1.0.0` (`git tag v1.0.0 && git push --tags`, or
create a Release on GitHub with that tag). The workflow then attaches the APKs to the Release page.

## Using the app

1. **Paste your links**, one per line, or tap **Paste**.
   Easiest of all: in Spotify or YouTube Music tap **Share** and choose **songdl**; the link appears in the box.
2. **Choose a format and quality.** MP3 works everywhere. M4A and Opus are smaller for the same quality.
   FLAC is lossless (big files, no quality setting). Quality numbers are kbps: Best 320, High 256, Medium 192, Low 128.
   YouTube's own audio is only about 128-256 kbps, so higher numbers make bigger files, not extra detail.
3. Press **Download**. You can leave the app; a notification shows progress and has a **Cancel** button.

Songs are saved in your phone's **Music > songdl** folder. Playlists and albums get their own sub-folder, and
songs that are already there are skipped, so it's safe to run the same playlist again.

### Spotify setup (optional)

Without any setup, Spotify links read roughly the first 100 songs of a playlist. For bigger playlists, create a
free app at [developer.spotify.com/dashboard](https://developer.spotify.com/dashboard) and paste its **Client ID**
and **Client secret** under **Spotify setup** in the app. They stay on your phone.

**How Spotify songs are matched:** for each song the app searches YouTube and only accepts a result whose title,
artist and length fit the Spotify song. Covers, remixes, live versions, sped-up edits, long loops and other artists'
songs with the same title are rejected. If nothing fits, the song is **skipped and listed under "Not downloaded"**
rather than saving a wrong song. Re-run the playlist later (already-saved songs are skipped) or search for those
songs by hand.

### Updating the app (from your GitHub releases)

The app can update itself from the newest **Release** in your GitHub repository. It checks quietly when you open it
(at most every few hours) and shows a box at the top when a newer version exists. You can also press **Check for
app update**. Then press **Download update**, and **Install** when it's ready. Android shows its normal install
screen; your settings and saved songs are kept.

**To publish an update:**
1. Push your code changes to GitHub as usual.
2. On GitHub open **Releases > Draft a new release**, click **Choose a tag**, type a new version such as `v1.0.1`
   (higher than the last one) and choose **Create new tag**, then **Publish release**.
   (Or from a terminal: `git tag v1.0.1 && git push --tags`.)
3. The **Actions** tab builds the APKs and attaches them to that release in about 10 minutes.
   The app only offers the update once the APKs are attached.

Good to know:
- The repository must be **public**. The app has no GitHub login, so it can't see private releases.
- The first time, Android asks you to allow installs from songdl (Settings > Install unknown apps > songdl).
- Always use a *higher* version tag than the last one (`v1.0.2` after `v1.0.1`, never reuse a tag).
- The app picks the APK that matches your phone automatically (arm64 for most phones).
- The version shown at the bottom of the app comes from the tag. Builds not made from a tag show `1.0.0-dev`.
- **Update yt-dlp** is a different thing: it refreshes only the YouTube engine inside the app, not the app itself.
- If your repository ever moves or is renamed, change `REPO` at the top of `Updater.kt`.

### Copying errors and logs

- **Copy log** (next to *Show details*) copies a full report: app and Android version, yt-dlp version, the songs
  that weren't downloaded, and the whole log. Paste it into a message to report a problem.
- **Copy this list** copies just the "Not downloaded" songs.
- If the app ever crashes, the next time you open it a red box offers **Copy error**.
- The details box is selectable, so you can also copy part of it by long-pressing.

### If downloads suddenly stop working

YouTube changes things often. The app refreshes yt-dlp about once a day, and you can do it by hand with
**Update yt-dlp**. If that doesn't help, rebuild the app (a new build bundles a newer yt-dlp).

## Build it yourself

Android Studio (Ladybug or newer): open this folder, let it sync, press Run. Or from a terminal with JDK 17 and
the Android SDK installed: `./gradlew :app:assembleRelease`. The APKs end up in `app/build/outputs/apk/release/`.

If Gradle can't find the yt-dlp library version, open `app/build.gradle.kts` and change
`val ytdlpAndroid = "0.18.1"` to `"0.17.3"`.

## Good to know

- **Signing key:** `app/songdl.keystore` (password `songdl123`) is included on purpose so every GitHub build is
  signed the same way and installs over the previous one. It is fine for a personal app. If you ever publish
  the app, generate your own key and don't reuse this one.
- **Android versions:** Android 7.0 and newer. On Android 9 and older the app asks for storage permission;
  on newer versions it doesn't need any.
- **Size:** each APK is large (roughly 60 to 100 MB) because it carries Python, yt-dlp and ffmpeg.
- **Not supported:** Spotify artist pages (use an album or playlist link), videos as video (audio only).

## What's in the project

| Path | What it does |
| --- | --- |
| `app/src/main/java/com/songdl/app/MainActivity.kt` | The screen |
| `.../Engine.kt` | Runs downloads with yt-dlp, saves finished songs |
| `.../Spotify.kt` | Reads song lists from Spotify links |
| `.../Matcher.kt` | Checks that a YouTube result really is the Spotify song |
| `.../Storage.kt` | Saves into Music/songdl |
| `.../Updater.kt` | Checks GitHub Releases and installs newer APKs |
| `.../DownloadService.kt` | Background service and progress notification |
| `.github/workflows/android.yml` | Builds the APKs on GitHub |
