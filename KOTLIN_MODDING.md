# Kotlin Modding Guide — Lattice

This guide covers authoring Lattice mods in Kotlin. Java mods continue to work unchanged;
Kotlin is an additive front-end over the same §3 API model. The engine itself stays Java.

---

## Quick start

Use JDK 26 to build against Lattice 0.1.0. The release mod kit includes the API in a
bundled Maven directory. From a source checkout, run `./gradlew publishToMavenLocal`
and add `mavenLocal()` to your mod project's repositories. In either case, declare
`compileOnly("io.github.mainulf.lattice:lattice-api:0.1.0")`. Lattice provides the API
at runtime. See [the release guide](RELEASE.md) for the build and example mod.

### 1. Component

```kotlin
import io.github.mainulf.lattice.ecs.Component

data class Position(val x: Double, val y: Double, val z: Double) : Component
data class Velocity(val dx: Double, val dy: Double, val dz: Double) : Component
```

Use `data class` with `val` properties — immutable by construction. Mutable components
break snapshot isolation (the compute/commit contract, §1.2).

### 2. System

```kotlin
import io.github.mainulf.lattice.ecs.*
import io.github.mainulf.lattice.ext.*   // reified extensions + access DSL

@SystemDef(phase = Phase.MOVEMENT, priority = 50)
class MySystem : LatticeSystem {

    companion object {
        @JvmField                          // required: exposes ACCESS as a public static field
        val ACCESS: Access = access {      // DSL from lattice.ext
            reads<Position>()
            reads<Velocity>()
            writes<Position>()
            writes<Velocity>()
        }
    }

    override fun run(view: View, commit: Commit) {
        for (id in view.query<Position, Velocity>()) {
            val pos = view.get<Position>(id)!!
            val vel = view.get<Velocity>(id)!!
            commit.set(id, Position(pos.x + vel.dx, pos.y + vel.dy, pos.z + vel.dz))
        }
    }
}
```

**`@JvmField` is mandatory on `ACCESS`.** Without it, `companion object` properties
are not public static fields in JVM bytecode. The scheduler's reflection registration
(`cls.getField("ACCESS")`) will throw `NoSuchFieldException` and silently fall back to
`Access.OPAQUE`, making the system serial and removing it from the conflict graph. The
harness hash is still flat (opaque systems are deterministic), so the regression is
invisible without an explicit `assertFalse(MySystem.ACCESS.isOpaque)` check.

### 3. Package as a mod

A mod is a jar with `lattice.mod.properties` at its root:

```properties
id=mymod                       # [a-z][a-z0-9_]*
version=1.0.0
entrypoint=com.example.MyMod   # implements LatticeMod (class or Kotlin object)
depends=othermod               # optional, comma-separated
```

```kotlin
class MyMod : LatticeMod {
    override fun init(ctx: ModContext) {
        ctx.registerSystem("my_system") { MySystem() }   // id becomes "mymod:my_system"
    }
}
```

Start the server with `-Dlattice.modsDir=<dir>`. Rules the loader enforces at startup:
- Init order is dependency order, ties by mod id — never jar/file order. System ids are
  namespaced, and the RNG stream and same-priority order key on them.
- The factory is called once per region; don't share mutable state between instances.
- An intra-phase access conflict with another mod or an engine system is a startup error.
- `ACCESS` without `@JvmField` is an error (it would otherwise silently run opaque).
- Anything registered after `init` returns throws.
- All mod jars share one class loader: depend on another mod's component classes directly.

### Events (§2.8) — no synchronous world mutation

This is a deliberate break from Forge/Fabric buses:
- **Decision events** (`ctx.onDecision(DecisionEvent.of("ns:name"), priority) { view, context, value -> newValue }`):
  handlers fold over a value in `(priority, mod id)` order and return a value — no writes.
  Publishers call `ctx.events.decide(event, view, context, initial)` from a system.
- **Observation events** (`ctx.onObservation(name, MyEvent::class.java, access, phase, priority) { view, commit, e -> }`):
  any payload sent with `commit.message(region, event)` is delivered next tick, once per region,
  sorted by the event's natural order (`MyEvent : Comparable<MyEvent>`). The handler may stage
  writes through `commit`, nothing else.
- **Partition hook (§2.5b):** `ctx.setBlockUpdatePartitioner(p)` splits BLOCK_FX cascades into
  independent networks. At most one mod may set one; the engine checks it is a true partition,
  but independence is your contract.

Without the loader (tests, tools), register directly:

```kotlin
scheduler.register("MySystem", MySystem())                                    // reflection path
scheduler.register("MySystem", MySystem(), MySystem.ACCESS, Phase.MOVEMENT, 50) // explicit
```

---

## Enforcement gradient (§3.3)

The scheduler supports a gradual porting path:

| Mode | How to declare | Behaviour | Speed |
|---|---|---|---|
| **Opaque** | `Access.OPAQUE` or omit `ACCESS` field | Runs serial on the global thread with full store access. Always correct, works instantly. | Slowest |
| **Declared** | `ACCESS` field with `reads`/`writes` | Eligible for parallel scheduling against non-conflicting systems. | Fast |
| **Parallel** | Declared + `scheduler.setParallelism(N)` | Entity-range fan-out across N cores within each declared system. | Fastest |

Every annotation step is a *pure optimisation* — world state is identical at every step,
verifiable by running the determinism harness before and after. Conflicts between declared
systems in the same phase are a **build-time error** (§3.4).

---

## API surface

### `lattice.ext` — reified extensions

```kotlin
import io.github.mainulf.lattice.ext.*

view.get<Position>(id)               // replaces view.get(id, Position::class.java)
view.has<Velocity>(id)               // replaces view.has(id, Velocity::class.java)
view.query<Position, Velocity>()     // replaces view.query(Position::class.java, Velocity::class.java)
commit.remove<Position>(id)          // replaces commit.remove(id, Position::class.java)

val access = access {                // DSL: same Access object as the Java builder
    reads<Position>()
    writes<Velocity>()
}
```

### `lattice.math` — StrictMath wrappers (tick-path safe)

```kotlin
import io.github.mainulf.lattice.math.*  // sin, cos, tan, exp, log, sqrt, pow, atan2, ...

val angle = rng.random().nextDouble() * PI * 2.0
val dx = cos(angle) * speed   // StrictMath.cos — deterministic across JVMs (§1.5)
val dy = sin(angle) * speed   // StrictMath.sin
```

---

## Determinism rules for Kotlin mods

### ❌ `kotlin.math.*` on the tick path

`kotlin.math.sin`, `kotlin.math.cos`, etc. delegate to `java.lang.Math`, **not**
`StrictMath`. `Math.sin` is not guaranteed bit-identical across JVM implementations.
This silently violates §1.5 and can produce diverging hashes on different machines.

**Always use `lattice.math.*` on the tick path.** There is no runtime detector for this
(intercepting a static `Math.sin` without bytecode instrumentation is impractical).
Enforcement is wrappers + documentation + optional static analysis lint.

### ❌ Coroutines on the tick path

Kotlin coroutines introduce scheduling nondeterminism (the coroutine dispatcher chooses
the thread). Same reasoning as SIMD/GPU acceleration (§1.5) — legal only in fenced
off-tick zones (§4 worldgen/IO), never on the deterministic tick path.

### ⚠️ Float-literal precision

Java widens `float` to `double` implicitly in mixed arithmetic. Kotlin does not — `Double * Float`
is a **type error**. To replicate a Java `0.98F` constant (which becomes `0.9800000190734863`
as double) in a Kotlin system that must hash-match a Java twin, use:

```kotlin
private val FRICTION_XZ: Double = 0.98f.toDouble()   // float precision, widened to double
```

Mismatch (using `0.98` instead of `0.98f.toDouble()`) produces a different hash — caught
immediately by the cross-language equivalence gate.

### ⚠️ Mutable component references

A `data class` holding a `MutableList` or other mutable reference breaks snapshot isolation:
the system can observe writes from the current tick through the reference. Keep components
deeply immutable (`val` + only immutable types like `List`, primitive wrappers, other records).

### ⚠️ Collection iteration order in mod logic

`hashMapOf` / `mutableMapOf` have non-deterministic iteration order. The commit sort
neutralises iteration order *on the commit path*, but mod *logic* that branches on it
(e.g. `if (map.keys.first() == ...)`) is non-deterministic. Use `sortedMapOf` or sort
explicitly before branching.

---

## Per-entity RNG

```kotlin
override fun run(view: View, commit: Commit) {
    for (id in view.query<Position>()) {
        val rng = view.rng().forEntity(id)          // split-invariant: keyed by entityId only
        val angle = rng.random().nextDouble() * PI * 2.0
        // ...
    }
}
```

`view.rng()` is the per-system root stream, keyed to `(worldSeed, tick, systemId)`.
`forEntity(id)` derives a child stream — a pure function of the root seed and entity ID,
independent of thread or region. Calling it multiple times for the same entity returns
the same stream (it does not advance the root). See §1.4.

**Do not use `view.rng().random()` directly in a parallel system** — the root stream
is shared across entity chunks and its `nextDouble()` is not thread-safe. Always use
`view.rng().forEntity(id)` inside the entity loop.

---

## Example: gravity + wander

See `src/main/kotlin/.../examplemod/KtPhysicsWanderSystem.kt` for a full example
exercising the complete API surface (access DSL, reified query/get, per-entity RNG,
and lattice.math wrappers). Its K3 harness test runs at 1/2/4 cores with a flat hash.
