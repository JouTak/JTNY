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
import java.io.IOException
import java.util.logging.Level
import java.util.logging.Logger

internal object JTNYCommand {
    fun create(santa: SantaManager, logger: Logger): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("jtny")
            .requires { it.sender.hasPermission("joutak.newyear.admin") }
            .then(Commands.literal("start").executes { update(it.source.sender, santa, logger, true) })
            .then(Commands.literal("stop").executes { update(it.source.sender, santa, logger, false) })
            .then(Commands.literal("settree").executes { setTree(it.source.sender, santa, logger) })
            .build()

    private fun setTree(sender: CommandSender, santa: SantaManager, logger: Logger): Int {
        val block = (sender as? Player)?.getTargetBlockExact(6)
        if (block == null) {
            sender.sendMessage(Component.text("Посмотри на блок ёлки с расстояния до шести блоков.", NamedTextColor.RED))
            return 0
        }
        try {
            santa.setTree(block)
        } catch (exception: IOException) {
            logger.log(Level.SEVERE, "Не удалось сохранить блок ёлки", exception)
            sender.sendMessage(Component.text("Не удалось сохранить блок ёлки.", NamedTextColor.RED))
            return 0
        }
        sender.sendMessage(Component.text("Блок ёлки сохранён: ${block.x}, ${block.y}, ${block.z}."))
        return SINGLE_SUCCESS
    }

    private fun update(sender: CommandSender, santa: SantaManager, logger: Logger, running: Boolean): Int {
        val changed = try {
            santa.updateRunning(running)
        } catch (exception: IOException) {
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
