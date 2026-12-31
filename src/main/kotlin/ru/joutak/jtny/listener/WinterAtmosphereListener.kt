package ru.joutak.jtny.listener

import io.netty.buffer.Unpooled
import io.papermc.paper.event.packet.PlayerChunkLoadEvent
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.minecraft.core.registries.Registries
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket.ChunkBiomeData
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.biome.Biomes
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.PalettedContainer
import net.minecraft.world.level.chunk.Strategy
import net.minecraft.world.level.chunk.status.ChunkStatus
import org.bukkit.Bukkit
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.WeatherType
import org.bukkit.World
import org.bukkit.craftbukkit.CraftChunk
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.craftbukkit.entity.CraftPlayer
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.java.JavaPlugin
import ru.joutak.jtny.santa.SantaManager
import ru.joutak.jtny.santa.TreeRegion
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.random.Random

private const val CHUNK_BATCH_SIZE = 64

internal class WinterAtmosphereListener(
    private val santa: SantaManager,
    private val plugin: JavaPlugin,
    private val logger: Logger,
) : Listener {
    private val snowDisabledKey = NamespacedKey(plugin, "snow_disabled")
    private val activeSnowPlayers = mutableSetOf<UUID>()
    private val pendingSnowChunks = mutableMapOf<UUID, MutableSet<ChunkPos>>()
    private val snowBiomeBuffers = mutableMapOf<UUID, ByteArray>()
    private var tickCounter = 0

    fun isSnowEnabled(player: Player): Boolean =
        !player.persistentDataContainer.has(snowDisabledKey, PersistentDataType.BYTE)

    fun toggleSnow(player: Player): Boolean {
        val data = player.persistentDataContainer
        val currentlyDisabled = data.has(snowDisabledKey, PersistentDataType.BYTE)
        return if (currentlyDisabled) {
            data.remove(snowDisabledKey)
            if (santa.running && player.world.environment == World.Environment.NORMAL) {
                enableVanillaSnow(player)
            }
            true
        } else {
            data.set(snowDisabledKey, PersistentDataType.BYTE, 1.toByte())
            disableVanillaSnow(player)
            false
        }
    }

    fun cleanup(players: Collection<Player>) {
        for (player in players) {
            if (player.uniqueId in activeSnowPlayers) {
                disableVanillaSnow(player)
            }
        }
        activeSnowPlayers.clear()
        pendingSnowChunks.clear()
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        if (!santa.running) return
        val player = event.player
        if (!isSnowEnabled(player)) return

        if (player.world.environment == World.Environment.NORMAL) {
            plugin.server.scheduler.runTaskLater(
                plugin,
                Runnable {
                    if (!player.isOnline || !santa.running || !isSnowEnabled(player)) return@Runnable
                    if (player.world.environment == World.Environment.NORMAL) {
                        enableVanillaSnow(player)
                    }
                },
                10L,
            )
        }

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

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        val id = event.player.uniqueId
        activeSnowPlayers.remove(id)
        pendingSnowChunks.remove(id)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onWorldChange(event: PlayerChangedWorldEvent) {
        val player = event.player
        pendingSnowChunks.remove(player.uniqueId)
        if (!santa.running || !isSnowEnabled(player) || player.world.environment != World.Environment.NORMAL) {
            if (activeSnowPlayers.remove(player.uniqueId)) {
                player.resetPlayerWeather()
            }
            return
        }
        plugin.server.scheduler.runTaskLater(
            plugin,
            Runnable {
                if (player.isOnline && santa.running && isSnowEnabled(player) && player.world.environment == World.Environment.NORMAL) {
                    enableVanillaSnow(player)
                }
            },
            5L,
        )
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkLoad(event: PlayerChunkLoadEvent) {
        val player = event.player
        if (!santa.running || !isSnowEnabled(player)) return
        if (event.world.environment != World.Environment.NORMAL) return
        pendingSnowChunks.getOrPut(player.uniqueId) { linkedSetOf() }
            .add(ChunkPos(event.chunk.x, event.chunk.z))
    }

    fun tick(players: Collection<Player>) {
        if (!santa.running) {
            if (activeSnowPlayers.isNotEmpty()) cleanup(players)
            return
        }

        val onlineIds = players.mapTo(mutableSetOf()) { it.uniqueId }
        activeSnowPlayers.retainAll(onlineIds)
        pendingSnowChunks.keys.retainAll(onlineIds)

        // Ensure players who were already online when /jtny start ran get snow enabled
        for (player in players) {
            if (!player.isOnline) continue
            val shouldSnow = isSnowEnabled(player) && player.world.environment == World.Environment.NORMAL
            if (shouldSnow && player.uniqueId !in activeSnowPlayers) {
                enableVanillaSnow(player)
            } else if (!shouldSnow && player.uniqueId in activeSnowPlayers) {
                disableVanillaSnow(player)
            }
        }

        flushPendingSnowChunks(players)

        tickCounter++
        if (tickCounter % 3 != 0) return

        val tree = santa.tree ?: return
        spawnTreeSparkles(tree, players)
    }

    private fun enableVanillaSnow(player: Player) {
        if (player.world.environment != World.Environment.NORMAL) return
        activeSnowPlayers.add(player.uniqueId)
        pendingSnowChunks.remove(player.uniqueId)
        player.setPlayerWeather(WeatherType.DOWNFALL)
        try {
            val world = player.world
            val buffer = snowBiomeBuffer(world)
            val positions = player.sentChunks
                .asSequence()
                .filter { it.world.uid == world.uid && it.isLoaded }
                .map { ChunkPos(it.x, it.z) }
                .toList()
            sendSnowBiomes(player, positions, buffer)
        } catch (exception: Exception) {
            logger.log(Level.WARNING, "Не удалось применить снежные биомы для ${player.name}", exception)
        }
    }

    private fun disableVanillaSnow(player: Player) {
        activeSnowPlayers.remove(player.uniqueId)
        pendingSnowChunks.remove(player.uniqueId)
        player.resetPlayerWeather()
        if (!player.isOnline || player.world.environment != World.Environment.NORMAL) return
        try {
            val world = player.world
            val chunks = player.sentChunks
                .asSequence()
                .filter { it.world.uid == world.uid && it.isLoaded }
                .mapNotNull { (it as? CraftChunk)?.getHandle(ChunkStatus.FULL) as? LevelChunk }
                .toList()
            val connection = (player as CraftPlayer).handle.connection
            for (batch in chunks.chunked(CHUNK_BATCH_SIZE)) {
                connection.send(ClientboundChunksBiomesPacket.forChunks(batch))
            }
        } catch (exception: Exception) {
            logger.log(Level.WARNING, "Не удалось восстановить оригинальные биомы для ${player.name}", exception)
        }
    }

    private fun flushPendingSnowChunks(players: Collection<Player>) {
        if (pendingSnowChunks.isEmpty()) return
        val byId = players.associateBy { it.uniqueId }
        val iterator = pendingSnowChunks.entries.iterator()
        while (iterator.hasNext()) {
            val (id, positions) = iterator.next()
            iterator.remove()
            val player = byId[id] ?: continue
            if (!player.isOnline || !isSnowEnabled(player) || player.world.environment != World.Environment.NORMAL) continue
            if (positions.isEmpty()) continue
            try {
                val world = player.world
                val loaded = positions.filter { world.isChunkLoaded(it.x, it.z) }
                if (loaded.isEmpty()) continue
                sendSnowBiomes(player, loaded, snowBiomeBuffer(world))
            } catch (exception: Exception) {
                logger.log(Level.WARNING, "Не удалось отправить снежные биомы чанков для ${player.name}", exception)
            }
        }
    }

    private fun sendSnowBiomes(player: Player, positions: List<ChunkPos>, buffer: ByteArray) {
        if (positions.isEmpty()) return
        val connection = (player as CraftPlayer).handle.connection
        for (batch in positions.chunked(CHUNK_BATCH_SIZE)) {
            val data = batch.map { pos -> ChunkBiomeData(pos, buffer) }
            connection.send(ClientboundChunksBiomesPacket(data))
        }
    }

    private fun snowBiomeBuffer(world: World): ByteArray = snowBiomeBuffers.computeIfAbsent(world.uid) {
        val level = (world as CraftWorld).handle
        val biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME)
        val snowyPlains = biomeRegistry.getOrThrow(Biomes.SNOWY_PLAINS)
        val strategy = Strategy.createForBiomes(biomeRegistry.asHolderIdMap())
        val container = PalettedContainer(snowyPlains, strategy)
        val sectionsCount = level.sectionsCount
        val buf = FriendlyByteBuf(Unpooled.buffer(container.serializedSize * sectionsCount))
        try {
            repeat(sectionsCount) {
                container.write(buf)
            }
            ByteArray(buf.readableBytes()).also { buf.readBytes(it) }
        } finally {
            buf.release()
        }
    }

    private fun spawnTreeSparkles(tree: TreeRegion, players: Collection<Player>) {
        val queued = santa.queuedCount()
        if (queued <= 0) return

        val centerX = (tree.x.first + tree.x.last + 1) / 2.0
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
