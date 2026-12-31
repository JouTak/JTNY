package ru.joutak.jtny.command

import com.mojang.brigadier.Command.SINGLE_SUCCESS
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.suggestion.Suggestions
import com.mojang.brigadier.suggestion.SuggestionsBuilder
import com.mojang.brigadier.tree.LiteralCommandNode
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import ru.joutak.jtny.listener.ExpireAndReturnResult
import ru.joutak.jtny.listener.GiftDeliveryListener
import ru.joutak.jtny.listener.WinterAtmosphereListener
import ru.joutak.jtny.santa.ForceDeliveryResult
import ru.joutak.jtny.santa.GiftLookup
import ru.joutak.jtny.santa.GiftStatus
import ru.joutak.jtny.santa.OnlineStatistics
import ru.joutak.jtny.santa.SantaManager
import ru.joutak.jtny.santa.TreeBlock
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Level
import java.util.logging.Logger

internal class JTNYCommand(
    private val santa: SantaManager,
    private val delivery: GiftDeliveryListener,
    private val online: OnlineStatistics,
    private val atmosphere: WinterAtmosphereListener,
    private val reload: () -> String,
    private val logger: Logger,
) {
    private enum class TreeSelection { SINGLE, FIRST, SECOND }

    private val firstCorners = mutableMapOf<UUID, TreeBlock>()

    fun create(): LiteralCommandNode<CommandSourceStack> {
        val isAdmin: (CommandSourceStack) -> Boolean = { it.sender.hasPermission("joutak.newyear.admin") }

        val giftsNode = Commands.literal("gifts")
            .requires(isAdmin)
            .executes { gifts(it.source.sender, null, "all", 1) }
            .then(
                Commands.literal("all")
                    .executes { gifts(it.source.sender, null, "all", 1) }
                    .then(
                        Commands.argument("page", IntegerArgumentType.integer(1))
                            .executes { gifts(it.source.sender, null, "all", IntegerArgumentType.getInteger(it, "page")) },
                    ),
            )
        for (status in GiftStatus.entries) {
            val literal = status.name.lowercase()
            giftsNode.then(
                Commands.literal(literal)
                    .executes { gifts(it.source.sender, status, literal, 1) }
                    .then(
                        Commands.argument("page", IntegerArgumentType.integer(1))
                            .executes { gifts(it.source.sender, status, literal, IntegerArgumentType.getInteger(it, "page")) },
                    ),
            )
        }

        return Commands.literal("jtny")
            .executes { root(it.source.sender) }
            .then(
                Commands.literal("snow")
                    .requires { it.sender is Player }
                    .executes { toggleSnow(it.source.sender) },
            )
            .then(Commands.literal("help").requires(isAdmin).executes { help(it.source.sender) })
            .then(Commands.literal("start").requires(isAdmin).executes { update(it.source.sender, true) })
            .then(Commands.literal("stop").requires(isAdmin).executes { update(it.source.sender, false) })
            .then(Commands.literal("reload").requires(isAdmin).executes { reloadSettings(it.source.sender) })
            .then(
                Commands.literal("settree")
                    .requires(isAdmin)
                    .executes { setTree(it.source.sender, TreeSelection.SINGLE) }
                    .then(Commands.literal("pos1").executes { setTree(it.source.sender, TreeSelection.FIRST) })
                    .then(Commands.literal("pos2").executes { setTree(it.source.sender, TreeSelection.SECOND) }),
            )
            .then(Commands.literal("status").requires(isAdmin).executes { status(it.source.sender) })
            .then(
                Commands.literal("queue")
                    .requires(isAdmin)
                    .executes { queue(it.source.sender, 1) }
                    .then(
                        Commands.argument("page", IntegerArgumentType.integer(1))
                            .executes { queue(it.source.sender, IntegerArgumentType.getInteger(it, "page")) },
                    ),
            )
            .then(giftsNode)
            .then(
                Commands.literal("gift")
                    .requires(isAdmin)
                    .then(
                        Commands.argument("id", StringArgumentType.word())
                            .suggests { _, builder -> suggestGiftIds(builder, onlyQueued = false) }
                            .executes { giftDetail(it.source.sender, StringArgumentType.getString(it, "id")) },
                    ),
            )
            .then(
                Commands.literal("top")
                    .requires(isAdmin)
                    .executes { top(it.source.sender, 10) }
                    .then(
                        Commands.argument("limit", IntegerArgumentType.integer(1, 50))
                            .executes { top(it.source.sender, IntegerArgumentType.getInteger(it, "limit")) },
                    ),
            )
            .then(Commands.literal("stats").requires(isAdmin).executes { stats(it.source.sender) })
            .then(Commands.literal("skip").requires(isAdmin).executes { skip(it.source.sender) })
            .then(
                Commands.literal("deliver")
                    .requires(isAdmin)
                    .executes { deliver(it.source.sender, targetName = null, allowSelf = false) }
                    .then(
                        Commands.argument("player", StringArgumentType.word())
                            .suggests { _, builder -> suggestOnlinePlayers(builder) }
                            .executes { deliver(it.source.sender, StringArgumentType.getString(it, "player"), allowSelf = false) }
                            .then(
                                Commands.literal("force")
                                    .executes { deliver(it.source.sender, StringArgumentType.getString(it, "player"), allowSelf = true) },
                            ),
                    ),
            )
            .then(
                Commands.literal("expire")
                    .requires(isAdmin)
                    .executes { expire(it.source.sender, giftQuery = null) }
                    .then(
                        Commands.argument("id", StringArgumentType.word())
                            .suggests { _, builder -> suggestGiftIds(builder, onlyQueued = true) }
                            .executes { expire(it.source.sender, StringArgumentType.getString(it, "id")) },
                    ),
            )
            .build()
    }

    private fun root(sender: CommandSender): Int {
        if (sender.hasPermission("joutak.newyear.admin")) return help(sender)
        sender.sendMessage(Component.text("Используй /jtny snow, чтобы включить или выключить новогодний снегопад.", NamedTextColor.GRAY))
        return SINGLE_SUCCESS
    }

    private fun toggleSnow(sender: CommandSender): Int {
        val player = sender as? Player ?: return 0
        val enabled = atmosphere.toggleSnow(player)
        val message = when {
            enabled && santa.running -> "Новогодний снегопад включён."
            enabled -> "Новогодний снегопад включён (будет идти во время ивента)."
            else -> "Новогодний снегопад выключен. Вернуть: /jtny snow."
        }
        player.sendMessage(Component.text(message, if (enabled) NamedTextColor.AQUA else NamedTextColor.GRAY))
        return SINGLE_SUCCESS
    }

    private fun help(sender: CommandSender): Int {
        sender.sendMessage(SantaAdminView.renderHelp())
        return SINGLE_SUCCESS
    }

    private fun status(sender: CommandSender): Int {
        val now = Instant.now()
        val players = try {
            delivery.inspectPlayers(Bukkit.getOnlinePlayers(), now)
        } catch (exception: SQLException) {
            logger.log(Level.SEVERE, "Не удалось загрузить состояние Тайного Санты", exception)
            sender.sendMessage(Component.text("Не удалось загрузить состояние Тайного Санты.", NamedTextColor.RED))
            return 0
        }
        sender.sendMessage(SantaAdminView.renderStatus(santa, players, now))
        return SINGLE_SUCCESS
    }

    private fun queue(sender: CommandSender, page: Int): Int {
        val gifts = try {
            santa.gifts().toList()
        } catch (exception: SQLException) {
            logger.log(Level.SEVERE, "Не удалось загрузить очередь подарков", exception)
            sender.sendMessage(Component.text("Не удалось загрузить очередь подарков.", NamedTextColor.RED))
            return 0
        }
        sender.sendMessage(SantaAdminView.renderQueue(gifts, santa, page, Instant.now()))
        return SINGLE_SUCCESS
    }

    private fun gifts(sender: CommandSender, status: GiftStatus?, filterLabel: String, page: Int): Int {
        val all = try {
            santa.gifts()
        } catch (exception: SQLException) {
            logger.log(Level.SEVERE, "Не удалось загрузить список подарков", exception)
            sender.sendMessage(Component.text("Не удалось загрузить список подарков.", NamedTextColor.RED))
            return 0
        }
        val filtered = if (status == null) all.toList() else all.filter { it.status == status }
        sender.sendMessage(SantaAdminView.renderGifts(filtered, filterLabel, page, santa.currentTimeZone))
        return SINGLE_SUCCESS
    }

    private fun giftDetail(sender: CommandSender, query: String): Int {
        val lookup = try {
            santa.findGift(query)
        } catch (exception: SQLException) {
            logger.log(Level.SEVERE, "Не удалось загрузить подарок $query", exception)
            sender.sendMessage(Component.text("Не удалось загрузить данные подарка.", NamedTextColor.RED))
            return 0
        }
        return when (lookup) {
            is GiftLookup.Found -> {
                sender.sendMessage(SantaAdminView.renderGiftDetail(lookup.gift, santa, santa.currentTimeZone, Instant.now()))
                SINGLE_SUCCESS
            }
            GiftLookup.NotFound -> {
                sender.sendMessage(Component.text("Подарок «$query» не найден.", NamedTextColor.RED))
                0
            }
            is GiftLookup.Ambiguous -> {
                val ids = lookup.matches.take(5).joinToString(", ") { SantaAdminView.shortId(it.id) }
                sender.sendMessage(Component.text("Найдено несколько подарков ($ids) — укажи больше символов ID.", NamedTextColor.RED))
                0
            }
        }
    }

    private fun top(sender: CommandSender, limit: Int): Int {
        val entries = try {
            santa.leaderboard()
        } catch (exception: SQLException) {
            logger.log(Level.SEVERE, "Не удалось загрузить рейтинг Тайного Санты", exception)
            sender.sendMessage(Component.text("Не удалось загрузить рейтинг Тайного Санты.", NamedTextColor.RED))
            return 0
        }
        sender.sendMessage(SantaAdminView.renderTop(entries, limit))
        return SINGLE_SUCCESS
    }

    private fun stats(sender: CommandSender): Int {
        val gifts = try {
            santa.gifts()
        } catch (exception: SQLException) {
            logger.log(Level.SEVERE, "Не удалось загрузить статистику Тайного Санты", exception)
            sender.sendMessage(Component.text("Не удалось загрузить статистику Тайного Санты.", NamedTextColor.RED))
            return 0
        }
        sender.sendMessage(SantaAdminView.renderStats(gifts, online.snapshot(), santa.currentTimeZone))
        return SINGLE_SUCCESS
    }

    private fun skip(sender: CommandSender): Int {
        val result = try {
            delivery.skipDelivery(Bukkit.getOnlinePlayers())
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось пропустить ожидание раздачи", exception)
            sender.sendMessage(Component.text("Не удалось выполнить раздачу подарка.", NamedTextColor.RED))
            return 0
        }

        if (result.returned > 0) {
            sender.sendMessage(Component.text("Возвращено просроченных подарков: ${result.returned}.", NamedTextColor.GRAY))
        }
        result.delivery?.let { delivered ->
            val donor = SantaAdminView.playerName(delivered.donor)
            val id = SantaAdminView.shortId(delivered.id)
            val bonus = if (delivered.dailyBonus > 0) ", бонус дня +${delivered.dailyBonus}" else ""
            sender.sendMessage(
                Component.text(
                    "Подарок $id вручён игроку ${delivered.recipient.name} (от $donor, +${delivered.points} оч.$bonus).",
                    NamedTextColor.GREEN,
                ),
            )
            return SINGLE_SUCCESS
        }

        val lines = buildList {
            when {
                !result.running -> add(Component.text("Тайный Санта остановлен.", NamedTextColor.YELLOW))
                result.queuedCount == 0 -> add(Component.text("В очереди нет подарков для вручения.", NamedTextColor.YELLOW))
                result.statuses.isEmpty() -> add(Component.text("На сервере нет онлайн-игроков.", NamedTextColor.YELLOW))
                else -> {
                    add(Component.text("Никто не прошёл условия штатной раздачи (в очереди: ${result.queuedCount}):", NamedTextColor.YELLOW))
                    for (entry in result.statuses.sortedBy { it.player.name.lowercase() }) {
                        val reason = entry.blocker?.let(SantaAdminView::renderBlocker) ?: "готов"
                        add(Component.text("• ${entry.player.name} — $reason", NamedTextColor.GRAY))
                    }
                    add(Component.text("Для обхода кулдаунов используй /jtny deliver [игрок] [force].", NamedTextColor.GRAY))
                }
            }
        }
        sender.sendMessage(Component.join(JoinConfiguration.newlines(), lines))
        return SINGLE_SUCCESS
    }

    private fun deliver(sender: CommandSender, targetName: String?, allowSelf: Boolean): Int {
        val target = if (targetName != null) {
            Bukkit.getPlayerExact(targetName) ?: run {
                sender.sendMessage(Component.text("Игрок $targetName не в сети.", NamedTextColor.RED))
                return 0
            }
        } else {
            null
        }

        val result = try {
            delivery.forceDeliver(Bukkit.getOnlinePlayers(), target, allowSelf)
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось принудительно вручить подарок", exception)
            sender.sendMessage(Component.text("Не удалось вручить подарок.", NamedTextColor.RED))
            return 0
        }

        return when (result) {
            is ForceDeliveryResult.Delivered -> {
                val delivered = result.delivery
                val donor = SantaAdminView.playerName(delivered.donor)
                val id = SantaAdminView.shortId(delivered.id)
                val bonus = if (delivered.dailyBonus > 0) ", бонус дня +${delivered.dailyBonus}" else ""
                sender.sendMessage(
                    Component.text(
                        "Подарок $id принудительно вручён игроку ${delivered.recipient.name} (от $donor, +${delivered.points} оч.$bonus).",
                        NamedTextColor.GREEN,
                    ),
                )
                SINGLE_SUCCESS
            }
            is ForceDeliveryResult.Failure -> {
                sender.sendMessage(Component.text(result.reason, NamedTextColor.YELLOW))
                0
            }
        }
    }

    private fun expire(sender: CommandSender, giftQuery: String?): Int {
        val giftId = if (giftQuery != null) {
            val lookup = try {
                santa.findGift(giftQuery)
            } catch (exception: SQLException) {
                logger.log(Level.SEVERE, "Не удалось найти подарок $giftQuery", exception)
                sender.sendMessage(Component.text("Не удалось загрузить данные подарка.", NamedTextColor.RED))
                return 0
            }
            when (lookup) {
                is GiftLookup.Found -> lookup.gift.id
                GiftLookup.NotFound -> {
                    sender.sendMessage(Component.text("Подарок «$giftQuery» не найден.", NamedTextColor.RED))
                    return 0
                }
                is GiftLookup.Ambiguous -> {
                    val ids = lookup.matches.take(5).joinToString(", ") { SantaAdminView.shortId(it.id) }
                    sender.sendMessage(Component.text("Найдено несколько подарков ($ids) — укажи больше символов ID.", NamedTextColor.RED))
                    return 0
                }
            }
        } else {
            null
        }

        val result = try {
            delivery.expireAndReturn(Bukkit.getOnlinePlayers(), giftId)
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось перевести подарки в возврат", exception)
            sender.sendMessage(Component.text("Не удалось перевести подарки в возврат.", NamedTextColor.RED))
            return 0
        }

        return when (result) {
            is ExpireAndReturnResult.Done -> {
                val message = when {
                    result.expired == 0 -> "В очереди нет подарков для возврата."
                    result.returned > 0 -> "Переведено в возврат: ${result.expired} · сразу возвращено онлайн-дарителям: ${result.returned}."
                    else -> "Переведено в возврат: ${result.expired}. Дарители получат подарки при входе или наличии свободного слота."
                }
                sender.sendMessage(Component.text(message, if (result.expired > 0) NamedTextColor.GREEN else NamedTextColor.YELLOW))
                SINGLE_SUCCESS
            }
            is ExpireAndReturnResult.Failure -> {
                sender.sendMessage(Component.text(result.reason, NamedTextColor.RED))
                0
            }
        }
    }

    private fun reloadSettings(sender: CommandSender): Int {
        val message = try {
            reload()
        } catch (exception: Exception) {
            logger.log(Level.SEVERE, "Не удалось перезагрузить настройки JTNY", exception)
            val reason = exception.message?.takeIf { it.isNotBlank() } ?: "подробности в логах сервера"
            sender.sendMessage(Component.text("Перезагрузка отклонена, старые настройки сохранены: $reason", NamedTextColor.RED))
            return 0
        }
        sender.sendMessage(Component.text(message, NamedTextColor.GREEN))
        return SINGLE_SUCCESS
    }

    private fun setTree(sender: CommandSender, selection: TreeSelection): Int {
        val player = sender as? Player
        val block = player?.getTargetBlockExact(6)
        if (player == null || block == null) {
            sender.sendMessage(Component.text("Посмотри на блок ёлки с расстояния до шести блоков.", NamedTextColor.RED))
            return 0
        }

        val point = TreeBlock(block)
        if (selection == TreeSelection.FIRST) {
            firstCorners[player.uniqueId] = point
            sender.sendMessage(Component.text("Первый угол отмечен. Выбери противоположный командой /jtny settree pos2."))
            return SINGLE_SUCCESS
        }

        val first = if (selection == TreeSelection.SECOND) firstCorners[player.uniqueId] else point
        if (first == null) {
            sender.sendMessage(Component.text("Сначала отметь первый угол командой /jtny settree pos1.", NamedTextColor.RED))
            return 0
        }
        if (first.world != point.world) {
            sender.sendMessage(Component.text("Оба угла ёлки должны быть в одном мире.", NamedTextColor.RED))
            return 0
        }

        try {
            santa.setTree(first, point)
        } catch (exception: SQLException) {
            logger.log(Level.SEVERE, "Не удалось сохранить область ёлки", exception)
            sender.sendMessage(Component.text("Не удалось сохранить область ёлки.", NamedTextColor.RED))
            return 0
        }

        firstCorners.remove(player.uniqueId)
        sender.sendMessage(Component.text("Область ёлки сохранена."))
        return SINGLE_SUCCESS
    }

    private fun update(sender: CommandSender, running: Boolean): Int {
        val changed = try {
            santa.updateRunning(running)
        } catch (exception: SQLException) {
            logger.log(Level.SEVERE, "Не удалось сохранить состояние Тайного Санты", exception)
            sender.sendMessage(Component.text("Не удалось сохранить состояние Тайного Санты.", NamedTextColor.RED))
            return 0
        }

        val message = when {
            running && changed -> "Тайный Санта запущен."
            running -> "Тайный Санта уже запущен."
            changed -> "Тайный Санта завершён."
            else -> "Тайный Санта уже остановлен."
        }
        sender.sendMessage(Component.text(message))
        return SINGLE_SUCCESS
    }

    private fun suggestOnlinePlayers(builder: SuggestionsBuilder): CompletableFuture<Suggestions> {
        val prefix = builder.remainingLowerCase
        for (player in Bukkit.getOnlinePlayers()) {
            if (player.name.lowercase().startsWith(prefix)) builder.suggest(player.name)
        }
        return builder.buildFuture()
    }

    private fun suggestGiftIds(builder: SuggestionsBuilder, onlyQueued: Boolean): CompletableFuture<Suggestions> {
        val prefix = builder.remainingLowerCase
        val gifts = runCatching { santa.gifts() }.getOrElse { return builder.buildFuture() }
        gifts.asSequence()
            .filter { !onlyQueued || it.status == GiftStatus.QUEUED }
            .sortedByDescending { it.deliveredAt ?: it.returnedAt ?: it.sentAt ?: it.transferAt ?: Instant.EPOCH }
            .map { SantaAdminView.shortId(it.id) }
            .filter { it.startsWith(prefix) }
            .take(20)
            .forEach(builder::suggest)
        return builder.buildFuture()
    }
}
