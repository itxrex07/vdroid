package org.waxmoon.play.analyze

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

open class AnalyzeProvider : ContentProvider() {
    private val appThreadBinder = Binder()

    override fun onCreate(): Boolean = false

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == "acquire") {
            return Bundle().apply { putBinder("appThread", appThreadBinder) }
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

    override fun getType(uri: Uri): String = ""
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    class P0 : AnalyzeProvider()
    class P1 : AnalyzeProvider()
    class P2 : AnalyzeProvider()
    class P3 : AnalyzeProvider()
    class P4 : AnalyzeProvider()
    class P5 : AnalyzeProvider()
    class P6 : AnalyzeProvider()
    class P7 : AnalyzeProvider()
    class P8 : AnalyzeProvider()
    class P9 : AnalyzeProvider()
    class P10 : AnalyzeProvider()
    class P11 : AnalyzeProvider()
    class P12 : AnalyzeProvider()
    class P13 : AnalyzeProvider()
    class P14 : AnalyzeProvider()
    class P15 : AnalyzeProvider()
    class P16 : AnalyzeProvider()
    class P17 : AnalyzeProvider()
    class P18 : AnalyzeProvider()
    class P19 : AnalyzeProvider()
}
