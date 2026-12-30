package ru.joutak.jtny.command

import io.papermc.paper.datacomponent.DataComponentTypes
import io.papermc.paper.registry.RegistryAccess
import io.papermc.paper.registry.RegistryKey
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ArmorMeta
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.inventory.meta.EnchantmentStorageMeta
import org.bukkit.inventory.meta.PotionMeta
import ru.joutak.jtny.santa.BlockReason
import ru.joutak.jtny.santa.DailyOnline
import ru.joutak.jtny.santa.DeliveryBlocker
import ru.joutak.jtny.santa.Gift
import ru.joutak.jtny.santa.GiftStatus
import ru.joutak.jtny.santa.LeaderboardEntry
import ru.joutak.jtny.santa.PlayerDeliveryStatus
import ru.joutak.jtny.santa.ReturnReason
import ru.joutak.jtny.santa.SantaManager
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID

internal object SantaAdminView {
    private const val PAGE_SIZE = 8
    private val TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss")

    fun renderHelp(): Component = joinLines(
        listOf(
            Component.text("Тайный Санта · команды админа", NamedTextColor.GOLD),
            helpLine("/jtny start | stop", "запустить или завершить ивент"),
            helpLine("/jtny reload", "перезагрузить config.yml и values.yml на лету"),
            helpLine("/jtny settree [pos1|pos2]", "задать блок или область ёлки"),
            helpLine("/jtny status", "состояние ивента, очереди и онлайн-игроков"),
            helpLine("/jtny queue [стр]", "активная очередь и ожидающие возвраты"),
            helpLine("/jtny gifts [статус] [стр]", "список подарков с фильтром по статусу"),
            helpLine("/jtny gift <id>", "подробности подарка, очки и содержимое"),
            helpLine("/jtny top [кол-во]", "таблица лидеров дарителей"),
            helpLine("/jtny stats", "статистика ивента и онлайна по дням"),
            helpLine("/jtny skip", "пропустить ожидание и провести ближайшую раздачу"),
            helpLine("/jtny deliver [игрок] [force]", "вручить подарок сразу в обход кд (force — и себе)"),
            helpLine("/jtny expire [id]", "просрочить подарок или всю очередь и вернуть дарителям"),
        ),
    )

    fun renderStatus(santa: SantaManager, players: List<PlayerDeliveryStatus>, now: Instant): Component {
        val gifts = santa.gifts()
        val counts = gifts.groupingBy { it.status }.eachCount()
        val queued = counts.getOrDefault(GiftStatus.QUEUED, 0)
        val delivered = counts.getOrDefault(GiftStatus.DELIVERED, 0)
        val returnPending = counts.getOrDefault(GiftStatus.RETURN_PENDING, 0)
        val returned = counts.getOrDefault(GiftStatus.RETURNED, 0)
        val inFlight = counts.getOrDefault(GiftStatus.ACCEPTING, 0) +
            counts.getOrDefault(GiftStatus.DELIVERING, 0) +
            counts.getOrDefault(GiftStatus.RETURNING, 0)
        val blocked = counts.getOrDefault(GiftStatus.BLOCKED, 0)

        val stateLine = Component.text("Ивент: ")
            .append(
                if (santa.running) Component.text("запущен", NamedTextColor.GREEN)
                else Component.text("остановлен", NamedTextColor.RED),
            )
            .append(Component.text(" · ёлка: ", NamedTextColor.GRAY))
            .append(Component.text(formatTree(santa), if (santa.tree != null) NamedTextColor.WHITE else NamedTextColor.YELLOW))

        val next = santa.nextDeliveryAt
        val scheduleText = when {
            !santa.running -> "ивент остановлен"
            queued == 0 -> "очередь пуста"
            next == null -> "не запланирована (ждёт тик)"
            !now.isBefore(next) -> "готова к выдаче"
            else -> "через ${formatDuration(Duration.between(now, next))}"
        }

        val lines = buildList {
            add(Component.text("Тайный Санта · статус", NamedTextColor.GOLD))
            add(stateLine)
            add(Component.text("Следующая раздача: $scheduleText"))
            add(
                Component.text(
                    "Подарки: в очереди $queued · вручено $delivered · к возврату $returnPending · возвращено $returned",
                ),
            )
            if (inFlight > 0 || blocked > 0) {
                val extras = buildList {
                    if (inFlight > 0) add("в передаче $inFlight")
                    if (blocked > 0) add("на проверке $blocked")
                }.joinToString(" · ")
                add(Component.text(extras, NamedTextColor.YELLOW))
            }
            if (players.isEmpty()) {
                add(Component.text("Онлайн: нет игроков", NamedTextColor.GRAY))
            } else {
                val readyCount = players.count { it.blocker == null }
                add(Component.text("Онлайн (${players.size}, готовы к получению: $readyCount):", NamedTextColor.GOLD))
                for (entry in players.sortedBy { it.player.name.lowercase() }) {
                    val detail = if (entry.blocker == null) {
                        Component.text("готов (доступно подарков: ${entry.eligibleGifts})", NamedTextColor.GREEN)
                    } else {
                        Component.text(renderBlocker(entry.blocker), NamedTextColor.GRAY)
                    }
                    add(
                        Component.text("• ${entry.player.name} — ", NamedTextColor.WHITE)
                            .append(detail),
                    )
                }
            }
        }
        return joinLines(lines)
    }

    fun renderQueue(gifts: List<Gift>, santa: SantaManager, page: Int, now: Instant): Component {
        val activeStatuses = setOf(
            GiftStatus.QUEUED,
            GiftStatus.RETURN_PENDING,
            GiftStatus.ACCEPTING,
            GiftStatus.DELIVERING,
            GiftStatus.RETURNING,
            GiftStatus.BLOCKED,
        )
        val active = gifts
            .filter { it.status in activeStatuses }
            .sortedWith(compareBy<Gift> { queueSortOrder(it.status) }.thenBy { it.sentAt ?: it.transferAt ?: Instant.EPOCH })
        if (active.isEmpty()) {
            return Component.text("Очередь подарков пуста.", NamedTextColor.GRAY)
        }

        val totalPages = ((active.size - 1) / PAGE_SIZE) + 1
        val currentPage = page.coerceIn(1, totalPages)
        val slice = active.drop((currentPage - 1) * PAGE_SIZE).take(PAGE_SIZE)

        val lines = buildList {
            add(Component.text("Тайный Санта · очередь (стр. $currentPage/$totalPages, всего ${active.size})", NamedTextColor.GOLD))
            for (gift in slice) {
                val donor = playerName(gift.donor)
                val summary = bundleSummary(gift.bundle)
                val estimate = if (gift.status == GiftStatus.QUEUED || gift.status == GiftStatus.DELIVERING) {
                    santa.scorePreview(gift, now)?.let { " · ~+${it.points} оч." }.orEmpty()
                } else {
                    ""
                }
                val timing = when (gift.status) {
                    GiftStatus.QUEUED -> {
                        val expiresAt = gift.sentAt?.plus(santa.lifetime)
                        if (expiresAt != null && expiresAt.isAfter(now)) {
                            " · истечёт через ${formatDuration(Duration.between(now, expiresAt))}"
                        } else {
                            " · истёк"
                        }
                    }
                    GiftStatus.RETURN_PENDING -> gift.returnReason?.let { " · ${formatReturnReason(it)}" }.orEmpty()
                    GiftStatus.BLOCKED -> gift.blockReason?.let { " · ${formatBlockReason(it)}" }.orEmpty()
                    else -> ""
                }
                add(
                    clickableGiftId(gift.id)
                        .append(Component.text(" [", NamedTextColor.DARK_GRAY))
                        .append(statusComponent(gift.status))
                        .append(Component.text("] ", NamedTextColor.DARK_GRAY))
                        .append(Component.text(donor, NamedTextColor.WHITE))
                        .append(Component.text("$estimate · $summary$timing", NamedTextColor.GRAY)),
                )
            }
            if (totalPages > 1) {
                add(Component.text("Страницы: /jtny queue <1..$totalPages>", NamedTextColor.DARK_GRAY))
            }
        }
        return joinLines(lines)
    }

    fun renderGifts(
        gifts: List<Gift>,
        filterLabel: String,
        page: Int,
        zone: ZoneId,
    ): Component {
        val sorted = gifts.sortedByDescending {
            it.deliveredAt ?: it.returnedAt ?: it.sentAt ?: it.transferAt ?: Instant.EPOCH
        }
        if (sorted.isEmpty()) {
            return Component.text("Подарков со статусом «$filterLabel» нет.", NamedTextColor.GRAY)
        }

        val totalPages = ((sorted.size - 1) / PAGE_SIZE) + 1
        val currentPage = page.coerceIn(1, totalPages)
        val slice = sorted.drop((currentPage - 1) * PAGE_SIZE).take(PAGE_SIZE)

        val lines = buildList {
            add(Component.text("Подарки ($filterLabel · стр. $currentPage/$totalPages, всего ${sorted.size})", NamedTextColor.GOLD))
            for (gift in slice) {
                val donor = playerName(gift.donor)
                val target = gift.recipient?.let { " → ${playerName(it)}" }.orEmpty()
                val points = gift.points?.let { " · +$it оч." }.orEmpty()
                val reason = when {
                    gift.blockReason != null -> " · ${formatBlockReason(gift.blockReason)}"
                    gift.returnReason != null && gift.status != GiftStatus.DELIVERED -> " · ${formatReturnReason(gift.returnReason)}"
                    else -> ""
                }
                val whenTime = (gift.deliveredAt ?: gift.returnedAt ?: gift.sentAt ?: gift.transferAt)
                    ?.let { " · ${formatInstant(it, zone)}" }
                    .orEmpty()
                add(
                    clickableGiftId(gift.id)
                        .append(Component.text(" [", NamedTextColor.DARK_GRAY))
                        .append(statusComponent(gift.status))
                        .append(Component.text("] ", NamedTextColor.DARK_GRAY))
                        .append(Component.text("$donor$target", NamedTextColor.WHITE))
                        .append(Component.text("$points$reason$whenTime", NamedTextColor.GRAY)),
                )
            }
            if (totalPages > 1) {
                add(Component.text("Страницы: /jtny gifts $filterLabel <1..$totalPages>", NamedTextColor.DARK_GRAY))
            }
        }
        return joinLines(lines)
    }

    fun renderGiftDetail(gift: Gift, santa: SantaManager, zone: ZoneId, now: Instant): Component {
        val fullId = Component.text(gift.id.toString(), NamedTextColor.AQUA)
            .clickEvent(ClickEvent.copyToClipboard(gift.id.toString()))
            .hoverEvent(HoverEvent.showText(Component.text("Нажми, чтобы скопировать UUID", NamedTextColor.GRAY)))

        val lines = buildList {
            add(Component.text("Подарок ", NamedTextColor.GOLD).append(fullId))
            add(
                Component.text("Статус: ")
                    .append(statusComponent(gift.status))
                    .append(
                        gift.returnReason?.let { Component.text(" · возврат: ${formatReturnReason(it)}", NamedTextColor.GRAY) }
                            ?: Component.empty(),
                    )
                    .append(
                        gift.blockReason?.let { Component.text(" · блок: ${formatBlockReason(it)}", NamedTextColor.RED) }
                            ?: Component.empty(),
                    ),
            )
            add(
                Component.text("Даритель: ${playerName(gift.donor)}")
                    .append(
                        gift.recipient?.let { Component.text(" · получатель: ${playerName(it)}", NamedTextColor.WHITE) }
                            ?: Component.empty(),
                    ),
            )

            val times = buildList {
                gift.sentAt?.let { add("отправлен ${formatInstant(it, zone)}") }
                gift.deliveredAt?.let { add("вручён ${formatInstant(it, zone)}") }
                gift.returnedAt?.let { add("возвращён ${formatInstant(it, zone)}") }
                gift.transferAt?.let { add("передача ${formatInstant(it, zone)}") }
            }
            if (times.isNotEmpty()) {
                add(Component.text(times.joinToString(" · "), NamedTextColor.GRAY))
            }
            if (gift.status == GiftStatus.QUEUED && gift.sentAt != null) {
                val expiresAt = gift.sentAt.plus(santa.lifetime)
                val ttl = if (expiresAt.isAfter(now)) {
                    "истечёт ${formatInstant(expiresAt, zone)} (через ${formatDuration(Duration.between(now, expiresAt))})"
                } else {
                    "срок истёк (${formatInstant(expiresAt, zone)})"
                }
                add(Component.text("Срок хранения: $ttl", NamedTextColor.GRAY))
            }
            gift.recipientEligibleAt?.takeIf { it.isAfter(now) }?.let { eligibleAt ->
                add(
                    Component.text(
                        "Кд получателя до ${formatInstant(eligibleAt, zone)} (ещё ${formatDuration(Duration.between(now, eligibleAt))})",
                        NamedTextColor.GRAY,
                    ),
                )
            }

            if (gift.points != null) {
                val version = gift.valueVersion?.let { " · каталог v$it" }.orEmpty()
                val bonus = if (gift.dailyBonus > 0) ", бонус дня: +${gift.dailyBonus}" else ""
                add(Component.text("Очки: +${gift.points} (common: ${gift.commonPoints}$bonus$version)", NamedTextColor.GOLD))
                val breakdown = gift.pointBreakdown?.lines()?.filter { it.isNotBlank() }.orEmpty()
                for (row in breakdown) {
                    add(Component.text("  $row", NamedTextColor.GRAY))
                }
            } else if (gift.status == GiftStatus.QUEUED || gift.status == GiftStatus.DELIVERING) {
                santa.scorePreview(gift, now)?.let { preview ->
                    val bonus = if (preview.daily.bonusAwarded > 0) ", бонус дня: +${preview.daily.bonusAwarded}" else ""
                    add(
                        Component.text(
                            "Ожидаемые очки: ~+${preview.points} (common: ${preview.score.commonCentis / 100}$bonus)",
                            NamedTextColor.GOLD,
                        ),
                    )
                    val breakdown = preview.score.breakdown(preview.daily).lines().filter { it.isNotBlank() }
                    for (row in breakdown) {
                        add(Component.text("  $row", NamedTextColor.GRAY))
                    }
                }
            }

            val contents = bundleDetails(gift.bundle)
            add(Component.text("Мешочек: ${contents.title}", NamedTextColor.WHITE))
            for (itemLine in contents.items) {
                add(Component.text("  • $itemLine", NamedTextColor.GRAY))
            }
        }
        return joinLines(lines)
    }

    fun renderTop(entries: List<LeaderboardEntry>, limit: Int): Component {
        if (entries.isEmpty()) {
            return Component.text("В рейтинге пока нет дарителей.", NamedTextColor.GRAY)
        }
        val shown = entries.take(limit)
        val lines = buildList {
            add(Component.text("Тайный Санта · рейтинг (топ ${shown.size} из ${entries.size})", NamedTextColor.GOLD))
            for (entry in shown) {
                add(
                    Component.text("#${entry.place} ", NamedTextColor.GOLD)
                        .append(Component.text(playerName(entry.donor), NamedTextColor.WHITE))
                        .append(Component.text(" · ${entry.points} оч. · подарков: ${entry.deliveredCount}", NamedTextColor.GRAY)),
                )
            }
        }
        return joinLines(lines)
    }

    fun renderStats(gifts: Collection<Gift>, online: Map<LocalDate, DailyOnline>, zone: ZoneId): Component {
        val activeGifts = gifts.filter { it.status != GiftStatus.CANCELLED }
        val statuses = activeGifts.groupingBy { it.status }.eachCount()
        val delivered = activeGifts.filter { it.status == GiftStatus.DELIVERED }
        val returned = activeGifts.filter { it.status == GiftStatus.RETURNED }
        val donors = activeGifts.groupBy { it.donor }
        val recipients = delivered.mapNotNull { it.recipient }.toSet()
        val repeatDonors = donors.values.count { group ->
            group.mapNotNull { it.sentAt?.atZone(zone)?.toLocalDate() }.toSet().size > 1
        }
        val repeatPairs = delivered.groupingBy { it.donor to it.recipient }.eachCount().values.count { it > 1 }
        val waiting = statuses.getOrDefault(GiftStatus.QUEUED, 0)
        val pendingReturns = statuses.getOrDefault(GiftStatus.RETURN_PENDING, 0)
        val transfers = statuses.getOrDefault(GiftStatus.ACCEPTING, 0) +
            statuses.getOrDefault(GiftStatus.DELIVERING, 0) +
            statuses.getOrDefault(GiftStatus.RETURNING, 0)
        val blocked = statuses.getOrDefault(GiftStatus.BLOCKED, 0)
        val median = medianDeliveryMinutes(delivered)?.let { "$it мин" } ?: "—"
        val sentDays = activeGifts.mapNotNull { it.sentAt?.atZone(zone)?.toLocalDate() }.groupingBy { it }.eachCount()
        val deliveredDays = delivered.mapNotNull { it.deliveredAt?.atZone(zone)?.toLocalDate() }.groupingBy { it }.eachCount()
        val returnedDays = returned.mapNotNull { it.returnedAt?.atZone(zone)?.toLocalDate() }.groupingBy { it }.eachCount()
        val dates = (sentDays.keys + deliveredDays.keys + returnedDays.keys + online.keys).sortedDescending()

        val lines = buildList {
            add(Component.text("Тайный Санта · статистика", NamedTextColor.GOLD))
            add(Component.text("Отправлено: ${activeGifts.size} · вручено: ${delivered.size} · возвращено: ${returned.size}"))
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
                    " · заходили: ${activity.players.size} · средний: $average · пик: ${activity.peak}"
                } else if (activity != null) {
                    " · заходили: ${activity.players.size}"
                } else {
                    ""
                }
                add(Component.text("$date · $counts$dailyOnline", NamedTextColor.GRAY))
            }
        }
        return joinLines(lines)
    }

    fun renderBlocker(blocker: DeliveryBlocker): String = when (blocker) {
        is DeliveryBlocker.Activity -> blocker.reason
        DeliveryBlocker.PendingTransfer -> "незавершённая передача"
        DeliveryBlocker.InventoryFull -> "нет свободного слота"
        DeliveryBlocker.QueueEmpty -> "очередь пуста"
        DeliveryBlocker.OnlyOwnGifts -> "в очереди только свои подарки"
        DeliveryBlocker.PairCooldown -> "кд пары с дарителями в очереди"
        is DeliveryBlocker.RecipientCooldown -> "кд получателя (ещё ${formatDuration(blocker.remaining)})"
    }

    fun playerName(uuid: UUID): String =
        Bukkit.getPlayer(uuid)?.name ?: Bukkit.getOfflinePlayer(uuid).name ?: shortId(uuid)

    fun shortId(uuid: UUID): String = uuid.toString().take(8)

    fun formatDuration(duration: Duration): String {
        val totalSeconds = duration.seconds.coerceAtLeast(0)
        val days = totalSeconds / 86_400
        val hours = (totalSeconds % 86_400) / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return when {
            days > 0 -> "${days}д ${hours}ч"
            hours > 0 -> "${hours}ч ${minutes}м"
            minutes > 0 -> "${minutes}м ${seconds}с"
            else -> "${seconds}с"
        }
    }

    private fun helpLine(usage: String, description: String): Component =
        Component.text(usage, NamedTextColor.YELLOW)
            .append(Component.text(" — $description", NamedTextColor.GRAY))

    private fun clickableGiftId(id: UUID): Component {
        val short = shortId(id)
        return Component.text(short, NamedTextColor.AQUA)
            .clickEvent(ClickEvent.runCommand("/jtny gift $short"))
            .hoverEvent(HoverEvent.showText(Component.text("Нажми, чтобы открыть /jtny gift $short", NamedTextColor.GRAY)))
    }

    private fun statusComponent(status: GiftStatus): Component = when (status) {
        GiftStatus.QUEUED -> Component.text("очередь", NamedTextColor.YELLOW)
        GiftStatus.DELIVERED -> Component.text("вручён", NamedTextColor.GREEN)
        GiftStatus.RETURN_PENDING -> Component.text("к возврату", NamedTextColor.GOLD)
        GiftStatus.RETURNED -> Component.text("возвращён", NamedTextColor.GRAY)
        GiftStatus.ACCEPTING -> Component.text("приём", NamedTextColor.AQUA)
        GiftStatus.DELIVERING -> Component.text("доставка", NamedTextColor.AQUA)
        GiftStatus.RETURNING -> Component.text("возврат", NamedTextColor.AQUA)
        GiftStatus.BLOCKED -> Component.text("блок", NamedTextColor.RED)
        GiftStatus.CANCELLED -> Component.text("отменён", NamedTextColor.DARK_GRAY)
    }

    private fun queueSortOrder(status: GiftStatus): Int = when (status) {
        GiftStatus.BLOCKED -> 0
        GiftStatus.ACCEPTING, GiftStatus.DELIVERING, GiftStatus.RETURNING -> 1
        GiftStatus.RETURN_PENDING -> 2
        GiftStatus.QUEUED -> 3
        else -> 4
    }

    private fun formatTree(santa: SantaManager): String {
        val region = santa.tree ?: return "не задана"
        val worldName = Bukkit.getWorld(region.world)?.name ?: shortId(region.world)
        val min = "${region.x.first}, ${region.y.first}, ${region.z.first}"
        val max = "${region.x.last}, ${region.y.last}, ${region.z.last}"
        return if (min == max) "$worldName ($min)" else "$worldName ($min) .. ($max)"
    }

    private fun formatReturnReason(reason: ReturnReason): String = when (reason) {
        ReturnReason.EXPIRED -> "таймаут"
        ReturnReason.EVENT_STOPPED -> "остановка ивента"
    }

    private fun formatBlockReason(reason: BlockReason): String = when (reason) {
        BlockReason.INVALID_BUNDLE -> "битый мешочек"
        BlockReason.MISSING_RECEIPT -> "нет квитанции"
    }

    private fun formatInstant(instant: Instant, zone: ZoneId): String =
        TIMESTAMP_FORMAT.format(instant.atZone(zone))

    private fun medianDeliveryMinutes(delivered: List<Gift>): Long? {
        val durations = delivered.mapNotNull { gift ->
            val sent = gift.sentAt ?: return@mapNotNull null
            gift.deliveredAt?.let { Duration.between(sent, it).toSeconds().coerceAtLeast(0) }
        }.sorted()
        if (durations.isEmpty()) return null

        val middle = durations.size / 2
        val lower = durations[(durations.size - 1) / 2]
        return (lower + (durations[middle] - lower) / 2) / 60
    }

    private data class BundleDetails(val title: String, val items: List<String>)

    private fun bundleSummary(bytes: ByteArray): String {
        val details = bundleDetails(bytes)
        return when {
            details.items.isEmpty() -> details.title
            details.items.size <= 2 -> "${details.title} (${details.items.joinToString(", ")})"
            else -> "${details.title} (${details.items.take(2).joinToString(", ")} +${details.items.size - 2})"
        }
    }

    private fun bundleDetails(bytes: ByteArray): BundleDetails {
        val bundle = runCatching { ItemStack.deserializeBytes(bytes) }.getOrNull()
            ?: return BundleDetails("<повреждённый мешочек>", emptyList())
        val meta = bundle.itemMeta as? BundleMeta
            ?: return BundleDetails(bundle.type.key.key, emptyList())
        val title = meta.customName()
            ?.let { PlainTextComponentSerializer.plainText().serialize(it) }
            ?.takeIf { it.isNotBlank() }
            ?: bundle.type.key.key

        val pending = ArrayDeque(meta.items)
        val lines = mutableListOf<String>()
        while (pending.isNotEmpty()) {
            val item = pending.removeFirst()
            if (item.isEmpty) continue
            val itemMeta = item.itemMeta
            if (itemMeta is BundleMeta && itemMeta.hasItems()) {
                pending.addAll(itemMeta.items)
                continue
            }
            lines.add(formatItem(item))
        }
        return BundleDetails(title, lines)
    }

    private fun formatItem(item: ItemStack): String {
        val base = if (item.amount > 1) "${item.type.key.key} ×${item.amount}" else item.type.key.key
        val details = buildList {
            val meta = item.itemMeta
            if (meta is EnchantmentStorageMeta && meta.storedEnchants.isNotEmpty()) {
                add(meta.storedEnchants.entries.joinToString(", ") { "${it.key.key.key} ${it.value}" })
            } else if (item.enchantments.isNotEmpty()) {
                add(item.enchantments.entries.joinToString(", ") { "${it.key.key.key} ${it.value}" })
            }
            (meta as? PotionMeta)?.basePotionType?.let { add(it.key.key) }
            (meta as? ArmorMeta)?.trim?.pattern?.let { pattern ->
                val key = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_PATTERN).getKey(pattern)
                if (key != null) add("trim:${key.key}")
            }
            item.getData(DataComponentTypes.PROFILE)?.let { profile ->
                val label = profile.name() ?: profile.uuid()?.let(::playerName)
                if (label != null) add(label)
            }
        }
        return if (details.isEmpty()) base else "$base (${details.joinToString("; ")})"
    }

    private fun joinLines(lines: List<Component>): Component =
        Component.join(JoinConfiguration.newlines(), lines)
}
