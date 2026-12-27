package ru.joutak.jtny.santa

import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.inventory.ItemStack
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.util.Base64
import java.util.UUID

internal class SantaManager(private val dataDirectory: Path) {
    private val stateFile = dataDirectory.resolve("santa.yml")
    private val giftsFile = dataDirectory.resolve("gifts.yml")
    private val gifts = YamlConfiguration().apply {
        if (!Files.notExists(giftsFile)) {
            load(giftsFile.toFile())
            check(isConfigurationSection("gifts")) { "Некорректная очередь подарков в ${giftsFile.fileName}" }
        }
    }

    var running = load()
        private set

    fun updateRunning(running: Boolean): Boolean {
        if (this.running == running) return false

        val state = YamlConfiguration()
        state.set("running", running)
        save(state, stateFile)

        this.running = running
        return true
    }

    fun enqueueGift(donor: UUID, bundle: ItemStack) {
        check(running) { "Тайный Санта остановлен" }

        val giftPath = "gifts.${UUID.randomUUID()}"
        gifts.createSection(
            giftPath,
            mapOf(
                "donor" to donor.toString(),
                "sent-at" to Instant.now().toString(),
                "bundle" to Base64.getEncoder().encodeToString(bundle.serializeAsBytes()),
            ),
        )
        try {
            save(gifts, giftsFile)
        } catch (exception: IOException) {
            gifts.set(giftPath, null)
            throw exception
        }
    }

    private fun save(config: YamlConfiguration, file: Path) {
        Files.createDirectories(dataDirectory)
        val temporaryFile = Files.createTempFile(dataDirectory, "santa-", ".tmp")
        try {
            config.save(temporaryFile.toFile())
            Files.move(temporaryFile, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporaryFile)
        }
    }

    private fun load(): Boolean {
        if (Files.notExists(stateFile)) return false

        val state = YamlConfiguration()
        state.load(stateFile.toFile())
        check(state.isBoolean("running")) { "Некорректное состояние Тайного Санты в ${stateFile.fileName}" }
        return state.getBoolean("running")
    }
}
