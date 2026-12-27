package ru.joutak.jtny

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import org.bukkit.plugin.java.JavaPlugin
import ru.joutak.jtny.command.JTNYCommand
import ru.joutak.jtny.santa.SantaManager

class JTNYPlugin : JavaPlugin() {
    override fun onEnable() {
        val santa = SantaManager(dataFolder.toPath().resolve("santa.yml"))
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) {
            it.registrar().register(JTNYCommand.create(santa, logger), "Управление Тайным Сантой")
        }

        logger.info("Плагин ${pluginMeta.name} версии ${pluginMeta.version} включён!")
    }
}
