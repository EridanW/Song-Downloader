package com.songdl.app

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()

        // If the app ever crashes, keep the error so it can be copied the next time it opens.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            Engine.recordCrash(this, error)
            previous?.uncaughtException(thread, error)
        }

        // Unpacks yt-dlp and ffmpeg on first launch (takes a few seconds), off the main thread.
        Engine.init(this)
    }
}
