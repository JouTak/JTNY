package ru.joutak.jtny.listener

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.inventory.EquipmentSlot
import ru.joutak.jtny.santa.ClaimResult
import ru.joutak.jtny.santa.SantaManager
import java.util.logging.Level
import java.util.logging.Logger

internal class GiftTreeListener(
    private val santa: SantaManager,
    private val logger: Logger,
    private val treeBlocks: Set<Material>,
) : Listener {
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onTreeClick(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.player.gameMode == GameMode.SPECTATOR || event.player.isDead) return
        val block = event.clickedBlock ?: return
        if (!santa.isTree(block) || (treeBlocks.isNotEmpty() && block.type !in treeBlocks)) return

        event.setUseInteractedBlock(Event.Result.DENY)
        event.setUseItemInHand(Event.Result.DENY)
        if (event.hand != EquipmentSlot.HAND) return

        val result = try {
            santa.claimGift(event.player)
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось вручить подарок", exception)
            event.player.sendMessage(Component.text("Не удалось получить подарок. Попробуй позже.", NamedTextColor.RED))
            return
        }

        val message = when (result) {
            ClaimResult.DELIVERED -> "Ты получил подарок от Тайного Санты!"
            ClaimResult.STOPPED -> "Тайный Санта сейчас не принимает и не раздаёт подарки."
            ClaimResult.NO_GIFT -> "Подходящих подарков для тебя пока нет."
            ClaimResult.NO_ROOM -> "Освободи одно место в инвентаре, чтобы забрать подарок."
        }
        event.player.sendMessage(Component.text(message))
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        returnGifts(listOf(event.player))
    }

    fun returnGifts(players: Collection<Player>) {
        try {
            santa.expireWaiting()
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось обновить очередь возвратов", exception)
            return
        }
        for (player in players) {
            try {
                val count = santa.returnGifts(player)
                if (count > 0) player.sendMessage(Component.text("Возвращено подарков от Тайного Санты: $count."))
            } catch (exception: Exception) {
                logger.log(Level.SEVERE, "Не удалось вернуть подарки игроку ${player.name}", exception)
            }
        }
    }
}
