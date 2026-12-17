package dev.flutterlauncher.runner

import android.content.Context
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.DraftBuildInputs
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.DigestInputStream
import java.security.MessageDigest

/** Reuse one validated source archive after hashing the current workspace, including direct Dart writes. */
internal class FrozenInputs private constructor(val project: String, val revision: ByteArray,
        private val entry: String, private val format: Int, private val packageRevision: String,
        private val declarations: ByteArray, private val archiveSize: Long, private val checksum: ByteArray) {
    fun restore(context: Context, privateFile: ((OutputStream) -> Unit) -> ParcelFileDescriptor): DraftBuildInputs? {
        val file = cache(context)
        return try {
            val stream = synchronized(DevelopmentCache) {
                if (last !== this || file.length() != archiveSize) return null
                file.inputStream()
            }
            val hash = MessageDigest.getInstance("SHA-256")
            val copy = stream.use { input ->
                privateFile { out -> DigestInputStream(input, hash).use { it.copyTo(out, 65536) } }
            }
            if (!hash.digest().contentEquals(checksum) || copy.statSize != archiveSize) {
                copy.close()
                return null
            }
            try {
                DraftBuildInputs().also {
                    it.entry = entry
                    it.dataFormat = format
                    it.revision = revision.clone()
                    it.packageRevision = packageRevision
                    it.declarations = privateFile { out -> out.write(declarations) }
                    it.archive = copy
                }
            } catch (failure: Throwable) { copy.close(); throw failure }
        } catch (_: IOException) { null }
    }

    companion object {
        @Volatile var last: FrozenInputs? = null
            private set
        private fun cache(context: Context) = context.cacheDir.resolve("jit-kernels/last-input.zip")

        fun remember(context: Context, project: String, inputs: DraftBuildInputs): Unit = synchronized(DevelopmentCache) {
            val target = cache(context)
            val archive = requireNotNull(inputs.archive)
            if (archive.statSize !in 1L..64L * 1024 * 1024) return
            try {
                Files.createDirectories(target.parentFile!!.toPath())
                val temp = Files.createTempFile(target.parentFile!!.toPath(), ".input-", ".zip")
                try {
                    val hash = MessageDigest.getInstance("SHA-256")
                    File("/proc/self/fd/${archive.fd}").inputStream().use { raw ->
                        DigestInputStream(raw, hash).use { input -> Files.newOutputStream(temp).use { input.copyTo(it, 65536) } }
                    }
                    val caps = File("/proc/self/fd/${inputs.declarations.fd}").readBytes()
                    Files.move(temp, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    last = FrozenInputs(project, inputs.revision.clone(), inputs.entry, inputs.dataFormat,
                        inputs.packageRevision, caps, archive.statSize, hash.digest())
                } finally { Files.deleteIfExists(temp) }
            } catch (error: IOException) { android.util.Log.w("RunnerCompiler", "Could not cache frozen sources", error) }
        }

        fun forget(context: Context, project: String) = synchronized(DevelopmentCache) {
            if (last == null || last?.project == project) {
                last = null
                cache(context).delete()
            }
        }
    }
}
