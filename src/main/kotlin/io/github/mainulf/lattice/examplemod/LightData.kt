package io.github.mainulf.lattice.examplemod

import io.github.mainulf.lattice.ecs.Component

/** Computed light level for a block entity. Java record via @JvmRecord for full-precision hashing. */
@JvmRecord
data class LightData(val level: Int) : Component
