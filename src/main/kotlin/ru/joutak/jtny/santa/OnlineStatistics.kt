package ru.joutak.jtny.santa

import org.bukkit.configuration.file.YamlConfiguration
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

internal data class DailyOnline(
    val players: Set<UUID> = emptySet(),
    val samples: Int = 0,
    val total: Long = 0,
    val peak: Int = 0,
)

internal class OnlineStatistics(private val file: Path, private val zone: ZoneId) {
    private var lastSample: Long
    private var days: Map<LocalDate, DailyOnline>

    init {
        val saved = YamlConfiguration().apply {
            if (!Files.notExists(file)) load(file.toFile())
        }
        lastSample = saved.getLong("last-sample-minute", Long.MIN_VALUE)
        days = saved.getConfigurationSection("days")?.let { section ->
            section.getKeys(false).associate { key ->
                val day = checkNotNull(section.getConfigurationSection(key))
                LocalDate.parse(key) to DailyOnline(
                    players = day.getStringList("players").mapTo(mutableSetOf(), UUID::fromString),
                    samples = day.getInt("samples"),
                    total = day.getLong("total"),
                    peak = day.getInt("peak"),
                )
            }
        }.orEmpty()
    }

    fun snapshot(): Map<LocalDate, DailyOnline> = days

    fun recordJoin(now: Instant, player: UUID, online: Int) {
        val date = now.atZone(zone).toLocalDate()
        val day = days[date] ?: DailyOnline()
        if (player !in day.players || online > day.peak) {
            save(date, day.copy(players = day.players + player, peak = maxOf(day.peak, online)), lastSample)
        }
    }

    fun sample(now: Instant, players: Collection<UUID>) {
        val minute = now.epochSecond / 60
        if (minute <= lastSample) return

        val date = now.atZone(zone).toLocalDate()
        val day = days[date] ?: DailyOnline()
        save(
            date,
            day.copy(
                players = day.players + players,
                samples = day.samples + 1,
                total = day.total + players.size,
                peak = maxOf(day.peak, players.size),
            ),
            minute,
        )
    }

    private fun save(date: LocalDate, day: DailyOnline, minute: Long) {
        val updated = days + (date to day)
        val config = YamlConfiguration()
        config.set("last-sample-minute", minute)
        val section = config.createSection("days")
        for ((key, stats) in updated) {
            section.createSection(
                key.toString(),
                mapOf(
                    "players" to stats.players.map(UUID::toString),
                    "samples" to stats.samples,
                    "total" to stats.total,
                    "peak" to stats.peak,
                ),
            )
        }
        config.saveAtomically(file)
        days = updated
        lastSample = minute
    }
}
