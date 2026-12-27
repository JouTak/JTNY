package ru.joutak.jtny.santa

import org.bukkit.NamespacedKey
import org.bukkit.OfflinePlayer
import org.bukkit.block.Block
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.random.Random

internal class SantaManager(
    private val store: SantaStore,
    private val receiptKey: NamespacedKey,
    private val pairCooldown: Duration,
    private val giftLifetime: Duration,
    private val delivery: DeliverySettings,
) {
    private data class Candidate(val player: Player, val slot: Int, val gifts: List<Gift>, val lastDelivery: Instant?)
    private enum class Receipt { READY, GIVEN }

    init {
        require(!pairCooldown.isNegative) { "pair-cooldown-hours должен быть не меньше нуля" }
        require(!giftLifetime.isNegative && !giftLifetime.isZero) { "gift-lifetime-hours должен быть больше нуля" }
    }

    private var state = store.load()

    val running: Boolean
        get() = state.running

    fun updateRunning(running: Boolean): Boolean {
        if (this.running == running) return false

        val now = Instant.now()
        val gifts = state.gifts.mapValues { (_, gift) ->
            val reason = returnReason(gift, now) ?: ReturnReason.EVENT_STOPPED
            when (gift.status) {
                GiftStatus.QUEUED -> gift.copy(status = GiftStatus.RETURN_PENDING, returnReason = reason)
                GiftStatus.DELIVERING -> gift.copy(returnReason = reason)
                else -> gift
            }
        }
        save(state.copy(running = running, gifts = gifts, nextDeliveryAt = null))
        return true
    }

    fun setTree(first: TreeBlock, second: TreeBlock) {
        save(state.copy(tree = TreeRegion(first, second)))
    }

    fun isTree(block: Block): Boolean = state.tree?.contains(block) == true

    fun enqueueGift(donor: UUID, bundle: ItemStack) {
        check(running) { "Тайный Санта остановлен" }
        val gift = Gift(
            id = UUID.randomUUID(),
            donor = donor,
            sentAt = Instant.now(),
            bundle = Base64.getEncoder().encodeToString(bundle.serializeAsBytes()),
        )
        saveGift(gift)
    }

    fun deliverNext(players: Collection<Player>, now: Instant): Player? {
        val queued = state.gifts.values.filter { it.status == GiftStatus.QUEUED && returnReason(it, now) == null }
        if (!running || players.isEmpty() || queued.isEmpty()) {
            if (state.nextDeliveryAt != null) save(state.copy(nextDeliveryAt = null))
            return null
        }

        val next = state.nextDeliveryAt
        if (next != null && now.isBefore(next)) return null

        val deliveries = state.gifts.values.filter { it.status == GiftStatus.DELIVERED }.groupBy { it.recipient }
        val reserved = pendingPlayers()
        val candidates = players.mapNotNull { player ->
            if (player.uniqueId in reserved) return@mapNotNull null
            val slot = freeSlot(player)
            if (slot < 0) return@mapNotNull null
            val history = deliveries[player.uniqueId].orEmpty()
            val last = history.maxByOrNull { checkNotNull(it.deliveredAt) }
            val cutoff = now.minus(pairCooldown)
            val recent = history.filter { checkNotNull(it.deliveredAt).isAfter(cutoff) }.mapTo(mutableSetOf()) { it.donor }
            val gifts = queued.filter { it.donor != player.uniqueId && it.donor != last?.donor && it.donor !in recent }
            if (gifts.isEmpty()) null else Candidate(player, slot, gifts, last?.deliveredAt)
        }
        if (candidates.isEmpty()) return null
        if (next == null) {
            save(state.copy(nextDeliveryAt = now.plus(delivery.minGap)))
            return null
        }

        val priorityCutoff = now.minus(Duration.ofHours(2))
        val priority = candidates.filter { it.lastDelivery == null || !it.lastDelivery.isAfter(priorityCutoff) }
        val pool = if (priority.isNotEmpty() && Random.nextInt(4) != 0) priority else candidates
        val candidate = pool.random()
        val gift = candidate.gifts.random()
        val remaining = candidates.asSequence().flatMap { it.gifts.asSequence() }.map { it.id }.toSet().size - 1
        val nextDelivery = now.plus(delivery.gap(remaining))
        handOver(
            candidate.player,
            candidate.slot,
            gift.copy(status = GiftStatus.DELIVERING, recipient = candidate.player.uniqueId),
            nextDelivery,
        )
        return candidate.player
    }

    fun expireWaiting(now: Instant = Instant.now()) {
        val expired = state.gifts.values.mapNotNull { gift ->
            if (gift.status != GiftStatus.QUEUED) return@mapNotNull null
            val reason = returnReason(gift, now) ?: return@mapNotNull null
            gift.copy(status = GiftStatus.RETURN_PENDING, returnReason = reason)
        }
        if (expired.isNotEmpty()) {
            save(state.copy(gifts = state.gifts + expired.associateBy { it.id }))
        }
    }

    fun returnGifts(player: Player): Int {
        if (!player.isOnline || player.isDead) return 0
        recoverTransfer(player)

        var returned = 0
        for (gift in state.gifts.values) {
            if (gift.status != GiftStatus.RETURN_PENDING || gift.donor != player.uniqueId) continue
            val slot = freeSlot(player)
            if (slot < 0) break
            handOver(player, slot, gift.copy(status = GiftStatus.RETURNING))
            returned++
        }
        return returned
    }

    private fun returnReason(gift: Gift, now: Instant): ReturnReason? = when {
        gift.returnReason != null -> gift.returnReason
        !running -> ReturnReason.EVENT_STOPPED
        !gift.sentAt.plus(giftLifetime).isAfter(now) -> ReturnReason.EXPIRED
        else -> null
    }

    private fun freeSlot(player: Player): Int = player.inventory.storageContents.indexOfFirst { it == null || it.isEmpty }

    fun giftHistory(): Collection<Gift> = state.gifts.values

    fun pendingPlayers(): Set<UUID> = state.gifts.values.mapNotNull(::transferTarget).toSet()

    fun recoverOfflineTransfer(player: OfflinePlayer) {
        val transfer = state.gifts.values.firstOrNull { transferTarget(it) == player.uniqueId } ?: return
        val receipt = try {
            player.persistentDataContainer.get(receiptKey, PersistentDataType.STRING)
        } catch (exception: Exception) {
            if (recoveryExpired(transfer)) blockUnconfirmedTransfer(transfer, exception)
            throw exception
        }
        when (receipt) {
            receiptValue(transfer, Receipt.GIVEN) -> finishTransfer(transfer)
            receiptValue(transfer, Receipt.READY) -> releaseTransfer(transfer)
            else -> {
                if (recoveryExpired(transfer)) blockUnconfirmedTransfer(transfer)
            }
        }
    }

    private fun handOver(player: Player, slot: Int, gift: Gift, nextDeliveryAt: Instant? = state.nextDeliveryAt) {
        check(player.uniqueId == transferTarget(gift) && player.uniqueId !in pendingPlayers())
        val bundle = try {
            ItemStack.deserializeBytes(Base64.getDecoder().decode(gift.bundle)).also { check(!it.isEmpty) }
        } catch (exception: Exception) {
            saveGift(gift.copy(status = GiftStatus.BLOCKED, recipient = null, blockReason = BlockReason.INVALID_BUNDLE))
            throw IllegalStateException("Не удалось восстановить мешочек подарка ${gift.id}", exception)
        }

        val receipt = player.persistentDataContainer
        val transfer = gift.copy(transferAt = Instant.now())
        receipt.set(receiptKey, PersistentDataType.STRING, receiptValue(transfer, Receipt.READY))
        player.saveData()
        check(player.isOnline && !player.isDead && player.inventory.getItem(slot)?.isEmpty != false)
        saveGift(transfer, nextDeliveryAt)

        try {
            player.inventory.setItem(slot, bundle)
            receipt.set(receiptKey, PersistentDataType.STRING, receiptValue(transfer, Receipt.GIVEN))
            player.saveData()
            finishTransfer(transfer)
        } catch (exception: Exception) {
            try {
                player.inventory.setItem(slot, null)
                receipt.set(receiptKey, PersistentDataType.STRING, receiptValue(transfer, Receipt.READY))
                player.saveData()
            } catch (rollbackFailure: Exception) {
                exception.addSuppressed(rollbackFailure)
            }
            throw exception
        }
        receipt.remove(receiptKey)
    }

    private fun recoverTransfer(player: Player) {
        val transfer = state.gifts.values.firstOrNull { transferTarget(it) == player.uniqueId }
        val receipt = player.persistentDataContainer
        if (transfer != null) {
            when (receipt.get(receiptKey, PersistentDataType.STRING)) {
                receiptValue(transfer, Receipt.GIVEN) -> {
                    player.saveData()
                    finishTransfer(transfer)
                }
                receiptValue(transfer, Receipt.READY) -> releaseTransfer(transfer)
                else -> blockUnconfirmedTransfer(transfer)
            }
        }
        receipt.remove(receiptKey)
    }

    private fun transferTarget(gift: Gift): UUID? = when (gift.status) {
        GiftStatus.DELIVERING -> checkNotNull(gift.recipient)
        GiftStatus.RETURNING -> gift.donor
        else -> null
    }

    private fun receiptValue(gift: Gift, phase: Receipt): String = "${gift.id}:${phase.name}"

    private fun recoveryExpired(gift: Gift): Boolean {
        val started = gift.transferAt ?: return true
        return !Instant.now().isBefore(started.plus(Duration.ofMinutes(15)))
    }

    private fun blockUnconfirmedTransfer(gift: Gift, cause: Exception? = null): Nothing {
        saveGift(gift.copy(status = GiftStatus.BLOCKED, blockReason = BlockReason.MISSING_RECEIPT))
        val message = "Нет подтверждения передачи подарка ${gift.id} игроку ${transferTarget(gift)}. Подарок сохранён для проверки"
        throw IllegalStateException(message, cause)
    }

    private fun releaseTransfer(gift: Gift) {
        val reason = returnReason(gift, Instant.now())
        val status = if (reason == null) GiftStatus.QUEUED else GiftStatus.RETURN_PENDING
        saveGift(gift.copy(status = status, recipient = null, returnReason = reason, transferAt = null))
    }

    private fun finishTransfer(gift: Gift) {
        val now = Instant.now()
        val completed = if (gift.status == GiftStatus.RETURNING) {
            gift.copy(status = GiftStatus.RETURNED, returnedAt = now)
        } else {
            gift.copy(status = GiftStatus.DELIVERED, deliveredAt = now, returnReason = null)
        }
        saveGift(completed.copy(transferAt = null))
    }

    private fun saveGift(gift: Gift, nextDeliveryAt: Instant? = state.nextDeliveryAt) {
        save(state.copy(gifts = state.gifts + (gift.id to gift), nextDeliveryAt = nextDeliveryAt))
    }

    private fun save(updatedState: SantaState) {
        store.save(updatedState)
        state = updatedState
    }
}
