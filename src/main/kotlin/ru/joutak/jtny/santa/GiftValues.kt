package ru.joutak.jtny.santa

import io.papermc.paper.registry.RegistryAccess
import io.papermc.paper.registry.RegistryKey
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ArmorMeta
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.inventory.meta.EnchantmentStorageMeta
import java.math.BigInteger
import java.util.ArrayDeque

internal data class FamilyScore(val family: String, val units: Long, val points: Long)

internal data class GiftScore(val parts: List<FamilyScore>, val commonPoints: Long) {
    val points: Long
        get() = parts.sumOf { it.points }

    fun breakdown(): String = parts.joinToString("\n") { "${it.family}: ${it.units} -> ${it.points}" }
}

internal class GiftValues(config: ConfigurationSection) {
    private data class Curve(val cap: Long, val half: Long, val common: Boolean) {
        fun total(units: Long): Long {
            val amount = BigInteger.valueOf(units)
            return (BigInteger.valueOf(cap) * amount / (amount + BigInteger.valueOf(half))).longValueExact()
        }
    }

    private data class ItemValue(val family: String, val units: Long)
    private data class EnchantBonus(val level: Int, val multiplier: Long)

    val version: Int = config.getInt("version").also { require(it > 0) { "Не указана версия каталога" } }
    private val commonCap = config.getLong("common-cap").also { require(it > 0) { "Некорректный общий потолок" } }
    private val fallback = curve(checkNotNull(config.getConfigurationSection("default")))
    private val families = checkNotNull(config.getConfigurationSection("families"))
    private val curves = families.getKeys(false).associateWith { key ->
        require(!key.startsWith("item/")) { "Зарезервированный префикс семейства: $key" }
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
    private val bonuses = config.getConfigurationSection("enchantments")?.let { section ->
        section.getKeys(false).associateWith { key ->
            val rule = checkNotNull(section.getConfigurationSection(key))
            val level = rule.getInt("level")
            val multiplier = rule.getLong("multiplier")
            require(level > 0 && multiplier in 1..3) { "Некорректное правило чар: $key" }
            EnchantBonus(level, multiplier)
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

            val value = items[item.type] ?: ItemValue("item/${item.type.key}", 1)
            val enchants = when {
                meta is EnchantmentStorageMeta -> meta.storedEnchants
                item.type.maxDurability > 0 -> item.enchantments.filterKeys { it.canEnchantItem(item) }
                else -> emptyMap()
            }
            val multiplier = enchants.mapNotNull { (enchantment, level) ->
                bonuses[enchantment.key.toString()]?.takeIf { level >= it.level }?.multiplier
            }.maxOrNull() ?: 1L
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

    fun score(before: Map<String, Long>, offered: Map<String, Long>, commonUsed: Long): GiftScore {
        val commonBudget = (commonCap - commonUsed).coerceAtLeast(0)
        var commonLeft = commonBudget
        val parts = offered.toSortedMap().map { (family, units) ->
            val curve = curves[family] ?: fallback
            val previous = before[family] ?: 0L
            val increase = curve.total(Math.addExact(previous, units)) - curve.total(previous)
            val points = if (curve.common) minOf(increase, commonLeft) else increase
            if (curve.common) commonLeft -= points
            FamilyScore(family, units, points)
        }
        return GiftScore(parts, commonBudget - commonLeft)
    }

    private fun curve(section: ConfigurationSection): Curve {
        val cap = section.getLong("cap")
        val half = section.getLong("half")
        require(cap > 0 && half > 0) { "Некорректная оценка семейства ${section.currentPath}" }
        return Curve(cap, half, section.getBoolean("common", true))
    }
}
