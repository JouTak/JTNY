package ru.joutak.jtny.listener

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import ru.joutak.jtny.santa.SantaManager

internal class GiftTreeListener(
    private val santa: SantaManager,
    private var treeBlocks: Set<Material>,
    private var rankTiers: List<Long> = emptyList(),
) : Listener {
    fun updateSettings(treeBlocks: Set<Material>, rankTiers: List<Long>) {
        this.treeBlocks = treeBlocks
        this.rankTiers = rankTiers
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onTreeClick(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.player.gameMode == GameMode.SPECTATOR || event.player.isDead) return
        val block = event.clickedBlock ?: return
        if (!santa.isTree(block) || (treeBlocks.isNotEmpty() && block.type !in treeBlocks)) return

        event.setUseInteractedBlock(Event.Result.DENY)
        event.setUseItemInHand(Event.Result.DENY)
        if (event.hand != EquipmentSlot.HAND) return

        val rank = santa.rank(event.player.uniqueId)
        val message = if (rank == null) {
            "У тебя пока нет очков."
        } else {
            buildString {
                append("Место в рейтинге #${rank.place} · ${rank.points} оч.")
                if (rank.maxBonusDays > 0) {
                    append(" · Активных дней: ${rank.bonusDays}/${rank.maxBonusDays}")
                }
                val nextTier = rankTiers.firstOrNull { it > rank.points }
                if (nextTier != null) {
                    append(" · До следующей ступени: ${nextTier - rank.points} оч.")
                }
            }
        }
        event.player.sendMessage(Component.text(message, NamedTextColor.GOLD))
    }
}
