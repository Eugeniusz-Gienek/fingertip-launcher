package io.github.eugeniusz_gienek.fingertip

import android.content.ClipData
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** The parts of a setup, so another device can take over some and keep the rest of its own. */
enum class SetupPart { APPS, NAMES, GESTURES, LOOK, SIZES, REST }

/** Your setup as a file: for keeping, and for handing it to another device. */
object SetupFile {
    const val NAME = "fingertip-launcher-setup.json"
    const val TYPE = "application/json"

    /** Even with a picture for every app it stays far below that. */
    private const val MAX_BYTES = 32 * 1024 * 1024

    private fun shared(context: Context) = File(File(context.cacheDir, "share"), NAME)

    private fun address(context: Context): Uri = Uri.parse("content://${context.packageName}.share/$NAME")

    /** Writes the file others may read, and returns what Android's share sheet needs to pass it on. */
    fun share(context: Context, json: String, title: String): Intent {
        val file = shared(context)
        file.parentFile?.mkdirs()
        file.writeText(json)
        val send = Intent(Intent.ACTION_SEND)
            .setType(TYPE)
            .putExtra(Intent.EXTRA_STREAM, address(context))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(NAME, address(context))
        return Intent.createChooser(send, title)
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
    }

    /** All of it as text. Anyone can offer us a file, so not more than makes sense. */
    fun read(input: InputStream): String {
        val bytes = input.readNBytes(MAX_BYTES + 1)
        if (bytes.size > MAX_BYTES) throw IOException("too big for a setup file")
        return bytes.toString(Charsets.UTF_8)
    }

    /** Hands out that one file, read-only, and only to the app you picked in the share sheet. */
    class Provider : ContentProvider() {
        override fun onCreate() = true

        private fun fileFor(uri: Uri): File =
            context?.takeIf { uri.lastPathSegment == NAME }?.let(::shared)?.takeIf { it.isFile } ?: throw FileNotFoundException(uri.toString())

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (mode != "r") throw FileNotFoundException("read-only")
            return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
            val file = try {
                fileFor(uri)
            } catch (e: FileNotFoundException) {
                return null
            }
            val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            return MatrixCursor(columns, 1).apply {
                addRow(
                    columns.map {
                        when (it) {
                            OpenableColumns.DISPLAY_NAME -> NAME
                            OpenableColumns.SIZE -> file.length()
                            else -> null
                        }
                    },
                )
            }
        }

        override fun getType(uri: Uri) = TYPE
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }
}
