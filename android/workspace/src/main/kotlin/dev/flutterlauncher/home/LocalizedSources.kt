package dev.flutterlauncher.home

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

object LocalizedSources {
    @JvmStatic @Throws(IOException::class)
    fun enabled(root: Path): Boolean {
        val flutter = DartPackageSpec.readYaml(root.resolve("pubspec.yaml"))["flutter"] as? Map<*, *>
        return flutter?.get("generate") == true &&
            (Files.exists(root.resolve("l10n.yaml")) || Files.isDirectory(root.resolve("lib/l10n")))
    }
}
