package ru.joutak.jtny.listener

import io.papermc.paper.datacomponent.DataComponentTypes
import io.papermc.paper.datacomponent.item.DeathProtection
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.EntityEffect
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.scheduler.BukkitRunnable
import ru.joutak.jtny.santa.DeliverySettings
import ru.joutak.jtny.santa.ExpireGiftResult
import ru.joutak.jtny.santa.ForceDeliveryResult
import ru.joutak.jtny.santa.GiftDelivery
import ru.joutak.jtny.santa.GiftStatus
import ru.joutak.jtny.santa.OnlineStatistics
import ru.joutak.jtny.santa.PlayerDeliveryStatus
import ru.joutak.jtny.santa.SantaManager
import ru.joutak.jtny.santa.isDeliveryMilestone
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger

internal data class SkipDeliveryResult(
    val delivery: GiftDelivery?,
    val returned: Int,
    val running: Boolean,
    val queuedCount: Int,
    val statuses: List<PlayerDeliveryStatus>,
)

internal sealed interface ExpireAndReturnResult {
    data class Done(val expired: Int, val returned: Int) : ExpireAndReturnResult
    data class Failure(val reason: String) : ExpireAndReturnResult
}

internal class GiftDeliveryListener(
    private val santa: SantaManager,
    private var settings: DeliverySettings,
    private val online: OnlineStatistics,
    private val logger: Logger,
    private val plugin: JavaPlugin,
) : Listener {
    private val joined = mutableMapOf<UUID, Instant>()
    private val deliveryFullNotified = mutableMapOf<UUID, Instant>()
    private val returnFullNotified = mutableMapOf<UUID, Instant>()
    private val fullInventoryNotifyCooldown = Duration.ofMinutes(10)
    private val purpurIsAfk = runCatching { Player::class.java.getMethod("isAfk") }.getOrNull()

    fun updateSettings(settings: DeliverySettings) {
        this.settings = settings
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        val now = Instant.now()
        val player = event.player
        joined[player.uniqueId] = now
        if (santa.running) {
            try {
                online.recordJoin(now, player.uniqueId, Bukkit.getOnlinePlayers().size)
            } catch (exception: Exception) {
                logger.log(Level.WARNING, "Не удалось записать вход игрока для статистики", exception)
            }
        }
        if (expireWaiting(now)) returnGifts(player, now, forceNotify = true)
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        val id = event.player.uniqueId
        joined.remove(id)
        deliveryFullNotified.remove(id)
        returnFullNotified.remove(id)
    }

    fun tick(players: Collection<Player>) {
        val now = Instant.now()
        val onlineIds = syncOnline(players, now)
        deliveryFullNotified.keys.retainAll(onlineIds)
        returnFullNotified.keys.retainAll(onlineIds)

        if (santa.running) {
            try {
                online.sample(now, onlineIds)
            } catch (exception: Exception) {
                logger.log(Level.WARNING, "Не удалось сохранить статистику онлайна", exception)
            }
        }

        if (!expireWaiting(now)) return
        if (!recoverOfflineTransfers(onlineIds)) return

        for (player in players) {
            if (!returnGifts(player, now)) return
        }

        val playing = players.filter { activityBlocker(it, now, ignoreSession = false) == null }
        try {
            val delivered = santa.deliverNext(playing, Instant.now())
            delivered?.let {
                deliveryFullNotified.remove(it.recipient.uniqueId)
                notifyDelivery(it)
            }
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось завершить вручение подарка", exception)
        }
        notifyBlockedByFullInventory(playing, now)
    }

    fun inspectPlayers(
        players: Collection<Player>,
        now: Instant = Instant.now(),
        ignoreSession: Boolean = false,
    ): List<PlayerDeliveryStatus> {
        syncOnline(players, now)
        return santa.inspectDelivery(players, now) { activityBlocker(it, now, ignoreSession) }
    }

    fun skipDelivery(players: Collection<Player>): SkipDeliveryResult {
        val now = Instant.now()
        val onlineIds = syncOnline(players, now)
        santa.expireWaiting(now)
        for (id in santa.pendingPlayers() - onlineIds) {
            try {
                santa.recoverOfflineTransfer(Bukkit.getOfflinePlayer(id))
            } catch (exception: SQLException) {
                throw exception
            } catch (exception: Exception) {
                logger.log(Level.WARNING, "Не удалось сверить передачу подарка игроку $id", exception)
            }
        }
        val returned = returnGiftsForAll(players)

        val playing = players.filter { activityBlocker(it, now, ignoreSession = true) == null }
        val delivery = santa.deliverNext(playing, Instant.now(), skipWait = true)
        if (delivery != null) {
            notifyDelivery(delivery)
            return SkipDeliveryResult(delivery, returned, santa.running, 0, emptyList())
        }

        val queuedCount = santa.gifts().count { it.status == GiftStatus.QUEUED }
        val statuses = if (santa.running && queuedCount > 0) {
            inspectPlayers(players, Instant.now(), ignoreSession = true)
        } else {
            emptyList()
        }
        return SkipDeliveryResult(null, returned, santa.running, queuedCount, statuses)
    }

    fun forceDeliver(players: Collection<Player>, target: Player?, allowSelf: Boolean): ForceDeliveryResult {
        val now = Instant.now()
        syncOnline(players, now)
        santa.expireWaiting(now)
        returnGiftsForAll(players)
        val result = santa.forceDeliver(players, target, allowSelf, Instant.now())
        if (result is ForceDeliveryResult.Delivered) notifyDelivery(result.delivery)
        return result
    }

    fun expireAndReturn(players: Collection<Player>, giftId: UUID?): ExpireAndReturnResult {
        val result = santa.expireQueued(giftId)
        if (result is ExpireGiftResult.Failure) return ExpireAndReturnResult.Failure(result.reason)
        val expired = (result as ExpireGiftResult.Expired).count
        val returned = returnGiftsForAll(players)
        return ExpireAndReturnResult.Done(expired, returned)
    }

    private fun returnGiftsForAll(players: Collection<Player>): Int {
        var returned = 0
        for (player in players) {
            try {
                val count = santa.returnGifts(player)
                if (count > 0) {
                    player.sendMessage(Component.text("Возвращено подарков от Тайного Санты: $count."))
                    returned += count
                }
            } catch (exception: SQLException) {
                throw exception
            } catch (exception: Exception) {
                logger.log(Level.SEVERE, "Не удалось вернуть подарки игроку ${player.name}", exception)
            }
        }
        return returned
    }

    private fun syncOnline(players: Collection<Player>, now: Instant): Set<UUID> {
        val onlineIds = players.mapTo(mutableSetOf()) { it.uniqueId }
        joined.keys.retainAll(onlineIds)
        for (id in onlineIds) joined.putIfAbsent(id, now)
        return onlineIds
    }

    private fun recoverOfflineTransfers(onlineIds: Set<UUID>): Boolean {
        for (id in santa.pendingPlayers() - onlineIds) {
            try {
                santa.recoverOfflineTransfer(Bukkit.getOfflinePlayer(id))
            } catch (exception: SQLException) {
                logger.log(Level.WARNING, "Не удалось сверить передачи подарков в базе", exception)
                return false
            } catch (exception: Exception) {
                logger.log(Level.WARNING, "Не удалось сверить передачу подарка игроку $id", exception)
            }
        }
        return true
    }

    private fun activityBlocker(player: Player, now: Instant, ignoreSession: Boolean): String? {
        if (!player.isOnline) return "офлайн"
        if (player.isDead) return "мёртв"
        if (player.gameMode != GameMode.SURVIVAL && player.gameMode != GameMode.ADVENTURE) {
            return "режим ${player.gameMode.name.lowercase()}"
        }
        if (!ignoreSession) {
            val readyAt = joined.getOrDefault(player.uniqueId, now).plus(settings.minSession)
            if (now.isBefore(readyAt)) {
                return "сессия ещё ${formatShortDuration(Duration.between(now, readyAt))}"
            }
        }
        val afkMethod = purpurIsAfk
        if (afkMethod != null) {
            if (runCatching { afkMethod.invoke(player) as? Boolean }.getOrNull() == true) {
                return "AFK"
            }
        } else if (player.idleDuration > settings.maxIdle) {
            return "AFK ${formatShortDuration(player.idleDuration)}"
        }
        return null
    }

    private fun notifyBlockedByFullInventory(playing: Collection<Player>, now: Instant) {
        val blocked = try {
            santa.blockedByFullInventory(playing, now)
        } catch (exception: Exception) {
            logger.log(Level.WARNING, "Не удалось проверить игроков с полным инвентарём", exception)
            return
        }
        val blockedIds = blocked.mapTo(mutableSetOf()) { it.uniqueId }
        deliveryFullNotified.keys.retainAll(blockedIds)
        for (player in blocked) {
            val last = deliveryFullNotified[player.uniqueId]
            if (last != null && now.isBefore(last.plus(fullInventoryNotifyCooldown))) continue
            player.sendMessage(
                Component.text(
                    "Тайный Санта не смог передать тебе подарок — в инвентаре нет свободного места. Освободи один слот!",
                    NamedTextColor.YELLOW,
                ),
            )
            deliveryFullNotified[player.uniqueId] = now
        }
    }

    private fun notifyDelivery(gift: GiftDelivery) {
        gift.recipient.sendMessage(Component.text("Тебе подарок от Тайного Санты!", NamedTextColor.GREEN))
        playDeliveryEffect(gift.recipient, gift.bundleType)
        val message = when {
            gift.points > 0 && gift.dailyBonus > 0 ->
                "Твой подарок дошёл! +${gift.points} к рейтингу (включая +${gift.dailyBonus} за активный день)."
            gift.points > 0 -> "Твой подарок дошёл! +${gift.points} к рейтингу."
            else -> "Твой подарок дошёл!"
        }
        Bukkit.getPlayer(gift.donor)?.sendMessage(Component.text(message, NamedTextColor.GREEN))
        val totalDelivered = santa.deliveredCount()
        if (isDeliveryMilestone(totalDelivered)) {
            Bukkit.broadcast(Component.text("Тайный Санта уже вручил $totalDelivered подарков!", NamedTextColor.GOLD))
        }
    }

    private fun playDeliveryEffect(player: Player, bundleType: Material) {
        val visual = ItemStack(bundleType, 1).apply {
            santa.getBundleCMDid(type)?.let { cmd ->
                editMeta { it.setCustomModelData(cmd) }
            }
            setData(DataComponentTypes.DEATH_PROTECTION, DeathProtection.deathProtection().build())
        }

        val realMainHand = player.inventory.itemInMainHand
        player.sendEquipmentChange(player, EquipmentSlot.HAND, visual)
        player.sendEntityEffect(EntityEffect.PROTECTED_FROM_DEATH, player)
        player.sendEquipmentChange(player, EquipmentSlot.HAND, realMainHand)
        player.stopSound(Sound.ITEM_TOTEM_USE)
        player.playSound(player.location, Sound.BLOCK_AMETHYST_BLOCK_RESONATE, 1.0f, 1.0f)

        plugin.server.scheduler.runTask(
            plugin,
            Runnable {
                if (player.isOnline) {
                    player.stopSound(Sound.ITEM_TOTEM_USE)
                    player.updateInventory()
                }
            },
        )

        object : BukkitRunnable() {
            private var step = 0
            private val chimePitches = mapOf(0 to 1.0f, 3 to 1.25f, 6 to 1.5f)

            override fun run() {
                if (!player.isOnline || player.isDead || step >= 25) {
                    cancel()
                    return
                }
                val loc = player.location
                repeat(5) {
                    val angle = Math.random() * Math.PI * 2.0
                    val radius = 0.8 + Math.random() * 1.4
                    val sx = loc.x + kotlin.math.cos(angle) * radius
                    val sy = loc.y + 2.0 + Math.random() * 1.2
                    val sz = loc.z + kotlin.math.sin(angle) * radius
                    loc.world.spawnParticle(Particle.SNOWFLAKE, sx, sy, sz, 0, 0.02, -0.12, 0.01, 1.0)
                }
                chimePitches[step]?.let { pitch ->
                    player.playSound(loc, Sound.BLOCK_NOTE_BLOCK_CHIME, 0.45f, pitch)
                }
                step++
            }
        }.runTaskTimer(plugin, 0L, 4L)
    }

    private fun expireWaiting(now: Instant): Boolean = try {
        santa.expireWaiting(now)
        true
    } catch (exception: Exception) {
        logger.log(Level.SEVERE, "Не удалось обновить очередь возвратов", exception)
        false
    }

    private fun returnGifts(player: Player, now: Instant, forceNotify: Boolean = false): Boolean = try {
        val count = santa.returnGifts(player)
        if (count > 0) player.sendMessage(Component.text("Возвращено подарков от Тайного Санты: $count."))
        if (!santa.hasPendingReturns(player.uniqueId)) {
            returnFullNotified.remove(player.uniqueId)
        } else {
            val last = returnFullNotified[player.uniqueId]
            if (forceNotify || last == null || !now.isBefore(last.plus(fullInventoryNotifyCooldown))) {
                player.sendMessage(
                    Component.text(
                        "Тайный Санта хочет вернуть тебе невыданный подарок, но в инвентаре нет свободного места. Освободи один слот — он вернётся сам.",
                        NamedTextColor.YELLOW,
                    ),
                )
                returnFullNotified[player.uniqueId] = now
            }
        }
        true
    } catch (exception: Exception) {
        logger.log(Level.SEVERE, "Не удалось вернуть подарки игроку ${player.name}", exception)
        exception !is SQLException
    }

    private fun formatShortDuration(duration: Duration): String {
        val totalSeconds = duration.seconds.coerceAtLeast(0)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return when {
            hours > 0 -> "${hours}ч ${minutes}м"
            minutes > 0 -> "${minutes}м ${seconds}с"
            else -> "${seconds}с"
        }
    }
}
