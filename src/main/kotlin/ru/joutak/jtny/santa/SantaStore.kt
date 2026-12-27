package ru.joutak.jtny.santa

import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.util.UUID

internal data class SantaState(
    val running: Boolean,
    val tree: TreeRegion?,
    val gifts: Map<UUID, Gift>,
)

internal class SantaStore(private val directory: Path) {
    private val giftsFile = directory.resolve("gifts.yml")

    fun load(): SantaState {
        val config = YamlConfiguration()
        if (!Files.notExists(giftsFile)) {
            config.load(giftsFile.toFile())
            check(config.isConfigurationSection("gifts")) { "Некорректная очередь подарков в ${giftsFile.fileName}" }
        }

        val running = if (config.contains("running")) {
            readRunning(config)
        } else {
            val legacyFile = directory.resolve("santa.yml")
            !Files.notExists(legacyFile) && readRunning(YamlConfiguration().apply { load(legacyFile.toFile()) })
        }
        val tree = config.getConfigurationSection("tree")?.let(::readTree)
        val gifts = config.getConfigurationSection("gifts")?.let { section ->
            section.getKeys(false).associate { key ->
                val id = UUID.fromString(key)
                id to readGift(id, checkNotNull(section.getConfigurationSection(key)))
            }
        }.orEmpty()
        return SantaState(running, tree, gifts)
    }

    fun save(state: SantaState) {
        val config = YamlConfiguration()
        config.set("running", state.running)
        state.tree?.let {
            config.createSection(
                "tree",
                mapOf(
                    "world" to it.world.toString(),
                    "x" to it.x.first,
                    "y" to it.y.first,
                    "z" to it.z.first,
                    "max-x" to it.x.last,
                    "max-y" to it.y.last,
                    "max-z" to it.z.last,
                ),
            )
        }
        val gifts = config.createSection("gifts")
        for (gift in state.gifts.values) {
            val section = gifts.createSection(gift.id.toString())
            section.set("donor", gift.donor.toString())
            section.set("sent-at", gift.sentAt.toString())
            section.set("bundle", gift.bundle)
            section.set("status", gift.status.name)
            section.set("recipient", gift.recipient?.toString())
            section.set("delivered-at", gift.deliveredAt?.toString())
            section.set("return-reason", gift.returnReason?.name)
            section.set("returned-at", gift.returnedAt?.toString())
        }

        Files.createDirectories(directory)
        val temporaryFile = Files.createTempFile(directory, "santa-", ".tmp")
        try {
            config.save(temporaryFile.toFile())
            Files.move(temporaryFile, giftsFile, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporaryFile)
        }
    }

    private fun readRunning(config: YamlConfiguration): Boolean {
        check(config.isBoolean("running")) { "Некорректное состояние Тайного Санты" }
        return config.getBoolean("running")
    }

    private fun readTree(section: ConfigurationSection): TreeRegion {
        val world = UUID.fromString(checkNotNull(section.getString("world")))
        val first = TreeBlock(world, section.getInt("x"), section.getInt("y"), section.getInt("z"))
        val second = TreeBlock(
            world,
            section.getInt("max-x", first.x),
            section.getInt("max-y", first.y),
            section.getInt("max-z", first.z),
        )
        return TreeRegion(first, second)
    }

    private fun readGift(id: UUID, section: ConfigurationSection): Gift = Gift(
        id = id,
        donor = UUID.fromString(checkNotNull(section.getString("donor"))),
        sentAt = Instant.parse(checkNotNull(section.getString("sent-at"))),
        bundle = checkNotNull(section.getString("bundle")),
        status = section.getString("status")?.let(GiftStatus::valueOf) ?: GiftStatus.QUEUED,
        recipient = section.getString("recipient")?.let(UUID::fromString),
        deliveredAt = section.getString("delivered-at")?.let(Instant::parse),
        returnReason = section.getString("return-reason")?.let(ReturnReason::valueOf),
        returnedAt = section.getString("returned-at")?.let(Instant::parse),
    )
}
