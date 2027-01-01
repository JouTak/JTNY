package ru.joutak.jtny.santa

import io.papermc.paper.datacomponent.DataComponentTypes
import io.papermc.paper.registry.RegistryAccess
import io.papermc.paper.registry.RegistryKey
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ArmorMeta
import org.bukkit.inventory.meta.BookMeta
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.inventory.meta.EnchantmentStorageMeta
import org.bukkit.inventory.meta.PotionMeta
import org.bukkit.potion.PotionType
import java.time.LocalDate
import java.util.ArrayDeque
import java.util.UUID

private const val POTION_BUNDLE_MULTIPLIER = 128L
private const val TIPPED_ARROW_MULTIPLIER = 1L

internal fun writtenBookPageMultiplier(pages: List<String>, maxPages: Int, minPageChars: Int): Long {
    if (maxPages <= 1) return 1L
    val uniqueContentPages = pages.asSequence()
        .map { it.filterNot(Char::isWhitespace).lowercase() }
        .filter { it.length >= minPageChars }
        .distinct()
        .take(maxPages)
        .count()
    return uniqueContentPages.coerceIn(1, maxPages).toLong()
}

internal class GiftValues(config: ConfigurationSection) {
    private data class ItemValue(val family: String, val units: Long)
    private data class EnchantBonus(val level: Int, val multiplier: Long, val book: ItemValue?)

    val version: Int = config.getInt("version").also { require(it > 0) { "Не указана версия каталога" } }
    private val headOwnerPoints = config.getLong("player-heads.points-per-owner").also {
        require(it >= 0) { "Некорректная оценка головы игрока" }
    }
    private val writtenBookMaxPages = config.getInt("written-books.max-pages", 1).also {
        require(it >= 1) { "Некорректный лимит страниц книги" }
    }
    private val writtenBookMinPageChars = config.getInt("written-books.min-page-chars", 20).also {
        require(it >= 0) { "Некорректная минимальная длина страницы книги" }
    }
    private val knownHeadOwners = mutableSetOf<UUID>()
    private val fallback = curve(checkNotNull(config.getConfigurationSection("default")))
    private val families = checkNotNull(config.getConfigurationSection("families"))
    private val curves = families.getKeys(false).associateWith { key ->
        require(!key.startsWith("item/") && !key.startsWith(HEAD_OWNER_PREFIX)) { "Зарезервированный префикс семейства: $key" }
        curve(checkNotNull(families.getConfigurationSection(key)))
    }
    val daily: DailyPacing = DailyPacing(
        fullPoints = config.getLong("daily.full-points", Long.MAX_VALUE),
        divisor = config.getLong("daily.divisor", 1L),
        bonusPoints = config.getLong("daily.bonus-points", 0L),
        bonusMinPoints = config.getLong("daily.bonus-min-points", 0L),
        maxBonusDays = config.getInt("daily.max-bonus-days", 0),
    )
    private val engine = GiftScoringEngine(
        commonCap = config.getLong("common-cap"),
        bulkFullPoints = config.getLong("bulk.full-points", Long.MAX_VALUE),
        bulkDivisor = config.getLong("bulk.divisor", 1L),
        headOwnerPoints = headOwnerPoints,
        headMaxPoints = config.getLong("player-heads.max-points", Long.MAX_VALUE),
        fallback = fallback,
        curves = curves,
        daily = daily,
    )
    private val items = buildMap {
        for (family in curves.keys) {
            val materials = checkNotNull(families.getConfigurationSection("$family.items"))
            for (name in materials.getKeys(false)) {
                val material = Material.matchMaterial(name)
                require(material != null && material.isItem && !material.isAir) { "Неизвестный предмет в каталоге: $name" }
                val units = materials.getLong(name)
                require(units > 0 && put(material, ItemValue(family, units)) == null) { "Некорректная запись предмета: $name" }
            }
        }
    }
    private val trimRegistry = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_PATTERN)
    private val trims = buildMap {
        for (family in curves.keys) {
            val patterns = families.getConfigurationSection("$family.trims") ?: continue
            for (name in patterns.getKeys(false)) {
                val key = NamespacedKey.fromString(name)
                require(key != null && trimRegistry.get(key) != null) { "Неизвестный узор в каталоге: $name" }
                val units = patterns.getLong(name)
                require(units > 0 && put(key, ItemValue(family, units)) == null) { "Некорректная запись узора: $name" }
            }
        }
    }
    private val trimMaterialRegistry = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_MATERIAL)
    private val trimMaterials = buildMap {
        for (family in curves.keys) {
            val materials = families.getConfigurationSection("$family.trim-materials") ?: continue
            for (name in materials.getKeys(false)) {
                val key = NamespacedKey.fromString(name)
                require(key != null && trimMaterialRegistry.get(key) != null) { "Неизвестный материал узора в каталоге: $name" }
                val units = materials.getLong(name)
                require(units > 0 && put(key, ItemValue(family, units)) == null) { "Некорректная запись материала узора: $name" }
            }
        }
    }
    private val potions = buildMap {
        val types = PotionType.entries.associateBy { it.key }
        for (family in curves.keys) {
            val effects = families.getConfigurationSection("$family.potions") ?: continue
            for (name in effects.getKeys(false)) {
                val type = NamespacedKey.fromString(name)?.let(types::get)
                require(type != null) { "Неизвестное зелье в каталоге: $name" }
                val units = effects.getLong(name)
                require(units > 0 && put(type, ItemValue(family, units)) == null) { "Некорректная запись зелья: $name" }
            }
        }
    }
    private val bonuses = config.getConfigurationSection("enchantments")?.let { section ->
        section.getKeys(false).associateWith { key ->
            val rule = checkNotNull(section.getConfigurationSection(key))
            val level = rule.getInt("level", 1)
            val multiplier = rule.getLong("multiplier", 1)
            require(level > 0 && multiplier in 1..3) { "Некорректное правило чар: $key" }
            val book = rule.getString("book-family")?.let { family ->
                val units = rule.getLong("book-units")
                require(family in curves && units > 0) { "Некорректная оценка книги: $key" }
                ItemValue(family, units)
            }
            EnchantBonus(level, multiplier, book)
        }
    }.orEmpty()

    fun quantities(bundle: ItemStack): Map<String, Long> {
        val pending = ArrayDeque((bundle.itemMeta as BundleMeta).items)
        val quantities = mutableMapOf<String, Long>()
        while (pending.isNotEmpty()) {
            val item = pending.removeFirst()
            if (item.isEmpty) continue
            val meta = item.itemMeta
            if (meta is BundleMeta && meta.hasItems()) {
                pending.addAll(meta.items)
                continue
            }
            val owner = headOwner(item)
            if (owner != null) {
                quantities["$HEAD_OWNER_PREFIX$owner"] = 1L
                continue
            }

            val enchants = when {
                meta is EnchantmentStorageMeta -> meta.storedEnchants
                item.type.maxDurability > 0 -> item.enchantments.filterKeys { it.canEnchantItem(item) }
                else -> emptyMap()
            }
            val book = if (meta is EnchantmentStorageMeta) {
                enchants.mapNotNull { (enchantment, level) ->
                    val value = bonuses[enchantment.key.toString()]?.book ?: return@mapNotNull null
                    val vanillaLevel = minOf(level, enchantment.maxLevel).toLong()
                    if (vanillaLevel <= 0) return@mapNotNull null
                    value.copy(units = Math.multiplyExact(value.units, vanillaLevel))
                }.maxWithOrNull(compareBy<ItemValue> { curves.getValue(it.family).totalCentis(it.units) }
                    .thenBy { it.family }
                    .thenBy { it.units })
            } else null
            val potion = (meta as? PotionMeta)?.basePotionType?.let(potions::get)
            val value = book ?: potion ?: items[item.type] ?: ItemValue("item/${item.type.key}", 1)
            val multiplier = when {
                book != null -> 1L
                potion != null -> if (item.type == Material.TIPPED_ARROW) TIPPED_ARROW_MULTIPLIER else POTION_BUNDLE_MULTIPLIER
                item.type == Material.WRITTEN_BOOK && meta is BookMeta && writtenBookMaxPages > 1 -> {
                    val plain = PlainTextComponentSerializer.plainText()
                    val pages = meta.pages().map(plain::serialize)
                    writtenBookPageMultiplier(pages, writtenBookMaxPages, writtenBookMinPageChars)
                }
                else -> enchants.mapNotNull { (enchantment, level) ->
                    bonuses[enchantment.key.toString()]?.takeIf { level >= it.level }?.multiplier
                }.maxOrNull() ?: 1L
            }
            val amount = item.amount.toLong()
            val units = Math.multiplyExact(Math.multiplyExact(value.units, amount), multiplier)
            quantities.merge(value.family, units) { current, added -> Math.addExact(current, added) }

            val armorTrim = (meta as? ArmorMeta)?.trim
            val trim = armorTrim?.pattern?.let(trimRegistry::getKey)?.let(trims::get)
            if (trim != null) {
                val trimUnits = Math.multiplyExact(trim.units, amount)
                quantities.merge(trim.family, trimUnits) { current, added -> Math.addExact(current, added) }
            }
            val trimMaterial = armorTrim?.material?.let(trimMaterialRegistry::getKey)?.let(trimMaterials::get)
            if (trimMaterial != null) {
                val trimMaterialUnits = Math.multiplyExact(trimMaterial.units, amount)
                quantities.merge(trimMaterial.family, trimMaterialUnits) { current, added -> Math.addExact(current, added) }
            }
        }
        return quantities
    }

    private fun headOwner(item: ItemStack): UUID? {
        if (headOwnerPoints == 0L || item.type != Material.PLAYER_HEAD) return null
        val profile = item.getData(DataComponentTypes.PROFILE) ?: return null
        if (profile.dynamic()) return null
        val owner = profile.uuid() ?: return null
        if (owner !in knownHeadOwners) {
            val player = Bukkit.getOfflinePlayer(owner)
            if (!player.isOnline && !player.hasPlayedBefore()) return null
            knownHeadOwners.add(owner)
        }
        return owner
    }

    fun assessDelivery(
        delivered: List<DonorGiftHistory>,
        offered: Map<String, Long>,
        sentDay: LocalDate,
    ): GiftAssessment = engine.assessDelivery(delivered, offered, sentDay)

    fun estimate(
        delivered: List<DonorGiftHistory>,
        pending: List<Pair<LocalDate, Map<String, Long>>>,
        offered: Map<String, Long>,
        today: LocalDate,
    ): GiftAssessment = engine.estimate(delivered, pending, offered, today)

    private fun curve(section: ConfigurationSection): ValueCurve = ValueCurve(
        cap = section.getLong("cap"),
        half = section.getLong("half"),
        common = section.getBoolean("common", true),
        bulk = section.getBoolean("bulk", false),
    )
}
