package ai.walnut.app.sandbox

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest

class FileTooLarge(val bytes: Long) : Exception("file is larger than ${ShareRules.MAX_BYTES shr 20} MB")

/**
 * Exports a verified `/work` file to the phone's `Download/Walnut/` folder
 * (using MediaStore on Android 10+ so no storage permission is required).
 */
class ShareExporter(private val context: Context) {

    suspend fun export(file: GatedFile, requestedName: String): SharedFile = withContext(Dispatchers.IO) {
        if (!ShareRules.plainName(requestedName)) {
            throw SandboxError("invalid_arguments", "name: must be a plain file name", recoverable = true)
        }
        val name = ShareRules.fitName(requestedName)
        if (file.size > ShareRules.MAX_BYTES) throw FileTooLarge(file.size)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            copyOutMediaStore(file.input(), name)
        } else {
            copyOutLegacy(file.input(), name)
        }
    }

    private suspend fun copyOutMediaStore(input: InputStream, name: String): SharedFile {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return copyOutLegacy(input, name)
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/${ShareRules.EXPORT_DIR_NAME}/")
            mimeOf(name)?.let { put(MediaStore.Downloads.MIME_TYPE, it) }
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore insert failed")
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            resolver.openOutputStream(uri)!!.use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    size += n
                    if (size > ShareRules.MAX_BYTES) throw FileTooLarge(size)
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                }
            }
            currentCoroutineContext().ensureActive()
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        val actual = displayName(uri) ?: name
        return SharedFile(
            name = actual,
            size = size,
            savedAs = "Download/${ShareRules.EXPORT_DIR_NAME}/$actual",
            uri = uri.toString(),
            sha256 = digest.digest().joinToString("") { "%02x".format(it) },
        )
    }

    private suspend fun copyOutLegacy(input: InputStream, name: String): SharedFile {
        val externalDownloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        val baseDir = externalDownloads ?: File(context.filesDir, Environment.DIRECTORY_DOWNLOADS)
        val dir = File(baseDir, ShareRules.EXPORT_DIR_NAME)
        dir.mkdirs()
        var target = File(dir, name)
        var counter = 2
        while (target.exists() && counter < 1000) {
            val dot = name.lastIndexOf('.')
            val numbered = if (dot > 0) "${name.substring(0, dot)} ($counter)${name.substring(dot)}" else "$name ($counter)"
            target = File(dir, numbered)
            counter++
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            FileOutputStream(target).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    size += n
                    if (size > ShareRules.MAX_BYTES) throw FileTooLarge(size)
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                }
            }
        } catch (e: Throwable) {
            runCatching { target.delete() }
            throw e
        }
        val savedAs = if (externalDownloads != null) {
            "Android/data/${context.packageName}/files/Download/${ShareRules.EXPORT_DIR_NAME}/${target.name}"
        } else {
            "Download/${ShareRules.EXPORT_DIR_NAME}/${target.name}"
        }
        return SharedFile(
            name = target.name,
            size = size,
            savedAs = savedAs,
            uri = Uri.fromFile(target).toString(),
            sha256 = digest.digest().joinToString("") { "%02x".format(it) },
        )
    }

    /** Cleans up stale IS_PENDING rows left behind if the process died mid-export. */
    fun cleanPending() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val resolver = context.contentResolver
        val selection =
            "${MediaStore.MediaColumns.IS_PENDING} = 1 AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?"
        val selectionArgs = arrayOf(
            "${Environment.DIRECTORY_DOWNLOADS}/${ShareRules.EXPORT_DIR_NAME}/%",
            context.packageName,
        )
        val ids = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val args = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID), args, null)
        } else {
            @Suppress("DEPRECATION")
            val pendingUri = MediaStore.setIncludePending(MediaStore.Downloads.EXTERNAL_CONTENT_URI)
            resolver.query(pendingUri, arrayOf(MediaStore.MediaColumns._ID), selection, selectionArgs, null)
        }?.use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0)) }
        }.orEmpty()
        for (id in ids) {
            runCatching { resolver.delete(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id), null, null) }
        }
    }

    private fun displayName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private fun mimeOf(name: String): String? =
        name.substringAfterLast('.', "").lowercase().takeIf { it.isNotEmpty() }?.let {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(it)
        }
}
