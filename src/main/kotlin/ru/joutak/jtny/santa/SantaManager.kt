package ru.joutak.jtny.santa

import org.bukkit.configuration.file.YamlConfiguration
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal class SantaManager(private val stateFile: Path) {
    var running = load()
        private set

    fun updateRunning(running: Boolean): Boolean {
        if (this.running == running) return false

        val state = YamlConfiguration()
        state.set("running", running)

        val directory = Files.createDirectories(stateFile.parent)
        val temporaryFile = Files.createTempFile(directory, "santa-", ".tmp")
        try {
            state.save(temporaryFile.toFile())
            Files.move(temporaryFile, stateFile, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporaryFile)
        }

        this.running = running
        return true
    }

    private fun load(): Boolean {
        if (Files.notExists(stateFile)) return false

        val state = YamlConfiguration()
        state.load(stateFile.toFile())
        check(state.isBoolean("running")) { "Некорректное состояние Тайного Санты в ${stateFile.fileName}" }
        return state.getBoolean("running")
    }
}
