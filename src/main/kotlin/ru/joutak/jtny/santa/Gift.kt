package ru.joutak.jtny.santa

import java.time.Instant
import java.util.UUID

internal data class Gift(
    val id: UUID,
    val donor: UUID,
    val sentAt: Instant,
    val bundle: String,
    val status: GiftStatus = GiftStatus.QUEUED,
    val recipient: UUID? = null,
    val deliveredAt: Instant? = null,
    val returnReason: ReturnReason? = null,
    val returnedAt: Instant? = null,
    val transferAt: Instant? = null,
    val blockReason: BlockReason? = null,
)

internal enum class GiftStatus {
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
