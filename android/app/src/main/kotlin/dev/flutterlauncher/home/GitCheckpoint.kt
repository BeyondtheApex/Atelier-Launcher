package dev.flutterlauncher.home

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

internal data class GitCheckpoint(val id: String, val time: Long, val title: String, val branch: String, val snapshot: String) {
    init {
        require(UUID.fromString(id).toString() == id)
        require(snapshot.matches(Regex("(?:[0-9a-f]{40})?:[0-9a-f]{40}:[0-9a-f]{40}")))
        require(title.isNotBlank() && title.none { it.isISOControl() })
    }
    val index get() = snapshot.split(':')[1]
    val work get() = snapshot.substringAfterLast(':')
    val head get() = snapshot.substringBefore(':')

    // An index from a different base would stage an unintended reverse commit.
    fun plan(currentBranch: String, currentSnapshot: String, currentTree: () -> String): CheckpointPlan {
        val current = currentSnapshot.split(':')
        val crossed = branch != currentBranch || head != current[0]
        val targetIndex = if (crossed) currentTree() else index
        return CheckpointPlan(currentBranch, currentSnapshot, targetIndex, work, crossed)
    }

    fun save(dir: Path) {
        Files.createDirectories(dir)
        val temp = dir.resolve("$id.tmp")
        Files.write(temp, listOf(time.toString(), title, branch, snapshot))
        Files.move(temp, dir.resolve(id), ATOMIC_MOVE)
    }

    companion object {
        fun list(dir: Path): List<GitCheckpoint> {
            if (!Files.isDirectory(dir)) return emptyList()
            return Files.newDirectoryStream(dir).use { entries ->
                entries.filterNot { it.fileName.toString().endsWith(".tmp") }.map { path ->
                    val rows = Files.readAllLines(path)
                    GitCheckpoint(path.fileName.toString(), rows[0].toLong(), rows[1], rows[2], rows[3])
                }.sortedByDescending { it.time }
            }
        }
    }
}

internal data class CheckpointPlan(
    val branch: String, val snapshot: String, val index: String, val work: String, val crossed: Boolean
) {
    val changed get() = snapshot.substringAfter(':') != "$index:$work"

    fun matches(currentBranch: String, currentSnapshot: String) =
        branch == currentBranch && snapshot == currentSnapshot
}
