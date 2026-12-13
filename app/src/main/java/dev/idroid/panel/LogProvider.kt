// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** Exposes read-only ZIP log archives from cache/logs/ via scoped content URIs. */
class LogProvider : ContentProvider() {
    companion object {
        fun dir(c: Context): File = File(c.cacheDir, "logs")

        fun uri(c: Context, f: File): Uri = Uri.Builder()
            .scheme("content")
            .authority("${c.packageName}.logs")
            .appendPath(f.name)
            .build()
    }

    @Throws(FileNotFoundException::class)
    private fun file(uri: Uri): File {
        val name = uri.lastPathSegment
        if (name == null || name.contains("/") || name.startsWith(".")) {
            throw FileNotFoundException(uri.toString())
        }
        val ctx = context ?: throw FileNotFoundException(uri.toString())
        val f = File(dir(ctx), name)
        if (!f.isFile) throw FileNotFoundException(uri.toString())
        return f
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "application/zip"

    @Throws(FileNotFoundException::class)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read-only: $uri")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val f = try {
            file(uri)
        } catch (_: FileNotFoundException) {
            return null
        }
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val columns = mutableListOf<String>()
        val values = mutableListOf<Any>()
        for (col in cols) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> {
                    columns += col
                    values += f.name
                }
                OpenableColumns.SIZE -> {
                    columns += col
                    values += f.length()
                }
            }
        }
        val cursor = MatrixCursor(columns.toTypedArray(), 1)
        cursor.addRow(values.toTypedArray())
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException()
}
