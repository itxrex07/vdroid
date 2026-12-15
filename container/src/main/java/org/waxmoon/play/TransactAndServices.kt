package org.waxmoon.play

import android.app.Service
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder

class TransactProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == "transact" && extras != null) {
            extras.classLoader = TransactProvider::class.java.classLoader
            if (extras.getInt("transact_cmd") == 3) {
                @Suppress("DEPRECATION")
                val uri = extras.getParcelable<Uri>("authority")
                if (uri != null) {
                    context?.contentResolver?.acquireUnstableContentProviderClient(uri)?.close()
                }
            }
        }
        return null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}

open class StubBinderService : Service() {
    private val binder = Binder()
    override fun onBind(intent: Intent?): IBinder = binder
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY
}

class AdminService : StubBinderService()
class AssistService : StubBinderService()
class CompatAdminService : StubBinderService()
