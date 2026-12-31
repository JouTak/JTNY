package ru.joutak.jtny.santa

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.OfflinePlayer
import org.bukkit.block.Block
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.persistence.PersistentDataType
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.ArrayDeque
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
internal data class GiftDelivery(
    val id: UUID,
    val recipient: Player,
    val donor: UUID,
    val points: Long,
    val dailyBonus: Long = 0,
    val bundleType: Material = Material.BUNDLE,
)
internal data class GiftRank(val place: Int, val points: Long, val bonusPoints: Long = 0)
internal data class PlayerSantaStats(
    val rank: GiftRank?,
    val deliveredCount: Int,
    val queuedCount: Int,
    val returnPendingCount: Int = 0,
)
internal data class LeaderboardEntry(val donor: UUID, val place: Int, val points: Long, val deliveredCount: Int)
internal data class PlayerDeliveryStatus(val player: Player, val eligibleGifts: Int, val blocker: DeliveryBlocker?)

internal sealed interface DeliveryBlocker {
    data class Activity(val reason: String) : DeliveryBlocker
    data object PendingTransfer : DeliveryBlocker
    data object InventoryFull : DeliveryBlocker
    data object QueueEmpty : DeliveryBlocker
    data object OnlyOwnGifts : DeliveryBlocker
    data object PairCooldown : DeliveryBlocker
    data class RecipientCooldown(val remaining: Duration) : DeliveryBlocker
}

internal sealed interface GiftLookup {
    data class Found(val gift: Gift) : GiftLookup
    data object NotFound : GiftLookup
    data class Ambiguous(val matches: List<Gift>) : GiftLookup
}

internal sealed interface ForceDeliveryResult {
    data class Delivered(val delivery: GiftDelivery) : ForceDeliveryResult
    data class Failure(val reason: String) : ForceDeliveryResult
}

internal sealed interface ExpireGiftResult {
    data class Expired(val count: Int) : ExpireGiftResult
    data class Failure(val reason: String) : ExpireGiftResult
}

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
    private data class DeliveryContext(
        val queued: List<Gift>,
        val received: Map<UUID?, List<Gift>>,
        val recentPartners: Map<UUID, Set<UUID>>,
        val reserved: Set<UUID>,
        val candidates: List<Candidate>,
        val recipientCooldown: Duration,
        val coolingDownUntil: Map<UUID, Instant>,
    )
    private data class HandOverResult(val gift: Gift, val bundleType: Material)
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

    fun queuedCount(): Int = state.gifts.values.count { it.status == GiftStatus.QUEUED }

    fun deliveredCount(): Int = state.gifts.values.count { it.status == GiftStatus.DELIVERED }

    val tree: TreeRegion?
        get() = state.tree

    val nextDeliveryAt: Instant?
        get() = state.nextDeliveryAt

    val lifetime: Duration
        get() = giftLifetime

    val currentTimeZone: ZoneId
        get() = timeZone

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
        needsReload = true
    }

    private fun refresh() {
        if (!needsReload) return
        state = store.load()
        needsReload = false
    }

    fun gifts(): Collection<Gift> {
        refresh()
        return state.gifts.values
    }

    fun findGift(query: String): GiftLookup {
        refresh()
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) return GiftLookup.NotFound
        runCatching { UUID.fromString(normalized) }.getOrNull()?.let { id ->
            return state.gifts[id]?.let(GiftLookup::Found) ?: GiftLookup.NotFound
        }
        val matches = state.gifts.values.filter { it.id.toString().startsWith(normalized) }
        return when (matches.size) {
            0 -> GiftLookup.NotFound
            1 -> GiftLookup.Found(matches.single())
            else -> GiftLookup.Ambiguous(matches)
        }
    }

    fun leaderboard(): List<LeaderboardEntry> {
        refresh()
        val grouped = state.gifts.values
            .filter { it.status == GiftStatus.DELIVERED }
            .groupBy { it.donor }
            .map { (donor, gifts) ->
                Triple(donor, gifts.sumOf { checkNotNull(it.points) }, gifts.size)
            }
            .filter { it.second > 0L }
            .sortedWith(compareByDescending<Triple<UUID, Long, Int>> { it.second }
                .thenByDescending { it.third }
                .thenBy { it.first.toString() })
        return grouped.map { (donor, points, count) ->
            val place = 1 + grouped.count { it.second > points }
            LeaderboardEntry(donor, place, points, count)
        }
    }

    fun scorePreview(gift: Gift, now: Instant = Instant.now()): GiftAssessment? {
        refresh()
        val offered = runCatching { quantities(gift) }.getOrNull() ?: return null
        val delivered = deliveredBy(gift.donor).map(::toHistory)
        val earlierPending = state.gifts.values
            .filter {
                it.donor == gift.donor &&
                    it.id != gift.id &&
                    (it.status == GiftStatus.QUEUED || it.status == GiftStatus.DELIVERING) &&
                    isEarlierQueued(it, gift)
            }
            .sortedWith(compareBy<Gift>({ it.sentAt ?: it.transferAt ?: now }, { it.id }))
            .map { giftDay(it, now) to quantities(it) }
        return values.estimate(delivered, earlierPending, offered, giftDay(gift, now))
    }

    private fun isEarlierQueued(other: Gift, current: Gift): Boolean {
        val otherTime = other.sentAt ?: other.transferAt ?: Instant.EPOCH
        val currentTime = current.sentAt ?: current.transferAt ?: Instant.MAX
        val byTime = otherTime.compareTo(currentTime)
        return if (byTime != 0) byTime < 0 else other.id.toString() < current.id.toString()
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

    private val bundleModels = mapOf(
        Material.BUNDLE to 202700,
        Material.WHITE_BUNDLE to 202701,
        Material.ORANGE_BUNDLE to 202702,
        Material.MAGENTA_BUNDLE to 202703,
        Material.LIGHT_BLUE_BUNDLE to 202704,
        Material.YELLOW_BUNDLE to 202705,
        Material.LIME_BUNDLE to 202706,
        Material.PINK_BUNDLE to 202707,
        Material.GRAY_BUNDLE to 202708,
        Material.LIGHT_GRAY_BUNDLE to 202709,
        Material.CYAN_BUNDLE to 202710,
        Material.PURPLE_BUNDLE to 202711,
        Material.BLUE_BUNDLE to 202712,
        Material.BROWN_BUNDLE to 202713,
        Material.GREEN_BUNDLE to 202714,
        Material.RED_BUNDLE to 202715,
        Material.BLACK_BUNDLE to 202716,
    )

    private val receivedGiftKey = checkNotNull(NamespacedKey.fromString("${receiptKey.namespace}:received_gift"))
    private val bundleModelIds = bundleModels.values.toSet()

    fun getBundleCMDid(type: Material): Int? = bundleModels[type]

    fun isReceivedGift(item: ItemStack): Boolean {
        val meta = item.itemMeta ?: return false
        if (meta.persistentDataContainer.has(receivedGiftKey, PersistentDataType.BYTE)) return true
        return meta.hasCustomModelData() && meta.customModelData in bundleModelIds
    }

    fun containsReceivedGift(item: ItemStack): Boolean {
        val pending = ArrayDeque<ItemStack>()
        pending.add(item)
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            if (current.isEmpty) continue
            if (isReceivedGift(current)) return true
            val meta = current.itemMeta as? BundleMeta ?: continue
            if (meta.hasItems()) pending.addAll(meta.items)
        }
        return false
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
        val bonusPoints = delivered.asSequence()
            .filter { it.donor == player }
            .sumOf { it.dailyBonus }
        return GiftRank(1 + scores.values.count { it > points }, points, bonusPoints)
    }

    fun playerStats(player: UUID): PlayerSantaStats {
        val own = state.gifts.values.filter { it.donor == player }
        val deliveredCount = own.count { it.status == GiftStatus.DELIVERED }
        val queuedCount = own.count { it.status == GiftStatus.QUEUED || it.status == GiftStatus.DELIVERING }
        val returnPendingCount = own.count { it.status == GiftStatus.RETURN_PENDING || it.status == GiftStatus.RETURNING }
        return PlayerSantaStats(rank(player), deliveredCount, queuedCount, returnPendingCount)
    }

    fun prepareGift(player: Player, bundle: ItemStack): GiftReservation {
        refresh()
        check(running) { "Тайный Санта остановлен" }
        require(!containsReceivedGift(bundle)) { "Полученный подарок нельзя отправить повторно" }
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

    fun deliverNext(players: Collection<Player>, now: Instant, skipWait: Boolean = false): GiftDelivery? {
        refresh()
        val queued = state.gifts.values.filter { it.status == GiftStatus.QUEUED && returnReason(it, now) == null }
        if (!running || players.isEmpty() || queued.isEmpty()) {
            if (state.nextDeliveryAt != null) save(state.copy(nextDeliveryAt = null))
            return null
        }

        val next = state.nextDeliveryAt
        val context = deliveryContext(players, queued, now)
        val eligible = context.candidates.filter { candidate ->
            cooldownUntil(candidate.player.uniqueId, candidate.lastDelivery, context, now) == null
        }
        if (eligible.isEmpty()) return null

        val eligibleGifts = eligible.asSequence().flatMap { it.gifts.asSequence() }.map { it.id }.toSet().size
        if (!skipWait) {
            if (next == null) {
                save(state.copy(nextDeliveryAt = now.plus(delivery.minGap)))
                return null
            }
            val currentGap = delivery.gap(eligibleGifts, context.candidates.size)
            val lastDelivered = state.gifts.values.asSequence()
                .filter { it.status == GiftStatus.DELIVERED }
                .mapNotNull { it.deliveredAt }
                .maxOrNull()
            val effectiveNext = if (lastDelivered != null) minOf(next, lastDelivered.plus(currentGap)) else next
            if (now.isBefore(effectiveNext)) return null
        }

        val fewestReceived = eligible.minOf { it.received }
        val candidate = eligible.filter { it.received == fewestReceived }.random()
        val gift = pickGiftForDelivery(candidate.gifts)
        val remaining = eligibleGifts - 1
        val nextDelivery = if (remaining > 0) now.plus(delivery.gap(remaining, context.candidates.size)) else null
        val handed = handOver(
            candidate.player,
            candidate.slot,
            gift.copy(
                status = GiftStatus.DELIVERING,
                recipient = candidate.player.uniqueId,
                recipientEligibleAt = now.plus(context.recipientCooldown),
            ),
            nextDelivery,
        )
        val completed = handed.gift
        return GiftDelivery(
            completed.id,
            candidate.player,
            completed.donor,
            checkNotNull(completed.points),
            completed.dailyBonus,
            handed.bundleType,
        )
    }

    fun inspectDelivery(
        players: Collection<Player>,
        now: Instant,
        activityBlocker: (Player) -> String?,
    ): List<PlayerDeliveryStatus> {
        refresh()
        val queued = state.gifts.values.filter { it.status == GiftStatus.QUEUED && returnReason(it, now) == null }
        val blockers = players.associateWith(activityBlocker)
        val activePlayers = players.filter { blockers[it] == null }
        val context = deliveryContext(activePlayers, queued, now)
        return players.map { player ->
            val activity = blockers[player]
            if (activity != null) {
                return@map PlayerDeliveryStatus(player, 0, DeliveryBlocker.Activity(activity))
            }
            if (player.uniqueId in context.reserved) {
                return@map PlayerDeliveryStatus(player, 0, DeliveryBlocker.PendingTransfer)
            }
            if (freeSlot(player) < 0) {
                return@map PlayerDeliveryStatus(player, 0, DeliveryBlocker.InventoryFull)
            }
            if (queued.isEmpty()) {
                return@map PlayerDeliveryStatus(player, 0, DeliveryBlocker.QueueEmpty)
            }
            val foreign = queued.filter { it.donor != player.uniqueId }
            if (foreign.isEmpty()) {
                return@map PlayerDeliveryStatus(player, 0, DeliveryBlocker.OnlyOwnGifts)
            }
            val recent = context.recentPartners[player.uniqueId].orEmpty()
            val available = foreign.filter { it.donor !in recent }
            if (available.isEmpty()) {
                return@map PlayerDeliveryStatus(player, 0, DeliveryBlocker.PairCooldown)
            }
            val last = context.received[player.uniqueId].orEmpty().maxByOrNull { checkNotNull(it.deliveredAt) }?.deliveredAt
            val until = cooldownUntil(player.uniqueId, last, context, now)
            if (until != null) {
                return@map PlayerDeliveryStatus(
                    player,
                    0,
                    DeliveryBlocker.RecipientCooldown(Duration.between(now, until)),
                )
            }
            PlayerDeliveryStatus(player, available.size, null)
        }
    }

    fun forceDeliver(
        players: Collection<Player>,
        target: Player?,
        allowSelf: Boolean,
        now: Instant,
    ): ForceDeliveryResult {
        refresh()
        if (!running) return ForceDeliveryResult.Failure("Тайный Санта остановлен.")
        val queued = state.gifts.values.filter { it.status == GiftStatus.QUEUED && returnReason(it, now) == null }
        if (queued.isEmpty()) return ForceDeliveryResult.Failure("В очереди нет подарков.")

        val received = state.gifts.values.filter { it.status == GiftStatus.DELIVERED }.groupBy { it.recipient }
        val reserved = pendingPlayers()

        if (target != null) {
            if (!target.isOnline || target.isDead) {
                return ForceDeliveryResult.Failure("Игрок ${target.name} должен быть онлайн и жив.")
            }
            if (target.uniqueId in reserved) {
                return ForceDeliveryResult.Failure("У игрока ${target.name} есть незавершённая передача подарка.")
            }
            val slot = freeSlot(target)
            if (slot < 0) {
                return ForceDeliveryResult.Failure("У игрока ${target.name} нет свободного слота в инвентаре.")
            }
            val foreign = queued.filter { it.donor != target.uniqueId }
            val pool = when {
                foreign.isNotEmpty() -> foreign
                allowSelf -> queued
                else -> return ForceDeliveryResult.Failure(
                    "В очереди только подарки игрока ${target.name}. Для соло-теста используй /jtny deliver ${target.name} force.",
                )
            }
            val gift = pickGiftForDelivery(pool)
            val remaining = (queued.size - 1).coerceAtLeast(0)
            val cooldown = delivery.recipientCooldown(players.size.coerceAtLeast(1))
            val handed = handOver(
                target,
                slot,
                gift.copy(
                    status = GiftStatus.DELIVERING,
                    recipient = target.uniqueId,
                    recipientEligibleAt = now.plus(cooldown),
                ),
                if (remaining > 0) now.plus(delivery.gap(remaining, players.size)) else null,
            )
            val completed = handed.gift
            return ForceDeliveryResult.Delivered(
                GiftDelivery(
                    completed.id,
                    target,
                    completed.donor,
                    checkNotNull(completed.points),
                    completed.dailyBonus,
                    handed.bundleType,
                ),
            )
        }

        val readyPlayers = players.mapNotNull { player ->
            if (!player.isOnline || player.isDead || player.uniqueId in reserved) return@mapNotNull null
            val slot = freeSlot(player)
            if (slot < 0) return@mapNotNull null
            val pool = queued.filter { allowSelf || it.donor != player.uniqueId }
            if (pool.isEmpty()) return@mapNotNull null
            val history = received[player.uniqueId].orEmpty()
            Candidate(player, slot, pool, history.size, null)
        }
        if (readyPlayers.isEmpty()) {
            val onlineWithSlot = players.filter { it.isOnline && !it.isDead && it.uniqueId !in reserved && freeSlot(it) >= 0 }
            val message = if (onlineWithSlot.isNotEmpty()) {
                "Нет подходящего получателя для чужого подарка. Для соло-теста используй /jtny deliver ${onlineWithSlot.first().name} force."
            } else {
                "Нет онлайн-игроков со свободным слотом."
            }
            return ForceDeliveryResult.Failure(message)
        }

        val fewestReceived = readyPlayers.minOf { it.received }
        val candidate = readyPlayers.filter { it.received == fewestReceived }.random()
        val gift = pickGiftForDelivery(candidate.gifts)
        val remaining = (queued.size - 1).coerceAtLeast(0)
        val cooldown = delivery.recipientCooldown(readyPlayers.size)
        val handed = handOver(
            candidate.player,
            candidate.slot,
            gift.copy(
                status = GiftStatus.DELIVERING,
                recipient = candidate.player.uniqueId,
                recipientEligibleAt = now.plus(cooldown),
            ),
            if (remaining > 0) now.plus(delivery.gap(remaining, readyPlayers.size)) else null,
        )
        val completed = handed.gift
        return ForceDeliveryResult.Delivered(
            GiftDelivery(
                completed.id,
                candidate.player,
                completed.donor,
                checkNotNull(completed.points),
                completed.dailyBonus,
                handed.bundleType,
            ),
        )
    }

    fun expireQueued(giftId: UUID? = null): ExpireGiftResult {
        refresh()
        if (giftId != null) {
            val gift = state.gifts[giftId] ?: return ExpireGiftResult.Failure("Подарок не найден.")
            if (gift.status != GiftStatus.QUEUED) {
                return ExpireGiftResult.Failure("Подарок ${gift.id.toString().take(8)} не в очереди (статус: ${gift.status}).")
            }
            val hasMoreQueued = state.gifts.values.any { it.id != giftId && it.status == GiftStatus.QUEUED }
            saveGift(
                gift.copy(status = GiftStatus.RETURN_PENDING, returnReason = ReturnReason.EXPIRED),
                if (hasMoreQueued) state.nextDeliveryAt else null,
            )
            return ExpireGiftResult.Expired(1)
        }
        val queued = state.gifts.values.filter { it.status == GiftStatus.QUEUED }
        if (queued.isEmpty()) return ExpireGiftResult.Expired(0)
        val updated = queued.associate { it.id to it.copy(status = GiftStatus.RETURN_PENDING, returnReason = ReturnReason.EXPIRED) }
        save(state.copy(gifts = state.gifts + updated, nextDeliveryAt = null))
        return ExpireGiftResult.Expired(updated.size)
    }

    private fun deliveryContext(players: Collection<Player>, queued: List<Gift>, now: Instant): DeliveryContext {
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
        val coolingDownUntil = mutableMapOf<UUID, Instant>()
        for (gift in state.gifts.values) {
            val recipient = gift.recipient ?: continue
            val eligibleAt = gift.recipientEligibleAt ?: continue
            if (gift.status != GiftStatus.BLOCKED) continue
            val effective = capRecipientCooldown(eligibleAt, gift.deliveredAt ?: gift.transferAt, delivery.soloCooldown)
            if (effective.isAfter(now)) {
                coolingDownUntil.merge(recipient, effective) { current, added -> if (added.isAfter(current)) added else current }
            }
        }
        return DeliveryContext(queued, received, recentPartners, reserved, candidates, recipientCooldown, coolingDownUntil)
    }

    private fun cooldownUntil(player: UUID, lastDelivery: Instant?, context: DeliveryContext, now: Instant): Instant? {
        val stored = context.coolingDownUntil[player]
        val dynamic = lastDelivery?.plus(context.recipientCooldown)?.takeIf { it.isAfter(now) }
        return listOfNotNull(stored, dynamic).maxOrNull()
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

    fun hasPendingReturns(player: UUID): Boolean =
        state.gifts.values.any { it.status == GiftStatus.RETURN_PENDING && it.donor == player }

    fun blockedByFullInventory(players: Collection<Player>, now: Instant): List<Player> {
        refresh()
        if (!running || players.isEmpty()) return emptyList()
        val queued = state.gifts.values.filter { it.status == GiftStatus.QUEUED && returnReason(it, now) == null }
        if (queued.isEmpty()) return emptyList()
        val context = deliveryContext(players, queued, now)
        val recipientCooldown = delivery.recipientCooldown(context.candidates.size + 1)
        return players.filter { player ->
            if (player.uniqueId in context.reserved || freeSlot(player) >= 0) return@filter false
            val recent = context.recentPartners[player.uniqueId].orEmpty()
            if (queued.none { it.donor != player.uniqueId && it.donor !in recent }) return@filter false
            val last = context.received[player.uniqueId].orEmpty().maxByOrNull { checkNotNull(it.deliveredAt) }?.deliveredAt
            val stored = context.coolingDownUntil[player.uniqueId]
            val dynamic = last?.plus(recipientCooldown)?.takeIf { it.isAfter(now) }
            stored == null && dynamic == null
        }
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

    private fun handOver(player: Player, slot: Int, gift: Gift, nextDeliveryAt: Instant? = state.nextDeliveryAt): HandOverResult {
        val bundle = try {
            ItemStack.deserializeBytes(gift.bundle).also {
                check(!it.isEmpty)
                if (gift.status == GiftStatus.DELIVERING) {
                    valuedBundles.getOrPut(gift.id) { values.quantities(it) }
                }
                if ((gift.status == GiftStatus.DELIVERING || gift.status == GiftStatus.RETURNING) && !isReceivedGift(it)) {
                    val donorName = Bukkit.getPlayer(gift.donor)?.name
                        ?: Bukkit.getOfflinePlayer(gift.donor).name
                        ?: gift.donor.toString().take(8)
                    val signature = Component.text("От: $donorName", NamedTextColor.GOLD)
                        .decoration(TextDecoration.ITALIC, false)
                    it.editMeta { meta ->
                        getBundleCMDid(it.type)?.let { cmd -> meta.setCustomModelData(cmd) }
                        meta.persistentDataContainer.set(receivedGiftKey, PersistentDataType.BYTE, 1.toByte())
                        val lore = meta.lore().orEmpty().toMutableList()
                        lore.add(signature)
                        meta.lore(lore)
                    }
                }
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
        return HandOverResult(confirmTransfer(player, transfer), bundle.type)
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

internal fun capRecipientCooldown(stored: Instant, handedAt: Instant?, maxCooldown: Duration): Instant {
    val ceiling = handedAt?.plus(maxCooldown) ?: return stored
    return if (stored.isAfter(ceiling)) ceiling else stored
}

internal fun isDeliveryMilestone(deliveredCount: Int): Boolean =
    deliveredCount in setOf(10, 25, 50, 75, 100) || (deliveredCount > 100 && deliveredCount % 50 == 0)
