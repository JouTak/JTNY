package ru.joutak.jtny

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import org.bukkit.NamespacedKey
import org.bukkit.plugin.java.JavaPlugin
import ru.joutak.jtny.command.JTNYCommand
import ru.joutak.jtny.listener.GiftAnvilListener
import ru.joutak.jtny.listener.GiftTreeListener
import ru.joutak.jtny.santa.SantaManager
import ru.joutak.jtny.santa.SantaStore
import java.time.Duration

class JTNYPlugin : JavaPlugin() {
    override fun onEnable() {
        saveDefaultConfig()
        val santa = SantaManager(
            SantaStore(dataFolder.toPath()),
            NamespacedKey(this, "santa_receipt"),
            Duration.ofHours(config.getLong("pair-cooldown-hours", 24)),
            Duration.ofHours(config.getLong("gift-lifetime-hours", 72)),
        )
        val tree = GiftTreeListener(santa, logger)
        server.pluginManager.registerEvents(GiftAnvilListener(santa, logger), this)
        server.pluginManager.registerEvents(tree, this)
        server.scheduler.runTaskTimer(this, Runnable { tree.returnGifts(server.onlinePlayers) }, 1L, 600L)
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) {
            it.registrar().register(JTNYCommand.create(santa, logger), "Управление Тайным Сантой")
        }

        logger.info("Плагин ${pluginMeta.name} версии ${pluginMeta.version} включён!")
    }
}
