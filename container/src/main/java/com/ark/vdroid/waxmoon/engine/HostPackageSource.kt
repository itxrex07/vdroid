package com.ark.vdroid.waxmoon.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import java.io.File

data class AppEntry(
    val packageName: String,
    val label: String,
    val icon: Drawable?
)

interface HostPackageSource {
    val hostPackageName: String
    val dataRootDir: File
    fun resolveApkPath(packageName: String): String?
    fun queryLaunchablePackages(): List<String>
    fun resolveAppEntry(packageName: String, loadIcon: Boolean = true): AppEntry
}

class AndroidHostPackageSource(context: Context) : HostPackageSource {
    private val appContext = context.applicationContext
    private val pm: PackageManager = appContext.packageManager

    override val hostPackageName: String = appContext.packageName
    override val dataRootDir: File = appContext.dataDir

    override fun resolveApkPath(packageName: String): String? {
        val appInfo = runCatching { pm.getApplicationInfo(packageName, 0) }.getOrNull() ?: return null
        return if (!appInfo.splitSourceDirs.isNullOrEmpty()) {
            File(appInfo.sourceDir).parent ?: appInfo.sourceDir
        } else {
            appInfo.sourceDir
        }
    }

    override fun queryLaunchablePackages(): List<String> {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        return resolved.asSequence()
            .mapNotNull { it.activityInfo?.packageName }
            .filter { it != hostPackageName }
            .distinct()
            .toList()
    }

    override fun resolveAppEntry(packageName: String, loadIcon: Boolean): AppEntry {
        return try {
            val info = pm.getApplicationInfo(packageName, 0)
            AppEntry(
                packageName = packageName,
                label = pm.getApplicationLabel(info).toString(),
                icon = if (loadIcon) pm.getApplicationIcon(info) else null
            )
        } catch (_: Exception) {
            AppEntry(packageName = packageName, label = packageName, icon = null)
        }
    }
}
