package ru.joutak.jtny.santa

import org.bukkit.configuration.file.YamlConfiguration
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal fun YamlConfiguration.saveAtomically(file: Path) {
    val directory = Files.createDirectories(file.parent)
    val temporaryFile = Files.createTempFile(directory, "santa-", ".tmp")
    try {
        save(temporaryFile.toFile())
        Files.move(temporaryFile, file, ATOMIC_MOVE, REPLACE_EXISTING)
    } catch (exception: Exception) {
        runCatching { Files.deleteIfExists(temporaryFile) }.onFailure(exception::addSuppressed)
        throw exception
    }
}
