package ru.joutak.jtny.listener

import org.bukkit.Material
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockFadeEvent
import ru.joutak.jtny.santa.SantaManager

internal class SnowListener(private val santa: SantaManager) : Listener {

    @EventHandler
    fun onMelt(event: BlockFadeEvent) {
        if (!santa.running) return
        if (event.block.type == Material.SNOW) {
            if (santa.isTree(event.block)) {
                event.isCancelled = true
            }
        }
    }
}