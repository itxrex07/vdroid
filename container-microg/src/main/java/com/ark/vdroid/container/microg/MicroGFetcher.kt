package com.ark.vdroid.container.microg

import android.util.Log
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Current GMS / microG installation state inside a **Profile**.
 */
data class MicroGStatus(
    val gmsInstalled: Boolean,
    val vendingInstalled: Boolean,
    val gsfInstalled: Boolean,
    val isMicroG: Boolean,
)

/**
 * Progress update emitted during [MicroGManager.install] or [MicroGManager.installHostPlayStore].
 */
data class MicroGProgress(
    val message: String,
    val percent: Int? = null,
)

/**
 * Strategy for resolving and downloading microG APK artifacts.
 *
 * Implement this interface to supply microG APKs from a private CDN or bundled assets.
 */
interface MicroGFetcher {
    /** Returns `(gmsApkUrl, vendingApkUrl)`. */
    fun resolveLatestUrls(): Pair<String, String>

    /** Downloads [urlStr] to [dest], invoking [onPct] with `0..100` progress updates. */
    fun downloadFile(urlStr: String, dest: File, onPct: (Int) -> Unit)
}

/**
 * Default [MicroGFetcher] that fetches the latest `microg/GmsCore` release from GitHub
 * (falling back to pinned release URLs if the GitHub API is unreachable).
 */
class GitHubMicroGFetcher : MicroGFetcher {
    override fun resolveLatestUrls(): Pair<String, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "vdroid-container-microg")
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
                setRequestProperty("User-Agent", "vdroid-container-microg")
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
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedIOException("Download cancelled")
                        }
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
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        private const val TAG = "GitHubMicroGFetcher"
        private const val RELEASES_API = "https://api.github.com/repos/microg/GmsCore/releases/latest"
        private const val FALLBACK_TAG = "v0.3.18.252432"
        private const val FALLBACK_GMS_URL =
            "https://github.com/microg/GmsCore/releases/download/$FALLBACK_TAG/com.google.android.gms-252432036.apk"
        private const val FALLBACK_VENDING_URL =
            "https://github.com/microg/GmsCore/releases/download/$FALLBACK_TAG/com.android.vending-84022636.apk"
    }
}
