package global

import file.clearFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Replace only files shipped in the archive. Keep the old files until every move succeeds. */
internal fun installFiles(entries: List<Path>, destination: Path) {
    val backup = Files.createTempDirectory(destination, ".previous-")
    val installed = mutableListOf<Path>()
    val saved = mutableListOf<Pair<Path, Path>>()
    var keepBackup = false
    try {
        for (entry in entries) {
            Files.walk(entry).use { paths ->
                paths.filter { Files.isRegularFile(it) }.forEach { source ->
                    val relative = entry.parent.relativize(source)
                    val target = destination.resolve(relative)
                    if (Files.exists(target)) {
                        if (!Files.isRegularFile(target)) throw IOException("Expected a file at $target")
                        if ((!Files.isExecutable(source) || Files.isExecutable(target)) &&
                            Files.mismatch(source, target) == -1L) return@forEach
                        val previous = backup.resolve(relative)
                        Files.createDirectories(previous.parent)
                        Files.move(target, previous)
                        saved.add(previous to target)
                    }
                    Files.createDirectories(target.parent)
                    Files.move(source, target)
                    installed.add(target)
                }
            }
        }
    } catch (failure: IOException) {
        try {
            for (file in installed.asReversed()) Files.deleteIfExists(file)
            for ((previous, target) in saved.asReversed()) Files.move(previous, target)
        } catch (rollback: IOException) {
            keepBackup = true
            failure.addSuppressed(rollback)
            throw IOException("Could not restore the previous compiler. Backup retained at $backup", failure)
        }
        throw failure
    } finally {
        if (!keepBackup) {
            clearFolder(backup)
            Files.deleteIfExists(backup)
        }
    }
}
