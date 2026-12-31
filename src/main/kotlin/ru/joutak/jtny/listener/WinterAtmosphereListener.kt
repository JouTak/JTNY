package ru.joutak.jtny.listener

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Bukkit
import org.bukkit.Particle
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.NamespacedKey
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin
import ru.joutak.jtny.santa.SantaManager
import ru.joutak.jtny.santa.TreeRegion
import kotlin.random.Random

internal class WinterAtmosphereListener(
    private val santa: SantaManager,
    private val plugin: JavaPlugin,
) : Listener {
    private val snowDisabledKey = NamespacedKey(plugin, "snow_disabled")
    private var tickCounter = 0

    fun isSnowEnabled(player: Player): Boolean =
        !player.persistentDataContainer.has(snowDisabledKey, PersistentDataType.BYTE)

    fun toggleSnow(player: Player): Boolean {
        val data = player.persistentDataContainer
        val currentlyDisabled = data.has(snowDisabledKey, PersistentDataType.BYTE)
        return if (currentlyDisabled) {
            data.remove(snowDisabledKey)
            true
        } else {
            data.set(snowDisabledKey, PersistentDataType.BYTE, 1.toByte())
            false
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        if (!santa.running) return
        val player = event.player
        if (!isSnowEnabled(player)) return
        plugin.server.scheduler.runTaskLater(
            plugin,
            Runnable {
                if (!player.isOnline || !santa.running || !isSnowEnabled(player)) return@Runnable
                val command = Component.text("/jtny snow", NamedTextColor.AQUA)
                    .decorate(TextDecoration.UNDERLINED)
                    .clickEvent(ClickEvent.runCommand("/jtny snow"))
                    .hoverEvent(HoverEvent.showText(Component.text("Нажми, чтобы переключить снегопад", NamedTextColor.GRAY)))
                val message = Component.text("На сервере идёт новогодний снегопад. Переключить его можно командой ", NamedTextColor.GRAY)
                    .append(command)
                    .append(Component.text(".", NamedTextColor.GRAY))
                player.sendMessage(message)
            },
            40L,
        )
    }

    fun tick(players: Collection<Player>) {
        if (!santa.running || players.isEmpty()) return
        tickCounter++

        for (player in players) {
            if (!player.isOnline || player.isDead || !isSnowEnabled(player)) continue
            if (player.world.environment != World.Environment.NORMAL) continue
            spawnPersonalSnow(player)
        }

        val tree = santa.tree ?: return
        spawnTreeEffects(tree, players)
    }

    private fun spawnPersonalSnow(player: Player) {
        val world = player.world
        val base = player.location
        val baseBlockY = base.blockY
        repeat(7) {
            val x = base.x + Random.nextDouble(-10.0, 10.0)
            val z = base.z + Random.nextDouble(-10.0, 10.0)
            val bx = kotlin.math.floor(x).toInt()
            val bz = kotlin.math.floor(z).toInt()
            if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return@repeat
            val highestY = world.getHighestBlockYAt(bx, bz)
            if (baseBlockY < highestY - 4) return@repeat
            val minY = maxOf(base.y + 2.5, highestY + 1.2)
            val y = minY + Random.nextDouble(0.0, 6.0)
            player.spawnParticle(Particle.SNOWFLAKE, x, y, z, 1, 0.25, 0.1, 0.25, 0.01)
        }
    }

    private fun spawnTreeEffects(tree: TreeRegion, players: Collection<Player>) {
        val world = Bukkit.getWorld(tree.world) ?: return
        val centerX = (tree.x.first + tree.x.last + 1) / 2.0
        val centerY = (tree.y.first + tree.y.last + 1) / 2.0
        val centerZ = (tree.z.first + tree.z.last + 1) / 2.0
        val radiusX = (tree.x.last - tree.x.first + 1) / 2.0 + 18.0
        val radiusZ = (tree.z.last - tree.z.first + 1) / 2.0 + 18.0
        val maxDistSq = maxOf(radiusX, radiusZ).let { it * it }

        val nearby = players.filter { player ->
            if (!player.isOnline || player.world.uid != tree.world) return@filter false
            val loc = player.location
            val dx = loc.x - centerX
            val dz = loc.z - centerZ
            dx * dx + dz * dz <= maxDistSq
        }
        if (nearby.isEmpty()) return

        // Soft snow around tree for players who kept snow enabled
        val snowViewers = nearby.filter(::isSnowEnabled)
        if (snowViewers.isNotEmpty() && world.environment == World.Environment.NORMAL) {
            val minX = tree.x.first - 6.0
            val maxX = tree.x.last + 7.0
            val minZ = tree.z.first - 6.0
            val maxZ = tree.z.last + 7.0
            val topY = tree.y.last + 3.0
            repeat(6) {
                val x = Random.nextDouble(minX, maxX)
                val z = Random.nextDouble(minZ, maxZ)
                val bx = kotlin.math.floor(x).toInt()
                val bz = kotlin.math.floor(z).toInt()
                if (!world.isChunkLoaded(bx shr 4, bz shr 4)) return@repeat
                val highestY = world.getHighestBlockYAt(bx, bz)
                val y = maxOf(Random.nextDouble(centerY, topY), highestY + 1.2)
                for (viewer in snowViewers) {
                    viewer.spawnParticle(Particle.SNOWFLAKE, x, y, z, 1, 0.3, 0.2, 0.3, 0.01)
                }
            }
        }

        // Festive queue sparkles on the tree when gifts are waiting
        val queued = santa.queuedCount()
        if (queued <= 0) return
        val sparkCount = (2 + queued / 6).coerceAtMost(10)
        repeat(sparkCount) { idx ->
            val onXEdge = Random.nextBoolean()
            val x = if (onXEdge) {
                if (Random.nextBoolean()) tree.x.first - 0.3 else tree.x.last + 1.3
            } else {
                Random.nextDouble(tree.x.first.toDouble(), tree.x.last + 1.0)
            }
            val z = if (!onXEdge) {
                if (Random.nextBoolean()) tree.z.first - 0.3 else tree.z.last + 1.3
            } else {
                Random.nextDouble(tree.z.first.toDouble(), tree.z.last + 1.0)
            }
            val y = Random.nextDouble(tree.y.first + 0.5, tree.y.last + 1.0)
            val particle = if ((tickCounter + idx) % 3 == 0) Particle.WAX_ON else Particle.END_ROD
            for (viewer in nearby) {
                viewer.spawnParticle(particle, x, y, z, 1, 0.15, 0.15, 0.15, 0.01)
            }
        }
    }
}
