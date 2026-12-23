package dev.atelier.launcher

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.LruCache
import androidx.annotation.RequiresApi
import org.json.JSONException
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

/** The manifest binds the device build to its code, resources, declarations and toolchain. */
internal object BuildManifest {
    const val NAME = "build.json"

    private data class Stamp(val device: Long, val inode: Long, val size: Long, val seconds: Long, val nanos: Long)
    private val verified = LruCache<Pair<Path, String>, List<Stamp>>(32)

    private fun members(mode: String): List<String> = listOf(
        if (mode == "jit") "application.dill" else "libapp.so",
        ProjectAssets.FILENAME, "declarations.json", "revision.sha256"
    )

    @JvmStatic @Throws(IOException::class)
    fun write(stage: Path, project: String, entry: String, dataFormat: Int, buildId: String,
              revision: ByteArray, mode: String, compileMicros: Long, remote: JSONObject) {
        try {
            val digests = JSONObject()
            for (name in members(mode)) {
                val hash = when (name) {
                    "libapp.so", "application.dill", ProjectAssets.FILENAME -> remote.getString(name)
                    else -> digest(stage.resolve(name))
                }
                require(hash.matches(Regex("[0-9a-f]{64}")))
                digests.put(name, hash)
            }
            val manifest = JSONObject()
                .put("format", 1).put("runnerOwned", true).put("project", project).put("build", buildId).put("mode", mode)
                .put("targets", OutputTargets.read(remote)).put("entry", entry).put("revision", hex(revision)).put("compileMicros", compileMicros)
                .put(DataFormat.KEY, dataFormat)
                .put("allowOtherWallpapers", remote.optBoolean("allowOtherWallpapers", true))
                .put("standaloneWallpaper", remote.optBoolean("standaloneWallpaper", true))
                .put("wallpaperSupport", OutputTargets.wallpaperSupport(remote))
                .put("engine", ProjectRevision.ENGINE).put("abi", Build.SUPPORTED_ABIS[0])
                .put("compiler", BuildConfig.DEVICE_COMPILER_ID).put("hostApi", HostOperations.VERSION)
                .put("nativeCatalog", NativeCatalog.VERSION).put("files", digests)
            Files.write(stage.resolve(NAME), manifest.toString().toByteArray())
        } catch (bad: JSONException) {
            throw IOException("无法生成产物清单", bad)
        }
    }

    @JvmStatic @JvmOverloads
    fun compatible(directory: Path, mode: String = "aot") = verify(directory, mode, metadataOnly = false)

    @JvmStatic @JvmOverloads
    fun candidate(directory: Path, mode: String = "aot") = verify(directory, mode, metadataOnly = true)

    private fun verify(directory: Path, mode: String, metadataOnly: Boolean): Boolean {
        if (mode != "jit" && mode != "aot") return false
        try {
            val files = if (metadataOnly) listOf("declarations.json", "revision.sha256") else members(mode)
            val key = directory to (if (metadataOnly) "metadata/$mode" else mode)
            val before = stamps(directory, files)
            if (before != null && before == verified.get(key)) return true
            val path = directory.resolve(NAME)
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > 16384) return false
            val manifest = JSONObject(Files.readAllBytes(path).toString(Charsets.UTF_8))
            if (metadataOnly && !manifest.optBoolean("runnerOwned")) return false
            DataFormat.read(manifest)
            OutputTargets.read(manifest)
            if (manifest.getInt("format") != 1 || manifest.getInt("hostApi") != HostOperations.VERSION ||
                manifest.has("nativeCatalog") && manifest.getInt("nativeCatalog") != NativeCatalog.VERSION ||
                manifest.getString("project") != directory.parent.fileName.toString() ||
                manifest.getString("build") != directory.fileName.toString() ||
                manifest.getString("abi") != Build.SUPPORTED_ABIS[0] || manifest.getString("engine") != ProjectRevision.ENGINE ||
                manifest.getString("compiler") != BuildConfig.DEVICE_COMPILER_ID || manifest.optString("mode", "aot") != mode ||
                manifest.getString("entry").isEmpty()) return false
            if (files.any { !Files.isRegularFile(directory.resolve(it), NOFOLLOW_LINKS) }) return false
            val revision = directory.resolve("revision.sha256")
            if (Files.size(revision) != 32L || hex(Files.readAllBytes(revision)) != manifest.getString("revision")) return false
            if (!metadataOnly) checkCode(directory, mode)
            val expected = manifest.getJSONObject("files")
            if (files.any { expected.getString(it) != digest(directory.resolve(it)) }) return false
            if (before != null) {
                if (before != stamps(directory, files)) return false
                verified.put(key, before)
            }
            return true
        } catch (_: IOException) { return false }
        catch (_: JSONException) { return false }
        catch (_: ErrnoException) { return false }
    }

    private fun stamps(root: Path, files: List<String>): List<Stamp>? {
        // Android 8.0 exposes whole-second ctime, so verify the bytes on each use.
        if (Build.VERSION.SDK_INT < 27) return null
        return (listOf(NAME) + files).map { stamp(root.resolve(it)) }
    }

    @RequiresApi(27)
    private fun stamp(path: Path): Stamp {
        val stat = Os.lstat(path.toString())
        if (!OsConstants.S_ISREG(stat.st_mode)) throw IOException("无效的产物文件")
        return Stamp(stat.st_dev, stat.st_ino, stat.st_size, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec)
    }

    private fun checkCode(directory: Path, mode: String) {
        if (mode == "jit") {
            DataInputStream(Files.newInputStream(directory.resolve("application.dill"))).use {
                if (it.readInt() != 0x90abcdef.toInt()) throw IOException("无效的 Dart Kernel 文件")
            }
            return
        }
        val header = ByteArray(64)
        DataInputStream(Files.newInputStream(directory.resolve("libapp.so"))).use { it.readFully(header) }
        val elf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val machine = when (Build.SUPPORTED_ABIS[0]) {
            "arm64-v8a" -> 183
            "x86_64" -> 62
            else -> throw IOException("未知的设备 ABI")
        }
        if (elf.getInt(0) != 0x464c457f || header[4].toInt() != 2 || header[5].toInt() != 1 ||
            elf.getShort(16).toInt() != 3 || elf.getShort(18).toInt() != machine)
            throw IOException("AOT 动态库与当前设备 ABI 不匹配")
    }

    fun digest(path: Path): String {
        val hash = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(65536)
            var size = input.read(buffer)
            while (size >= 0) {
                hash.update(buffer, 0, size)
                size = input.read(buffer)
            }
        }
        return hex(hash.digest())
    }

    @JvmStatic fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (byte in bytes) {
            append(Character.forDigit((byte.toInt() and 255) ushr 4, 16))
            append(Character.forDigit(byte.toInt() and 15, 16))
        }
    }
}
