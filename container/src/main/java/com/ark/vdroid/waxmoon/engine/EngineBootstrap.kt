package com.ark.vdroid.waxmoon.engine

import android.content.Context
import android.os.Build
import android.os.Process
import com.ark.vdroid.container.BuildConfig
import dalvik.system.DexClassLoader
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.ZipFile

/**
 * Internal bootstrap helper for [DexWaxmoonEngine]: XOR asset decryption,
 * Zip-slip-guarded `.so` extraction, and ABI-filtered `DexClassLoader` wiring.
 */
internal object EngineBootstrap {
    private const val RESOURCE_DIR = "rootfs/vendor/resource"
    private const val IO_BUFFER_SIZE = 64 * 1024

    fun loadEngineClassLoader(context: Context): DexClassLoader {
        val baseDir = File(context.filesDir.parentFile, RESOURCE_DIR)
        baseDir.mkdirs()
        val lockFile = File(baseDir, ".extract.lock")
        val slotDir = File(baseDir, "i0")
        val extJar = File(slotDir, "ext.jar")
        val engineJar = File(slotDir, "engine.jar")
        val readyMarker = File(slotDir, ".ready")
        val targetAbi = resolvePrimaryAbi()
        val expectedStamp = resolveAssetStamp(context, targetAbi)

        RandomAccessFile(lockFile, "rw").use { raf ->
            raf.channel.lock().use {
                val currentStamp = if (readyMarker.exists()) {
                    runCatching { readyMarker.readText().trim() }.getOrNull()
                } else {
                    null
                }
                if (currentStamp != expectedStamp || !extJar.exists() || !engineJar.exists()) {
                    slotDir.deleteRecursively()
                    slotDir.mkdirs()
                    context.assets.open("ext-crypt").use { xorDecrypt(it, extJar) }
                    context.assets.open("engine-crypt").use { xorDecrypt(it, engineJar) }
                    extractLibs(engineJar, slotDir, targetAbi)
                    readyMarker.writeText(expectedStamp)
                }
            }
        }

        extJar.setReadOnly()
        engineJar.setReadOnly()

        val bootLoader = findBootClassLoader()
        val extLoader = DexClassLoader(extJar.path, slotDir.path, null, bootLoader)
        val nativeLibPath = resolveNativeLibPath(File(slotDir, "lib"))
        return DexClassLoader(engineJar.path, slotDir.path, nativeLibPath, extLoader)
    }

    internal fun xorDecrypt(input: InputStream, target: File) {
        target.parentFile?.mkdirs()
        BufferedOutputStream(FileOutputStream(target), IO_BUFFER_SIZE).use { output ->
            val buf = ByteArray(IO_BUFFER_SIZE)
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                for (i in 0 until read) {
                    buf[i] = (buf[i].toInt() xor 1).toByte()
                }
                output.write(buf, 0, read)
            }
        }
    }

    internal fun extractLibs(engineJar: File, targetDir: File, targetAbi: String?) {
        val canonicalRoot = targetDir.canonicalPath
        val canonicalPrefix = if (canonicalRoot.endsWith(File.separator)) {
            canonicalRoot
        } else {
            canonicalRoot + File.separator
        }
        val abiPrefix = targetAbi?.let { "lib/$it/" }
        val buf = ByteArray(IO_BUFFER_SIZE)
        ZipFile(engineJar).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.name.startsWith("lib/") || entry.isDirectory) continue
                if (abiPrefix != null && !entry.name.startsWith(abiPrefix)) continue
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalPath.startsWith(canonicalPrefix)) {
                    throw SecurityException("Zip path traversal: ${entry.name}")
                }
                outFile.parentFile?.mkdirs()
                zip.getInputStream(entry).use { input ->
                    BufferedOutputStream(FileOutputStream(outFile), IO_BUFFER_SIZE).use { output ->
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            output.write(buf, 0, read)
                        }
                    }
                }
            }
        }
    }

    internal fun resolveNativeLibPath(
        libDir: File,
        is64Bit: Boolean = Process.is64Bit(),
        supported64: Array<String> = Build.SUPPORTED_64_BIT_ABIS,
        supported32: Array<String> = Build.SUPPORTED_32_BIT_ABIS
    ): String {
        val abis = if (is64Bit) {
            supported64.takeIf { it.isNotEmpty() } ?: supported32
        } else {
            supported32.takeIf { it.isNotEmpty() } ?: supported64
        }
        val dirs = abis.map { File(libDir, it) }.filter { it.isDirectory }
        return if (dirs.isNotEmpty()) {
            dirs.joinToString(File.pathSeparator) { it.path }
        } else {
            libDir.path
        }
    }

    private fun resolveAssetStamp(context: Context, primaryAbi: String?): String {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            formatAssetStamp(BuildConfig.SDK_VERSION, versionCode, info.lastUpdateTime, primaryAbi)
        }.getOrElse { formatAssetStamp(BuildConfig.SDK_VERSION, 1L, 0L, primaryAbi) }
    }

    internal fun formatAssetStamp(
        sdkVersion: String,
        versionCode: Long,
        lastUpdateTime: Long,
        primaryAbi: String?
    ): String = "${sdkVersion}_${versionCode}_${lastUpdateTime}_${primaryAbi.orEmpty()}"

    private fun resolvePrimaryAbi(): String? {
        return if (Process.is64Bit()) {
            Build.SUPPORTED_64_BIT_ABIS.firstOrNull()
        } else {
            Build.SUPPORTED_32_BIT_ABIS.firstOrNull()
        }
    }

    private fun findBootClassLoader(): ClassLoader {
        var cl = EngineBootstrap::class.java.classLoader
        while (cl?.parent != null) {
            cl = cl.parent
        }
        return cl ?: ClassLoader.getSystemClassLoader()
    }
}
