package com.ark.vdroid.container

import android.app.Application
import android.content.Context
import android.util.Log
import com.ark.vdroid.waxmoon.engine.AndroidHostPackageSource
import com.ark.vdroid.waxmoon.engine.DexWaxmoonEngine
import com.ark.vdroid.waxmoon.engine.PersistentLog
import com.ark.vdroid.waxmoon.engine.ProxyGuestCompat
import com.ark.vdroid.waxmoon.engine.VirtualEngine
import java.io.File

/**
 * Top-level entry point for embedding the vdroid Container SDK in a **Host** [Application].
 *
 * Call [attachBase] in [Application.attachBaseContext] and [onCreate] in [Application.onCreate],
 * then guard Host-only initialization with [isHostMainProcess].
 */
object ContainerSdk {
    internal val CONTAINER_PROCESS_MARKERS = listOf(":admin", ":assist", ":tool", ":analyze.", ":proxy.")

    @Volatile
    private var config: ContainerConfig = ContainerConfig()

    @Volatile
    private var containerInstance: Container? = null

    private val lock = Any()

    /**
     * Attaches the Container runtime to the **Host** [Application] before [Application.onCreate].
     *
     * Must be invoked in every process (including `:admin`, `:analyze.*`, and `:proxy.*`)
     * right after `super.attachBaseContext(base)`.
     */
    fun attachBase(app: Application, config: ContainerConfig = ContainerConfig()) {
        this.config = config
        PersistentLog.configure(
            context = app,
            logger = config.logger,
            installCrashHandler = config.installCrashHandler
        )
        ProxyGuestCompat.configure(
            hostAppClass = app.javaClass.name,
            gmsCompatMode = config.gmsCompatMode,
            edgeToEdgeGuestFix = config.edgeToEdgeGuestFix
        )
        DexWaxmoonEngine.attachBase(app)
    }

    /**
     * Completes Container runtime initialization inside [Application.onCreate].
     *
     * Must be invoked in every process before checking [isHostMainProcess].
     */
    fun onCreate(app: Application) {
        DexWaxmoonEngine.onAppCreate()
    }

    /**
     * Returns `true` when running in the **Host**'s main process (not a Container worker process).
     *
     * Use this in [Application.onCreate] to skip Host-only setup (DI, databases, WorkManager)
     * inside `:admin`, `:analyze.*`, and `:proxy.*` processes.
     */
    fun isHostMainProcess(context: Context): Boolean = !isContainerProcess(context)

    /**
     * Returns `true` when running inside a Container-managed worker process
     * (`:admin`, `:assist`, `:tool`, `:analyze.*`, or `:proxy.*`).
     */
    fun isContainerProcess(context: Context): Boolean {
        val processName = runCatching { Application.getProcessName() }.getOrNull().orEmpty()
        return isContainerProcessName(processName)
    }

    internal fun isContainerProcessName(processName: String): Boolean {
        val suffix = processName.substringAfter(':', "")
        if (suffix.isEmpty()) return false
        val colonSuffix = ":$suffix"
        return CONTAINER_PROCESS_MARKERS.any { colonSuffix.startsWith(it) }
    }

    /**
     * Returns the singleton [Container] instance for the **Host** application.
     */
    fun container(context: Context): Container {
        containerInstance?.let { return it }
        synchronized(lock) {
            containerInstance?.let { return it }
            val appCtx = context.applicationContext ?: context
            return createContainer(
                appContext = appCtx,
                engine = DexWaxmoonEngine,
                hostPackages = AndroidHostPackageSource(appCtx)
            ).also { containerInstance = it }
        }
    }

    internal fun createContainer(
        appContext: Context,
        engine: VirtualEngine,
        hostPackages: com.ark.vdroid.waxmoon.engine.HostPackageSource
    ): Container = DefaultContainer(appContext, engine, hostPackages)
}

/**
 * Configuration for [ContainerSdk.attachBase].
 *
 * @property logger Sink for Container runtime diagnostics. Defaults to [ContainerLogger.Logcat].
 * @property installCrashHandler Whether to install a global uncaught-exception handler for logging.
 *   Defaults to `false` so Host crash reporters (e.g., Crashlytics, Sentry) are not overridden.
 * @property gmsCompatMode Controls GMS signature-spoofing in `:proxy.*` processes for microG compatibility.
 * @property edgeToEdgeGuestFix Applies edge-to-edge window styling to Guest App activities.
 */
data class ContainerConfig(
    val logger: ContainerLogger = ContainerLogger.Logcat,
    val installCrashHandler: Boolean = false,
    val gmsCompatMode: GmsCompatMode = GmsCompatMode.AUTO,
    val edgeToEdgeGuestFix: Boolean = true,
)

/**
 * Controls GMS signature-spoofing inside `:proxy.*` Guest App processes.
 */
enum class GmsCompatMode {
    /** Automatically spoof GMS signatures when microG is detected in the Container. */
    AUTO,
    /** Always enable GMS signature-spoofing in proxy processes. */
    ENABLED,
    /** Disable GMS signature-spoofing in proxy processes. */
    DISABLED,
}

/**
 * Logging sink for Container runtime diagnostics.
 */
interface ContainerLogger {
    fun log(level: Level, tag: String, message: String, throwable: Throwable? = null)

    enum class Level { DEBUG, INFO, WARN, ERROR }

    /** Writes Container logs to Android Logcat only. */
    object Logcat : ContainerLogger {
        override fun log(level: Level, tag: String, message: String, throwable: Throwable?) {
            when (level) {
                Level.DEBUG -> if (throwable != null) Log.d(tag, message, throwable) else Log.d(tag, message)
                Level.INFO -> if (throwable != null) Log.i(tag, message, throwable) else Log.i(tag, message)
                Level.WARN -> if (throwable != null) Log.w(tag, message, throwable) else Log.w(tag, message)
                Level.ERROR -> if (throwable != null) Log.e(tag, message, throwable) else Log.e(tag, message)
            }
        }
    }

    /**
     * Writes Container logs asynchronously to `<filesDir>/logs/` with automatic TTL pruning
     * and optional Logcat mirroring.
     */
    class File(
        val maxRetentionHours: Int = 24,
        val mirrorToLogcat: Boolean = true,
    ) : ContainerLogger {
        init {
            require(maxRetentionHours > 0) { "maxRetentionHours must be > 0" }
        }

        override fun log(level: Level, tag: String, message: String, throwable: Throwable?) {
            if (!mirrorToLogcat) return
            Logcat.log(level, tag, message, throwable)
        }
    }
}
