@file:JvmName("LatticeMath")
package io.github.mainulf.lattice.math

/**
 * StrictMath wrappers for Kotlin mods on the deterministic tick path (§1.5).
 *
 * Use these instead of `kotlin.math.*` on the tick path. `kotlin.math.sin` delegates
 * to `java.lang.Math` (not `StrictMath`), which is not guaranteed bit-identical across
 * JVM implementations. Import with `import io.github.mainulf.lattice.math.*`.
 */

fun sin(a: Double): Double = StrictMath.sin(a)
fun cos(a: Double): Double = StrictMath.cos(a)
fun tan(a: Double): Double = StrictMath.tan(a)
fun asin(a: Double): Double = StrictMath.asin(a)
fun acos(a: Double): Double = StrictMath.acos(a)
fun atan(a: Double): Double = StrictMath.atan(a)
fun atan2(y: Double, x: Double): Double = StrictMath.atan2(y, x)
fun exp(a: Double): Double = StrictMath.exp(a)
fun log(a: Double): Double = StrictMath.log(a)
fun log10(a: Double): Double = StrictMath.log10(a)
fun sqrt(a: Double): Double = StrictMath.sqrt(a)
fun cbrt(a: Double): Double = StrictMath.cbrt(a)
fun pow(a: Double, b: Double): Double = StrictMath.pow(a, b)
fun abs(a: Double): Double = StrictMath.abs(a)
fun floor(a: Double): Double = StrictMath.floor(a)
fun ceil(a: Double): Double = StrictMath.ceil(a)
fun round(a: Double): Long = StrictMath.round(a)
fun hypot(x: Double, y: Double): Double = StrictMath.hypot(x, y)
