package dev.flutterlauncher.home

import android.os.Build
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal object ProjectRevision {
    @JvmField val ENGINE: String = BuildConfig.FLUTTER_ENGINE_REVISION
    @JvmField val TARGET = ENGINE + "/" + Build.SUPPORTED_ABIS[0]

    fun compilerPrefix(): ByteArray = TARGET.toByteArray() +
        BuildConfig.DEVICE_COMPILER_ID.toByteArray(Charsets.US_ASCII) +
        ByteBuffer.allocate(8).putInt(HostOperations.VERSION).putInt(NativeCatalog.VERSION).array()

    @JvmStatic @Throws(IOException::class)
    fun matches(build: Path, revision: ByteArray): Boolean {
        val fingerprint = build.resolve("revision.sha256")
        return Files.isRegularFile(fingerprint) && Files.size(fingerprint) == revision.size.toLong() &&
            Files.readAllBytes(fingerprint).contentEquals(revision)
    }

}
