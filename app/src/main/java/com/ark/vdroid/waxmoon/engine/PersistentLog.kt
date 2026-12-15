package com.ark.vdroid.waxmoon.engine

import android.app.Application
import android.content.Context
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue

/**
 * Multi-process persistent logger with automatic TTL pruning.
 * Each process writes asynchronously to `<filesDir>/logs/<YYYY-MM-DD>.log`
 * so main-thread callers never block on disk I/O.
 */
object PersistentLog {
    private const val LOG_DIR = "logs"
    private const val DEFAULT_TTL_MS = 24L * 60 * 60 * 1000L // 24 hours
    private const val QUEUE_CAPACITY = 1024

    private val queue = LinkedBlockingQueue<String>(QUEUE_CAPACITY)
    private val dayFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd", Locale.US)
    }
    private val lineTimeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    @Volatile
    private var logDir: File? = null

    @Volatile
    private var procTag: String = "main"

    @Volatile
    private var writerStarted = false

    fun init(context: Context, ttlMs: Long = DEFAULT_TTL_MS) {
        val dir = File(context.filesDir, LOG_DIR).apply { mkdirs() }
        logDir = dir
        val proc = runCatching { Application.getProcessName() }.getOrNull().orEmpty()
        procTag = proc.substringAfter(':', "main").ifEmpty { "main" }

        pruneExpired(dir, System.currentTimeMillis(), ttlMs)
        startWriterIfNeeded()
        installCrashHook()
    }

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        enqueue("I", tag, msg)
    }

    fun w(tag: String, msg: String, tr: Throwable? = null) {
        if (tr != null) Log.w(tag, msg, tr) else Log.w(tag, msg)
        val suffix = tr?.let { "\n${Log.getStackTraceString(it)}" }.orEmpty()
        enqueue("W", tag, "$msg$suffix")
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        if (tr != null) Log.e(tag, msg, tr) else Log.e(tag, msg)
        val suffix = tr?.let { "\n${Log.getStackTraceString(it)}" }.orEmpty()
        enqueue("E", tag, "$msg$suffix")
    }

    internal fun pruneExpired(dir: File, nowMs: Long, ttlMs: Long) {
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.isFile && nowMs - f.lastModified() > ttlMs) {
                f.delete()
            }
        }
    }

    private fun enqueue(level: String, tag: String, msg: String) {
        if (logDir == null) return
        val ts = lineTimeFormat.get()?.format(Date()) ?: ""
        val tid = android.os.Process.myTid()
        val line = "$ts [$procTag/$tid] $level/$tag: $msg\n"
        queue.offer(line)
    }

    private fun startWriterIfNeeded() {
        if (writerStarted) return
        synchronized(this) {
            if (writerStarted) return
            writerStarted = true
            val t = Thread({
                while (true) {
                    val first = try {
                        queue.take()
                    } catch (_: InterruptedException) {
                        continue
                    }
                    val dir = logDir ?: continue
                    val file = File(dir, "waxmoon-${dayFormat.get()?.format(Date())}.log")
                    runCatching {
                        BufferedOutputStream(FileOutputStream(file, true), 16 * 1024).use { out ->
                            out.write(first.toByteArray())
                            while (true) {
                                val next = queue.poll() ?: break
                                out.write(next.toByteArray())
                            }
                            out.flush()
                        }
                    }
                }
            }, "WaxmoonLogWriter").apply { isDaemon = true }
            t.start()
        }
    }

    private fun installCrashHook() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val dir = logDir
            if (dir != null) {
                runCatching {
                    val file = File(dir, "waxmoon-${dayFormat.get()?.format(Date())}.log")
                    val ts = lineTimeFormat.get()?.format(Date()) ?: ""
                    val msg = "$ts [$procTag] FATAL/${thread.name}: ${Log.getStackTraceString(throwable)}\n"
                    FileOutputStream(file, true).use { it.write(msg.toByteArray()) }
                }
            }
            prev?.uncaughtException(thread, throwable)
        }
    }
}
