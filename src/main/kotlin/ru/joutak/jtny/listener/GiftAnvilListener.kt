package ru.joutak.jtny.listener

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.GameMode
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryType.SlotType
import org.bukkit.event.inventory.PrepareAnvilEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.inventory.view.AnvilView
import org.bukkit.persistence.PersistentDataType
import ru.joutak.jtny.santa.SantaManager
import java.util.logging.Level
import java.util.logging.Logger

internal class GiftAnvilListener(
    private val santa: SantaManager,
    private val previewKey: NamespacedKey,
    private val logger: Logger,
) : Listener {
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onAnvilPrepare(event: PrepareAnvilEvent) {
        val result = event.result ?: return
        val bundle = if (santa.running) giftBundle(event.view, result) else null
        val points = bundle?.let {
            try {
                santa.estimateGift(event.view.player.uniqueId, it)
            } catch (exception: Exception) {
                logger.log(Level.WARNING, "Не удалось оценить подарок", exception)
                null
            }
        }
        val preview = updatePreview(result, points)
        if (preview !== result) event.result = preview
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onAnvilClick(event: InventoryClickEvent) {
        if (event.slotType != SlotType.RESULT) return
        val view = event.view as? AnvilView ?: return
        val player = event.whoClicked as? Player ?: return
        val result = event.currentItem ?: return
        val bundle = if (santa.running) giftBundle(view, result) else null
        if (bundle == null) {
            val cleaned = updatePreview(result, null)
            if (cleaned !== result) event.currentItem = cleaned
            return
        }

        event.isCancelled = true
        when (event.action) {
            InventoryAction.PICKUP_ALL, InventoryAction.PICKUP_SOME, InventoryAction.PICKUP_HALF,
            InventoryAction.PICKUP_ONE, InventoryAction.MOVE_TO_OTHER_INVENTORY -> Unit
            else -> return
        }

        val creative = player.gameMode == GameMode.CREATIVE
        val cost = view.repairCost
        if (player.gameMode == GameMode.SPECTATOR || cost < 0 || (!creative && player.level < cost)) return

        val reservation = try {
            santa.prepareGift(player, bundle)
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось записать подарок в очередь", exception)
            player.sendMessage(
                Component.text("Подарок не отправился. Мешочек на месте.", NamedTextColor.RED),
            )
            return
        }

        view.topInventory.firstItem = null
        view.topInventory.result = null
        if (!creative && cost > 0) player.giveExpLevels(-cost)
        try {
            santa.completeGift(player, reservation.id)
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось подтвердить отправку подарка ${reservation.id}", exception)
            player.sendMessage(Component.text("Подарок ещё отправляется.", NamedTextColor.YELLOW))
            return
        }
        val message = if (reservation.estimate > 0) {
            "Подарок отправлен! Примерно +${reservation.estimate} к рейтингу."
        } else {
            "Подарок отправлен!"
        }
        player.sendMessage(Component.text(message, NamedTextColor.GREEN))
    }

    private fun giftBundle(view: AnvilView, result: ItemStack): ItemStack? {
        val inventory = view.topInventory
        if (view.renameText.isNullOrBlank() || inventory.secondItem?.isEmpty == false) return null

        val bundle = inventory.firstItem ?: return null
        if (bundle.amount != 1 || result.type != bundle.type || result.amount != 1) return null

        val bundleMeta = bundle.itemMeta as? BundleMeta ?: return null
        val resultMeta = result.itemMeta as? BundleMeta ?: return null
        val name = resultMeta.customName() ?: return null
        return bundle.takeIf { bundleMeta.hasItems() && resultMeta.items == bundleMeta.items && name != bundleMeta.customName() }
    }

    private fun updatePreview(item: ItemStack, points: Long?): ItemStack {
        val meta = item.itemMeta ?: return item
        val data = meta.persistentDataContainer
        val previous = data.get(previewKey, PersistentDataType.LONG)
        if (previous == points) return item

        val lore = meta.lore().orEmpty().toMutableList()
        if (previous != null) lore.remove(previewLine(previous))
        if (points == null) {
            data.remove(previewKey)
        } else {
            lore.add(previewLine(points))
            data.set(previewKey, PersistentDataType.LONG, points)
        }
        meta.lore(lore.takeIf { it.isNotEmpty() })
        return item.clone().apply { itemMeta = meta }
    }

    private fun previewLine(points: Long): Component =
        Component.text("Примерно +$points к рейтингу", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)
}
