package dev.flutterlauncher.home

import java.nio.file.Path
import java.security.MessageDigest

object WorkspaceRevision {
    fun read(root: Path, compilerPrefix: ByteArray, localizationCompiler: String, requested: String? = null): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update(compilerPrefix)
        if (LocalizedSources.enabled(root)) hash.update(localizationCompiler.toByteArray(Charsets.US_ASCII))
        val format = WorkspaceManifest.read(root).dataFormat
        if (format != WorkspaceManifest.ORIGINAL_FORMAT) hash.update("data-format/$format".toByteArray(Charsets.US_ASCII))
        ProjectPackageLock.updateDigest(hash, root, ProjectPackageLock(root)::includes, requested)
        return hash.digest()
    }
}
