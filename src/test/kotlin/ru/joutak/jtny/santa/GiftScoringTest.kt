package ru.joutak.jtny.santa

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GiftScoringTest {
    private val day1 = LocalDate.of(2026, 12, 31)
    private val day2 = LocalDate.of(2027, 1, 1)
    private val day3 = LocalDate.of(2027, 1, 2)
    private val day4 = LocalDate.of(2027, 1, 3)

    private fun testEngine(
        daily: DailyPacing = DailyPacing(
            fullPoints = 160,
            divisor = 3,
            bonusPoints = 25,
            bonusMinPoints = 8,
            maxBonusDays = 3,
        ),
        commonCap: Long = 4,
        headMaxPoints: Long = 6,
    ): GiftScoringEngine = GiftScoringEngine(
        commonCap = commonCap,
        bulkFullPoints = 55,
        bulkDivisor = 4,
        headOwnerPoints = 2,
        headMaxPoints = headMaxPoints,
        fallback = ValueCurve(cap = 2, half = 64, common = true, bulk = false),
        curves = mapOf(
            "netherite" to ValueCurve(cap = 125, half = 40, common = false, bulk = false),
            "diamonds" to ValueCurve(cap = 90, half = 60, common = false, bulk = false),
            "elytra" to ValueCurve(cap = 90, half = 3, common = false, bulk = false),
            "iron" to ValueCurve(cap = 20, half = 120, common = false, bulk = true),
            "food" to ValueCurve(cap = 18, half = 30, common = false, bulk = true),
            "lighting" to ValueCurve(cap = 20, half = 36, common = false, bulk = true),
            "wood" to ValueCurve(cap = 20, half = 64, common = false, bulk = true),
        ),
        daily = daily,
    )

    private fun deliverAll(
        engine: GiftScoringEngine,
        gifts: List<Pair<LocalDate, Map<String, Long>>>,
    ): Pair<Long, List<DonorGiftHistory>> {
        val history = mutableListOf<DonorGiftHistory>()
        var totalPoints = 0L
        for ((day, items) in gifts) {
            val result = engine.assessDelivery(history, items, day)
            totalPoints += result.points
            history.add(
                DonorGiftHistory(
                    day = day,
                    quantities = items,
                    commonCentis = result.score.commonCentis,
                    rawCentis = result.score.centis,
                    creditedCentis = result.daily.creditedCentis,
                    dailyBonus = result.daily.bonusAwarded,
                ),
            )
        }
        return totalPoints to history
    }

    @Test
    fun splittingGiftsOnSameDayNeverIncreasesTotalPoints() {
        val engine = testEngine()
        val combined = mapOf("netherite" to 120L, "diamonds" to 180L, "iron" to 240L)
        val (singleTotal, _) = deliverAll(engine, listOf(day1 to combined))

        val split = listOf(
            day1 to mapOf("netherite" to 40L),
            day1 to mapOf("netherite" to 80L, "diamonds" to 60L),
            day1 to mapOf("diamonds" to 120L),
            day1 to mapOf("iron" to 100L),
            day1 to mapOf("iron" to 140L),
        )
        val (splitTotal, _) = deliverAll(engine, split)

        assertEquals(singleTotal, splitTotal)
    }

    @Test
    fun smallStarterGiftAccumulatesFractionalPointsWithoutMicroSpamExploit() {
        val engine = testEngine(daily = DailyPacing())
        val starter = mapOf("iron" to 9L, "food" to 2L, "lighting" to 2L, "wood" to 4L)
        val combined = engine.assessDelivery(emptyList(), starter, day1)
        assertTrue(combined.points >= 3L, "Combined starter bundle should give meaningful points, got ${combined.points}")

        val oneByOne = List(16) { day1 to mapOf("wood" to 1L) }
        val (spamTotal, _) = deliverAll(engine, oneByOne)
        val (singleSixteen, _) = deliverAll(engine, listOf(day1 to mapOf("wood" to 16L)))
        assertEquals(singleSixteen, spamTotal)
    }

    @Test
    fun unknownItemsRespectLowCommonCap() {
        val engine = testEngine(daily = DailyPacing(), commonCap = 4)
        val junk = (1..10).map { i -> day1 to mapOf("item/minecraft:junk_$i" to 64L) }
        val (total, _) = deliverAll(engine, junk)
        assertEquals(4L, total)
    }

    @Test
    fun playerHeadsRespectMaxPointsCapAndUniqueOwners() {
        val engine = testEngine(daily = DailyPacing(), headMaxPoints = 6)
        val bundle = mapOf(
            "${HEAD_OWNER_PREFIX}00000000-0000-0000-0000-000000000001" to 1L,
            "${HEAD_OWNER_PREFIX}00000000-0000-0000-0000-000000000002" to 1L,
            "${HEAD_OWNER_PREFIX}00000000-0000-0000-0000-000000000003" to 1L,
            "${HEAD_OWNER_PREFIX}00000000-0000-0000-0000-000000000004" to 1L,
            "${HEAD_OWNER_PREFIX}00000000-0000-0000-0000-000000000005" to 1L,
        )
        val first = engine.assessDelivery(emptyList(), bundle, day1)
        assertEquals(6L, first.points)

        val repeat = deliverAll(
            engine,
            listOf(
                day1 to mapOf("${HEAD_OWNER_PREFIX}00000000-0000-0000-0000-000000000001" to 1L),
                day2 to mapOf("${HEAD_OWNER_PREFIX}00000000-0000-0000-0000-000000000001" to 1L),
            ),
        ).first
        assertEquals(2L, repeat)
    }

    @Test
    fun dailyBonusTriggersOncePerDayUpToMaxDaysAndAllowsCombinedSmallGifts() {
        val engine = testEngine()
        val history = mutableListOf<DonorGiftHistory>()

        // Day 1: two small gifts that cross bonusMinPoints=8 together
        val d1a = engine.assessDelivery(history, mapOf("food" to 10L), day1) // 4.50 pts
        assertEquals(0L, d1a.daily.bonusAwarded)
        history.add(DonorGiftHistory(day1, mapOf("food" to 10L), d1a.score.commonCentis, d1a.score.centis, d1a.daily.creditedCentis, d1a.daily.bonusAwarded))

        val d1b = engine.assessDelivery(history, mapOf("lighting" to 12L), day1) // +5.00 pts -> 9.50 >= 8
        assertEquals(25L, d1b.daily.bonusAwarded)
        assertEquals(1, d1b.daily.bonusDayNumber)
        history.add(DonorGiftHistory(day1, mapOf("lighting" to 12L), d1b.score.commonCentis, d1b.score.centis, d1b.daily.creditedCentis, d1b.daily.bonusAwarded))

        // Second qualifying gift on Day 1 must not grant bonus again
        val d1c = engine.assessDelivery(history, mapOf("diamonds" to 20L), day1)
        assertEquals(0L, d1c.daily.bonusAwarded)
        history.add(DonorGiftHistory(day1, mapOf("diamonds" to 20L), d1c.score.commonCentis, d1c.score.centis, d1c.daily.creditedCentis, d1c.daily.bonusAwarded))

        // Day 2 & Day 3 grant bonus (days 2/3 and 3/3)
        val d2 = engine.assessDelivery(history, mapOf("netherite" to 10L), day2)
        assertEquals(25L, d2.daily.bonusAwarded)
        assertEquals(2, d2.daily.bonusDayNumber)
        history.add(DonorGiftHistory(day2, mapOf("netherite" to 10L), d2.score.commonCentis, d2.score.centis, d2.daily.creditedCentis, d2.daily.bonusAwarded))

        val d3 = engine.assessDelivery(history, mapOf("elytra" to 2L), day3)
        assertEquals(25L, d3.daily.bonusAwarded)
        assertEquals(3, d3.daily.bonusDayNumber)
        history.add(DonorGiftHistory(day3, mapOf("elytra" to 2L), d3.score.commonCentis, d3.score.centis, d3.daily.creditedCentis, d3.daily.bonusAwarded))

        // Day 4 exceeds maxBonusDays=3 -> no bonus
        val d4 = engine.assessDelivery(history, mapOf("diamonds" to 40L), day4)
        assertEquals(0L, d4.daily.bonusAwarded)
    }

    @Test
    fun spreadingGiftsAcrossDaysOutscoresOneDayHoardDump() {
        val engine = testEngine()
        val gifts = listOf(
            mapOf("netherite" to 256L),
            mapOf("diamonds" to 576L),
            mapOf("elytra" to 6L),
        )
        val (oneDayTotal, _) = deliverAll(engine, gifts.map { day1 to it })
        val (threeDayTotal, _) = deliverAll(engine, listOf(day1 to gifts[0], day2 to gifts[1], day3 to gifts[2]))

        assertTrue(threeDayTotal > oneDayTotal + 80L, "Spreading across 3 days ($threeDayTotal) should strongly beat 1-day dump ($oneDayTotal)")
    }

    @Test
    fun estimateAccountsForPendingQueuePacingAndSaturation() {
        val engine = testEngine()
        val pending = listOf(day1 to mapOf("netherite" to 256L, "diamonds" to 576L))
        val previewToday = engine.estimate(emptyList(), pending, mapOf("elytra" to 2L), day1)
        assertTrue(previewToday.daily.pacingReduced)
        assertEquals(0L, previewToday.daily.bonusAwarded)
        assertFalse(previewToday.saturated)

        val previewTomorrow = engine.estimate(emptyList(), pending, mapOf("elytra" to 2L), day2)
        assertFalse(previewTomorrow.daily.pacingReduced)
        assertEquals(25L, previewTomorrow.daily.bonusAwarded)
        assertTrue(previewTomorrow.points > previewToday.points)

        val saturatedPreview = engine.estimate(emptyList(), pending, mapOf("netherite" to 16L), day2)
        assertTrue(saturatedPreview.saturated)
    }

    @Test
    fun deliverySelectionBalancesAcrossDonorsAndUsesFifoWithinDonor() {
        val vasya = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val petya = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val baseTime = Instant.parse("2026-12-31T12:00:00Z")
        val vasyaGift = Gift(UUID.randomUUID(), vasya, baseTime.plusSeconds(60), ByteArray(1), GiftStatus.QUEUED)
        val petyaOldest = Gift(UUID.randomUUID(), petya, baseTime, ByteArray(1), GiftStatus.QUEUED)
        val petyaRest = List(29) { idx ->
            Gift(UUID.randomUUID(), petya, baseTime.plusSeconds(120L + idx), ByteArray(1), GiftStatus.QUEUED)
        }
        val queue = listOf(vasyaGift, petyaOldest) + petyaRest

        val random = Random(42)
        var vasyaPicked = 0
        var petyaPicked = 0
        repeat(200) {
            val chosen = pickGiftForDelivery(queue, random)
            if (chosen.donor == vasya) {
                vasyaPicked++
            } else {
                petyaPicked++
                assertEquals(petyaOldest.id, chosen.id, "Within a donor, the oldest queued gift should go first")
            }
        }
        assertTrue(vasyaPicked in 70..130, "Expected ~50/50 split between donors, got vasya=$vasyaPicked petya=$petyaPicked")
    }

    @Test
    fun midEventRuleAdjustmentPreservesPriorHistoryAndAppliesNewPacing() {
        val initialEngine = testEngine(
            daily = DailyPacing(fullPoints = 100, divisor = 4, bonusPoints = 25, bonusMinPoints = 8, maxBonusDays = 3),
        )
        val (beforePoints, history) = deliverAll(
            initialEngine,
            listOf(day1 to mapOf("netherite" to 120L)),
        )
        assertTrue(beforePoints > 0L)

        // Admin hot-reloads higher daily cap mid-event without stopping
        val tunedEngine = testEngine(
            daily = DailyPacing(fullPoints = 220, divisor = 2, bonusPoints = 25, bonusMinPoints = 8, maxBonusDays = 3),
        )
        val nextOnSameDay = tunedEngine.assessDelivery(history, mapOf("diamonds" to 60L), day1)
        assertEquals(0L, nextOnSameDay.daily.bonusAwarded, "Already-earned daily bonus must not trigger twice after reload")
        assertFalse(nextOnSameDay.daily.pacingReduced, "Raised daily cap should immediately relieve pacing on same day")
        assertTrue(nextOnSameDay.points >= 40L, "New gift should get full points under updated daily cap, got ${nextOnSameDay.points}")
    }

    @Test
    fun storedRecipientCooldownIsCappedByCurrentSoloCooldown() {
        val deliveredAt = Instant.parse("2026-12-31T05:30:00Z")
        val misconfigured = deliveredAt.plus(Duration.ofHours(180))
        val newSolo = Duration.ofHours(3)

        assertEquals(deliveredAt.plus(newSolo), capRecipientCooldown(misconfigured, deliveredAt, newSolo))

        val normalStored = deliveredAt.plus(Duration.ofHours(1))
        assertEquals(normalStored, capRecipientCooldown(normalStored, deliveredAt, newSolo))

        assertEquals(misconfigured, capRecipientCooldown(misconfigured, null, newSolo))
    }

    @Test
    fun deliveryGapScalesWithQueueAndOnlineWithoutStallingLastGift() {
        val settings = DeliverySettings(
            minSession = Duration.ofMinutes(3),
            maxIdle = Duration.ofMinutes(3),
            minGap = Duration.ofMinutes(1),
            maxGap = Duration.ofMinutes(10),
            spread = Duration.ofHours(4),
            soloCooldown = Duration.ofMinutes(180),
            minRecipientCooldown = Duration.ofMinutes(30),
        )

        // Last gift in queue slows down to maxGap (10m), never stalls forever
        assertEquals(Duration.ofMinutes(10), settings.gap(eligibleGifts = 1, compatiblePlayers = 1))
        assertEquals(Duration.ofMinutes(10), settings.gap(eligibleGifts = 1, compatiblePlayers = 15))

        // Large queue accelerates strongly when online grows from 1 -> 2 -> 6 -> 15
        val gapSolo33 = settings.gap(eligibleGifts = 33, compatiblePlayers = 1)
        val gapPair33 = settings.gap(eligibleGifts = 33, compatiblePlayers = 2)
        val gapCrowd33 = settings.gap(eligibleGifts = 33, compatiblePlayers = 15)
        assertTrue(gapPair33 < gapSolo33, "2 players ($gapPair33) should pace faster than 1 ($gapSolo33)")
        assertTrue(gapCrowd33 < gapPair33, "15 players ($gapCrowd33) should pace faster than 2 ($gapPair33)")
        assertTrue(gapCrowd33 <= Duration.ofSeconds(90), "33 gifts with 15 online should deliver roughly every ~1.2m, got $gapCrowd33")

        // Small queue with big online stays calm near maxGap instead of draining instantly
        assertEquals(Duration.ofMinutes(10), settings.gap(eligibleGifts = 3, compatiblePlayers = 15))

        // Personal cooldown still prevents 2 players from draining dozens of gifts per hour
        assertEquals(Duration.ofMinutes(180), settings.recipientCooldown(1))
        assertEquals(Duration.ofMinutes(90), settings.recipientCooldown(2))
        assertEquals(Duration.ofMinutes(30), settings.recipientCooldown(15))
    }

    @Test
    fun deliveryMilestonesMatchExpectedServerThresholds() {
        val expected = setOf(10, 25, 50, 75, 100, 150, 200, 250)
        for (n in 0..260) {
            assertEquals(n in expected, isDeliveryMilestone(n), "Milestone mismatch for count=$n")
        }
    }

    @Test
    fun writtenBookPageMultiplierCountsUniqueContentPagesUpToCap() {
        assertEquals(1L, writtenBookPageMultiplier(emptyList(), maxPages = 12, minPageChars = 20))
        assertEquals(1L, writtenBookPageMultiplier(listOf("   ", "short", "a b c d e f g h"), maxPages = 12, minPageChars = 20))
        assertEquals(
            1L,
            writtenBookPageMultiplier(
                listOf(
                    "Same repeated text across every single page!",
                    "same repeated text across every single page!",
                    "  SAME REPEATED TEXT ACROSS EVERY SINGLE PAGE!  ",
                ),
                maxPages = 12,
                minPageChars = 20,
            ),
        )
        val distinctPages = (1..20).map { idx -> "Unique story chapter number $idx with enough text." }
        assertEquals(12L, writtenBookPageMultiplier(distinctPages, maxPages = 12, minPageChars = 20))
        assertEquals(1L, writtenBookPageMultiplier(distinctPages, maxPages = 1, minPageChars = 20))
    }
}
