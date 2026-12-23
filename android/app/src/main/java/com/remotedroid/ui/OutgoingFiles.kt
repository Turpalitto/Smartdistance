package com.remotedroid.ui

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import com.remotedroid.core.*
import kotlinx.coroutines.*

internal fun ContentResolver.selectedFiles(files: List<Uri>): List<BulkItem> {
    require(files.size in 1..1000)
    return files.distinct().map { uri ->
        require(uri.scheme == "content")
        requireNotNull(query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null)).use {
            require(it.moveToFirst() && !it.isNull(1))
            BulkItem(it.getString(0) ?: "file.bin", it.getLong(1)) { requireNotNull(openInputStream(uri)) }
        }
    }
}

internal suspend fun ContentResolver.selectedFolder(tree: Uri): List<ArchiveEntry> {
    require(tree.scheme == "content")
    val root = DocumentsContract.getTreeDocumentId(tree)
    val seen = hashSetOf(root)
    val queue = ArrayDeque<Pair<String, String>>()
    queue.add(root to "")
    val result = mutableListOf<ArchiveEntry>()
    val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
    while (queue.isNotEmpty()) {
        val (parent, prefix) = queue.removeFirst()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        requireNotNull(query(children, columns, null, null, null)).use { cursor ->
            require(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
            while (cursor.moveToNext()) {
                currentCoroutineContext().ensureActive()
                val id = requireNotNull(cursor.getString(0))
                require(seen.add(id) && result.size < 10000)
                val path = prefix + archiveSegment(cursor.getString(1))
                require(path.length <= 1024)
                if (cursor.getString(2) == Document.MIME_TYPE_DIR) {
                    queue.add(id to "$path/")
                    result.add(ArchiveEntry(path, 0, null))
                } else {
                    require(!cursor.isNull(3))
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    result.add(ArchiveEntry(path, cursor.getLong(3)) { requireNotNull(openInputStream(uri)) })
                }
            }
        }
    }
    return result.sortedBy { it.path }
}

// Single process. Remove interrupted staging files once, before the first new ZIP.
internal object FolderCache {
    private var initialized = false
    @Synchronized fun clean(cache: java.io.File) {
        if (initialized) return
        cache.listFiles()?.filter { it.name.startsWith("sd-folder-") && it.name.endsWith(".zip") }
            ?.forEach { it.delete() }
        initialized = true
    }
    fun create(cache: java.io.File): java.io.File {
        clean(cache)
        return java.io.File.createTempFile("sd-folder-", ".zip", cache)
    }
}
