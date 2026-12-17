package dev.flutterlauncher.contract

import android.os.ParcelFileDescriptor
import android.system.ErrnoException

/** Linux descriptor operations without relying on Android's non-public API 26 Java bindings. */
object DescriptorOptions {
    init { System.loadLibrary("launcher_descriptors") }

    private external fun timeout(fd: Int, sending: Boolean, millis: Int): Int
    private external fun flags(fd: Int): Int

    fun setTimeout(file: ParcelFileDescriptor, sending: Boolean, millis: Int) {
        require(millis > 0)
        val error = timeout(file.fd, sending, millis)
        if (error != 0) throw ErrnoException("setsockopt", error)
    }

    fun status(file: ParcelFileDescriptor): Int {
        val result = flags(file.fd)
        if (result < 0) throw ErrnoException("fcntl", -result)
        return result
    }
}
