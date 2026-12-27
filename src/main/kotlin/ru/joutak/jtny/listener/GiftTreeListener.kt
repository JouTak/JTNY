package ru.joutak.jtny.listener

import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import ru.joutak.jtny.santa.GiftReport
import ru.joutak.jtny.santa.OnlineStatistics
import ru.joutak.jtny.santa.SantaManager

internal class GiftTreeListener(
    private val santa: SantaManager,
    private val treeBlocks: Set<Material>,
    private val online: OnlineStatistics,
) : Listener {
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onTreeClick(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.player.gameMode == GameMode.SPECTATOR || event.player.isDead) return
        val block = event.clickedBlock ?: return
        if (!santa.isTree(block) || (treeBlocks.isNotEmpty() && block.type !in treeBlocks)) return

        event.setUseInteractedBlock(Event.Result.DENY)
        event.setUseItemInHand(Event.Result.DENY)
        if (event.hand != EquipmentSlot.HAND) return

        event.player.sendMessage(GiftReport.render(santa.giftHistory(), online.snapshot(), online.zone))
    }
}
