package ru.joutak.jtny.santa

import org.bukkit.NamespacedKey
import org.bukkit.OfflinePlayer
import org.bukkit.block.Block
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.random.Random

internal data class GiftEstimate(
    val points: Long,
    val dailyBonus: Long = 0,
    val bonusDayNumber: Int = 0,
    val maxBonusDays: Int = 0,
    val pacingReduced: Boolean = false,
    val saturated: Boolean = false,
)

internal data class GiftReservation(val id: UUID, val estimate: GiftEstimate)
internal data class GiftDelivery(val recipient: Player, val donor: UUID, val points: Long, val dailyBonus: Long = 0)
internal data class GiftRank(val place: Int, val points: Long, val bonusDays: Int = 0, val maxBonusDays: Int = 0)

internal class SantaManager(
    private val store: SantaStore,
    private val receiptKey: NamespacedKey,
    private var pairCooldown: Duration,
    private var giftLifetime: Duration,
    private var delivery: DeliverySettings,
    private var values: GiftValues,
    private var timeZone: ZoneId = ZoneId.systemDefault(),
) {
    private data class Candidate(
        val player: Player,
        val slot: Int,
        val gifts: List<Gift>,
        val received: Int,
        val lastDelivery: Instant?,
    )
    private enum class Receipt { READY, GIVEN }

    init {
        require(!pairCooldown.isNegative) { "pair-cooldown-hours должен быть не меньше нуля" }
        require(!giftLifetime.isNegative && !giftLifetime.isZero) { "gift-lifetime-hours должен быть больше нуля" }
    }

    private var state = store.load()
    private var needsReload = false
    private val valuedBundles = mutableMapOf<UUID, Map<String, Long>>()

    val running: Boolean
        get() = state.running

    fun updateSettings(
        pairCooldown: Duration,
        giftLifetime: Duration,
        delivery: DeliverySettings,
        values: GiftValues,
        timeZone: ZoneId,
    ) {
        require(!pairCooldown.isNegative) { "pair-cooldown должен быть не меньше нуля" }
        require(!giftLifetime.isNegative && !giftLifetime.isZero) { "gift-lifetime-hours должен быть больше нуля" }
        this.pairCooldown = pairCooldown
        this.giftLifetime = giftLifetime
        this.delivery = delivery
        this.values = values
        this.timeZone = timeZone
        valuedBundles.clear()
    }

    private fun refresh() {
        if (!needsReload) return
        state = store.load()
        needsReload = false
    }

    fun updateRunning(running: Boolean): Boolean {
        refresh()
        if (this.running == running) return false

        val now = Instant.now()
        val gifts = state.gifts.mapValues { (_, gift) ->
            val reason = returnReason(gift, now) ?: ReturnReason.EVENT_STOPPED
            when (gift.status) {
                GiftStatus.QUEUED -> gift.copy(status = GiftStatus.RETURN_PENDING, returnReason = reason)
                GiftStatus.ACCEPTING, GiftStatus.DELIVERING -> gift.copy(returnReason = reason)
                else -> gift
            }
        }
        save(state.copy(running = running, gifts = gifts, nextDeliveryAt = null))
        return true
    }

    fun setTree(first: TreeBlock, second: TreeBlock) {
        refresh()
        save(state.copy(tree = TreeRegion(first, second)))
    }

    fun isTree(block: Block): Boolean = state.tree?.contains(block) == true

    fun estimateGift(donor: UUID, bundle: ItemStack, now: Instant = Instant.now()): GiftEstimate =
        estimateQuantities(donor, values.quantities(bundle), now).toEstimate(values.daily.maxBonusDays)

    fun rank(player: UUID): GiftRank? {
        val delivered = state.gifts.values.filter { it.status == GiftStatus.DELIVERED }
        val scores = delivered.asSequence()
            .groupingBy { it.donor }
            .fold(0L) { total, gift -> total + checkNotNull(gift.points) }
        val points = scores[player] ?: 0L
        if (points == 0L) return null
        val bonusDays = delivered.asSequence()
            .filter { it.donor == player && it.dailyBonus > 0L }
            .map { giftDay(it, it.deliveredAt ?: Instant.EPOCH) }
            .toSet()
            .size
        return GiftRank(1 + scores.values.count { it > points }, points, bonusDays, values.daily.maxBonusDays)
    }

    fun prepareGift(player: Player, bundle: ItemStack): GiftReservation {
        refresh()
        check(running) { "Тайный Санта остановлен" }
        recoverTransfer(player)
        val now = Instant.now()
        val gift = Gift(
            id = UUID.randomUUID(),
            donor = player.uniqueId,
            sentAt = null,
            bundle = bundle.serializeAsBytes(),
            status = GiftStatus.ACCEPTING,
            transferAt = now,
        )
        val quantities = values.quantities(bundle)
        val estimate = estimateQuantities(player.uniqueId, quantities, now).toEstimate(values.daily.maxBonusDays)
        prepareTransfer(player, gift)
        valuedBundles[gift.id] = quantities
        return GiftReservation(gift.id, estimate)
    }

    fun completeGift(player: Player, giftId: UUID) {
        val gift = checkNotNull(state.gifts[giftId])
        check(gift.status == GiftStatus.ACCEPTING && gift.donor == player.uniqueId)
        confirmTransfer(player, gift)
    }

    fun deliverNext(players: Collection<Player>, now: Instant): GiftDelivery? {
        refresh()
        val queued = state.gifts.values.filter { it.status == GiftStatus.QUEUED && returnReason(it, now) == null }
        if (!running || players.isEmpty() || queued.isEmpty()) {
            if (state.nextDeliveryAt != null) save(state.copy(nextDeliveryAt = null))
            return null
        }

        val next = state.nextDeliveryAt
        if (next != null && now.isBefore(next)) return null

        val received = state.gifts.values.filter { it.status == GiftStatus.DELIVERED }.groupBy { it.recipient }
        val cutoff = now.minus(pairCooldown)
        val recentPartners = mutableMapOf<UUID, MutableSet<UUID>>()
        for (gift in state.gifts.values) {
            val recipient = gift.recipient ?: continue
            val handedAt = gift.deliveredAt ?: gift.transferAt ?: continue
            if (!handedAt.isAfter(cutoff)) continue
            recentPartners.getOrPut(gift.donor) { mutableSetOf() }.add(recipient)
            recentPartners.getOrPut(recipient) { mutableSetOf() }.add(gift.donor)
        }
        val reserved = pendingPlayers()
        val candidates = players.mapNotNull { player ->
            if (player.uniqueId in reserved) return@mapNotNull null
            val slot = freeSlot(player)
            if (slot < 0) return@mapNotNull null
            val history = received[player.uniqueId].orEmpty()
            val last = history.maxByOrNull { checkNotNull(it.deliveredAt) }
            val recent = recentPartners[player.uniqueId].orEmpty()
            val gifts = queued.filter { it.donor != player.uniqueId && it.donor !in recent }
            if (gifts.isEmpty()) null else Candidate(player, slot, gifts, history.size, last?.deliveredAt)
        }
        val recipientCooldown = delivery.recipientCooldown(candidates.size)
        val coolingDown = state.gifts.values.mapNotNull { gift ->
            gift.recipient?.takeIf {
                (gift.status == GiftStatus.DELIVERED || gift.status == GiftStatus.BLOCKED) &&
                    gift.recipientEligibleAt?.isAfter(now) == true
            }
        }.toSet()
        val eligible = candidates.filter { candidate ->
            candidate.player.uniqueId !in coolingDown &&
                candidate.lastDelivery?.plus(recipientCooldown)?.isAfter(now) != true
        }
        if (eligible.isEmpty()) return null
        if (next == null) {
            save(state.copy(nextDeliveryAt = now.plus(delivery.minGap)))
            return null
        }

        val fewestReceived = eligible.minOf { it.received }
        val candidate = eligible.filter { it.received == fewestReceived }.random()
        val gift = pickGiftForDelivery(candidate.gifts)
        val remaining = eligible.asSequence().flatMap { it.gifts.asSequence() }.map { it.id }.toSet().size - 1
        val nextDelivery = now.plus(delivery.gap(remaining))
        val completed = handOver(
            candidate.player,
            candidate.slot,
            gift.copy(
                status = GiftStatus.DELIVERING,
                recipient = candidate.player.uniqueId,
                recipientEligibleAt = now.plus(recipientCooldown),
            ),
            nextDelivery,
        )
        return GiftDelivery(candidate.player, completed.donor, checkNotNull(completed.points), completed.dailyBonus)
    }

    fun expireWaiting(now: Instant = Instant.now()) {
        refresh()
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
        refresh()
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
        gift.sentAt?.plus(giftLifetime)?.isAfter(now) == false -> ReturnReason.EXPIRED
        else -> null
    }

    private fun freeSlot(player: Player): Int = player.inventory.storageContents.indexOfFirst { it == null || it.isEmpty }

    fun pendingPlayers(): Set<UUID> = state.gifts.values.mapNotNull(::transferTarget).toSet()

    fun recoverOfflineTransfer(player: OfflinePlayer) {
        refresh()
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

    private fun handOver(player: Player, slot: Int, gift: Gift, nextDeliveryAt: Instant? = state.nextDeliveryAt): Gift {
        val bundle = try {
            ItemStack.deserializeBytes(gift.bundle).also {
                check(!it.isEmpty)
                if (gift.status == GiftStatus.DELIVERING) valuedBundles.getOrPut(gift.id) { values.quantities(it) }
            }
        } catch (exception: Exception) {
            saveGift(gift.copy(
                status = GiftStatus.BLOCKED,
                recipient = null,
                recipientEligibleAt = null,
                blockReason = BlockReason.INVALID_BUNDLE,
            ))
            throw IllegalStateException("Не удалось восстановить мешочек подарка ${gift.id}", exception)
        }

        val transfer = gift.copy(transferAt = Instant.now())
        prepareTransfer(player, transfer, nextDeliveryAt)
        check(player.isOnline && !player.isDead && player.inventory.getItem(slot)?.isEmpty != false)
        player.inventory.setItem(slot, bundle)
        return confirmTransfer(player, transfer)
    }

    private fun prepareTransfer(player: Player, transfer: Gift, nextDeliveryAt: Instant? = state.nextDeliveryAt) {
        check(player.uniqueId == transferTarget(transfer) && player.uniqueId !in pendingPlayers())
        player.persistentDataContainer.set(receiptKey, PersistentDataType.STRING, receiptValue(transfer, Receipt.READY))
        player.saveData()
        saveGift(transfer, nextDeliveryAt)
    }

    private fun confirmTransfer(player: Player, transfer: Gift): Gift {
        val receipt = player.persistentDataContainer
        receipt.set(receiptKey, PersistentDataType.STRING, receiptValue(transfer, Receipt.GIVEN))
        player.saveData()
        val completed = finishTransfer(transfer)
        receipt.remove(receiptKey)
        return completed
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
        GiftStatus.ACCEPTING, GiftStatus.RETURNING -> gift.donor
        else -> null
    }

    private fun receiptValue(gift: Gift, phase: Receipt): String = "${gift.id}:${phase.name}"

    private fun recoveryExpired(gift: Gift): Boolean {
        val started = gift.transferAt ?: return true
        return !Instant.now().isBefore(started.plus(Duration.ofMinutes(15)))
    }

    private fun blockUnconfirmedTransfer(gift: Gift, cause: Exception? = null): Nothing {
        saveGift(gift.copy(status = GiftStatus.BLOCKED, blockReason = BlockReason.MISSING_RECEIPT))
        val message = "Нет подтверждения операции с подарком ${gift.id} у игрока ${transferTarget(gift)}. Подарок сохранён для проверки"
        throw IllegalStateException(message, cause)
    }

    private fun releaseTransfer(gift: Gift) {
        if (gift.status == GiftStatus.ACCEPTING) {
            saveGift(gift.copy(status = GiftStatus.CANCELLED, transferAt = null))
            return
        }
        val reason = returnReason(gift, Instant.now())
        val status = if (reason == null) GiftStatus.QUEUED else GiftStatus.RETURN_PENDING
        saveGift(gift.copy(
            status = status,
            recipient = null,
            recipientEligibleAt = null,
            returnReason = reason,
            transferAt = null,
        ))
    }

    private fun finishTransfer(gift: Gift): Gift {
        val time = checkNotNull(gift.transferAt)
        val completed = when (gift.status) {
            GiftStatus.ACCEPTING -> {
                val reason = returnReason(gift, Instant.now())
                val status = if (reason == null) GiftStatus.QUEUED else GiftStatus.RETURN_PENDING
                gift.copy(status = status, sentAt = time, returnReason = reason)
            }
            GiftStatus.DELIVERING -> {
                val delivered = deliveredBy(gift.donor).map(::toHistory)
                val assessment = values.assessDelivery(delivered, quantities(gift), giftDay(gift, time))
                gift.copy(
                    status = GiftStatus.DELIVERED,
                    deliveredAt = time,
                    returnReason = null,
                    points = assessment.points,
                    commonPoints = assessment.score.commonCentis / POINT_SCALE,
                    commonCentis = assessment.score.commonCentis,
                    rawCentis = assessment.score.centis,
                    creditedCentis = assessment.daily.creditedCentis,
                    dailyBonus = assessment.daily.bonusAwarded,
                    valueVersion = values.version,
                    pointBreakdown = assessment.score.breakdown(assessment.daily),
                )
            }
            GiftStatus.RETURNING -> gift.copy(status = GiftStatus.RETURNED, returnedAt = time)
            else -> error("Подарок ${gift.id} не участвует в передаче")
        }
        val settled = completed.copy(transferAt = null)
        saveGift(settled)
        return settled
    }

    private fun estimateQuantities(donor: UUID, offered: Map<String, Long>, now: Instant): GiftAssessment {
        val delivered = deliveredBy(donor).map(::toHistory)
        val pending = state.gifts.values
            .filter { it.donor == donor && (it.status == GiftStatus.QUEUED || it.status == GiftStatus.DELIVERING) }
            .sortedBy { it.sentAt ?: it.transferAt ?: now }
            .map { giftDay(it, now) to quantities(it) }
        return values.estimate(delivered, pending, offered, now.atZone(timeZone).toLocalDate())
    }

    private fun deliveredBy(donor: UUID): List<Gift> =
        state.gifts.values.filter { it.donor == donor && it.status == GiftStatus.DELIVERED }

    private fun toHistory(gift: Gift): DonorGiftHistory = DonorGiftHistory(
        day = giftDay(gift, gift.deliveredAt ?: Instant.EPOCH),
        quantities = quantities(gift),
        commonCentis = gift.commonCentis,
        rawCentis = gift.rawCentis,
        creditedCentis = gift.creditedCentis,
        dailyBonus = gift.dailyBonus,
    )

    private fun giftDay(gift: Gift, fallback: Instant): LocalDate =
        (gift.sentAt ?: gift.deliveredAt ?: fallback).atZone(timeZone).toLocalDate()

    private fun quantities(gift: Gift): Map<String, Long> =
        valuedBundles.getOrPut(gift.id) { values.quantities(ItemStack.deserializeBytes(gift.bundle)) }

    private fun saveGift(gift: Gift, nextDeliveryAt: Instant? = state.nextDeliveryAt) {
        save(state.copy(gifts = state.gifts + (gift.id to gift), nextDeliveryAt = nextDeliveryAt))
    }

    private fun save(updatedState: SantaState) {
        try {
            state = store.save(state, updatedState)
        } catch (exception: SQLException) {
            needsReload = true
            throw exception
        }
    }
}

private fun GiftAssessment.toEstimate(maxBonusDays: Int): GiftEstimate = GiftEstimate(
    points = points,
    dailyBonus = daily.bonusAwarded,
    bonusDayNumber = daily.bonusDayNumber,
    maxBonusDays = maxBonusDays,
    pacingReduced = daily.pacingReduced,
    saturated = saturated,
)

internal fun pickGiftForDelivery(gifts: List<Gift>, random: Random = Random.Default): Gift {
    val byDonor = gifts.groupBy { it.donor }
    val donorGifts = byDonor.values.elementAt(random.nextInt(byDonor.size))
    return donorGifts.minWith(compareBy<Gift>({ it.sentAt ?: Instant.EPOCH }, { it.id }))
}
