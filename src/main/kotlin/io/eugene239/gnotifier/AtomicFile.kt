package io.eugene239.gnotifier

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE

internal fun atomicWrite(file: Path, content: String) {
    val target = file.toAbsolutePath()
    Files.createDirectories(target.parent)
    val temp = Files.createTempFile(target.parent, ".gnotifier-", ".tmp")
    try {
        Files.writeString(temp, content)
        FileChannel.open(temp, WRITE).use { it.force(true) }
        Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temp)
    }
}
