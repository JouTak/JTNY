package ru.joutak.jtny.santa

import java.math.BigInteger
import java.time.Duration

internal data class DeliverySettings(
    val minSession: Duration,
    val maxIdle: Duration,
    val minGap: Duration,
    val maxGap: Duration,
    val spread: Duration,
    val soloCooldown: Duration,
    val minRecipientCooldown: Duration,
) {
    init {
        require(minSession > Duration.ZERO && maxIdle > Duration.ZERO) { "Время сессии и предел AFK должны быть положительными" }
        require(minGap > Duration.ZERO && maxGap >= minGap && spread >= maxGap) { "Некорректные интервалы выдачи подарков" }
        require(minRecipientCooldown > Duration.ZERO && soloCooldown >= minRecipientCooldown) {
            "Некорректные интервалы персонального кулдауна"
        }
    }

    fun gap(eligibleGifts: Int, compatiblePlayers: Int = 1): Duration {
        val gifts = eligibleGifts.coerceAtLeast(1).toLong()
        val scaledMillis = BigInteger.valueOf(spread.toMillis())
            .multiply(BigInteger.valueOf(recipientCooldown(compatiblePlayers).toMillis()))
            .divide(BigInteger.valueOf(gifts).multiply(BigInteger.valueOf(soloCooldown.toMillis())))
            .longValueExact()
        return Duration.ofMillis(scaledMillis).coerceIn(minGap, maxGap)
    }

    fun recipientCooldown(compatiblePlayers: Int): Duration =
        soloCooldown.dividedBy(compatiblePlayers.coerceAtLeast(1).toLong()).coerceAtLeast(minRecipientCooldown)
}
