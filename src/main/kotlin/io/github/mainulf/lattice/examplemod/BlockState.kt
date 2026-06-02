package io.github.mainulf.lattice.examplemod

import io.github.mainulf.lattice.ecs.Component

/** Block light-source level (0 = dark, 15 = max). Java record via @JvmRecord for full-precision hashing. */
@JvmRecord
data class BlockState(val lightLevel: Int) : Component
