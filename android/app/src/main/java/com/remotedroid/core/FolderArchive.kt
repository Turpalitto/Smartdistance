package com.remotedroid.core

import java.io.*
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*

internal data class ArchiveEntry(val path: String, val size: Long, val read: (() -> InputStream)?)

internal fun archiveSegment(name: String): String {
    require(name.isNotBlank() && name.length <= 255 && !name.endsWith('.') && !name.endsWith(' '))
    require(name.none { it.isISOControl() || it in "/\\:*?\"<>|" })
    return name
}

internal suspend fun packFolder(entries: List<ArchiveEntry>, target: File) {
    require(entries.size in 1..10000)
    val names = HashSet<String>()
    var total = 0L
    entries.forEach {
        require(it.path.length <= 1024 && names.add(it.path.lowercase()))
        it.path.split('/').forEach(::archiveSegment)
        require(it.size in 0..BULK_MAX && (it.read != null || it.size == 0L))
        total += it.size
    }
    require(total <= BULK_MAX && target.usableSpace > total + 64L * 1024 * 1024)
    val buffer = ByteArray(65536)
    ZipOutputStream(target.outputStream().buffered()).use { zip ->
        zip.setLevel(1)
        for (item in entries) {
            currentCoroutineContext().ensureActive()
            zip.putNextEntry(ZipEntry(item.path + if (item.read == null) "/" else "").apply {
                time = 946684800000L
            })
            item.read?.invoke()?.use { input ->
                var remaining = item.size
                while (remaining > 0) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    require(count > 0)
                    zip.write(buffer, 0, count)
                    remaining -= count
                }
                require(input.read() == -1)
            }
            zip.closeEntry()
        }
    }
    require(target.length() in 1..BULK_MAX)
}
