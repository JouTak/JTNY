package ru.joutak.jtny.santa

import io.papermc.paper.datacomponent.DataComponentTypes
import io.papermc.paper.registry.RegistryAccess
import io.papermc.paper.registry.RegistryKey
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ArmorMeta
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.inventory.meta.EnchantmentStorageMeta
import org.bukkit.inventory.meta.PotionMeta
import org.bukkit.potion.PotionType
import java.math.BigInteger
import java.util.ArrayDeque
import java.util.UUID

private const val HEAD_OWNER_PREFIX = "head-owner/"

internal data class FamilyScore(val family: String, val units: Long, val points: Long)

internal data class GiftScore(val parts: List<FamilyScore>, val commonPoints: Long) {
    val points: Long
        get() = parts.sumOf { it.points }

    fun breakdown(): String = parts.joinToString("\n") { "${it.family}: ${it.units} -> ${it.points}" }
}

internal class GiftValues(config: ConfigurationSection) {
    private data class Curve(val cap: Long, val half: Long, val common: Boolean, val bulk: Boolean) {
        fun total(units: Long): Long {
            val amount = BigInteger.valueOf(units)
            return (BigInteger.valueOf(cap) * amount / (amount + BigInteger.valueOf(half))).longValueExact()
        }
    }

    private data class ItemValue(val family: String, val units: Long)
    private data class EnchantBonus(val level: Int, val multiplier: Long, val book: ItemValue?)

    val version: Int = config.getInt("version").also { require(it > 0) { "Не указана версия каталога" } }
    private val commonCap = config.getLong("common-cap").also { require(it > 0) { "Некорректный общий потолок" } }
    private val bulkFullPoints = config.getLong("bulk.full-points", Long.MAX_VALUE).also {
        require(it >= 0) { "Некорректный порог массового лута" }
    }
    private val bulkDivisor = config.getLong("bulk.divisor", 1).also {
        require(it > 0) { "Некорректный делитель массового лута" }
    }
    private val headOwnerPoints = config.getLong("player-heads.points-per-owner").also {
        require(it >= 0) { "Некорректная оценка головы игрока" }
    }
    private val knownHeadOwners = mutableSetOf<UUID>()
    private val fallback = curve(checkNotNull(config.getConfigurationSection("default")))
    private val families = checkNotNull(config.getConfigurationSection("families"))
    private val curves = families.getKeys(false).associateWith { key ->
        require(!key.startsWith("item/") && !key.startsWith(HEAD_OWNER_PREFIX)) { "Зарезервированный префикс семейства: $key" }
        curve(checkNotNull(families.getConfigurationSection(key)))
    }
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
                }.maxWithOrNull(compareBy<ItemValue> { curves.getValue(it.family).total(it.units) }
                    .thenBy { it.family }
                    .thenBy { it.units })
            } else null
            val potion = (meta as? PotionMeta)?.basePotionType?.let(potions::get)
            val value = book ?: potion ?: items[item.type] ?: ItemValue("item/${item.type.key}", 1)
            val multiplier = when {
                book != null -> 1L
                potion != null -> if (item.type == Material.TIPPED_ARROW) 1L else 8L
                else -> enchants.mapNotNull { (enchantment, level) ->
                    bonuses[enchantment.key.toString()]?.takeIf { level >= it.level }?.multiplier
                }.maxOrNull() ?: 1L
            }
            val amount = item.amount.toLong()
            val units = Math.multiplyExact(Math.multiplyExact(value.units, amount), multiplier)
            quantities.merge(value.family, units) { current, added -> Math.addExact(current, added) }

            val pattern = (meta as? ArmorMeta)?.trim?.pattern
            val trim = pattern?.let(trimRegistry::getKey)?.let(trims::get)
            if (trim != null) {
                val trimUnits = Math.multiplyExact(trim.units, amount)
                quantities.merge(trim.family, trimUnits) { current, added -> Math.addExact(current, added) }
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

    fun score(before: Map<String, Long>, offered: Map<String, Long>, commonUsed: Long): GiftScore {
        val commonBudget = (commonCap - commonUsed).coerceAtLeast(0)
        var commonLeft = commonBudget
        var bulkBefore = before.entries.fold(0L) { total, (family, units) ->
            val curve = curves[family] ?: fallback
            if (curve.bulk && !family.startsWith(HEAD_OWNER_PREFIX)) Math.addExact(total, curve.total(units)) else total
        }
        val parts = offered.toSortedMap().map { (family, units) ->
            val previous = before[family] ?: 0L
            if (family.startsWith(HEAD_OWNER_PREFIX)) {
                return@map FamilyScore(family, units, if (previous == 0L) headOwnerPoints else 0L)
            }
            val curve = curves[family] ?: fallback
            val increase = curve.total(Math.addExact(previous, units)) - curve.total(previous)
            val adjusted = if (curve.bulk) {
                val bulkAfter = Math.addExact(bulkBefore, increase)
                val earned = bulkTotal(bulkAfter) - bulkTotal(bulkBefore)
                bulkBefore = bulkAfter
                earned
            } else increase
            val points = if (curve.common) minOf(adjusted, commonLeft) else adjusted
            if (curve.common) commonLeft -= points
            FamilyScore(family, units, points)
        }
        return GiftScore(parts, commonBudget - commonLeft)
    }

    private fun bulkTotal(points: Long): Long =
        minOf(points, bulkFullPoints) + (points - bulkFullPoints).coerceAtLeast(0) / bulkDivisor

    private fun curve(section: ConfigurationSection): Curve {
        val cap = section.getLong("cap")
        val half = section.getLong("half")
        require(cap > 0 && half > 0) { "Некорректная оценка семейства ${section.currentPath}" }
        return Curve(cap, half, section.getBoolean("common", true), section.getBoolean("bulk", false))
    }
}
