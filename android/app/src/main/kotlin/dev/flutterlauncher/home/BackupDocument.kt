package dev.flutterlauncher.home

import android.content.Context
import android.net.Uri
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.zip.ZipInputStream

internal object BackupDocument {
    @JvmStatic
    @Throws(IOException::class)
    fun unpack(context: Context, uri: Uri, destination: Path) {
        val source = context.contentResolver.openInputStream(uri) ?: throw IOException("无法读取备份")
        source.buffered().use { input ->
            ZipInputStream(input).use { zip ->
                var entries = 0
                var total = 0L
                val buffer = ByteArray(65536)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val limit = BackupManifest.limit(entry.name)
                    if (++entries > 50000 || entry.isDirectory) throw IOException("备份条目无效")
                    val path = destination.resolve(entry.name)
                    Files.createDirectories(path.parent)
                    Files.newOutputStream(path, CREATE_NEW).buffered().use { output ->
                        var size = 0L
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            size += count
                            total += count
                            if (size > limit || total > BackupManifest.MAX_BYTES) throw IOException("备份超过容量限制")
                            output.write(buffer, 0, count)
                        }
                    }
                }
                // The ZIP decoder stops at the central directory. A reliable provider can still
                // report a failed transfer at EOF, after returning every manifest and data byte.
                var remaining = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    remaining += count
                    if (remaining > BackupManifest.MAX_BYTES) throw IOException("备份超过容量限制")
                }
            }
        }
    }
}
