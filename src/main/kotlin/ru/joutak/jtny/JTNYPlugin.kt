package ru.joutak.jtny

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import ru.joutak.jtny.command.JTNYCommand
import ru.joutak.jtny.listener.GiftAnvilListener
import ru.joutak.jtny.listener.GiftDeliveryListener
import ru.joutak.jtny.listener.GiftTreeListener
import ru.joutak.jtny.santa.DeliverySettings
import ru.joutak.jtny.santa.GiftValues
import ru.joutak.jtny.santa.OnlineStatistics
import ru.joutak.jtny.santa.SantaManager
import ru.joutak.jtny.santa.SantaStore
import java.time.Duration
import java.time.ZoneId

class JTNYPlugin : JavaPlugin() {
    private var database: HikariDataSource? = null

    override fun onEnable() {
        saveDefaultConfig()
        val values = loadValues()
        val settings = DeliverySettings(
            minSession = Duration.ofMinutes(config.getLong("delivery.min-session-minutes")),
            maxIdle = Duration.ofMinutes(config.getLong("delivery.max-idle-minutes")),
            minGap = Duration.ofMinutes(config.getLong("delivery.min-gap-minutes")),
            maxGap = Duration.ofMinutes(config.getLong("delivery.max-gap-minutes")),
            spread = Duration.ofHours(config.getLong("delivery.spread-hours")),
            soloCooldown = Duration.ofHours(config.getLong("delivery.solo-recipient-cooldown-hours")),
            minRecipientCooldown = Duration.ofHours(config.getLong("delivery.min-recipient-cooldown-hours")),
        )
        val configuredBlocks = config.get("tree-blocks", emptyList<String>())
        require(configuredBlocks is List<*>) { "tree-blocks должен содержать список материалов" }
        val treeBlocks = configuredBlocks.map { entry ->
            val material = (entry as? String)?.let { Material.matchMaterial(it) }
            require(material != null && material.isBlock && !material.isAir) { "Некорректный блок ёлки: $entry" }
            material
        }.toSet()
        val online = OnlineStatistics(
            dataFolder.toPath().resolve("online.yml"),
            ZoneId.of(checkNotNull(config.getString("statistics-time-zone"))),
        )
        val source = openDatabase()
        database = source
        val santa = SantaManager(
            SantaStore(source),
            NamespacedKey(this, "santa_receipt"),
            Duration.ofHours(config.getLong("pair-cooldown-hours", 24)),
            Duration.ofHours(config.getLong("gift-lifetime-hours", 72)),
            settings,
            values,
        )
        val tree = GiftTreeListener(santa, treeBlocks)
        val delivery = GiftDeliveryListener(santa, settings, online, logger)
        val command = JTNYCommand(santa, logger)
        server.pluginManager.registerEvents(GiftAnvilListener(santa, NamespacedKey(this, "score_preview"), logger), this)
        server.pluginManager.registerEvents(tree, this)
        server.pluginManager.registerEvents(delivery, this)
        server.scheduler.runTaskTimer(this, Runnable { delivery.tick(server.onlinePlayers) }, 1L, 600L)
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) {
            it.registrar().register(command.create(), "Управление Тайным Сантой")
        }

        logger.info("Плагин ${pluginMeta.name} версии ${pluginMeta.version} включён!")
    }

    override fun onDisable() {
        database?.close()
    }

    private fun loadValues(): GiftValues {
        val catalog = YamlConfiguration()
        if (config.getBoolean("use-example-values")) {
            checkNotNull(getResource("values.example.yml")).reader(Charsets.UTF_8).use { catalog.load(it) }
        } else {
            val file = dataFolder.resolve("values.yml")
            require(file.isFile) { "Добавь values.yml в папку JTNY. Для тестов можно включить use-example-values в config.yml" }
            catalog.load(file)
        }
        return GiftValues(catalog)
    }

    private fun openDatabase(): HikariDataSource {
        val url = config.getString("database.jdbcUrl").orEmpty()
        val user = config.getString("database.username").orEmpty()
        require(url.startsWith("jdbc:mariadb://") && user.isNotBlank()) {
            "Укажи database.jdbcUrl и database.username для MariaDB в config.yml JTNY"
        }
        return HikariDataSource(HikariConfig().apply {
            jdbcUrl = url
            username = user
            password = config.getString("database.password").orEmpty()
            driverClassName = "org.mariadb.jdbc.Driver"
            maximumPoolSize = 2
            minimumIdle = 1
            connectionTimeout = 1_000
            validationTimeout = 750
            poolName = "JTNY"
            addDataSourceProperty("connectTimeout", "1000")
            addDataSourceProperty("socketTimeout", "2000")
        })
    }
}
