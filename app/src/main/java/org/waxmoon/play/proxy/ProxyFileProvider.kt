package org.waxmoon.play.proxy

import android.content.ContentProvider
import android.content.ContentProviderClient
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import com.ark.vdroid.waxmoon.engine.DexWaxmoonEngine
import com.ark.vdroid.waxmoon.engine.PersistentLog
import com.ark.vdroid.waxmoon.engine.VirtualEngine
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

open class ProxyFileProvider @JvmOverloads constructor(
    private val rewriteUri: (Uri) -> Uri? = { uri ->
        val engine: VirtualEngine = DexWaxmoonEngine
        engine.rewriteProxyUri(uri)
    }
) : ContentProvider() {
    private val clientCache = ConcurrentHashMap<String, ContentProviderClient>()

    override fun onCreate(): Boolean = true

    override fun shutdown() {
        clientCache.values.forEach { runCatching { it.close() } }
        clientCache.clear()
        super.shutdown()
    }

    private fun rewrite(uri: Uri): Uri? = rewriteUri(uri)

    private fun getOrAcquireClient(authority: String): ContentProviderClient? {
        clientCache[authority]?.let { return it }
        val resolver = context?.contentResolver ?: return null
        val client = resolver.acquireUnstableContentProviderClient(authority) ?: return null
        val existing = clientCache.putIfAbsent(authority, client)
        return if (existing != null) {
            client.close()
            existing
        } else {
            client
        }
    }

    private fun evictClient(authority: String, stale: ContentProviderClient) {
        if (clientCache.remove(authority, stale)) {
            runCatching { stale.close() }
        }
    }

    private inline fun <T> withTargetClient(
        uri: Uri,
        onError: (Exception) -> T,
        block: (ContentProviderClient, Uri) -> T
    ): T {
        val target = rewrite(uri) ?: return onError(FileNotFoundException(uri.toString()))
        val authority = target.authority ?: return onError(FileNotFoundException(uri.toString()))
        var client = getOrAcquireClient(authority) ?: return onError(FileNotFoundException(uri.toString()))
        return try {
            block(client, target)
        } catch (_: DeadObjectException) {
            evictClient(authority, client)
            client = getOrAcquireClient(authority) ?: return onError(FileNotFoundException(uri.toString()))
            try {
                block(client, target)
            } catch (e: Exception) {
                onError(e)
            }
        } catch (e: SecurityException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            PersistentLog.w("ProxyFileProvider", "Proxy call failed for $uri", e)
            onError(e)
        }
    }

    override fun bulkInsert(uri: Uri, values: Array<out ContentValues>): Int =
        withTargetClient(uri, onError = { 0 }) { client, target ->
            client.bulkInsert(target, values)
        }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        withTargetClient(uri, onError = { 0 }) { client, target ->
            client.delete(target, selection, selectionArgs)
        }

    override fun getType(uri: Uri): String? =
        withTargetClient(uri, onError = { null }) { client, target ->
            client.getType(target)
        }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        withTargetClient(uri, onError = { null }) { client, target ->
            client.insert(target, values)
        }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? =
        withTargetClient(uri, onError = { null }) { client, target ->
            client.query(target, projection, selection, selectionArgs, sortOrder)
        }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int =
        withTargetClient(uri, onError = { 0 }) { client, target ->
            client.update(target, values, selection, selectionArgs)
        }

    private inline fun <T> openWithFallback(
        uri: Uri,
        crossinline fallback: () -> T,
        block: (ContentProviderClient, Uri) -> T
    ): T = withTargetClient(
        uri,
        onError = { e ->
            if (e is FileNotFoundException) fallback()
            else throw FileNotFoundException(uri.toString()).apply { initCause(e) }
        },
        block = block
    )

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? =
        openWithFallback(uri, { super.openFile(uri, mode) }) { client, target ->
            client.openFile(target, mode)
        }

    override fun openFile(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor? =
        openWithFallback(uri, { super.openFile(uri, mode, signal) }) { client, target ->
            client.openFile(target, mode, signal)
        }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? =
        openWithFallback(uri, { super.openAssetFile(uri, mode) }) { client, target ->
            client.openAssetFile(target, mode)
        }

    override fun openAssetFile(
        uri: Uri,
        mode: String,
        signal: CancellationSignal?
    ): AssetFileDescriptor? =
        openWithFallback(uri, { super.openAssetFile(uri, mode, signal) }) { client, target ->
            client.openAssetFile(target, mode, signal)
        }

    override fun openTypedAssetFile(
        uri: Uri,
        mimeTypeFilter: String,
        opts: Bundle?
    ): AssetFileDescriptor? =
        openWithFallback(uri, { super.openTypedAssetFile(uri, mimeTypeFilter, opts) }) { client, target ->
            client.openTypedAssetFileDescriptor(target, mimeTypeFilter, opts)
        }

    override fun openTypedAssetFile(
        uri: Uri,
        mimeTypeFilter: String,
        opts: Bundle?,
        signal: CancellationSignal?
    ): AssetFileDescriptor? =
        openWithFallback(uri, { super.openTypedAssetFile(uri, mimeTypeFilter, opts, signal) }) { client, target ->
            if (Build.VERSION.SDK_INT >= 29) {
                client.openTypedAssetFile(target, mimeTypeFilter, opts, signal)
            } else {
                client.openTypedAssetFileDescriptor(target, mimeTypeFilter, opts, signal)
            }
        }
}
