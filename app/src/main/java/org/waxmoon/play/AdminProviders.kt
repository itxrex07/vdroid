package org.waxmoon.play

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.ark.vdroid.waxmoon.engine.DexWaxmoonEngine
import com.ark.vdroid.waxmoon.engine.EngineProviderRole
import com.ark.vdroid.waxmoon.engine.VirtualEngine

open class OpcodeProvider(
    private val role: EngineProviderRole,
    private val engine: VirtualEngine = DexWaxmoonEngine
) : ContentProvider() {
    override fun onCreate(): Boolean {
        engine.onProviderCreate(role, context)
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return engine.callProvider(role, method, arg, extras)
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

class AdminProvider : OpcodeProvider(EngineProviderRole.ADMIN)
class AssistProvider : OpcodeProvider(EngineProviderRole.ASSIST)
class ToolProvider : OpcodeProvider(EngineProviderRole.TOOL)
