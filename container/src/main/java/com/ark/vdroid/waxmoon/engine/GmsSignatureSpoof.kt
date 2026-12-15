package com.ark.vdroid.waxmoon.engine

import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Build
import android.os.Process
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.security.MessageDigest

/**
 * Spoofs `com.google.android.gms` / `com.android.vending` / `com.google.android.gsf`
 * package signatures in `:proxy.*` processes when microG is active, so Google apps
 * (such as YouTube) pass `GooglePlayServicesUtil` signature verification.
 */
internal object GmsSignatureSpoof {
    private const val TAG = "GmsSigSpoof"
    private const val PKG_GMS = "com.google.android.gms"
    private const val PKG_VENDING = "com.android.vending"
    private const val PKG_GSF = "com.google.android.gsf"
    private val TARGET_PACKAGES = setOf(PKG_GMS, PKG_VENDING, PKG_GSF)

    private class SpoofData(
        val signatures: Array<Signature>?,
        val signingInfo: SigningInfo?,
        val rawCerts: List<ByteArray>,
        val sha256Certs: List<ByteArray>,
        val longVersionCode: Long
    )

    @Volatile
    private var hostPackageName: String? = null

    @Volatile
    private var captured: Map<String, SpoofData> = emptyMap()

    @Suppress("DEPRECATION")
    fun captureHostSignatures(context: Context) {
        hostPackageName = context.packageName
        if (captured.isNotEmpty()) return
        val pm = context.packageManager
        val md = MessageDigest.getInstance("SHA-256")
        val map = HashMap<String, SpoofData>()
        for (pkg in TARGET_PACKAGES) {
            val sigInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching {
                    pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                }.getOrNull()
            } else {
                null
            }
            val legacyInfo = runCatching {
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
            }.getOrNull()

            val sigs = legacyInfo?.signatures
                ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    sigInfo?.signingInfo?.apkContentsSigners
                } else {
                    null
                }
            val signingInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                sigInfo?.signingInfo
            } else {
                null
            }
            if (sigs.isNullOrEmpty() && signingInfo == null) continue

            val rawList = sigs?.map { it.toByteArray() } ?: emptyList()
            val shaList = rawList.map { md.digest(it) }
            val hostVer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                sigInfo?.longVersionCode ?: legacyInfo?.longVersionCode ?: 0L
            } else {
                @Suppress("DEPRECATION")
                (legacyInfo?.versionCode ?: 0).toLong()
            }
            map[pkg] = SpoofData(sigs, signingInfo, rawList, shaList, hostVer)
        }
        captured = map
        PersistentLog.i(TAG, "Captured host signatures for ${map.keys}")
    }

    @SuppressLint("PrivateApi")
    fun installIfProxy(extraContext: Context? = null) {
        runCatching {
            val atCls = Class.forName("android.app.ActivityThread")
            val getPm = atCls.getDeclaredMethod("getPackageManager").apply { isAccessible = true }
            val currentPm = getPm.invoke(null) ?: return
            if (!isWrapped(currentPm)) {
                val iPmCls = Class.forName("android.content.pm.IPackageManager")
                val wrapped = Proxy.newProxyInstance(
                    iPmCls.classLoader,
                    arrayOf(iPmCls),
                    SpoofHandler(currentPm)
                )
                val field = atCls.getDeclaredField("sPackageManager").apply { isAccessible = true }
                field.set(null, wrapped)
                invalidatePmCaches()
                PersistentLog.i(TAG, "Installed IPackageManager signature spoof")
            }
            if (extraContext != null) {
                wrapContextPm(extraContext.packageManager)
                if (extraContext is ContextWrapper) {
                    extraContext.baseContext?.let { base ->
                        runCatching { wrapContextPm(base.packageManager) }
                    }
                }
            }
        }.onFailure {
            PersistentLog.w(TAG, "Failed to install IPackageManager spoof: ${it.message}", it)
        }
    }

    private fun isWrapped(pm: Any): Boolean =
        Proxy.isProxyClass(pm.javaClass) && Proxy.getInvocationHandler(pm) is SpoofHandler

    private fun wrapContextPm(pm: PackageManager) {
        runCatching {
            val mPmField = pm.javaClass.getDeclaredField("mPM").apply { isAccessible = true }
            val current = mPmField.get(pm) ?: return
            if (!isWrapped(current)) {
                val iPmCls = Class.forName("android.content.pm.IPackageManager")
                val wrapped = Proxy.newProxyInstance(
                    iPmCls.classLoader,
                    arrayOf(iPmCls),
                    SpoofHandler(current)
                )
                mPmField.set(pm, wrapped)
            }
        }
    }

    /**
     * Borrowed from chaos: purge PackageManager static caches so spoofed PackageInfo
     * is not bypassed by cached entries.
     */
    private fun invalidatePmCaches() {
        runCatching {
            val pmCls = PackageManager::class.java
            for (fieldName in listOf("sPackageInfoCache", "sApplicationInfoCache")) {
                runCatching {
                    val f = pmCls.getDeclaredField(fieldName).apply { isAccessible = true }
                    val cache = f.get(null) ?: return@runCatching
                    cache.javaClass.methods.firstOrNull {
                        it.name == "invalidateCache" && it.parameterCount == 0
                    }?.invoke(cache)
                }
            }
        }
    }

    internal fun applyToPackageInfo(info: PackageInfo?) {
        if (info == null) return
        val data = captured[info.packageName] ?: return
        @Suppress("DEPRECATION")
        if (data.signatures != null) {
            info.signatures = data.signatures
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && data.signingInfo != null) {
            info.signingInfo = data.signingInfo
        }
        if (data.longVersionCode > 0L) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (info.longVersionCode < data.longVersionCode) {
                    info.setLongVersionCode(data.longVersionCode)
                }
            } else {
                @Suppress("DEPRECATION")
                if (info.versionCode < data.longVersionCode.toInt()) {
                    info.versionCode = data.longVersionCode.toInt()
                }
            }
        }
    }

    private val DEFAULT_GMS_SHA256 = byteArrayOf(
        0xf0.toByte(), 0xfd.toByte(), 0x6c, 0x5b, 0x41, 0x0f, 0x25, 0xcb.toByte(),
        0x25, 0xc3.toByte(), 0xb5.toByte(), 0x33, 0x46, 0xc8.toByte(), 0x97.toByte(), 0x2f,
        0xae.toByte(), 0x30, 0xf8.toByte(), 0xee.toByte(), 0x74, 0x11, 0xdf.toByte(), 0x91.toByte(),
        0x04, 0x80.toByte(), 0xad.toByte(), 0x6b, 0x2d, 0x60, 0xdb.toByte(), 0x83.toByte()
    )

    internal fun matchesCertificate(packageName: String?, cert: ByteArray?, type: Int): Boolean? {
        if (packageName == null || cert == null) return null
        val data = captured[packageName]
        if (data != null) {
            return when (type) {
                PackageManager.CERT_INPUT_RAW_X509 -> data.rawCerts.any { it.contentEquals(cert) }
                PackageManager.CERT_INPUT_SHA256 -> data.sha256Certs.any { it.contentEquals(cert) }
                else -> null
            }
        }
        if (packageName == PKG_GMS) {
            val digest = when (type) {
                PackageManager.CERT_INPUT_SHA256 -> cert
                PackageManager.CERT_INPUT_RAW_X509 -> MessageDigest.getInstance("SHA-256").digest(cert)
                else -> null
            }
            if (digest != null) return digest.contentEquals(DEFAULT_GMS_SHA256)
        }
        return null
    }

    private class SpoofHandler(private val delegate: Any) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            val name = method.name
            if (name == "checkSignatures" && args?.size == 2) {
                val first = args[0] as? String
                val second = args[1] as? String
                if (first != null && second != null &&
                    first in TARGET_PACKAGES && second in TARGET_PACKAGES
                ) {
                    return PackageManager.SIGNATURE_MATCH
                }
            }
            if (name == "hasSigningCertificate" || name == "hasSigningCertificateUid") {
                val pkg = args?.firstOrNull() as? String
                val cert = args?.getOrNull(1) as? ByteArray
                val type = args?.getOrNull(2) as? Int
                if (pkg != null && cert != null && type != null) {
                    matchesCertificate(pkg, cert, type)?.let { return it }
                }
            }

            val result = try {
                if (args == null) {
                    method.invoke(delegate)
                } else {
                    method.invoke(delegate, *args)
                }
            } catch (e: InvocationTargetException) {
                throw e.targetException ?: e
            }

            if (result is PackageInfo) {
                applyToPackageInfo(result)
            } else if (name == "getPackagesForUid" && result is Array<*>) {
                val uid = args?.firstOrNull() as? Int
                val hostPkg = hostPackageName
                @Suppress("UNCHECKED_CAST")
                val pkgs = result as Array<String>
                if (uid != null && (uid >= 90000 || uid == Process.myUid()) && hostPkg != null && hostPkg !in pkgs) {
                    return pkgs + hostPkg
                }
            } else if ((name == "getPackageUid" || name == "getPackageUidEtc") && result is Int) {
                val pkg = args?.firstOrNull() as? String
                val callingUid = android.os.Binder.getCallingUid()
                if (pkg == hostPackageName && callingUid >= 90000) {
                    return callingUid
                }
            }
            return result
        }
    }
}
