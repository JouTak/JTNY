package ru.joutak.jtny.listener

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.entity.ItemDisplay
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
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.scheduler.BukkitRunnable
import org.bukkit.scheduler.BukkitTask
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import ru.joutak.jtny.santa.GiftEstimate
import ru.joutak.jtny.santa.SantaManager
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.math.PI
import kotlin.math.sin

internal class GiftAnvilListener(
    private val santa: SantaManager,
    private val previewKey: NamespacedKey,
    private val logger: Logger,
    private val plugin: JavaPlugin,
) : Listener {
    @EventHandler(priority = EventPriority.HIGHEST)
    fun onAnvilPrepare(event: PrepareAnvilEvent) {
        if (hasDirectReceivedGift(event.view)) {
            event.result = null
            return
        }
        if (santa.running && hasNestedReceivedGift(event.view)) {
            event.result = null
            return
        }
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

    private data class AnvilKey(val world: UUID, val x: Int, val y: Int, val z: Int)

    private val animations = mutableMapOf<AnvilKey, Pair<BukkitTask, ItemDisplay>>()

    fun cleanup() {
        for ((task, display) in animations.values) {
            task.cancel()
            if (display.isValid) display.remove()
        }
        animations.clear()
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onAnvilClick(event: InventoryClickEvent) {
        if (event.slotType != SlotType.RESULT) return
        val view = event.view as? AnvilView ?: return
        val player = event.whoClicked as? Player ?: return
        if (hasDirectReceivedGift(view)) {
            event.isCancelled = true
            view.topInventory.result = null
            player.sendMessage(Component.text("Подарочный носочек нельзя переименовать.", NamedTextColor.RED))
            return
        }
        if (santa.running && hasNestedReceivedGift(view)) {
            event.isCancelled = true
            view.topInventory.result = null
            player.sendMessage(
                Component.text("Внутри лежит подарочный носочек — убери его, чтобы отправить подарок.", NamedTextColor.RED),
            )
            return
        }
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

        val anvilBlock = view.topInventory.location?.block

        if (anvilBlock != null) {
            val loc = anvilBlock.location.clone().add(0.5, 1.5, 0.5)

            val display = loc.world.spawn(loc, ItemDisplay::class.java) {
                it.setItemStack(getAccordingBundleImage(result.type))
                it.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.GROUND
                it.isPersistent = false
                it.interpolationDelay = 0
                it.interpolationDuration = 2
                it.isGlowing = true
            }

            val blockLoc = anvilBlock.location.toBlockLocation()

            val id = AnvilKey(blockLoc.world.uid, blockLoc.blockX, blockLoc.blockY, blockLoc.blockZ)

            val previous = animations.remove(id)

            var delay = 0L

            if (previous != null) {
                previous.first.cancel()

                animationEnd(previous.second)

                delay += 2L
            }

            val task = playSendAnimation(display, id).runTaskTimer(plugin, delay, 2L)

            animations[id] = Pair(task, display)
        }
    }

    private fun getAccordingBundleImage(type: Material): ItemStack {
        val item = ItemStack(type, 1)

        santa.getBundleCMDid(item.type)?.let { cmd ->
            item.editMeta { it.setCustomModelData(cmd) }
        }

        return item
    }

    private fun playSendAnimation(_display: ItemDisplay, _id: AnvilKey) = object : BukkitRunnable() {

        val display = _display

        val startY = _display.y

        val id = _id

        var tick = 8 * 20L

        override fun run() {
            if (!display.isValid || display.isDead) {
                cancel()
                animations.remove(id)
                return
            }
            if (tick <= 0) {
                cancel()

                animations.remove(id)

                animationEnd(display)

                return
            }

            val y = 0.25 * sin(2 * PI * tick / 40)

            display.teleport(
                display.location.clone().apply {
                    this.y = y + startY
                }
            )

            val angle = (2 * PI * tick / 40).toFloat()

            display.transformation = Transformation(
                display.transformation.translation,
                Quaternionf().rotationY(angle),
                display.transformation.scale,
                display.transformation.rightRotation
            )

            val dLoc = display.location
            repeat(2) {
                val sx = dLoc.x + (Math.random() - 0.5) * 0.9
                val sy = dLoc.y + 0.3 + Math.random() * 0.4
                val sz = dLoc.z + (Math.random() - 0.5) * 0.9
                display.world.spawnParticle(Particle.SNOWFLAKE, sx, sy, sz, 0, 0.02, -0.10, 0.01, 1.0)
            }

            tick -= 2L
        }
    }

    private fun animationEnd(display: ItemDisplay) {
        if (!display.isValid) return
        display.world.spawnParticle(
            Particle.PORTAL,
            display.location,
            30,
            0.3, 0.5, 0.1,
            0.1
        )

        display.world.playSound(
            display.location,
            Sound.ENTITY_ENDERMAN_TELEPORT,
            0.75f,
            1.0f
        )

        display.remove()
    }

    private fun hasDirectReceivedGift(view: AnvilView): Boolean {
        val inventory = view.topInventory
        return listOfNotNull(inventory.firstItem, inventory.secondItem).any(santa::isReceivedGift)
    }

    private fun hasNestedReceivedGift(view: AnvilView): Boolean {
        val inventory = view.topInventory
        return listOfNotNull(inventory.firstItem, inventory.secondItem).any(santa::containsReceivedGift)
    }

    private fun giftBundle(view: AnvilView, result: ItemStack): ItemStack? {
        val inventory = view.topInventory
        if (view.renameText.isNullOrBlank() || inventory.secondItem?.isEmpty == false) return null

        val bundle = inventory.firstItem ?: return null
        if (bundle.amount != 1 || result.type != bundle.type || result.amount != 1) return null

        val bundleMeta = bundle.itemMeta as? BundleMeta ?: return null
        if (santa.containsReceivedGift(bundle)) return null
        val resultMeta = result.itemMeta as? BundleMeta ?: return null
        val name = resultMeta.customName() ?: return null
        if (!bundleMeta.hasItems() || resultMeta.items != bundleMeta.items || name == bundleMeta.customName()) return null
        return bundle.clone().apply {
            editMeta { it.customName(name) }
        }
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
        val expectedCmd = santa.getBundleCMDid(item.type)
        if (estimate == null) {
            data.remove(previewKey)
            if (!santa.isReceivedGift(item) && expectedCmd != null && meta.hasCustomModelData() && meta.customModelData == expectedCmd) {
                meta.setCustomModelData(null)
            }
        } else {
            lore.addAll(previewLines(estimate))
            data.set(previewKey, PersistentDataType.STRING, encoded!!)
            if (expectedCmd != null) {
                meta.setCustomModelData(expectedCmd)
            }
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
                    "Включая +${estimate.dailyBonus} бонусом за подарок сегодня",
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
