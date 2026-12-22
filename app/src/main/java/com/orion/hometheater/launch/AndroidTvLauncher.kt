package com.orion.hometheater.launch

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Settings
import java.text.Collator

internal data class InstalledTvApp(
    val component: ComponentName,
    val label: String,
)

internal class AndroidTvLauncher(private val context: Context) {
    private val packageManager = context.packageManager

    fun installedApps(): List<InstalledTvApp> {
        val collator = Collator.getInstance(context.resources.configuration.locales[0])
        return packageManager.queryIntentActivities(tvAppIntent(), 0)
            .mapNotNull { result ->
                val activity = result.activityInfo
                if (!activity.exported || activity.packageName == context.packageName) {
                    return@mapNotNull null
                }
                InstalledTvApp(
                    ComponentName(activity.packageName, activity.name),
                    result.loadLabel(packageManager).toString(),
                )
            }
            .distinctBy { it.component }
            .sortedWith(
                compareBy<InstalledTvApp, String>(collator) { it.label }
                    .thenBy { it.component.flattenToString() }
            )
    }

    fun openApp(app: InstalledTvApp): Boolean = open(tvAppIntent().apply {
        component = app.component
        addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    })

    fun openSettings(): Boolean = open(Intent(Settings.ACTION_SETTINGS))

    fun openHomeSettings(): Boolean = open(Intent(Settings.ACTION_HOME_SETTINGS))

    fun openSystemHome(): Boolean {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val systemHomes = packageManager.queryIntentActivities(home, PackageManager.MATCH_DEFAULT_ONLY)
            .mapNotNull { result ->
                val activity = result.activityInfo
                val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                if (!activity.exported || activity.packageName == context.packageName ||
                    (activity.applicationInfo.flags and systemFlags) == 0
                ) {
                    return@mapNotNull null
                }
                ComponentName(activity.packageName, activity.name)
            }
            .distinct()
        val systemHome = systemHomes.singleOrNull()
        if (systemHome != null && open(home.setComponent(systemHome))) {
            return true
        }
        return openHomeSettings()
    }

    private fun tvAppIntent(): Intent =
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)

    private fun open(intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
