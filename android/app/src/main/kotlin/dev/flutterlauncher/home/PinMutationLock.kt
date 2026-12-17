package dev.flutterlauncher.home

import android.content.Context
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.locks.ReentrantLock

internal class PinMutationLock private constructor(private val channel: FileChannel) : AutoCloseable {
    override fun close() {
        try { channel.close() }
        catch (failure: java.io.IOException) { throw IllegalStateException("无法释放快捷方式锁", failure) }
        finally { local.unlock() }
    }
    companion object {
        private val local = ReentrantLock()
        @JvmStatic fun acquire(context: Context): PinMutationLock {
            local.lock()
            try {
                val path = context.noBackupFilesDir.toPath().resolve("shortcut-pins.lock")
                val channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                return try { channel.lock(); PinMutationLock(channel) }
                catch (failure: Exception) { channel.close(); throw failure }
            } catch (failure: Exception) {
                local.unlock()
                throw IllegalStateException("无法锁定系统快捷方式", failure)
            }
        }
    }
}
