package dev.flutterlauncher.home

import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Single-pass, bounded import. Only a complete, synced file can be published. */
@JvmRecord
internal data class ImportedFile(val stage: Path, val digest: String, val size: Long) : AutoCloseable {
    @Throws(IOException::class)
    fun publish() {
        Files.move(stage, stage.resolveSibling(digest), StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING)
    }

    @Throws(IOException::class)
    override fun close() { Files.deleteIfExists(stage) }

    companion object {
        @JvmStatic
        @Throws(IOException::class)
        fun read(input: InputStream, directory: Path, limit: Long): ImportedFile {
            Files.createDirectories(directory)
            val stage = Files.createTempFile(directory, "import-", ".tmp")
            var complete = false
            try {
                val hash = MessageDigest.getInstance("SHA-256")
                var size = 0L
                val buffer = ByteArray(64 * 1024)
                FileOutputStream(stage.toFile()).use { output ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        if (size > limit) throw IOException("导入文件超过大小限制")
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
                val file = ImportedFile(stage, BuildManifest.hex(hash.digest()), size)
                complete = true
                return file
            } finally {
                if (!complete) Files.deleteIfExists(stage)
            }
        }
    }
}
