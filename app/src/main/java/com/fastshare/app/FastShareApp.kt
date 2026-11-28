package com.fastshare.app

import android.app.Application
import android.os.Build
import com.google.android.material.color.DynamicColors

class FastShareApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("fastshare", MODE_PRIVATE)
        // Material You colours from the wallpaper (Android 12+), on by default, switchable in Settings.
        if (Build.VERSION.SDK_INT >= 31 && prefs.getBoolean("dynamic", true)) {
            DynamicColors.applyToActivitiesIfAvailable(this)
        }
    }
}
