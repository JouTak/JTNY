package ru.joutak.jtny.santa

import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

internal data class SantaState(
    val running: Boolean,
    val tree: TreeRegion?,
    val gifts: Map<UUID, Gift>,
    val nextDeliveryAt: Instant? = null,
)

internal class SantaStore(private val directory: Path) {
    private val giftsFile = directory.resolve("gifts.yml")

    fun load(): SantaState {
        if (Files.notExists(giftsFile)) return SantaState(running = false, tree = null, gifts = emptyMap())

        val config = YamlConfiguration().apply { load(giftsFile.toFile()) }
        check(config.isBoolean("running")) { "Некорректное состояние Тайного Санты" }
        val tree = config.getConfigurationSection("tree")?.let(::readTree)
        val section = checkNotNull(config.getConfigurationSection("gifts")) { "Некорректная очередь подарков" }
        val gifts = section.getKeys(false).associate { key ->
            val id = UUID.fromString(key)
            id to readGift(id, checkNotNull(section.getConfigurationSection(key)))
        }
        val nextDeliveryAt = config.getString("next-delivery-at")?.let(Instant::parse)
        return SantaState(config.getBoolean("running"), tree, gifts, nextDeliveryAt)
    }

    fun save(state: SantaState) {
        val config = YamlConfiguration()
        config.set("running", state.running)
        config.set("next-delivery-at", state.nextDeliveryAt?.toString())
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
            section.set("transfer-at", gift.transferAt?.toString())
            section.set("block-reason", gift.blockReason?.name)
        }

        config.saveAtomically(giftsFile)
    }

    private fun readTree(section: ConfigurationSection): TreeRegion {
        check(listOf("x", "y", "z", "max-x", "max-y", "max-z").all(section::isInt)) {
            "Некорректные границы области ёлки"
        }
        val world = UUID.fromString(checkNotNull(section.getString("world")))
        val first = TreeBlock(world, section.getInt("x"), section.getInt("y"), section.getInt("z"))
        val second = TreeBlock(world, section.getInt("max-x"), section.getInt("max-y"), section.getInt("max-z"))
        return TreeRegion(first, second)
    }

    private fun readGift(id: UUID, section: ConfigurationSection): Gift = Gift(
        id = id,
        donor = UUID.fromString(checkNotNull(section.getString("donor"))),
        sentAt = Instant.parse(checkNotNull(section.getString("sent-at"))),
        bundle = checkNotNull(section.getString("bundle")),
        status = GiftStatus.valueOf(checkNotNull(section.getString("status"))),
        recipient = section.getString("recipient")?.let(UUID::fromString),
        deliveredAt = section.getString("delivered-at")?.let(Instant::parse),
        returnReason = section.getString("return-reason")?.let(ReturnReason::valueOf),
        returnedAt = section.getString("returned-at")?.let(Instant::parse),
        transferAt = section.getString("transfer-at")?.let(Instant::parse),
        blockReason = section.getString("block-reason")?.let(BlockReason::valueOf),
    )
}
