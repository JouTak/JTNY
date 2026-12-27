package ru.joutak.jtny.santa

import org.bukkit.NamespacedKey
import org.bukkit.block.Block
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

internal enum class ClaimResult {
    DELIVERED,
    STOPPED,
    NO_GIFT,
    NO_ROOM,
}

internal class SantaManager(
    private val store: SantaStore,
    private val receiptKey: NamespacedKey,
    private val pairCooldown: Duration,
    private val giftLifetime: Duration,
) {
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
        save(state.copy(running = running, gifts = gifts))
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

    fun claimGift(player: Player): ClaimResult {
        recoverTransfer(player)
        if (!running) return ClaimResult.STOPPED

        val now = Instant.now()
        expireWaiting(now)
        val recipient = player.uniqueId
        val deliveries = state.gifts.values.filter { it.status == GiftStatus.DELIVERED && it.recipient == recipient }
        val lastDonor = deliveries.maxByOrNull { checkNotNull(it.deliveredAt) }?.donor
        val cutoff = now.minus(pairCooldown)
        val recentDonors = deliveries.asSequence()
            .filter { checkNotNull(it.deliveredAt).isAfter(cutoff) }
            .map { it.donor }
            .toSet()
        val gift = state.gifts.values.filter {
            it.status == GiftStatus.QUEUED && it.donor != recipient && it.donor != lastDonor && it.donor !in recentDonors
        }.randomOrNull() ?: return ClaimResult.NO_GIFT

        val slot = freeSlot(player)
        if (slot < 0) return ClaimResult.NO_ROOM
        handOver(player, slot, gift.copy(status = GiftStatus.DELIVERING, recipient = recipient))
        return ClaimResult.DELIVERED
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

    private fun handOver(player: Player, slot: Int, gift: Gift) {
        val bundle = ItemStack.deserializeBytes(Base64.getDecoder().decode(gift.bundle))
        check(!bundle.isEmpty) { "Подарок ${gift.id} не содержит мешочка" }

        saveGift(gift)
        val receipt = player.persistentDataContainer
        try {
            player.inventory.setItem(slot, bundle)
            receipt.set(receiptKey, PersistentDataType.STRING, gift.id.toString())
            player.saveData()
            finishTransfer(gift)
        } catch (exception: Exception) {
            player.inventory.setItem(slot, null)
            receipt.remove(receiptKey)
            player.saveData()
            throw exception
        }
        receipt.remove(receiptKey)
    }

    private fun recoverTransfer(player: Player) {
        val transfer = state.gifts.values.firstOrNull {
            (it.status == GiftStatus.DELIVERING && it.recipient == player.uniqueId) ||
                (it.status == GiftStatus.RETURNING && it.donor == player.uniqueId)
        }
        val receipt = player.persistentDataContainer
        if (transfer != null) {
            if (receipt.get(receiptKey, PersistentDataType.STRING) == transfer.id.toString()) {
                finishTransfer(transfer)
            } else {
                val reason = returnReason(transfer, Instant.now())
                val status = if (reason == null) GiftStatus.QUEUED else GiftStatus.RETURN_PENDING
                saveGift(transfer.copy(status = status, recipient = null, returnReason = reason))
            }
        }
        receipt.remove(receiptKey)
    }

    private fun finishTransfer(gift: Gift) {
        val now = Instant.now()
        val completed = if (gift.status == GiftStatus.RETURNING) {
            gift.copy(status = GiftStatus.RETURNED, returnedAt = now)
        } else {
            gift.copy(status = GiftStatus.DELIVERED, deliveredAt = now, returnReason = null)
        }
        saveGift(completed)
    }

    private fun saveGift(gift: Gift) {
        save(state.copy(gifts = state.gifts + (gift.id to gift)))
    }

    private fun save(updatedState: SantaState) {
        store.save(updatedState)
        state = updatedState
    }
}
