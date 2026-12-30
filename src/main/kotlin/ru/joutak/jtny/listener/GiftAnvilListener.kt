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
import ru.joutak.jtny.santa.GiftEstimate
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
        val estimate = bundle?.let {
            try {
                santa.estimateGift(event.view.player.uniqueId, it)
            } catch (exception: Exception) {
                logger.log(Level.WARNING, "Не удалось оценить подарок", exception)
                null
            }
        }
        val preview = updatePreview(result, estimate)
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
        val estimate = reservation.estimate
        val message = when {
            estimate.points > 0 && estimate.dailyBonus > 0 ->
                "Подарок отправлен! Примерно +${estimate.points} к рейтингу (включая +${estimate.dailyBonus} за активный день)."
            estimate.points > 0 -> "Подарок отправлен! Примерно +${estimate.points} к рейтингу."
            else -> "Подарок отправлен!"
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

    private fun updatePreview(item: ItemStack, estimate: GiftEstimate?): ItemStack {
        val meta = item.itemMeta ?: return item
        val data = meta.persistentDataContainer
        val encoded = estimate?.let(::encodePreview)
        val previousString = if (data.has(previewKey, PersistentDataType.STRING)) {
            data.get(previewKey, PersistentDataType.STRING)
        } else {
            null
        }
        val previousLegacy = if (previousString == null && data.has(previewKey, PersistentDataType.LONG)) {
            data.get(previewKey, PersistentDataType.LONG)
        } else {
            null
        }
        if (previousLegacy == null && previousString == encoded) return item

        val lore = meta.lore().orEmpty().toMutableList()
        if (previousLegacy != null) {
            lore.remove(legacyPreviewLine(previousLegacy))
        }
        previousString?.let(::decodePreview)?.let { old ->
            for (line in previewLines(old)) lore.remove(line)
        }
        if (encoded == null || estimate == null) {
            data.remove(previewKey)
        } else {
            lore.addAll(previewLines(estimate))
            data.set(previewKey, PersistentDataType.STRING, encoded)
        }
        meta.lore(lore.takeIf { it.isNotEmpty() })
        return item.clone().apply { itemMeta = meta }
    }

    private fun previewLines(estimate: GiftEstimate): List<Component> = buildList {
        val summary = when {
            estimate.points > 0 -> "Примерно +${estimate.points} к рейтингу"
            estimate.saturated -> "Почти не даст очков (+0)"
            else -> "Подарок слишком скромный (+0)"
        }
        add(Component.text(summary, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false))
        if (estimate.dailyBonus > 0) {
            add(
                Component.text(
                    "Включая +${estimate.dailyBonus} за активный день (${estimate.bonusDayNumber}/${estimate.maxBonusDays})",
                    NamedTextColor.GOLD,
                ).decoration(TextDecoration.ITALIC, false),
            )
        }
        if (estimate.pacingReduced) {
            add(
                Component.text(
                    "Сегодня уже много очков — завтра даст больше",
                    NamedTextColor.YELLOW,
                ).decoration(TextDecoration.ITALIC, false),
            )
        } else if (estimate.saturated) {
            add(
                Component.text(
                    "Таких вещей уже было много — попробуй новое",
                    NamedTextColor.YELLOW,
                ).decoration(TextDecoration.ITALIC, false),
            )
        }
    }

    private fun legacyPreviewLine(points: Long): Component =
        Component.text("Примерно +$points к рейтингу", NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)

    private fun encodePreview(estimate: GiftEstimate): String = listOf(
        estimate.points,
        estimate.dailyBonus,
        estimate.bonusDayNumber,
        estimate.maxBonusDays,
        if (estimate.pacingReduced) 1 else 0,
        if (estimate.saturated) 1 else 0,
    ).joinToString("|")

    private fun decodePreview(encoded: String): GiftEstimate? {
        val parts = encoded.split('|')
        if (parts.size != 6) return null
        return GiftEstimate(
            points = parts[0].toLongOrNull() ?: return null,
            dailyBonus = parts[1].toLongOrNull() ?: return null,
            bonusDayNumber = parts[2].toIntOrNull() ?: return null,
            maxBonusDays = parts[3].toIntOrNull() ?: return null,
            pacingReduced = parts[4] == "1",
            saturated = parts[5] == "1",
        )
    }
}
