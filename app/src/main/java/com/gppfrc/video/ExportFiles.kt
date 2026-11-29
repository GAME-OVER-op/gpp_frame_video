package com.gppfrc.video

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.InputStream
import java.io.OutputStream

internal class ExportFiles(private val context: Context) {
    private val resolver = context.contentResolver
    private val journal = context.getSharedPreferences("export-journal", Context.MODE_PRIVATE)

    fun stage(): File {
        val dir = File(context.cacheDir, "exports")
        if (Build.VERSION.SDK_INT >= 29) recoverPending()
        check(dir.isDirectory || dir.mkdirs()) { "cannot create export cache" }
        dir.listFiles()?.filter { it.name.startsWith("stage-") }?.forEach { it.delete() }
        return File.createTempFile("stage-", ".mp4", dir)
    }

    fun publish(file: File, checkActive: () -> Unit): Uri {
        check(file.length() > 0) { "empty MP4" }
        val name = "GPP_FRC_${System.currentTimeMillis()}.mp4"
        if (Build.VERSION.SDK_INT >= 29) {
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/GPP FRC Video")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }) ?: throw ExportProblem(R.string.error_save)
            var published = false
            try {
                check(journal.edit().putString("pending", uri.toString()).commit())
                val stream = resolver.openOutputStream(uri) ?: throw ExportProblem(R.string.error_save)
                stream.use { output -> file.inputStream().use { copy(it, output, checkActive) } }
                checkActive()
                val rows = resolver.update(uri, ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }, null, null)
                if (rows != 1) throw ExportProblem(R.string.error_save)
                published = true
                return uri
            } finally {
                // Keep the journal entry if deletion failed, so recovery can retry.
                if (published || runCatching { resolver.delete(uri, null, null) }.isSuccess) {
                    journal.edit().remove("pending").apply()
                }
            }
        }

        val directory = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: throw ExportProblem(R.string.error_save)
        val result = File(directory, name)
        val partial = File(directory, "$name.part")
        directory.listFiles()?.filter { it.name.startsWith("GPP_FRC_") && it.name.endsWith(".part") }
            ?.forEach { it.delete() }
        try {
            partial.outputStream().use { output -> file.inputStream().use { copy(it, output, checkActive) } }
            checkActive()
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", result)
            if (!partial.renameTo(result)) throw ExportProblem(R.string.error_save)
            return uri
        } finally {
            partial.delete()
        }
    }

    private fun recoverPending() {
        val uri = journal.getString("pending", null)?.let(Uri::parse) ?: return
        // A crash just after publication must not delete a completed gallery entry.
        resolver.query(uri, arrayOf(MediaStore.Video.Media.IS_PENDING), null, null, null)?.use {
            if (it.moveToFirst() && it.getInt(0) == 1) resolver.delete(uri, null, null)
        }
        journal.edit().remove("pending").apply()
    }

    companion object {
        fun copy(input: InputStream, output: OutputStream, checkActive: () -> Unit) {
            val buffer = ByteArray(256 * 1024)
            while (true) {
                checkActive()
                val read = input.read(buffer)
                if (read < 0) return
                output.write(buffer, 0, read)
            }
        }
    }
}
