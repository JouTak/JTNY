package ru.joutak.jtny.santa

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.NamedTextColor
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

internal object GiftReport {
    fun render(gifts: Collection<Gift>, online: Map<LocalDate, DailyOnline>, zone: ZoneId): Component {
        val statuses = gifts.groupingBy { it.status }.eachCount()
        val delivered = gifts.filter { it.status == GiftStatus.DELIVERED }
        val returned = gifts.filter { it.status == GiftStatus.RETURNED }
        val donors = gifts.groupBy { it.donor }
        val recipients = delivered.mapNotNull { it.recipient }.toSet()
        val repeatDonors = donors.values.count { group ->
            group.map { it.sentAt.atZone(zone).toLocalDate() }.toSet().size > 1
        }
        val repeatPairs = delivered.groupingBy { it.donor to it.recipient }.eachCount().values.count { it > 1 }
        val waiting = statuses.getOrDefault(GiftStatus.QUEUED, 0)
        val pendingReturns = statuses.getOrDefault(GiftStatus.RETURN_PENDING, 0)
        val transfers = statuses.getOrDefault(GiftStatus.DELIVERING, 0) + statuses.getOrDefault(GiftStatus.RETURNING, 0)
        val blocked = statuses.getOrDefault(GiftStatus.BLOCKED, 0)
        val median = medianDeliveryMinutes(delivered)?.let { "$it мин" } ?: "—"
        val sentDays = gifts.groupingBy { it.sentAt.atZone(zone).toLocalDate() }.eachCount()
        val deliveredDays = delivered.mapNotNull { it.deliveredAt?.atZone(zone)?.toLocalDate() }.groupingBy { it }.eachCount()
        val returnedDays = returned.mapNotNull { it.returnedAt?.atZone(zone)?.toLocalDate() }.groupingBy { it }.eachCount()
        val dates = (sentDays.keys + deliveredDays.keys + returnedDays.keys + online.keys).sortedDescending()

        val lines = buildList {
            add(Component.text("Тайный Санта · статистика", NamedTextColor.GOLD))
            add(Component.text("Отправлено: ${gifts.size} · вручено: ${delivered.size} · возвращено: ${returned.size}"))
            add(Component.text("В очереди: $waiting · к возврату: $pendingReturns · в обработке: $transfers"))
            if (blocked > 0) add(Component.text("На проверке: $blocked", NamedTextColor.YELLOW))
            add(Component.text("Дарителей: ${donors.size} · получателей: ${recipients.size} · дарили в разные дни: $repeatDonors"))
            add(Component.text("Медиана до вручения: $median · повторных пар: $repeatPairs"))
            if (returned.isNotEmpty()) {
                val expired = returned.count { it.returnReason == ReturnReason.EXPIRED }
                val stopped = returned.count { it.returnReason == ReturnReason.EVENT_STOPPED }
                add(Component.text("Причины возврата: таймаут — $expired · остановка — $stopped"))
            }
            if (dates.isNotEmpty()) add(Component.text("По дням · отправлено / вручено / возвращено", NamedTextColor.GOLD))
            for (date in dates) {
                val activity = online[date]
                val counts = "${sentDays[date] ?: 0} / ${deliveredDays[date] ?: 0} / ${returnedDays[date] ?: 0}"
                val dailyOnline = if (activity != null && activity.samples > 0) {
                    val average = String.format(Locale.ROOT, "%.1f", activity.total.toDouble() / activity.samples)
                    " · заходили: ${activity.players.size} · средний по замерам: $average · пик: ${activity.peak}"
                } else if (activity != null) {
                    " · заходили: ${activity.players.size}"
                } else {
                    ""
                }
                add(Component.text("$date · $counts$dailyOnline", NamedTextColor.GRAY))
            }
        }
        return Component.join(JoinConfiguration.newlines(), lines)
    }

    private fun medianDeliveryMinutes(delivered: List<Gift>): Long? {
        val durations = delivered.mapNotNull { gift ->
            gift.deliveredAt?.let { Duration.between(gift.sentAt, it).toSeconds().coerceAtLeast(0) }
        }.sorted()
        if (durations.isEmpty()) return null

        val middle = durations.size / 2
        val lower = durations[(durations.size - 1) / 2]
        return (lower + (durations[middle] - lower) / 2) / 60
    }
}
