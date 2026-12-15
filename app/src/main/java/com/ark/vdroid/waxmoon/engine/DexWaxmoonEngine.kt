package com.ark.vdroid.waxmoon.engine

import android.app.Activity
import android.database.sqlite.SQLiteDatabase
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import dalvik.system.DexClassLoader
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.coroutines.resume

/**
 * Production [VirtualEngine] adapter backed by encrypted DEX assets and `vdroid_io` GOT hooks.
 */
object DexWaxmoonEngine : VirtualEngine {
    private const val TAG = "DexWaxmoonEngine"
    private const val RESOURCE_DIR = "rootfs/vendor/resource"
    private const val IO_BUFFER_SIZE = 64 * 1024

    private const val OP_ATTACH_BASE = 6
    private const val OP_APP_CREATE = 7
    private const val OP_ADMIN_PREPARE = 8
    private const val OP_ADMIN_START = 9
    private const val OP_ADMIN_WAIT = 10
    private const val OP_INSTALL_PKG = 14
    private const val OP_CLEAR_DATA = 18
    private const val OP_UNINSTALL_PKG = 19
    private const val OP_FORCE_STOP = 20
    private const val OP_LIST_PKGS = 36
    private const val OP_LAUNCH_INTENT_FOR_PKG = 38
    private const val OP_LAUNCH_INTENT = 50
    private const val OP_RESERVE_PROC = 52
    private const val OP_PROXY_CALL = 126
    private const val OP_ADMIN_PROVIDER_CREATE = 176
    private const val OP_ADMIN_PROVIDER_CALL = 177
    private const val OP_ASSIST_PROVIDER_CREATE = 236
    private const val OP_ASSIST_PROVIDER_CALL = 237
    private const val OP_TOOL_PROVIDER_CREATE = 238
    private const val OP_TOOL_PROVIDER_CALL = 239
    private const val OP_ASSIST_CREATE = 246
    private const val OP_ASSIST_SLOT_CREATE = 247
    private const val OP_REWRITE_URI = 266

    private const val INSTALL_FLAG_CLONE = 1
    private const val INSTALL_FLAG_REPLACE = 5

    @Volatile
    private var execMethod: Method? = null

    @Volatile
    private var baseAttached = false

    @Volatile
    private var appCreated = false

    @Volatile
    private var ioHookLoaded = false

    @Volatile
    private var hostPkgName: String = ""

    @Volatile
    private var engineLoader: DexClassLoader? = null

    override fun attachBase(context: Context) {
        if (baseAttached && execMethod != null) return
        synchronized(this) {
            if (baseAttached && execMethod != null) return
            val baseDir = File(context.filesDir.parentFile, RESOURCE_DIR)
            baseDir.mkdirs()
            val lockFile = File(baseDir, ".extract.lock")
            val slotDir = File(baseDir, "i0")
            val extJar = File(slotDir, "ext.jar")
            val engineJar = File(slotDir, "engine.jar")
            val readyMarker = File(slotDir, ".ready")
            val targetAbi = resolvePrimaryAbi()

            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    if (!readyMarker.exists() || !extJar.exists() || !engineJar.exists()) {
                        slotDir.deleteRecursively()
                        slotDir.mkdirs()
                        decryptAsset(context, "ext-crypt", extJar)
                        decryptAsset(context, "engine-crypt", engineJar)
                        extractLibs(engineJar, slotDir, targetAbi)
                        readyMarker.createNewFile()
                    }
                }
            }

            extJar.setReadOnly()
            engineJar.setReadOnly()

            val bootLoader = findBootClassLoader()
            val extLoader = DexClassLoader(extJar.path, slotDir.path, null, bootLoader)
            val nativeLibPath = resolveNativeLibPath(File(slotDir, "lib"))
            val engineLoader = DexClassLoader(engineJar.path, slotDir.path, nativeLibPath, extLoader)
            this.engineLoader = engineLoader

            val entryClass = engineLoader.loadClass("o.e.d")
            val jClass = engineLoader.loadClass("o.e.j")
            val method = entryClass.getDeclaredMethod(
                "exec",
                Integer.TYPE,
                Array<Any>::class.java
            ).apply { isAccessible = true }
            execMethod = method

            val procName = android.app.Application.getProcessName()
            hostPkgName = context.packageName
            if (procName.contains(":proxy.")) {
                GmsSignatureSpoof.captureHostSignatures(context)
                File(context.cacheDir, "profiles").mkdirs()
            }

            method.invoke(null, OP_ATTACH_BASE, arrayOf<Any>(context))
            if (procName.contains(":proxy.")) {
                seedVirtualAndroidId(context)

                ensureIoHookLoaded()
                val patched = nativeInit(jClass, context.packageName)
                PersistentLog.i(TAG, "vdroid_io patched $patched GOT slots in $procName")
            }
            baseAttached = true
            PersistentLog.i(TAG, "attachBase complete")
        }
    }

    override fun onAppCreate() {
        if (appCreated) return
        synchronized(this) {
            if (appCreated) return
            val m = execMethod ?: return
            m.invoke(null, OP_APP_CREATE, emptyArray<Any>())
            appCreated = true
            if (android.app.Application.getProcessName().contains(":proxy.")) {
                GmsSignatureSpoof.installIfProxy()
                scheduleGuestStartupFix(hostPkgName)
            }
            PersistentLog.i(TAG, "onAppCreate complete")
        }
    }

    private fun seedVirtualAndroidId(context: Context) {
        val id = runCatching {
            val file = File("/data/user/0/${context.packageName}/rootfs/data/user/0/com.google.android.gms/shared_prefs/checkin.xml")
            Regex("androidId\" value=\"(\\d+)\"").find(file.readText())?.groupValues?.get(1)
        }.getOrNull() ?: return
        runCatching {
            val cls = (engineLoader ?: return).loadClass("org.waxmoon.engine.sk0")
            val inst = cls.getDeclaredField("f").get(null)
            cls.getMethod("c", Integer.TYPE, Integer.TYPE, String::class.java, String::class.java)
                .invoke(inst, 0, 1, "android_id", id)
            PersistentLog.i(TAG, "Seeded virtual Settings.Secure android_id=$id")
        }.onFailure { PersistentLog.w(TAG, "Seed virtual android_id failed", it) }
        runCatching {
            val dbFile = File("/data/user/0/${context.packageName}/rootfs/data/user/0/com.google.android.gms/databases/gservices.db")
            dbFile.parentFile?.mkdirs()
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
                db.execSQL("CREATE TABLE IF NOT EXISTS main (name TEXT PRIMARY KEY, value TEXT)")
                db.execSQL("CREATE TABLE IF NOT EXISTS overrides (name TEXT PRIMARY KEY, value TEXT)")
                db.execSQL("CREATE TABLE IF NOT EXISTS saved_system (name TEXT PRIMARY KEY, value TEXT)")
                db.execSQL("CREATE TABLE IF NOT EXISTS saved_secure (name TEXT PRIMARY KEY, value TEXT)")
                db.version = 3
                db.execSQL("INSERT OR REPLACE INTO main(name, value) VALUES('android_id', ?)", arrayOf(id))
            }
            PersistentLog.i(TAG, "Seeded GServices android_id=$id")
        }.onFailure { PersistentLog.w(TAG, "Seed GServices android_id failed", it) }
    }

    private fun scheduleGuestStartupFix(hostPkg: String) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var attempts = 0
        val runnable = object : Runnable {
            override fun run() {
                if (CompatQuirks.applyForGuestApplications(hostPkg) || ++attempts >= 25) return
                handler.postDelayed(this, 200L)
            }
        }
        handler.post(runnable)
    }

    override fun startAdmin(): Boolean {
        exec(OP_ADMIN_PREPARE)
        exec(OP_ADMIN_START)
        val latch = CountDownLatch(1)
        exec(OP_ADMIN_WAIT, latch)
        return latch.await(8000L, TimeUnit.MILLISECONDS)
    }

    override fun listInstalledPackages(userId: Int): Set<String> {
        return (exec(OP_LIST_PKGS, 0, userId) as? List<*>)
            ?.filterIsInstance<String>()
            ?.toSet()
            ?: emptySet()
    }

    override fun installPackage(
        hostPackage: String,
        apkPath: String,
        replaceExisting: Boolean,
        userId: Int
    ): CloneResult {
        val flag = if (replaceExisting) INSTALL_FLAG_REPLACE else INSTALL_FLAG_CLONE
        val res = exec(OP_INSTALL_PKG, hostPackage, apkPath, flag, userId) as? List<*>
        val codeStr = res?.getOrNull(0)?.toString()
        val msg = res?.getOrNull(1)?.toString() ?: "Unknown response: $res"
        val code = codeStr?.toIntOrNull() ?: -110
        val ok = code == -1 || code == 1
        return CloneResult(ok, code, msg)
    }

    override fun uninstallPackage(guestPackage: String, userId: Int, reason: String) {
        exec(OP_UNINSTALL_PKG, guestPackage, userId, reason)
    }

    override fun clearData(guestPackage: String, userId: Int) {
        exec(OP_CLEAR_DATA, guestPackage, userId, "clearData")
    }

    override fun forceStop(guestPackage: String, userId: Int) {
        exec(OP_FORCE_STOP, guestPackage, userId, "forceStop")
    }

    override fun getLaunchIntent(guestPackage: String, userId: Int): Intent? {
        return exec(OP_LAUNCH_INTENT_FOR_PKG, guestPackage, userId) as? Intent
    }

    override suspend fun reserveProcess(userId: Int, launchIntent: Intent): ProcessReservation? {
        return withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine { cont ->
                val cb = InvocationHandler { _, _, args ->
                    val status = args?.getOrNull(0) as? Int
                    if (status == 0 && cont.isActive) {
                        val bundle = args.getOrNull(1) as? Bundle
                        val reservation = if (bundle != null) {
                            ProcessReservation(
                                slavePackage = bundle.getString("slave").orEmpty(),
                                pidIndex = bundle.getInt("pidIndex", -1),
                                startSeq = bundle.getInt("startSeq", -1),
                                ipcReq = bundle.getBinder("ipcReq")
                            )
                        } else {
                            null
                        }
                        cont.resume(reservation)
                    }
                    null
                }
                val rc = exec(OP_RESERVE_PROC, cb, userId, launchIntent, null, 0) as? Int
                if (rc != 0 && cont.isActive) {
                    cont.resume(null)
                }
            }
        }
    }

    override fun launchIntent(launchIntent: Intent, userId: Int): Int {
        return (exec(OP_LAUNCH_INTENT, launchIntent, null, userId) as? Int) ?: -1
    }

    fun onProviderCreate(role: EngineProviderRole, context: Context?) {
        val opcode = when (role) {
            EngineProviderRole.ADMIN -> OP_ADMIN_PROVIDER_CREATE
            EngineProviderRole.ASSIST -> OP_ASSIST_PROVIDER_CREATE
            EngineProviderRole.TOOL -> OP_TOOL_PROVIDER_CREATE
            EngineProviderRole.PROXY -> return
        }
        exec(opcode, context)
    }

    fun callProvider(role: EngineProviderRole, method: String, arg: String?, extras: Bundle?): Bundle? {
        val opcode = when (role) {
            EngineProviderRole.ADMIN -> OP_ADMIN_PROVIDER_CALL
            EngineProviderRole.ASSIST -> OP_ASSIST_PROVIDER_CALL
            EngineProviderRole.TOOL -> OP_TOOL_PROVIDER_CALL
            EngineProviderRole.PROXY -> OP_PROXY_CALL
        }
        return exec(opcode, method, arg, extras) as? Bundle
    }

    fun rewriteProxyUri(uri: Uri): Uri? = exec(OP_REWRITE_URI, uri) as? Uri

    fun onAssistCreate(activity: Activity) {
        exec(OP_ASSIST_CREATE, activity)
    }

    fun onAssistSlotCreate(activity: Activity) {
        exec(OP_ASSIST_SLOT_CREATE, activity)
    }

    private fun exec(opcode: Int, vararg args: Any?): Any? {
        val m = execMethod ?: error("DexWaxmoonEngine not initialized")
        return m.invoke(null, opcode, args)
    }

    private fun ensureIoHookLoaded() {
        if (!ioHookLoaded) {
            System.loadLibrary("vdroid_io")
            ioHookLoaded = true
        }
    }

    @JvmStatic
    external fun nativeInit(jClass: Class<*>, hostPkg: String): Int

    private fun decryptAsset(context: Context, assetName: String, target: File) {
        target.parentFile?.mkdirs()
        context.assets.open(assetName).use { input ->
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
    }

    private fun extractLibs(engineJar: File, targetDir: File, targetAbi: String?) {
        val canonicalRoot = targetDir.canonicalPath
        val abiPrefix = targetAbi?.let { "lib/$it/" }
        val buf = ByteArray(IO_BUFFER_SIZE)
        ZipFile(engineJar).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.name.startsWith("lib/") || entry.isDirectory) continue
                if (abiPrefix != null && !entry.name.startsWith(abiPrefix)) continue
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalPath.startsWith(canonicalRoot)) {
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

    private fun resolvePrimaryAbi(): String? {
        return Build.SUPPORTED_64_BIT_ABIS.firstOrNull()
            ?: Build.SUPPORTED_32_BIT_ABIS.firstOrNull()
    }

    private fun resolveNativeLibPath(libDir: File): String {
        val abis = Build.SUPPORTED_64_BIT_ABIS.takeIf { it.isNotEmpty() }
            ?: Build.SUPPORTED_32_BIT_ABIS
        val dirs = abis.map { File(libDir, it) }.filter { it.isDirectory }
        return if (dirs.isNotEmpty()) {
            dirs.joinToString(File.pathSeparator) { it.path }
        } else {
            libDir.path
        }
    }

    private fun findBootClassLoader(): ClassLoader {
        var cl = DexWaxmoonEngine::class.java.classLoader
        while (cl?.parent != null) {
            cl = cl.parent
        }
        return cl ?: ClassLoader.getSystemClassLoader()
    }
}
