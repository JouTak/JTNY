package ru.joutak.jtny

import org.bukkit.plugin.java.JavaPlugin

class JTNYPlugin : JavaPlugin() {
    override fun onEnable() {
        logger.info("Плагин ${pluginMeta.name} версии ${pluginMeta.version} включён!")
    }
}
