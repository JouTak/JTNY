package ru.joutak.jtny.santa

import java.time.Instant
import java.util.UUID

internal data class Gift(
    val id: UUID,
    val donor: UUID,
    val sentAt: Instant?,
    val bundle: ByteArray,
    val status: GiftStatus,
    val recipient: UUID? = null,
    val deliveredAt: Instant? = null,
    val recipientEligibleAt: Instant? = null,
    val returnReason: ReturnReason? = null,
    val returnedAt: Instant? = null,
    val transferAt: Instant? = null,
    val blockReason: BlockReason? = null,
    val points: Long? = null,
    val commonPoints: Long = 0,
    val commonCentis: Long = 0,
    val rawCentis: Long = 0,
    val creditedCentis: Long = 0,
    val dailyBonus: Long = 0,
    val valueVersion: Int? = null,
    val pointBreakdown: String? = null,
)

internal enum class GiftStatus {
    ACCEPTING,
    CANCELLED,
    QUEUED,
    DELIVERING,
    DELIVERED,
    RETURN_PENDING,
    RETURNING,
    RETURNED,
    BLOCKED,
}

internal enum class ReturnReason {
    EXPIRED,
    EVENT_STOPPED,
}

internal enum class BlockReason {
    INVALID_BUNDLE,
    MISSING_RECEIPT,
}
