package com.ark.vdroid.waxmoon.engine

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Production [VirtualEngine] adapter backed by encrypted DEX assets and `vdroid_io` GOT hooks.
 */
object DexWaxmoonEngine : VirtualEngine {
    private const val TAG = "DexWaxmoonEngine"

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

    private class ProcessReservation(
        val slavePackage: String,
        val pidIndex: Int,
        val startSeq: Int,
        val ipcReq: IBinder?
    )

    @Volatile
    private var execMethod: Method? = null

    @Volatile
    private var baseAttached = false

    @Volatile
    private var appCreated = false

    @Volatile
    private var ioHookLoaded = false

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var hostPkgName: String = ""

    override fun attachBase(context: Context) {
        if (baseAttached && execMethod != null) return
        synchronized(this) {
            if (baseAttached && execMethod != null) return
            val ctx = context.applicationContext ?: context
            appContext = ctx
            hostPkgName = context.packageName

            val loader = EngineBootstrap.loadEngineClassLoader(context)
            val entryClass = loader.loadClass("o.e.d")
            val jClass = loader.loadClass("o.e.j")
            val method = entryClass.getDeclaredMethod(
                "exec",
                Integer.TYPE,
                Array<Any>::class.java
            ).apply { isAccessible = true }
            execMethod = method

            val procName = Application.getProcessName()
            val isProxy = procName.contains(":proxy.")

            method.invoke(null, OP_ATTACH_BASE, arrayOf<Any>(context))
            if (isProxy) {
                ProxyGuestCompat.onProxyAttachBase(context, loader)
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
            if (Application.getProcessName().contains(":proxy.")) {
                ProxyGuestCompat.onProxyAppCreate(hostPkgName)
            }
            PersistentLog.i(TAG, "onAppCreate complete")
        }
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

    override suspend fun launchIntent(
        launchIntent: Intent,
        userId: Int,
        launchAssist: (suspend (Intent) -> Unit)?
    ): Int {
        if (launchAssist != null) {
            val reservation = withContext(Dispatchers.IO) {
                reserveProcess(userId, launchIntent)
            }
            PersistentLog.i(
                TAG,
                "reserveProc(${launchIntent.component?.packageName}) slave=${reservation?.slavePackage} pidIndex=${reservation?.pidIndex} startSeq=${reservation?.startSeq}"
            )
            if (reservation != null &&
                reservation.slavePackage.isNotEmpty() &&
                reservation.pidIndex >= 0 &&
                reservation.startSeq >= 0
            ) {
                withContext(Dispatchers.IO) {
                    prewarmProxySlot(reservation.pidIndex)
                }
                val assistIntent = Intent()
                    .setClassName(reservation.slavePackage, "org.waxmoon.play.proxy.AssistActivity\$P${reservation.pidIndex}")
                    .putExtra("reserveProc", true)
                launchAssist(assistIntent)
                reservation.ipcReq?.let { ipcReq ->
                    withContext(Dispatchers.IO) {
                        transactIpcReq(ipcReq)
                    }
                }
            }
        }
        return withContext(Dispatchers.IO) {
            (exec(OP_LAUNCH_INTENT, launchIntent, null, userId) as? Int) ?: -1
        }
    }

    override fun onProviderCreate(role: EngineProviderRole, context: Context?) {
        val opcode = when (role) {
            EngineProviderRole.ADMIN -> OP_ADMIN_PROVIDER_CREATE
            EngineProviderRole.ASSIST -> OP_ASSIST_PROVIDER_CREATE
            EngineProviderRole.TOOL -> OP_TOOL_PROVIDER_CREATE
            EngineProviderRole.PROXY -> return
        }
        exec(opcode, context)
    }

    override fun callProvider(role: EngineProviderRole, method: String, arg: String?, extras: Bundle?): Bundle? {
        val opcode = when (role) {
            EngineProviderRole.ADMIN -> OP_ADMIN_PROVIDER_CALL
            EngineProviderRole.ASSIST -> OP_ASSIST_PROVIDER_CALL
            EngineProviderRole.TOOL -> OP_TOOL_PROVIDER_CALL
            EngineProviderRole.PROXY -> OP_PROXY_CALL
        }
        return exec(opcode, method, arg, extras) as? Bundle
    }

    override fun rewriteProxyUri(uri: Uri): Uri? = exec(OP_REWRITE_URI, uri) as? Uri

    override fun onAssistCreate(activity: Activity) {
        exec(OP_ASSIST_CREATE, activity)
    }

    override fun onAssistSlotCreate(activity: Activity) {
        exec(OP_ASSIST_SLOT_CREATE, activity)
    }

    private suspend fun reserveProcess(userId: Int, launchIntent: Intent): ProcessReservation? {
        return withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine { cont ->
                val cb = InvocationHandler { _, _, args ->
                    val status = args?.getOrNull(0) as? Int
                    if (cont.isActive) {
                        if (status == 0) {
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
                        } else {
                            cont.resume(null)
                        }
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

    private fun prewarmProxySlot(pidIndex: Int) {
        val ctx = appContext ?: return
        runCatching {
            ctx.contentResolver
                .acquireUnstableContentProviderClient("${ctx.packageName}:ProxyProvider.p$pidIndex")
                ?.close()
        }.onFailure { t ->
            PersistentLog.w(TAG, "prewarmProxySlot(p$pidIndex) failed: ${t.message}")
        }
    }

    private fun transactIpcReq(ipcReq: IBinder) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken("ipc.hip.request")
            if (ipcReq.transact(3, data, reply, 0)) {
                reply.readException()
            }
        } catch (e: Exception) {
            PersistentLog.w(TAG, "ipcReq transact(3) failed: ${e.message}")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun exec(opcode: Int, vararg args: Any?): Any? {
        val m = execMethod ?: error("DexWaxmoonEngine not initialized")
        return try {
            m.invoke(null, opcode, args)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    private fun ensureIoHookLoaded() {
        if (!ioHookLoaded) {
            System.loadLibrary("vdroid_io")
            ioHookLoaded = true
        }
    }

    @JvmStatic
    external fun nativeInit(jClass: Class<*>, hostPkg: String): Int
}
