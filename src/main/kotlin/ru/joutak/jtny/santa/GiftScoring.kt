package ru.joutak.jtny.santa

import java.math.BigInteger
import java.time.LocalDate

internal const val POINT_SCALE = 100L
internal const val HEAD_OWNER_PREFIX = "head-owner/"

internal data class ValueCurve(
    val cap: Long,
    val half: Long,
    val common: Boolean = true,
    val bulk: Boolean = false,
) {
    init {
        require(cap > 0 && half > 0) { "Некорректные параметры кривой оценки" }
    }

    fun totalCentis(units: Long): Long {
        if (units <= 0L) return 0L
        val amount = BigInteger.valueOf(units)
        val scaledCap = BigInteger.valueOf(cap) * BigInteger.valueOf(POINT_SCALE)
        return (scaledCap * amount / (amount + BigInteger.valueOf(half))).longValueExact()
    }
}

internal data class DailyPacing(
    val fullPoints: Long = Long.MAX_VALUE,
    val divisor: Long = 1L,
    val bonusPoints: Long = 0L,
    val bonusMinPoints: Long = 0L,
    val maxBonusDays: Int = 0,
) {
    init {
        require(fullPoints >= 0) { "Некорректный дневной порог очков" }
        require(divisor > 0) { "Некорректный дневной делитель очков" }
        require(bonusPoints >= 0) { "Некорректный бонус активного дня" }
        require(bonusMinPoints >= 0) { "Некорректный минимальный порог бонуса дня" }
        require(maxBonusDays >= 0) { "Некорректный лимит активных дней" }
    }

    private val fullCentis: Long = toCentisSaturated(fullPoints)
    private val bonusMinCentis: Long = toCentisSaturated(bonusMinPoints)

    fun totalCentis(rawCentis: Long): Long {
        if (rawCentis <= 0L) return 0L
        return minOf(rawCentis, fullCentis) + (rawCentis - fullCentis).coerceAtLeast(0L) / divisor
    }

    fun apply(
        dayRawBeforeCentis: Long,
        giftRawCentis: Long,
        completedBonusDays: Int,
        dayAlreadyHasBonus: Boolean,
    ): DailyApplication {
        val after = Math.addExact(dayRawBeforeCentis, giftRawCentis)
        val creditedCentis = totalCentis(after) - totalCentis(dayRawBeforeCentis)
        val pacingReduced = divisor > 1L && giftRawCentis > 0L && after > fullCentis
        val earnsBonus = !dayAlreadyHasBonus &&
            completedBonusDays < maxBonusDays &&
            bonusPoints > 0L &&
            after >= bonusMinCentis
        return DailyApplication(
            creditedCentis = creditedCentis,
            bonusAwarded = if (earnsBonus) bonusPoints else 0L,
            bonusDayNumber = if (earnsBonus) completedBonusDays + 1 else completedBonusDays,
            pacingReduced = pacingReduced,
        )
    }
}

internal data class DailyApplication(
    val creditedCentis: Long,
    val bonusAwarded: Long,
    val bonusDayNumber: Int,
    val pacingReduced: Boolean,
)

internal data class FamilyScore(val family: String, val units: Long, val centis: Long) {
    val points: Long
        get() = centis / POINT_SCALE
}

internal data class GiftScore(val parts: List<FamilyScore>, val commonCentis: Long) {
    val centis: Long
        get() = parts.sumOf { it.centis }

    val points: Long
        get() = centis / POINT_SCALE

    fun breakdown(daily: DailyApplication? = null): String = buildList {
        for (part in parts) {
            add("${part.family}: ${part.units} -> ${formatCentis(part.centis)}")
        }
        if (daily != null) {
            if (daily.pacingReduced) {
                add("daily-pacing: ${formatCentis(centis)} -> ${formatCentis(daily.creditedCentis)}")
            }
            if (daily.bonusAwarded > 0L) {
                add("daily-bonus: +${daily.bonusAwarded}")
            }
        }
    }.joinToString("\n")
}

internal data class DonorGiftHistory(
    val day: LocalDate,
    val quantities: Map<String, Long>,
    val commonCentis: Long,
    val rawCentis: Long,
    val creditedCentis: Long,
    val dailyBonus: Long,
)

internal data class GiftAssessment(
    val score: GiftScore,
    val daily: DailyApplication,
    val points: Long,
    val saturated: Boolean,
)

internal class GiftScoringEngine(
    private val commonCap: Long,
    private val bulkFullPoints: Long,
    private val bulkDivisor: Long,
    private val headOwnerPoints: Long,
    private val headMaxPoints: Long,
    private val fallback: ValueCurve,
    private val curves: Map<String, ValueCurve>,
    val daily: DailyPacing,
) {
    init {
        require(commonCap >= 0) { "Некорректный общий потолок" }
        require(bulkFullPoints >= 0) { "Некорректный порог массового лута" }
        require(bulkDivisor > 0) { "Некорректный делитель массового лута" }
        require(headOwnerPoints >= 0) { "Некорректная оценка головы игрока" }
        require(headMaxPoints >= 0) { "Некорректный потолок оценки голов игроков" }
    }

    private val commonCapCentis = toCentisSaturated(commonCap)
    private val bulkFullCentis = toCentisSaturated(bulkFullPoints)
    private val headOwnerCentis = toCentisSaturated(headOwnerPoints)
    private val headMaxCentis = toCentisSaturated(headMaxPoints)

    fun score(before: Map<String, Long>, offered: Map<String, Long>, commonUsedCentis: Long): GiftScore {
        val commonBudget = (commonCapCentis - commonUsedCentis).coerceAtLeast(0L)
        var commonLeft = commonBudget
        var bulkBefore = before.entries.fold(0L) { total, (family, units) ->
            if (family.startsWith(HEAD_OWNER_PREFIX)) return@fold total
            val curve = curves[family] ?: fallback
            if (curve.bulk) Math.addExact(total, curve.totalCentis(units)) else total
        }
        val headsBefore = before.entries.count { (family, units) ->
            family.startsWith(HEAD_OWNER_PREFIX) && units > 0L
        }.toLong()
        val headUsed = if (headOwnerCentis == 0L) 0L else safeMultiplyCentis(headsBefore, headOwnerCentis)
        var headLeft = (headMaxCentis - headUsed).coerceAtLeast(0L)

        val parts = offered.toSortedMap().map { (family, units) ->
            val previous = before[family] ?: 0L
            if (family.startsWith(HEAD_OWNER_PREFIX)) {
                val awarded = if (previous == 0L && units > 0L) minOf(headOwnerCentis, headLeft) else 0L
                headLeft -= awarded
                return@map FamilyScore(family, units, awarded)
            }
            val curve = curves[family] ?: fallback
            val increase = curve.totalCentis(Math.addExact(previous, units)) - curve.totalCentis(previous)
            val adjusted = if (curve.bulk) {
                val bulkAfter = Math.addExact(bulkBefore, increase)
                val earned = bulkTotalCentis(bulkAfter) - bulkTotalCentis(bulkBefore)
                bulkBefore = bulkAfter
                earned
            } else {
                increase
            }
            val centis = if (curve.common) minOf(adjusted, commonLeft) else adjusted
            if (curve.common) commonLeft -= centis
            FamilyScore(family, units, centis)
        }
        return GiftScore(parts, commonBudget - commonLeft)
    }

    fun assessDelivery(
        delivered: List<DonorGiftHistory>,
        offered: Map<String, Long>,
        sentDay: LocalDate,
    ): GiftAssessment {
        val beforeTotals = mutableMapOf<String, Long>()
        var commonUsedCentis = 0L
        var priorCreditedCentis = 0L
        var dayRawBeforeCentis = 0L
        var dayHasBonus = false
        val bonusDays = mutableSetOf<LocalDate>()

        for (entry in delivered) {
            entry.quantities.forEach { (family, units) ->
                beforeTotals.merge(family, units) { current, added -> Math.addExact(current, added) }
            }
            commonUsedCentis = Math.addExact(commonUsedCentis, entry.commonCentis)
            priorCreditedCentis = Math.addExact(priorCreditedCentis, entry.creditedCentis)
            if (entry.day == sentDay) {
                dayRawBeforeCentis = Math.addExact(dayRawBeforeCentis, entry.rawCentis)
                if (entry.dailyBonus > 0L) dayHasBonus = true
            }
            if (entry.dailyBonus > 0L) bonusDays.add(entry.day)
        }

        val score = score(beforeTotals, offered, commonUsedCentis)
        val fresh = score(emptyMap(), offered, 0L)
        val saturated = fresh.centis > 0L && score.centis * 2L <= fresh.centis
        val dailyResult = daily.apply(dayRawBeforeCentis, score.centis, bonusDays.size, dayHasBonus)
        val basePoints = Math.addExact(priorCreditedCentis, dailyResult.creditedCentis) / POINT_SCALE -
            priorCreditedCentis / POINT_SCALE
        val points = Math.addExact(basePoints, dailyResult.bonusAwarded)
        return GiftAssessment(score, dailyResult, points, saturated)
    }

    fun estimate(
        delivered: List<DonorGiftHistory>,
        pending: List<Pair<LocalDate, Map<String, Long>>>,
        offered: Map<String, Long>,
        today: LocalDate,
    ): GiftAssessment {
        val simulated = delivered.toMutableList()
        for ((day, quantities) in pending) {
            val step = assessDelivery(simulated, quantities, day)
            simulated.add(
                DonorGiftHistory(
                    day = day,
                    quantities = quantities,
                    commonCentis = step.score.commonCentis,
                    rawCentis = step.score.centis,
                    creditedCentis = step.daily.creditedCentis,
                    dailyBonus = step.daily.bonusAwarded,
                ),
            )
        }
        return assessDelivery(simulated, offered, today)
    }

    private fun bulkTotalCentis(centis: Long): Long =
        minOf(centis, bulkFullCentis) + (centis - bulkFullCentis).coerceAtLeast(0L) / bulkDivisor
}

private fun toCentisSaturated(points: Long): Long =
    if (points > Long.MAX_VALUE / POINT_SCALE) Long.MAX_VALUE else points * POINT_SCALE

private fun safeMultiplyCentis(count: Long, unitCentis: Long): Long =
    if (count > 0L && unitCentis > Long.MAX_VALUE / count) Long.MAX_VALUE else count * unitCentis

private fun formatCentis(centis: Long): String {
    val whole = centis / POINT_SCALE
    val frac = centis % POINT_SCALE
    return if (frac == 0L) whole.toString() else "$whole.${frac.toString().padStart(2, '0')}"
}
