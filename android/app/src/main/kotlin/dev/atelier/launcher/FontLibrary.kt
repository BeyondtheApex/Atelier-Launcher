package dev.atelier.launcher

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

internal class FontLibrary(private val context: Context) {
    private val root = context.filesDir.toPath().resolve(DIRECTORY)

    private fun metadata(path: Path): Map<String, Any> {
        val name = path.fileName.toString()
        return mapOf("id" to name.take(64), "label" to label(name), "bytes" to Files.size(path))
    }

    @Throws(IOException::class)
    fun list(): List<Map<String, Any>> = buildList {
        add(mapOf("id" to SYSTEM, "label" to context.getString(R.string.font_system), "bytes" to 0L))
        if (Files.isDirectory(root)) Files.newDirectoryStream(root).use { entries ->
            addAll(entries.filter { published(it.fileName.toString()) }.mapNotNull {
                try { metadata(it) } catch (_: NoSuchFileException) { null }
            }.sortedBy { it.getValue("label") as String })
        }
    }

    private fun find(id: String?): Path {
        if (id == null || !DIGEST.matches(id)) throw HostError("invalid_argument", "Invalid imported font ID")
        if (Files.isDirectory(root)) Files.newDirectoryStream(root, "$id--*").use { files ->
            files.firstOrNull()?.let { return it }
        }
        throw HostError("font_missing", "Font is no longer installed")
    }

    @Throws(IOException::class)
    fun read(id: String?): ByteArray = try { Files.readAllBytes(find(id)) }
        catch (_: NoSuchFileException) { throw HostError("font_missing", "Font is no longer installed") }

    @Throws(IOException::class)
    fun remove(id: String?) {
        val path = find(id)
        ProfileStore(context).use { store ->
            val db = store.writableDatabase
            CommonProfiles.transaction(db) {
                val used = db.rawQuery("SELECT 1 FROM scope_values WHERE instance=? AND value=? LIMIT 1",
                    arrayOf(CommonProfiles.FONTS, requireNotNull(id))).use { it.moveToFirst() }
                if (used) throw HostError("in_use", "有 Profile 或预览正在使用此字体，请先更换。")
                Files.deleteIfExists(path)
            }
        }
    }

    private fun displayName(uri: Uri): String {
        val raw = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (raw.isNullOrBlank()) return "Font"
        return buildString {
            var bytes = 0
            val chars = raw.codePoints().iterator()
            while (chars.hasNext()) {
                val point = chars.nextInt()
                val part = if (Character.isISOControl(point) || point == '/'.code || point == 92) "_"
                    else String(Character.toChars(point))
                bytes += part.toByteArray(Charsets.UTF_8).size
                if (bytes > 160) break
                append(part)
            }
        }
    }

    @Throws(IOException::class)
    fun clearInterruptedImports() = synchronized(importLock) {
        if (Files.isDirectory(root)) Files.newDirectoryStream(root, "import-*.tmp").use { stages ->
            stages.forEach { Files.deleteIfExists(it) }
        }
    }

    @Throws(IOException::class)
    fun importFile(uri: Uri): Map<String, Any> {
        val name = displayName(uri)
        return synchronized(importLock) {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException(context.getString(R.string.font_invalid))
            input.use { stream ->
                ImportedFile.read(stream, root, 32L * 1024 * 1024).use { file ->
                    Files.newDirectoryStream(root, "${file.digest}--*").use { matches ->
                        matches.firstOrNull()?.let { return metadata(it) }
                    }
                    if (!valid(file.stage)) throw IOException(context.getString(R.string.font_invalid))
                    metadata(Files.move(file.stage, root.resolve("${file.digest}--$name"), ATOMIC_MOVE))
                }
            }
        }
    }

    companion object {
        const val DIRECTORY = "user-fonts"
        const val SYSTEM = "system"
        private val DIGEST = Regex("[a-f0-9]{64}")
        private val importLock = Any()

        @JvmStatic fun published(filename: String) = filename.length > 66 &&
            filename.substring(64, 66) == "--" && DIGEST.matches(filename.take(64))
        @JvmStatic fun label(filename: String) = filename.substring(66)

        private fun valid(path: Path): Boolean = RandomAccessFile(path.toFile(), "r").use { font ->
            val size = font.length()
            if (size < 12 || font.readInt() !in setOf(0x00010000, 0x4f54544f)) return false
            val count = font.readUnsignedShort()
            val directoryEnd = 12L + 16L * count
            if (count == 0 || directoryEnd > size) return false
            font.seek(12)
            val tags = HashSet<Int>()
            var head = -1L
            var cmap = -1L
            var maxp = -1L
            repeat(count) {
                val tag = font.readInt()
                font.readInt() // checksum
                val offset = Integer.toUnsignedLong(font.readInt())
                val length = Integer.toUnsignedLong(font.readInt())
                if (offset < directoryEnd || offset + length > size || !tags.add(tag)) return false
                when (tag) {
                    0x68656164 -> if (length >= 54) head = offset
                    0x636d6170 -> if (length >= 12) cmap = offset
                    0x6d617870 -> if (length >= 6) maxp = offset
                }
            }
            if (head < 0 || cmap < 0 || maxp < 0) return false
            font.seek(head + 12)
            if (font.readInt() != 0x5f0f3cf5) return false
            font.seek(maxp + 4)
            if (font.readUnsignedShort() == 0) return false
            font.seek(cmap)
            font.readUnsignedShort() == 0 && font.readUnsignedShort() > 0
        }
    }
}
