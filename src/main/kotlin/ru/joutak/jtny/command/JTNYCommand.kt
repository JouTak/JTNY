package ru.joutak.jtny.command

import com.mojang.brigadier.Command.SINGLE_SUCCESS
import com.mojang.brigadier.tree.LiteralCommandNode
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import ru.joutak.jtny.santa.SantaManager
import ru.joutak.jtny.santa.TreeBlock
import java.sql.SQLException
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger

internal class JTNYCommand(
    private val santa: SantaManager,
    private val reload: () -> String,
    private val logger: Logger,
) {
    private enum class TreeSelection { SINGLE, FIRST, SECOND }

    private val firstCorners = mutableMapOf<UUID, TreeBlock>()

    fun create(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("jtny")
            .requires { it.sender.hasPermission("joutak.newyear.admin") }
            .then(Commands.literal("start").executes { update(it.source.sender, true) })
            .then(Commands.literal("stop").executes { update(it.source.sender, false) })
            .then(Commands.literal("reload").executes { reloadSettings(it.source.sender) })
            .then(
                Commands.literal("settree")
                    .executes { setTree(it.source.sender, TreeSelection.SINGLE) }
                    .then(Commands.literal("pos1").executes { setTree(it.source.sender, TreeSelection.FIRST) })
                    .then(Commands.literal("pos2").executes { setTree(it.source.sender, TreeSelection.SECOND) }),
            )
            .build()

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
}
