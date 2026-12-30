package ru.joutak.jtny.santa

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Types
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal data class SantaState(
    val running: Boolean,
    val tree: TreeRegion?,
    val gifts: Map<UUID, Gift>,
    val nextDeliveryAt: Instant?,
    val revision: Long,
)

internal class SantaStore(private val dataSource: DataSource) {
    init {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS jtny_state (
                        id TINYINT PRIMARY KEY,
                        revision BIGINT NOT NULL DEFAULT 0,
                        running BOOLEAN NOT NULL DEFAULT FALSE,
                        next_delivery_at BIGINT,
                        tree_world CHAR(36),
                        tree_min_x INT, tree_min_y INT, tree_min_z INT,
                        tree_max_x INT, tree_max_y INT, tree_max_z INT
                    ) ENGINE=InnoDB
                    """.trimIndent(),
                )
                statement.executeUpdate("INSERT INTO jtny_state (id) VALUES (1) ON DUPLICATE KEY UPDATE id = 1")
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS jtny_gifts (
                        id CHAR(36) PRIMARY KEY,
                        donor CHAR(36) NOT NULL,
                        sent_at BIGINT,
                        bundle LONGBLOB NOT NULL,
                        status VARCHAR(24) NOT NULL,
                        recipient CHAR(36),
                        delivered_at BIGINT,
                        recipient_eligible_at BIGINT,
                        return_reason VARCHAR(24),
                        returned_at BIGINT,
                        transfer_at BIGINT,
                        block_reason VARCHAR(24),
                        points BIGINT,
                        common_points BIGINT NOT NULL DEFAULT 0,
                        value_version INT,
                        point_breakdown TEXT,
                        INDEX jtny_gifts_status_sent (status, sent_at),
                        INDEX jtny_gifts_recipient_delivered (recipient, delivered_at)
                    ) ENGINE=InnoDB
                    """.trimIndent(),
                )
                statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS jtny_gift_scores (
                        gift_id CHAR(36) PRIMARY KEY,
                        common_centis BIGINT NOT NULL DEFAULT 0,
                        raw_centis BIGINT NOT NULL DEFAULT 0,
                        credited_centis BIGINT NOT NULL DEFAULT 0,
                        daily_bonus BIGINT NOT NULL DEFAULT 0
                    ) ENGINE=InnoDB
                    """.trimIndent(),
                )
            }
        }
    }

    fun load(): SantaState = transaction { connection ->
        connection.createStatement().use { statement ->
            val state = statement.executeQuery("SELECT * FROM jtny_state WHERE id = 1 FOR UPDATE").use { row ->
                check(row.next()) { "В базе данных отсутствует состояние Тайного Санты" }
                SantaState(
                    running = row.getBoolean("running"),
                    tree = row.getString("tree_world")?.let { world ->
                        TreeRegion(
                            UUID.fromString(world),
                            row.getInt("tree_min_x")..row.getInt("tree_max_x"),
                            row.getInt("tree_min_y")..row.getInt("tree_max_y"),
                            row.getInt("tree_min_z")..row.getInt("tree_max_z"),
                        )
                    },
                    gifts = emptyMap(),
                    nextDeliveryAt = row.getInstant("next_delivery_at"),
                    revision = row.getLong("revision"),
                )
            }
            val gifts = statement.executeQuery(
                """
                SELECT g.*, s.common_centis, s.raw_centis, s.credited_centis, s.daily_bonus
                FROM jtny_gifts g
                LEFT JOIN jtny_gift_scores s ON s.gift_id = g.id
                """.trimIndent(),
            ).use { rows ->
                buildMap {
                    while (rows.next()) {
                        val gift = readGift(rows)
                        put(gift.id, gift)
                    }
                }
            }
            state.copy(gifts = gifts)
        }
    }

    fun save(previous: SantaState, updated: SantaState): SantaState = transaction { connection ->
        connection.prepareStatement(
            """
            UPDATE jtny_state SET revision = revision + 1, running = ?, next_delivery_at = ?,
                tree_world = ?, tree_min_x = ?, tree_min_y = ?, tree_min_z = ?,
                tree_max_x = ?, tree_max_y = ?, tree_max_z = ?
            WHERE id = 1 AND revision = ?
            """.trimIndent(),
        ).use { statement ->
            val tree = updated.tree
            statement.setBoolean(1, updated.running)
            statement.setInstant(2, updated.nextDeliveryAt)
            statement.setString(3, tree?.world?.toString())
            statement.setObject(4, tree?.x?.first, Types.INTEGER)
            statement.setObject(5, tree?.y?.first, Types.INTEGER)
            statement.setObject(6, tree?.z?.first, Types.INTEGER)
            statement.setObject(7, tree?.x?.last, Types.INTEGER)
            statement.setObject(8, tree?.y?.last, Types.INTEGER)
            statement.setObject(9, tree?.z?.last, Types.INTEGER)
            statement.setLong(10, previous.revision)
            if (statement.executeUpdate() != 1) throw SQLException("Состояние Тайного Санты изменилось в базе данных")
        }
        val changed = updated.gifts.values.filter { previous.gifts[it.id] != it }
        if (changed.isNotEmpty()) {
            writeGifts(connection, changed)
            val scored = changed.filter {
                it.status == GiftStatus.DELIVERED ||
                    it.commonCentis != 0L || it.rawCentis != 0L || it.creditedCentis != 0L || it.dailyBonus != 0L
            }
            if (scored.isNotEmpty()) writeGiftScores(connection, scored)
        }
        updated.copy(revision = previous.revision + 1)
    }

    private fun writeGifts(connection: Connection, gifts: List<Gift>) {
        connection.prepareStatement(
            """
            INSERT INTO jtny_gifts
                (id, donor, sent_at, bundle, status, recipient, delivered_at, recipient_eligible_at,
                 return_reason, returned_at, transfer_at, block_reason, points, common_points,
                 value_version, point_breakdown)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE sent_at = VALUES(sent_at), status = VALUES(status), recipient = VALUES(recipient),
                delivered_at = VALUES(delivered_at), recipient_eligible_at = VALUES(recipient_eligible_at),
                return_reason = VALUES(return_reason), returned_at = VALUES(returned_at),
                transfer_at = VALUES(transfer_at), block_reason = VALUES(block_reason),
                points = VALUES(points), common_points = VALUES(common_points),
                value_version = VALUES(value_version), point_breakdown = VALUES(point_breakdown)
            """.trimIndent(),
        ).use { statement ->
            for (gift in gifts) {
                statement.setString(1, gift.id.toString())
                statement.setString(2, gift.donor.toString())
                statement.setInstant(3, gift.sentAt)
                statement.setBytes(4, gift.bundle)
                statement.setString(5, gift.status.name)
                statement.setString(6, gift.recipient?.toString())
                statement.setInstant(7, gift.deliveredAt)
                statement.setInstant(8, gift.recipientEligibleAt)
                statement.setString(9, gift.returnReason?.name)
                statement.setInstant(10, gift.returnedAt)
                statement.setInstant(11, gift.transferAt)
                statement.setString(12, gift.blockReason?.name)
                statement.setObject(13, gift.points, Types.BIGINT)
                statement.setLong(14, gift.commonPoints)
                statement.setObject(15, gift.valueVersion, Types.INTEGER)
                statement.setString(16, gift.pointBreakdown)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    private fun writeGiftScores(connection: Connection, gifts: List<Gift>) {
        connection.prepareStatement(
            """
            INSERT INTO jtny_gift_scores (gift_id, common_centis, raw_centis, credited_centis, daily_bonus)
            VALUES (?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE common_centis = VALUES(common_centis), raw_centis = VALUES(raw_centis),
                credited_centis = VALUES(credited_centis), daily_bonus = VALUES(daily_bonus)
            """.trimIndent(),
        ).use { statement ->
            for (gift in gifts) {
                statement.setString(1, gift.id.toString())
                statement.setLong(2, gift.commonCentis)
                statement.setLong(3, gift.rawCentis)
                statement.setLong(4, gift.creditedCentis)
                statement.setLong(5, gift.dailyBonus)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    private fun readGift(row: ResultSet): Gift {
        val points = row.getLong("points").let { if (row.wasNull()) null else it }
        val commonPoints = row.getLong("common_points")
        val dailyBonus = row.getLong("daily_bonus").let { if (row.wasNull()) 0L else it }
        val commonCentis = row.getLong("common_centis").let { value ->
            if (row.wasNull() || (value == 0L && commonPoints > 0L)) Math.multiplyExact(commonPoints, POINT_SCALE) else value
        }
        val legacyBase = ((points ?: 0L) - dailyBonus).coerceAtLeast(0L)
        val rawCentis = row.getLong("raw_centis").let { value ->
            if (row.wasNull() || (value == 0L && legacyBase > 0L)) Math.multiplyExact(legacyBase, POINT_SCALE) else value
        }
        val creditedCentis = row.getLong("credited_centis").let { value ->
            if (row.wasNull() || (value == 0L && legacyBase > 0L)) Math.multiplyExact(legacyBase, POINT_SCALE) else value
        }
        return Gift(
            id = UUID.fromString(row.getString("id")),
            donor = UUID.fromString(row.getString("donor")),
            sentAt = row.getInstant("sent_at"),
            bundle = row.getBytes("bundle"),
            status = GiftStatus.valueOf(row.getString("status")),
            recipient = row.getString("recipient")?.let(UUID::fromString),
            deliveredAt = row.getInstant("delivered_at"),
            recipientEligibleAt = row.getInstant("recipient_eligible_at"),
            returnReason = row.getString("return_reason")?.let(ReturnReason::valueOf),
            returnedAt = row.getInstant("returned_at"),
            transferAt = row.getInstant("transfer_at"),
            blockReason = row.getString("block_reason")?.let(BlockReason::valueOf),
            points = points,
            commonPoints = commonPoints,
            commonCentis = commonCentis,
            rawCentis = rawCentis,
            creditedCentis = creditedCentis,
            dailyBonus = dailyBonus,
            valueVersion = row.getInt("value_version").let { if (row.wasNull()) null else it },
            pointBreakdown = row.getString("point_breakdown"),
        )
    }

    private fun PreparedStatement.setInstant(index: Int, value: Instant?) {
        setObject(index, value?.toEpochMilli(), Types.BIGINT)
    }

    private fun ResultSet.getInstant(column: String): Instant? {
        val value = getLong(column)
        return if (wasNull()) null else Instant.ofEpochMilli(value)
    }

    private fun <T> transaction(action: (Connection) -> T): T = dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            val result = action(connection)
            connection.commit()
            result
        } catch (exception: Exception) {
            runCatching { connection.rollback() }.onFailure(exception::addSuppressed)
            throw exception
        }
    }
}
