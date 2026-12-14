package com.songdl.app

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Unpacks yt-dlp and ffmpeg on first launch (takes a few seconds), off the main thread.
        Engine.init(this)
    }
}
