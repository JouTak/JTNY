package ru.joutak.jtny

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.plugin.java.JavaPlugin
import ru.joutak.jtny.command.JTNYCommand
import ru.joutak.jtny.listener.GiftAnvilListener
import ru.joutak.jtny.listener.GiftDeliveryListener
import ru.joutak.jtny.listener.GiftTreeListener
import ru.joutak.jtny.santa.DeliverySettings
import ru.joutak.jtny.santa.OnlineStatistics
import ru.joutak.jtny.santa.SantaManager
import ru.joutak.jtny.santa.SantaStore
import java.time.Duration
import java.time.ZoneId

class JTNYPlugin : JavaPlugin() {
    override fun onEnable() {
        saveDefaultConfig()
        val settings = DeliverySettings(
            minSession = Duration.ofMinutes(config.getLong("delivery.min-session-minutes")),
            maxIdle = Duration.ofMinutes(config.getLong("delivery.max-idle-minutes")),
            minGap = Duration.ofMinutes(config.getLong("delivery.min-gap-minutes")),
            maxGap = Duration.ofMinutes(config.getLong("delivery.max-gap-minutes")),
            spread = Duration.ofHours(config.getLong("delivery.spread-hours")),
        )
        val santa = SantaManager(
            SantaStore(dataFolder.toPath()),
            NamespacedKey(this, "santa_receipt"),
            Duration.ofHours(config.getLong("pair-cooldown-hours", 24)),
            Duration.ofHours(config.getLong("gift-lifetime-hours", 72)),
            settings,
        )
        val configuredBlocks = config.get("tree-blocks", emptyList<String>())
        require(configuredBlocks is List<*>) { "tree-blocks должен содержать список материалов" }
        val treeBlocks = configuredBlocks.map { entry ->
            val material = (entry as? String)?.let { Material.matchMaterial(it) }
            require(material != null && material.isBlock && !material.isAir) { "Некорректный блок ёлки: $entry" }
            material
        }.toSet()
        val online = OnlineStatistics(
            dataFolder.toPath().resolve("online.yml"),
            ZoneId.of(checkNotNull(config.getString("statistics-time-zone"))),
        )
        val tree = GiftTreeListener(santa, treeBlocks, online)
        val delivery = GiftDeliveryListener(santa, settings, online, logger)
        val command = JTNYCommand(santa, logger)
        server.pluginManager.registerEvents(GiftAnvilListener(santa, logger), this)
        server.pluginManager.registerEvents(tree, this)
        server.pluginManager.registerEvents(delivery, this)
        server.scheduler.runTaskTimer(this, Runnable { delivery.tick(server.onlinePlayers) }, 1L, 600L)
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) {
            it.registrar().register(command.create(), "Управление Тайным Сантой")
        }

        logger.info("Плагин ${pluginMeta.name} версии ${pluginMeta.version} включён!")
    }
}
