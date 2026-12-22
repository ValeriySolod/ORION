package com.orion.hometheater.launch

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

internal enum class LaunchMode { LAUNCHER, APPLICATION }

internal fun Context.currentLaunchMode(): LaunchMode {
    val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
    val resolved = packageManager.resolveActivity(
        home,
        PackageManager.MATCH_DEFAULT_ONLY
    )
    return if (resolved?.activityInfo?.packageName == packageName) {
        LaunchMode.LAUNCHER
    } else {
        LaunchMode.APPLICATION
    }
}
