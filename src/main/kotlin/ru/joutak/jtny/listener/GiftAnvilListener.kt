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
import ru.joutak.jtny.santa.SantaManager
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

    private val animations = mutableMapOf<Triple<Int, Int, Int>, Pair<BukkitTask, ItemDisplay>>()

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

            val id = Triple(blockLoc.blockX, blockLoc.blockY, blockLoc.blockZ)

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
            item.itemMeta = item.itemMeta.apply {
                setCustomModelData(cmd)
            }
        }

        return item
    }

    private fun playSendAnimation(_display: ItemDisplay, _id: Triple<Int, Int, Int>) = object : BukkitRunnable() {

        val display = _display

        val startY = _display.y

        val id = _id

        var tick = 8 * 20L

        override fun run() {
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

            tick -= 2L
        }
    }

    private fun animationEnd(display: ItemDisplay) {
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

        santa.getBundleCMDid(item.type)?.let { cmd ->
            meta.setCustomModelData(cmd)
        }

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
