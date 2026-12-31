package ru.joutak.jtny

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import ru.joutak.jtny.command.JTNYCommand
import ru.joutak.jtny.listener.GiftAnvilListener
import ru.joutak.jtny.listener.GiftDeliveryListener
import ru.joutak.jtny.listener.GiftTreeListener
import ru.joutak.jtny.listener.SnowListener
import ru.joutak.jtny.listener.WinterAtmosphereListener
import ru.joutak.jtny.santa.DeliverySettings
import ru.joutak.jtny.santa.GiftValues
import ru.joutak.jtny.santa.OnlineStatistics
import ru.joutak.jtny.santa.SantaManager
import ru.joutak.jtny.santa.SantaStore
import java.time.Duration
import java.time.ZoneId

class JTNYPlugin : JavaPlugin() {
    private data class RuntimeSettings(
        val pairCooldown: Duration,
        val giftLifetime: Duration,
        val delivery: DeliverySettings,
        val values: GiftValues,
        val treeBlocks: Set<Material>,
        val timeZone: ZoneId,
    )

    private var database: HikariDataSource? = null
    private var anvilListener: GiftAnvilListener? = null
    private var atmosphereListener: WinterAtmosphereListener? = null

    override fun onEnable() {
        saveDefaultConfig()
        val loaded = loadRuntimeSettings(config)
        val online = OnlineStatistics(
            dataFolder.toPath().resolve("online.yml"),
            loaded.timeZone,
        )
        val source = openDatabase()
        database = source
        val santa = SantaManager(
            SantaStore(source),
            NamespacedKey(this, "santa_receipt"),
            loaded.pairCooldown,
            loaded.giftLifetime,
            loaded.delivery,
            loaded.values,
            loaded.timeZone,
        )
        val tree = GiftTreeListener(santa, loaded.treeBlocks)
        val delivery = GiftDeliveryListener(santa, loaded.delivery, online, logger, this)
        val atmosphere = WinterAtmosphereListener(santa, this, logger)
        atmosphereListener = atmosphere
        val command = JTNYCommand(
            santa = santa,
            delivery = delivery,
            online = online,
            atmosphere = atmosphere,
            reload = {
                val configFile = dataFolder.resolve("config.yml")
                val freshConfig = YamlConfiguration().apply {
                    load(configFile)
                    config.defaults?.let(::setDefaults)
                }
                val updated = loadRuntimeSettings(freshConfig)
                santa.updateSettings(updated.pairCooldown, updated.giftLifetime, updated.delivery, updated.values, updated.timeZone)
                delivery.updateSettings(updated.delivery)
                tree.updateSettings(updated.treeBlocks)
                reloadConfig()
                "Настройки и values.yml (v${updated.values.version}) перезагружены без остановки ивента."
            },
            logger = logger,
        )
        val anvil = GiftAnvilListener(santa, NamespacedKey(this, "score_preview"), logger, this)
        anvilListener = anvil
        server.pluginManager.registerEvents(anvil, this)
        server.pluginManager.registerEvents(tree, this)
        server.pluginManager.registerEvents(delivery, this)
        server.pluginManager.registerEvents(SnowListener(santa), this)
        server.pluginManager.registerEvents(atmosphere, this)
        server.scheduler.runTaskTimer(this, Runnable { delivery.tick(server.onlinePlayers) }, 1L, 600L)
        server.scheduler.runTaskTimer(this, Runnable { atmosphere.tick(server.onlinePlayers) }, 20L, 2L)
        lifecycleManager.registerEventHandler(LifecycleEvents.COMMANDS) {
            it.registrar().register(command.create(), "Управление Тайным Сантой")
        }

        logger.info("Плагин ${pluginMeta.name} версии ${pluginMeta.version} включён!")
    }

    override fun onDisable() {
        atmosphereListener?.cleanup(server.onlinePlayers)
        atmosphereListener = null
        anvilListener?.cleanup()
        anvilListener = null
        database?.close()
    }

    private fun loadRuntimeSettings(source: ConfigurationSection): RuntimeSettings {
        val catalog = dataFolder.resolve("values.yml")
        require(catalog.isFile) { "Добавь values.yml в папку JTNY" }
        val values = GiftValues(YamlConfiguration().apply { load(catalog) })
        val settings = DeliverySettings(
            minSession = Duration.ofMinutes(source.getLong("delivery.min-session-minutes")),
            maxIdle = Duration.ofMinutes(source.getLong("delivery.max-idle-minutes")),
            minGap = Duration.ofMinutes(source.getLong("delivery.min-gap-minutes")),
            maxGap = Duration.ofMinutes(source.getLong("delivery.max-gap-minutes")),
            spread = Duration.ofHours(source.getLong("delivery.spread-hours")),
            soloCooldown = readDuration(source, "delivery.solo-recipient-cooldown-minutes", "delivery.solo-recipient-cooldown-hours"),
            minRecipientCooldown = readDuration(source, "delivery.min-recipient-cooldown-minutes", "delivery.min-recipient-cooldown-hours"),
        )
        val configuredBlocks = source.get("tree-blocks", emptyList<String>())
        require(configuredBlocks is List<*>) { "tree-blocks должен содержать список материалов" }
        val treeBlocks = configuredBlocks.map { entry ->
            val material = (entry as? String)?.let { Material.matchMaterial(it) }
            require(material != null && material.isBlock && !material.isAir) { "Некорректный блок ёлки: $entry" }
            material
        }.toSet()
        val timeZone = ZoneId.of(checkNotNull(source.getString("statistics-time-zone")))
        return RuntimeSettings(
            pairCooldown = readDuration(source, "pair-cooldown-minutes", "pair-cooldown-hours", defaultHours = 24),
            giftLifetime = Duration.ofHours(source.getLong("gift-lifetime-hours", 72)),
            delivery = settings,
            values = values,
            treeBlocks = treeBlocks,
            timeZone = timeZone,
        )
    }

    private fun readDuration(
        source: ConfigurationSection,
        minutesPath: String,
        hoursPath: String,
        defaultHours: Long = 0,
    ): Duration = if (source.contains(minutesPath)) {
        Duration.ofMinutes(source.getLong(minutesPath))
    } else {
        Duration.ofHours(source.getLong(hoursPath, defaultHours))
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
