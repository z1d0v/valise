package dev.valise.android.sync

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dev.valise.android.crypto.EncryptedFileStore
import java.io.File

object LocalStorageExporter {

    /**
     * Save a decrypted copy from Valise's encrypted internal cache into Android's standard user
     * filesystem (`Downloads/Valise/...`) via scoped MediaStore — zero special permissions needed.
     */
    fun storeLocally(
        context: Context,
        cachedFile: File,
        relPath: String,
        fileCrypto: EncryptedFileStore? = null
    ): String {
        val fileName = cachedFile.name
        val subDir = relPath.substringBeforeLast('/', "")
        val mime = guessMime(fileName)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relativeDest = if (subDir.isEmpty()) {
                "${Environment.DIRECTORY_DOWNLOADS}/Valise"
            } else {
                "${Environment.DIRECTORY_DOWNLOADS}/Valise/$subDir"
            }
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, relativeDest)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                ?: throw IllegalStateException("Could not create entry in Downloads")
            resolver.openOutputStream(uri)?.use { out ->
                if (fileCrypto != null) fileCrypto.copyDecryptedTo(cachedFile, out)
                else cachedFile.inputStream().use { it.copyTo(out) }
            }
            cv.clear()
            cv.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, cv, null, null)
            return "$relativeDest/$fileName"
        } else {
            @Suppress("DEPRECATION")
            val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val target = File(File(base, "Valise"), relPath)
            target.parentFile?.mkdirs()
            target.outputStream().use { out ->
                if (fileCrypto != null) fileCrypto.copyDecryptedTo(cachedFile, out)
                else cachedFile.inputStream().use { it.copyTo(out) }
            }
            return target.absolutePath
        }
    }

    /**
     * Import a user-picked file directly into Valise's encrypted self-contained Drive.
     */
    fun importContentUri(
        context: Context,
        uri: Uri,
        destDir: File,
        fileCrypto: EncryptedFileStore? = null
    ): File {
        destDir.mkdirs()
        var displayName = "file_${System.currentTimeMillis()}"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val n = c.getString(idx)
                    if (!n.isNullOrBlank()) displayName = n
                }
            }
        }
        val safeName = displayName.replace('/', '_').replace('\\', '_')
        val dst = File(destDir, safeName)
        context.contentResolver.openInputStream(uri)?.use { input ->
            if (fileCrypto != null) {
                fileCrypto.writeEncryptedFromStream(input, dst)
            } else {
                dst.outputStream().use { out -> input.copyTo(out) }
            }
        } ?: throw IllegalStateException("Unable to read selected file")
        return dst
    }

    /**
     * Recursively import an existing user-picked folder (SAF OpenDocumentTree) into Valise's
     * encrypted self-contained Drive, preserving subfolders (including empty ones).
     */
    fun importFolderTreeUri(
        context: Context,
        treeUri: Uri,
        targetParentDir: File,
        fileCrypto: EncryptedFileStore? = null
    ): Pair<String, Int> {
        val resolver = context.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)

        var rootName = rootDocId.substringAfterLast(':').substringAfterLast('/').ifBlank {
            "folder_${System.currentTimeMillis()}"
        }
        resolver.query(
            rootDocUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getString(0)
                if (!n.isNullOrBlank()) rootName = n
            }
        }

        val safeRootName = rootName.replace('/', '_').replace('\\', '_').trim().ifBlank { "Folder" }
        val rootDest = File(targetParentDir, safeRootName).apply { mkdirs() }
        var filesImported = 0

        fun walk(parentDocId: String, destDir: File) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val childId = cursor.getString(0) ?: continue
                    val rawName = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2) ?: ""
                    val safeName = rawName.replace('/', '_').replace('\\', '_').trim()
                    if (safeName.isEmpty() || safeName == "." || safeName == "..") continue

                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        val subDir = File(destDir, safeName).apply { mkdirs() }
                        walk(childId, subDir)
                    } else {
                        val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        val dstFile = File(destDir, safeName)
                        runCatching {
                            resolver.openInputStream(childUri)?.use { input ->
                                if (fileCrypto != null) {
                                    fileCrypto.writeEncryptedFromStream(input, dstFile)
                                } else {
                                    dstFile.outputStream().use { out -> input.copyTo(out) }
                                }
                                filesImported++
                            }
                        }
                    }
                }
            }
        }

        walk(rootDocId, rootDest)
        return Pair(safeRootName, filesImported)
    }

    private fun prepareReadableTemp(
        context: Context,
        cachedFile: File,
        fileCrypto: EncryptedFileStore?
    ): File {
        if (fileCrypto == null || !fileCrypto.isEncryptedFile(cachedFile)) return cachedFile
        val tmpDir = File(context.cacheDir, "open_tmp").apply { mkdirs() }
        val outFile = File(tmpDir, cachedFile.name)
        outFile.outputStream().use { out -> fileCrypto.copyDecryptedTo(cachedFile, out) }
        return outFile
    }

    fun clearOpenTempCache(context: Context) {
        val tmpDir = File(context.cacheDir, "open_tmp")
        if (tmpDir.exists()) tmpDir.deleteRecursively()
        val pdfDir = File(context.cacheDir, "pdf_tmp")
        if (pdfDir.exists()) pdfDir.deleteRecursively()
    }

    fun openCachedFile(context: Context, file: File, fileCrypto: EncryptedFileStore? = null) {
        val readable = prepareReadableTemp(context, file, fileCrypto)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", readable)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, guessMime(readable.name))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "Open ${readable.name}"))
    }

    fun shareCachedFile(context: Context, file: File, fileCrypto: EncryptedFileStore? = null) {
        val readable = prepareReadableTemp(context, file, fileCrypto)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", readable)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = guessMime(readable.name)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share ${readable.name}"))
    }

    private fun guessMime(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
