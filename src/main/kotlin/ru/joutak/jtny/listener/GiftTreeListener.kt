package ru.joutak.jtny.listener

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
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
) : Listener {
    fun updateSettings(treeBlocks: Set<Material>) {
        this.treeBlocks = treeBlocks
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    fun onTreeClick(event: PlayerInteractEvent) {
        if (!santa.running) return
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.player.gameMode == GameMode.SPECTATOR || event.player.isDead) return
        val block = event.clickedBlock ?: return
        if (!santa.isTree(block) || (treeBlocks.isNotEmpty() && block.type !in treeBlocks)) return

        event.setUseInteractedBlock(Event.Result.DENY)
        event.setUseItemInHand(Event.Result.DENY)
        if (event.hand != EquipmentSlot.HAND) return

        val stats = santa.playerStats(event.player.uniqueId)
        val rank = stats.rank
        val lines = buildList {
            if (rank == null) {
                add(Component.text("У тебя пока нет очков.", NamedTextColor.GOLD))
            } else {
                add(Component.text("Место в рейтинге #${rank.place} · ${rank.points} оч.", NamedTextColor.GOLD))
                if (rank.bonusPoints > 0) {
                    add(Component.text("Из них +${rank.bonusPoints} оч. бонусом за подарки в разные дни", NamedTextColor.GRAY))
                }
            }
            if (stats.deliveredCount > 0 || stats.queuedCount > 0 || stats.returnPendingCount > 0) {
                val summary = buildString {
                    append("Подарено: ${stats.deliveredCount} · В очереди: ${stats.queuedCount}")
                    if (stats.returnPendingCount > 0) {
                        append(" · К возврату: ${stats.returnPendingCount}")
                    }
                }
                add(Component.text(summary, NamedTextColor.GRAY))
            }
        }
        event.player.sendMessage(Component.join(JoinConfiguration.newlines(), lines))
    }
}
