package ru.joutak.jtny.santa

import org.bukkit.block.Block
import java.util.UUID

internal data class TreeBlock(val world: UUID, val x: Int, val y: Int, val z: Int) {
    constructor(block: Block) : this(block.world.uid, block.x, block.y, block.z)
}

internal data class TreeRegion(val world: UUID, val x: IntRange, val y: IntRange, val z: IntRange) {
    constructor(first: TreeBlock, second: TreeBlock) : this(
        first.world,
        minOf(first.x, second.x)..maxOf(first.x, second.x),
        minOf(first.y, second.y)..maxOf(first.y, second.y),
        minOf(first.z, second.z)..maxOf(first.z, second.z),
    ) {
        require(first.world == second.world)
    }

    operator fun contains(block: Block): Boolean =
        block.world.uid == world && block.x in x && block.y in y && block.z in z
}
