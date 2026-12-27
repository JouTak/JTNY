package ru.joutak.jtny.listener

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.GameMode
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryType.SlotType
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.inventory.view.AnvilView
import ru.joutak.jtny.santa.SantaManager
import java.util.logging.Level
import java.util.logging.Logger

internal class GiftAnvilListener(private val santa: SantaManager, private val logger: Logger) : Listener {
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onAnvilClick(event: InventoryClickEvent) {
        if (!santa.running || event.slotType != SlotType.RESULT) return
        val view = event.view as? AnvilView ?: return
        val player = event.whoClicked as? Player ?: return
        val inventory = view.topInventory
        if (view.renameText.isNullOrBlank() || inventory.secondItem?.isEmpty == false) return

        val bundle = inventory.firstItem ?: return
        val result = event.currentItem ?: return
        if (bundle.amount != 1 || result.type != bundle.type || result.amount != 1) return

        val bundleMeta = bundle.itemMeta as? BundleMeta ?: return
        val resultMeta = result.itemMeta as? BundleMeta ?: return
        val name = resultMeta.customName() ?: return
        if (!bundleMeta.hasItems() || resultMeta.items != bundleMeta.items || name == bundleMeta.customName()) return

        event.isCancelled = true
        when (event.action) {
            InventoryAction.PICKUP_ALL, InventoryAction.PICKUP_SOME, InventoryAction.PICKUP_HALF,
            InventoryAction.PICKUP_ONE, InventoryAction.MOVE_TO_OTHER_INVENTORY -> Unit
            else -> return
        }

        val creative = player.gameMode == GameMode.CREATIVE
        val cost = view.repairCost
        if (player.gameMode == GameMode.SPECTATOR || cost < 0 || (!creative && player.level < cost)) return

        val giftId = try {
            santa.prepareGift(player, bundle)
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось записать подарок в очередь", exception)
            player.sendMessage(
                Component.text("Не удалось отправить подарок. Мешочек остался на наковальне.", NamedTextColor.RED),
            )
            return
        }

        inventory.firstItem = null
        inventory.result = null
        if (!creative && cost > 0) player.giveExpLevels(-cost)
        try {
            santa.completeGift(player, giftId)
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось подтвердить отправку подарка $giftId", exception)
            player.sendMessage(Component.text("Отправка подарка ещё обрабатывается.", NamedTextColor.YELLOW))
            return
        }
        player.sendMessage(Component.text("Подарок запечатан и добавлен в очередь.", NamedTextColor.GREEN))
    }
}
