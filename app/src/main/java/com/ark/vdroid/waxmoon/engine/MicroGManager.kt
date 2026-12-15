package com.ark.vdroid.waxmoon.engine

import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class MicroGStatus(
    val gmsInstalled: Boolean,
    val vendingInstalled: Boolean,
    val gsfInstalled: Boolean,
    val isMicroG: Boolean
)

interface MicroGFetcher {
    fun resolveLatestUrls(): Pair<String, String>
    fun downloadFile(urlStr: String, dest: File, onPct: (Int) -> Unit)
}

class HttpMicroGFetcher : MicroGFetcher {
    override fun resolveLatestUrls(): Pair<String, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "vdroid-waxmoon")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val assets = JSONObject(body).getJSONArray("assets")
            var gmsUrl: String? = null
            var vendingUrl: String? = null
            for (i in 0 until assets.length()) {
                val item = assets.getJSONObject(i)
                val name = item.getString("name")
                if (!name.endsWith(".apk") || name.contains("-hw")) continue
                val url = item.getString("browser_download_url")
                if (name.startsWith("com.google.android.gms-")) gmsUrl = url
                if (name.startsWith("com.android.vending-")) vendingUrl = url
            }
            Pair(gmsUrl ?: FALLBACK_GMS_URL, vendingUrl ?: FALLBACK_VENDING_URL)
        } catch (e: Exception) {
            Log.w(TAG, "Falling back to pinned microG URLs: ${e.message}")
            Pair(FALLBACK_GMS_URL, FALLBACK_VENDING_URL)
        } finally {
            conn?.disconnect()
        }
    }

    override fun downloadFile(urlStr: String, dest: File, onPct: (Int) -> Unit) {
        val tmp = File(dest.parentFile, "${dest.name}.part")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15000
                readTimeout = 30000
                setRequestProperty("User-Agent", "vdroid-waxmoon")
            }
            if (conn.responseCode !in 200..299) {
                error("HTTP ${conn.responseCode} downloading $urlStr")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                BufferedOutputStream(FileOutputStream(tmp), 64 * 1024).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) {
                            val pct = ((downloaded * 100) / total).toInt()
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct
                                onPct(pct)
                            }
                        }
                    }
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                error("Failed to finalize ${dest.name}")
            }
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        private const val TAG = "HttpMicroGFetcher"
        private const val RELEASES_API = "https://api.github.com/repos/microg/GmsCore/releases/latest"
        private const val FALLBACK_TAG = "v0.3.18.252432"
        private const val FALLBACK_GMS_URL =
            "https://github.com/microg/GmsCore/releases/download/$FALLBACK_TAG/com.google.android.gms-252432036.apk"
        private const val FALLBACK_VENDING_URL =
            "https://github.com/microg/GmsCore/releases/download/$FALLBACK_TAG/com.android.vending-84022636.apk"
    }
}

class MicroGManager(
    private val repo: WaxmoonRepository,
    private val cacheRootDir: File,
    private val fetcher: MicroGFetcher = HttpMicroGFetcher()
) {
    fun getStatus(userId: Int = 0): MicroGStatus {
        val installed = repo.installedPackages(userId)
        val hasMicroGMarker = File(cacheRootDir, "installed.flag").exists() &&
            repo.hasUserAppDataDir(userId)
        return MicroGStatus(
            gmsInstalled = WaxmoonRepository.PKG_GMS in installed,
            vendingInstalled = WaxmoonRepository.PKG_VENDING in installed,
            gsfInstalled = WaxmoonRepository.PKG_GSF in installed,
            isMicroG = hasMicroGMarker && WaxmoonRepository.PKG_GMS in installed
        )
    }

    suspend fun installMicroG(
        userId: Int = 0,
        onProgress: (String) -> Unit
    ): Result<Unit> = runCatching {
        withContext(Dispatchers.IO) {
            repo.ensureAdminReady()
            cacheRootDir.mkdirs()

            onProgress("Fetching latest microG release...")
            val (gmsUrl, vendingUrl) = fetcher.resolveLatestUrls()
            Log.i(TAG, "Resolved microG URLs: gms=$gmsUrl vending=$vendingUrl")

            val gmsApk = File(File(cacheRootDir, "gms").apply { mkdirs() }, "base.apk")
            val vendingApk = File(File(cacheRootDir, "vending").apply { mkdirs() }, "base.apk")

            if (!gmsApk.exists() || gmsApk.length() < 10_000_000L) {
                fetcher.downloadFile(gmsUrl, gmsApk) { pct ->
                    onProgress("Downloading microG Services ($pct%)...")
                }
            }
            if (!vendingApk.exists() || vendingApk.length() < 1_000_000L) {
                fetcher.downloadFile(vendingUrl, vendingApk) { pct ->
                    onProgress("Downloading microG Companion ($pct%)...")
                }
            }

            onProgress("Installing microG Services into virtual space...")
            repo.uninstallApp(WaxmoonRepository.PKG_GMS, userId, reason = "microg")
            repo.uninstallApp(WaxmoonRepository.PKG_VENDING, userId, reason = "microg")

            val gmsRes = repo.installApk(gmsApk.absolutePath, replaceExisting = true, userId = userId)
            Log.i(TAG, "install microG gms -> $gmsRes")
            if (!gmsRes.success) {
                error("microG Services install failed: ${gmsRes.message}")
            }

            onProgress("Installing microG Companion (FakeStore)...")
            val vendRes = repo.installApk(vendingApk.absolutePath, replaceExisting = true, userId = userId)
            Log.i(TAG, "install microG vending -> $vendRes")
            if (!vendRes.success) {
                error("microG Companion install failed: ${vendRes.message}")
            }

            // Ensure GSF entry exists if host provides it so Waxmoon's b2.d() enables GMS/PairIP flags.
            val installed = repo.installedPackages(userId)
            if (WaxmoonRepository.PKG_GSF !in installed) {
                val gsfRes = repo.cloneHostPackageIfPresent(WaxmoonRepository.PKG_GSF, userId)
                Log.i(TAG, "install host gsf -> $gsfRes")
            }

            File(cacheRootDir, "installed.flag").writeText("1")
            repo.markGmsReady()
            onProgress("microG ready")
        }
    }

    suspend fun installHostPlayStore(
        userId: Int = 0,
        onProgress: (String) -> Unit
    ): Result<Unit> = runCatching {
        withContext(Dispatchers.IO) {
            repo.ensureAdminReady()
            onProgress("Removing microG Companion...")
            repo.uninstallApp(WaxmoonRepository.PKG_VENDING, userId, reason = "playstore")
            onProgress("Installing Play Store from device...")
            val res = repo.cloneHostPackageIfPresent(
                WaxmoonRepository.PKG_VENDING,
                userId,
                replaceExisting = true
            ) ?: error("Play Store is not installed on this device")
            Log.i(TAG, "install host Play Store -> $res")
            if (!res.success) error("Play Store install failed: ${res.message}")
            repo.markGmsReady()
            onProgress("Play Store ready")
        }
    }

    companion object {
        private const val TAG = "MicroGManager"

        fun create(context: Context): MicroGManager {
            val appCtx = context.applicationContext
            return MicroGManager(
                repo = WaxmoonRepository.getInstance(appCtx),
                cacheRootDir = File(appCtx.filesDir, "microg")
            )
        }

        fun settingsIntent(): Intent = Intent().setClassName(
            WaxmoonRepository.PKG_GMS,
            "org.microg.gms.ui.SettingsActivity"
        )

        fun googleLoginIntent(): Intent = Intent().setClassName(
            WaxmoonRepository.PKG_GMS,
            "org.microg.gms.auth.login.LoginActivity"
        )
    }
}
