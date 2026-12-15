package com.ark.vdroid.waxmoon.engine

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.View
import android.view.WindowManager
import com.ark.vdroid.container.GmsCompatMode
import java.io.File
import java.io.RandomAccessFile
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Deep `:proxy.*` guest compatibility module.
 * Owns host signature capture, `android_id` seeding (`checkin.xml` -> `sk0` & `gservices.db`),
 * `IPackageManager` spoofing ([GmsSignatureSpoof]), `AttributionSource` alignment, and OkHttp startup.
 */
object ProxyGuestCompat {
    private const val TAG = "ProxyGuestCompat"
    private val ANDROID_ID_REGEX = Regex("androidId\" value=\"(\\d+)\"")
    private val hookedApps: MutableSet<Application> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))

    @Volatile
    private var hostAppClassName: String? = null

    @Volatile
    private var gmsCompatMode: GmsCompatMode = GmsCompatMode.AUTO

    @Volatile
    private var edgeToEdgeGuestFix: Boolean = true

    internal fun configure(
        hostAppClass: String?,
        gmsCompatMode: GmsCompatMode,
        edgeToEdgeGuestFix: Boolean
    ) {
        this.hostAppClassName = hostAppClass
        this.gmsCompatMode = gmsCompatMode
        this.edgeToEdgeGuestFix = edgeToEdgeGuestFix
    }

    internal fun isHostApplication(appClassName: String?, hostClassName: String? = hostAppClassName): Boolean {
        return !hostClassName.isNullOrBlank() && appClassName == hostClassName
    }

    fun onProxyAttachBase(context: Context, engineLoader: ClassLoader?) {
        if (gmsCompatMode != GmsCompatMode.DISABLED) {
            GmsSignatureSpoof.captureHostSignatures(context)
        }
        File(context.cacheDir, "profiles").mkdirs()
        seedVirtualAndroidId(context.dataDir, engineLoader)
    }

    fun onProxyAppCreate(hostPackageName: String) {
        if (gmsCompatMode != GmsCompatMode.DISABLED) {
            GmsSignatureSpoof.installIfProxy()
        }
        scheduleGuestStartupFix(hostPackageName)
    }

    internal fun parseCheckinAndroidId(checkinXml: File): String? {
        if (!checkinXml.exists()) return null
        return runCatching {
            ANDROID_ID_REGEX.find(checkinXml.readText())?.groupValues?.get(1)
        }.getOrNull()
    }

    private fun seedVirtualAndroidId(dataDir: File, engineLoader: ClassLoader?) {
        val gmsRoot = File(dataDir, "rootfs/data/user/0/com.google.android.gms")
        val id = parseCheckinAndroidId(File(gmsRoot, "shared_prefs/checkin.xml")) ?: return
        runCatching {
            val cls = (engineLoader ?: return).loadClass("org.waxmoon.engine.sk0")
            val inst = cls.getDeclaredField("f").get(null)
            cls.getMethod("c", Integer.TYPE, Integer.TYPE, String::class.java, String::class.java)
                .invoke(inst, 0, 1, "android_id", id)
            PersistentLog.i(TAG, "Seeded virtual Settings.Secure android_id=$id")
        }.onFailure { PersistentLog.w(TAG, "Seed virtual android_id failed", it) }

        runCatching {
            val dbFile = File(gmsRoot, "databases/gservices.db")
            val idMarker = File(gmsRoot, "databases/.android_id_seeded")
            if (dbFile.exists() && idMarker.exists() && runCatching { idMarker.readText().trim() }.getOrNull() == id) {
                return@runCatching
            }
            dbFile.parentFile?.mkdirs()
            val lockFile = File(gmsRoot, "databases/.gservices.lock")
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
                        db.execSQL("CREATE TABLE IF NOT EXISTS main (name TEXT PRIMARY KEY, value TEXT)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS overrides (name TEXT PRIMARY KEY, value TEXT)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS saved_system (name TEXT PRIMARY KEY, value TEXT)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS saved_secure (name TEXT PRIMARY KEY, value TEXT)")
                        db.version = 3
                        db.execSQL("INSERT OR REPLACE INTO main(name, value) VALUES('android_id', ?)", arrayOf(id))
                    }
                    idMarker.writeText(id)
                }
            }
            PersistentLog.i(TAG, "Seeded GServices android_id=$id")
        }.onFailure { PersistentLog.w(TAG, "Seed GServices android_id failed", it) }
    }

    private fun scheduleGuestStartupFix(hostPkg: String) {
        val handler = Handler(Looper.getMainLooper())
        var attempts = 0
        val runnable = object : Runnable {
            override fun run() {
                if (applyForGuestApplications(hostPkg) || ++attempts >= 25) return
                handler.postDelayed(this, 200L)
            }
        }
        handler.post(runnable)
    }

    private fun applyForGuestApplications(hostPackageName: String): Boolean {
        return runCatching {
            val atCls = Class.forName("android.app.ActivityThread")
            val at = atCls.getMethod("currentActivityThread").invoke(null) ?: return false
            val appsField = atCls.getDeclaredField("mAllApplications").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val apps = appsField.get(at) as? List<Application> ?: return false
            var foundGuest = false
            for (app in apps) {
                if (isHostApplication(app.javaClass.name)) continue
                foundGuest = true
                if (gmsCompatMode != GmsCompatMode.DISABLED) {
                    GmsSignatureSpoof.installIfProxy(app)
                }
                alignContextIdentity(app, hostPackageName)
                initOkHttpAndStartup(app)
                if (edgeToEdgeGuestFix) {
                    installEdgeToEdgeHook(app)
                }
            }
            if (foundGuest && edgeToEdgeGuestFix) {
                applyEdgeToEdgeToExistingActivities(atCls, at)
            }
            foundGuest
        }.getOrDefault(false)
    }

    @SuppressLint("PrivateApi")
    private fun alignContextIdentity(app: Application, hostPackageName: String) {
        val guestPkg = app.packageName
        if (guestPkg.isNullOrBlank() || guestPkg == hostPackageName) return
        val base = (app as? ContextWrapper)?.baseContext ?: return
        runCatching {
            val cls = base.javaClass
            runCatching {
                val opField = cls.getDeclaredField("mOpPackageName").apply { isAccessible = true }
                if (opField.get(base) == hostPackageName) {
                    opField.set(base, guestPkg)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    val attrField = cls.getDeclaredField("mAttributionSource").apply { isAccessible = true }
                    val current = attrField.get(base) as? AttributionSource
                    if (current != null && current.packageName == hostPackageName) {
                        val updated = AttributionSource.Builder(Process.myUid())
                            .setPackageName(guestPkg)
                            .setAttributionTag(current.attributionTag)
                            .setNext(current.next)
                            .build()
                        attrField.set(base, updated)
                        PersistentLog.i(TAG, "Aligned AttributionSource for $guestPkg")
                    }
                }
            }
        }
    }

    private fun initOkHttpAndStartup(app: Application) {
        val cl = app.classLoader
        val okHttpInited = runCatching {
            val okHttpCls = Class.forName("okhttp3.OkHttp", false, cl)
            val instance = okHttpCls.getField("INSTANCE").get(null)
            okHttpCls.getMethod("initialize", Context::class.java).invoke(instance, app)
            true
        }.getOrDefault(false)
        val platformInited = runCatching {
            val initCls = Class.forName("okhttp3.internal.platform.PlatformInitializer", true, cl)
            val inst = initCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            initCls.getMethod("create", Context::class.java).invoke(inst, app)
            true
        }.getOrDefault(false)
        if (okHttpInited || platformInited) {
            PersistentLog.i(TAG, "Startup shim for ${app.packageName}: okHttp=$okHttpInited platform=$platformInited")
        }
    }

    private fun installEdgeToEdgeHook(app: Application) {
        if (!hookedApps.add(app)) return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                applyEdgeToEdge(activity)
            }

            override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
                applyEdgeToEdge(activity)
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    @SuppressLint("PrivateApi")
    private fun applyEdgeToEdgeToExistingActivities(atCls: Class<*>, at: Any) {
        runCatching {
            val mActivitiesField = atCls.getDeclaredField("mActivities").apply { isAccessible = true }
            val records = (mActivitiesField.get(at) as? Map<*, *>)?.values ?: return
            for (record in records) {
                if (record == null) continue
                val actField = record.javaClass.getDeclaredField("activity").apply { isAccessible = true }
                val activity = actField.get(record) as? Activity ?: continue
                if (!isHostApplication(activity.application?.javaClass?.name)) {
                    applyEdgeToEdge(activity)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun applyEdgeToEdge(activity: Activity) {
        runCatching {
            val window = activity.window ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
            } else {
                window.decorView.systemUiVisibility = (
                    window.decorView.systemUiVisibility
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isStatusBarContrastEnforced = false
                window.isNavigationBarContrastEnforced = false
            }
        }
    }
}
