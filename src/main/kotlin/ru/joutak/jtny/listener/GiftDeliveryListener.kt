package ru.joutak.jtny.listener

import io.papermc.paper.datacomponent.DataComponentTypes
import io.papermc.paper.datacomponent.item.DeathProtection
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.EntityEffect
import org.bukkit.GameMode
import org.bukkit.Sound
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.java.JavaPlugin
import ru.joutak.jtny.santa.DeliverySettings
import ru.joutak.jtny.santa.OnlineStatistics
import ru.joutak.jtny.santa.SantaManager
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger

internal class GiftDeliveryListener(
    private val santa: SantaManager,
    private val settings: DeliverySettings,
    private val online: OnlineStatistics,
    private val logger: Logger,
    private val plugin: JavaPlugin,
) : Listener {
    private val joined = mutableMapOf<UUID, Instant>()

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
        if (expireWaiting(now)) returnGifts(player)
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        joined.remove(event.player.uniqueId)
    }

    fun tick(players: Collection<Player>) {
        val now = Instant.now()
        val onlineIds = players.mapTo(mutableSetOf()) { it.uniqueId }
        joined.keys.retainAll(onlineIds)
        for (id in onlineIds) joined.putIfAbsent(id, now)

        if (santa.running) {
            try {
                online.sample(now, onlineIds)
            } catch (exception: Exception) {
                logger.log(Level.WARNING, "Не удалось сохранить статистику онлайна", exception)
            }
        }

        if (!expireWaiting(now)) return
        for (id in santa.pendingPlayers() - onlineIds) {
            try {
                santa.recoverOfflineTransfer(Bukkit.getOfflinePlayer(id))
            } catch (exception: SQLException) {
                logger.log(Level.WARNING, "Не удалось сверить передачи подарков в базе", exception)
                return
            } catch (exception: Exception) {
                logger.log(Level.WARNING, "Не удалось сверить передачу подарка игроку $id", exception)
            }
        }

        for (player in players) {
            if (!returnGifts(player)) return
        }

        val playing = players.filter {
            it.isOnline && !it.isDead &&
                (it.gameMode == GameMode.SURVIVAL || it.gameMode == GameMode.ADVENTURE) &&
                !now.isBefore(joined.getValue(it.uniqueId).plus(settings.minSession)) &&
                it.idleDuration <= settings.maxIdle
        }
        try {
            santa.deliverNext(playing, Instant.now())?.let { giftDelivery ->
                giftDelivery.recipient.sendMessage(Component.text("Тебе подарок от Тайного Санты!", NamedTextColor.GREEN))

                val gift = santa.lastReceivedGift(giftDelivery.recipient.uniqueId)

                val item = gift?.bundle?.let {
                    ItemStack.deserializeBytes(it)
                }

                if (item != null) {
                    santa.getBundleCMDid(item.type)?.let { cmd ->
                        item.itemMeta = item.itemMeta.apply {
                            setCustomModelData(cmd)
                        }
                    }

                    playItemEffect(giftDelivery.recipient, item.clone(), Triple(Sound.BLOCK_AMETHYST_BLOCK_RESONATE, 1.0f, 1.0f))
                }

                val message = if (giftDelivery.points > 0) "Твой подарок дошёл! +${giftDelivery.points} к рейтингу." else "Твой подарок дошёл!"
                Bukkit.getPlayer(giftDelivery.donor)?.sendMessage(Component.text(message, NamedTextColor.GREEN))
            }
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось завершить вручение подарка", exception)
        }
    }

    private fun playItemEffect(player: Player, item: ItemStack, audio: Triple<Sound, Float, Float>) {
        item.setData(
            DataComponentTypes.DEATH_PROTECTION, DeathProtection.deathProtection().build()
        )

        val savedItem = Pair(player.inventory.heldItemSlot, player.inventory.getItem(player.inventory.heldItemSlot))

        player.inventory.setItem(savedItem.component1(), item)

        player.stopAllSounds()

        player.sendEntityEffect(EntityEffect.PROTECTED_FROM_DEATH, player)

        player.stopAllSounds()

        plugin.server.scheduler.runTask(
            plugin,
            Runnable {
                if (player.isOnline && !player.isDead) {
                    player.inventory.setItem(savedItem.component1(), savedItem.component2())

                    player.playSound(player.location, audio.component1(), audio.component2(), audio.component3())
                }
            }
        )
    }

    private fun expireWaiting(now: Instant): Boolean = try {
        santa.expireWaiting(now)
        true
    } catch (exception: Exception) {
        logger.log(Level.SEVERE, "Не удалось обновить очередь возвратов", exception)
        false
    }

    private fun returnGifts(player: Player): Boolean = try {
        val count = santa.returnGifts(player)
        if (count > 0) player.sendMessage(Component.text("Возвращено подарков от Тайного Санты: $count."))
        true
    } catch (exception: Exception) {
        logger.log(Level.SEVERE, "Не удалось вернуть подарки игроку ${player.name}", exception)
        exception !is SQLException
    }
}
