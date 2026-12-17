package dev.flutterlauncher.contract

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream

/** Owns one end of a socket pair. Shutdown wakes both directions before the descriptor is released. */
class DebugChannel(private val fd: ParcelFileDescriptor) : Closeable {
    val input = FileInputStream(fd.fileDescriptor)
    val output = FileOutputStream(fd.fileDescriptor)
    private var closed = false

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        runCatching { Os.shutdown(fd.fileDescriptor, OsConstants.SHUT_RDWR) }
        fd.close()
    }
}
