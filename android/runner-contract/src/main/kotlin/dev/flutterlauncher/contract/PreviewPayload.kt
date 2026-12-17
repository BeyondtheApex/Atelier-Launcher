package dev.flutterlauncher.contract

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Path

/** Binder carries small values inline and larger values in an unlinked, read-only regular file. */
fun packedPayload(cache: File, buffer: ByteBuffer, maxBytes: Int = CatalogQuery.MAX_BYTES): CatalogPayload {
    val payload = CatalogPayload()
    payload.size = buffer.remaining()
    require(payload.size in 1..maxBytes)
    if (payload.size <= 32768) payload.inlineBytes = ByteArray(payload.size).also { buffer.get(it) }
    else {
        val file = File.createTempFile("preview-payload-", ".tmp", cache)
        try {
            file.outputStream().use { out -> while (buffer.hasRemaining()) out.channel.write(buffer) }
            payload.file = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally { file.delete() }
    }
    return payload
}

fun CatalogPayload.unpack(maxBytes: Int = CatalogQuery.MAX_BYTES): ByteBuffer {
    val fd = file
    if (fd == null) {
        val bytes = requireNotNull(inlineBytes)
        require(bytes.size == size && size in 1..32768)
        return ByteBuffer.wrap(bytes)
    }
    return fd.use {
        val stat = Os.fstat(it.fileDescriptor)
        require(inlineBytes == null && size in 1..maxBytes && OsConstants.S_ISREG(stat.st_mode) && stat.st_size == size.toLong())
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = Os.pread(it.fileDescriptor, bytes, offset, size - offset, offset.toLong())
            require(n > 0)
            offset += n
        }
        ByteBuffer.wrap(bytes)
    }
}

// Imported fonts can be 32 MiB. Allow space for the method codec's success envelope.
fun storageReplyLimit(operation: String) = if (operation == "fonts.read") 32 * 1024 * 1024 + 16 else CatalogQuery.MAX_BYTES

fun trimPreviewCaptures(directory: Path, newest: Path) {
    val older = directory.toFile().listFiles { _, name -> name.endsWith(".png") && name != newest.fileName.toString() } ?: return
    var bytes = newest.toFile().length()
    for ((index, file) in older.sortedByDescending(File::lastModified).withIndex()) {
        bytes += file.length()
        if (index >= 11 || bytes > 24L * 1024 * 1024) file.delete()
    }
}
