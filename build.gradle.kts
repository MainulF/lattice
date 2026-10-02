import java.security.MessageDigest
import java.util.zip.ZipInputStream
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    java
    kotlin("jvm") version "2.2.0"
    id("org.spongepowered.gradle.vanilla") version "0.3.2"
}

group = "io.github.mainulf.lattice"
version = "0.1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // Vector API (incubating) — soft dep for VectorNoiseKernel; absent = probe falls back to scalar.
    // FFM native-access flag suppresses the restricted-API warning from Arena.ofShared().
    jvmArgs(
        "--add-modules", "jdk.incubator.vector",
        "--enable-native-access=ALL-UNNAMED"
    )
    // Forward lattice.* system properties from the Gradle JVM to the test JVM so that
    // flag-conditional tests (e.g. MOVEMENT_CARVED oracle) are exercisable via
    // ./gradlew test -Dlattice.movementCarved=true without editing the build file.
    listOf("lattice.movementCarved", "lattice.ageCarved", "lattice.pickupCarved",
            "lattice.fireCarved", "lattice.healthCarved", "lattice.spatialRegions",
            "lattice.blockWriteCarved", "lattice.regions", "lattice.dynamicSplitMerge",
            "lattice.mergeCarved", "lattice.mergeScenario").forEach { key ->
        val v = System.getProperty(key)
        if (v != null) jvmArgs("-D$key=$v")
    }
}

// Make VectorNoiseKernel.java compile with the incubating Vector API module.
tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("--add-modules", "jdk.incubator.vector"))
}

val mcVersion = "26.1"

minecraft {
    version(mcVersion)
    runs {
        server()
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(26)
    }
}

kotlin {
    // Kotlin 2.2.0 does not yet support jvmTarget=26; explicitly pin to 24 (highest supported).
    // Engine Java stays at 26. Kotlin output at 24 runs fine on JDK 26.
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_24)
    }
}


// ── Helpers ───────────────────────────────────────────────────────────────────

fun git(workDir: File, vararg args: String) {
    val proc = ProcessBuilder("git", *args)
        .directory(workDir)
        .redirectErrorStream(true)
        .start()
    proc.inputStream.bufferedReader().lines().forEach { logger.lifecycle("  $it") }
    val exit = proc.waitFor()
    if (exit != 0) throw GradleException("git ${args.joinToString(" ")} failed (exit $exit)")
}

fun unzip(jarFile: File, destDir: File) {
    ZipInputStream(jarFile.inputStream().buffered()).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
            val target = destDir.resolve(entry.name)
            if (entry.isDirectory) {
                target.mkdirs()
            } else {
                target.parentFile?.mkdirs()
                target.outputStream().buffered().use { out -> zip.copyTo(out) }
            }
            zip.closeEntry()
            entry = zip.nextEntry
        }
    }
}

// ── Patch workflow ────────────────────────────────────────────────────────────
//
// applyPatches  – extracts decompiled sources to work/server/, inits git, applies .patch files
// rebuildPatches – turns commits above 'vanilla' tag in work/server/ back into patches/server/*.patch
//
// work/ is gitignored (decompiled MC source — never committed, per PLAN §2).
// patches/ is committed (legal — contains only diffs).

val workServerDir: File = layout.projectDirectory.dir("work/server").asFile
val patchServerDir: File = layout.projectDirectory.dir("patches/server").asFile

val sourcesJarFile: File by lazy {
    gradle.gradleUserHomeDir
        .resolve("caches/VanillaGradle/v2/jars/net/minecraft/joined/$mcVersion/joined-$mcVersion-sources.jar")
}

// VanillaGradle reads javaVersion=25 from MC 26.1's launcher manifest and locks runServer
// to a Java 25 toolchain. We only have JDK 26 installed; override to use it.
tasks.withType<JavaExec>().configureEach {
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(26))
    })
}

// ── Patched MC source set ──────────────────────────────────────────────────────
// Compiles only the MC files we've modified (listed by include patterns below).
// Output is prepended to runServer's classpath so our versions shadow the jar.
// Compile classpath inherits from main (MC jar + our own compiled classes).
val patchedMcSourceSet = sourceSets.create("patchedMc") {
    java.srcDir("work/server")
    java.include(
        "net/minecraft/server/MinecraftServer.java",
        "net/minecraft/world/entity/item/ItemEntity.java",
        "net/minecraft/server/level/ChunkMap.java",
        "net/minecraft/world/level/block/FallingBlock.java",
        "net/minecraft/server/level/ServerLevel.java",
        "net/minecraft/world/level/material/FlowingFluid.java",
        "net/minecraft/world/level/Level.java"
        // Add more files here as we patch them (one per line, comma-separated).
    )
    compileClasspath += sourceSets.main.get().compileClasspath + sourceSets.main.get().output
}

// Prepend patchedMc output so our patched classes take precedence over the MC jar.
tasks.named<JavaExec>("runServer") {
    classpath = files(patchedMcSourceSet.output.classesDirs) + classpath
    dependsOn(patchedMcSourceSet.compileJavaTaskName)

    // Baseline capture mode: ./gradlew runServer -PlatticeTickLimit=100
    // Add -PlatticeMoveCarve to also enable the MovementSystem carve for replay-diff testing.
    // Deletes world dirs (so every run starts from a fresh fixed-seed world), sets the tick limit.
    val tickLimit = project.findProperty("latticeTickLimit") as String?
    val moveCarve    = project.findProperty("latticeMoveCarve")
    val ageCarve     = project.findProperty("latticeAgeCarve")
    val pickupCarve  = project.findProperty("latticePickupCarve")
    if (tickLimit != null) {
        jvmArgs("-Dlattice.tickLimit=$tickLimit")
        doFirst {
            listOf("world", "world_nether", "world_the_end").forEach { dir ->
                delete(layout.projectDirectory.dir("run/runServer/$dir"))
            }
            // Force a flat world so all block columns have the same surface height.
            // This is required for the replayDiff oracle: FloorY is queried at the
            // entity's block column only, so a procedural world with variable heights
            // would cause a mismatch when an item's AABB straddles column boundaries.
            val serverProps = layout.projectDirectory.file("run/runServer/server.properties").asFile
            serverProps.parentFile.mkdirs()
            val existingText = if (serverProps.exists()) serverProps.readText() else ""
            val lines = existingText.lines().toMutableList()
            fun setOrAdd(key: String, value: String) {
                val idx = lines.indexOfFirst { it.trimStart().startsWith("$key=") }
                if (idx >= 0) lines[idx] = "$key=$value" else lines.add("$key=$value")
            }
            setOrAdd("level-type", "flat")
            setOrAdd("generate-structures", "false")
            serverProps.writeText(lines.joinToString("\n"))
            logger.lifecycle("[Lattice] baseline mode: world cleared, flat world, tick limit = $tickLimit")
        }
    }
    if (moveCarve != null) {
        jvmArgs("-Dlattice.movementCarved=1")
        logger.lifecycle("[Lattice] MovementSystem carve enabled")
    }
    if (ageCarve != null) {
        jvmArgs("-Dlattice.ageCarved=1")
        logger.lifecycle("[Lattice] LifetimeSystem carve enabled")
    }
    if (pickupCarve != null) {
        jvmArgs("-Dlattice.pickupCarved=1")
        logger.lifecycle("[Lattice] PickupDelaySystem carve enabled")
    }
    val fireCarve    = project.findProperty("latticeFireCarve")
    if (fireCarve != null) {
        jvmArgs("-Dlattice.fireCarved=1")
        logger.lifecycle("[Lattice] FireSystem carve enabled")
    }
    val healthCarve  = project.findProperty("latticeHealthCarve")
    if (healthCarve != null) {
        jvmArgs("-Dlattice.healthCarved=1")
        logger.lifecycle("[Lattice] HealthSystem carve enabled")
    }
    // Multi-region / parallelism flags: accept via -Dlattice.* on the Gradle command line.
    // Gradle sets -D args as JVM properties on the build JVM; we read them here and forward
    // to the server JVM so the syntax ./gradlew runServer -Dlattice.regions=4 works as written.
    // Every -Dlattice.* property is forwarded (no per-flag list to forget).
    System.getProperties().stringPropertyNames().filter { it.startsWith("lattice.") }.sorted().forEach { key ->
        jvmArgs("-D$key=${System.getProperty(key)}")
    }
}

tasks.register<JavaExec>("runBenchmark") {
    group = "lattice"
    description = "Run the Phase 3 PoC MSPT benchmark (10k entities, 1/2/4/8 cores)"
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("io.github.mainulf.lattice.ecs.EcsBenchmark")
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(26))
    })
}

tasks.register<JavaExec>("runPocBenchmark") {
    group = "lattice"
    description = "Run the Phase 7 PoC benchmark (10k entities, AI+Movement+Collision, partition-invariance oracle)"
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("io.github.mainulf.lattice.ecs.PocBenchmark")
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(26))
    })
    listOf("lattice.pocEntities", "lattice.pocCoreCounts", "lattice.pocRegions",
            "lattice.pocMultiRegionConfigs").forEach { key ->
        System.getProperty(key)?.let { jvmArgs("-D$key=$it") }
    }
}

tasks.register<JavaExec>("runWorldgenBenchmark") {
    group = "lattice"
    description = "Run the Phase 5 worldgen noise throughput benchmark (scalar vs. Vector API)"
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("io.github.mainulf.lattice.worldgen.WorldgenBenchmark")
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(26))
    })
    // Vector API (incubating) needed for VectorNoiseKernel; without it the probe falls
    // back to scalar and "speedup" reads 1.0× — a green-looking lie.
    // FFM flag suppresses the restricted-API warning from OffTickContext's Arena.ofShared().
    jvmArgs(
        "--add-modules", "jdk.incubator.vector",
        "--enable-native-access=ALL-UNNAMED"
    )
}

tasks.register<JavaExec>("runChunkBenchmark") {
    group = "lattice"
    description = "Run the Phase 5 chunk-scale worldgen noise benchmark (latency + OffTickContext throughput)"
    dependsOn("classes")
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("io.github.mainulf.lattice.worldgen.ChunkBenchmark")
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(26))
    })
    jvmArgs(
        "--add-modules", "jdk.incubator.vector",
        "--enable-native-access=ALL-UNNAMED"
    )
}

tasks.register("runAllBenchmarks") {
    group = "lattice"
    description = "Run all benchmarks sequentially: ECS Phase 3, PoC Phase 7, Worldgen Phase 5, Chunk Phase 5"
    dependsOn("runBenchmark", "runPocBenchmark", "runWorldgenBenchmark", "runChunkBenchmark")
}

// ── §10.5 Replay-diff oracle ──────────────────────────────────────────────────
//
// Runs the Minecraft server twice — vanilla (MOVEMENT_CARVED=false) then carved
// (MOVEMENT_CARVED=true) — for N ticks and asserts that the per-tick
// VanillaStateHasher output is bit-identical across both runs.
//
// This is the §10.5 exit gate: "a live server run with one real vanilla subsystem
// carved into the ECS reproduces the vanilla baseline hash sequence."
//
// Usage:
//   ./gradlew replayDiff                     — 30 ticks (default, ~2–4 min)
//   ./gradlew replayDiff -PlatticeTickLimit=100
//
// Logs saved to build/replayDiff/vanilla.log and carved.log.
tasks.register("replayDiff") {
    group = "lattice"
    description = "§10.5 oracle: run vanilla vs carved server for N ticks; assert identical VanillaStateHasher output."
    dependsOn(patchedMcSourceSet.compileJavaTaskName, "classes")

    doLast {
        val ticks = (project.findProperty("latticeTickLimit") as String?) ?: "30"
        val outputDir = layout.buildDirectory.get().asFile.resolve("replayDiff")
        outputDir.mkdirs()
        val gradlew = File(project.rootDir, "gradlew").absolutePath

        fun captureHashes(label: String, extraArgs: List<String>): List<String> {
            val logFile = File(outputDir, "$label.log")
            logger.lifecycle("[replayDiff] ▶ $label run ($ticks ticks)…")
            val cmd = listOf(gradlew, "--no-daemon", "runServer",
                "-PlatticeTickLimit=$ticks") + extraArgs
            val proc = ProcessBuilder(cmd)
                .directory(project.rootDir)
                .redirectErrorStream(true)
                .start()
            val allOutput = StringBuilder()
            val hashes = mutableListOf<String>()
            proc.inputStream.bufferedReader().forEachLine { line ->
                allOutput.appendLine(line)
                // Lines produced by VanillaStateHasher: "[Lattice] tick=N hash=HEX"
                if ("[Lattice] tick=" in line && "hash=" in line) {
                    hashes.add(line.substringAfter("[Lattice] ").trim())
                }
            }
            val exitCode = proc.waitFor()
            logFile.writeText(allOutput.toString())
            logger.lifecycle("[replayDiff]   $label done — exit=$exitCode, hashes=${hashes.size}")
            return hashes
        }

        // Forward lattice parallelism flags to the carved run if provided on the Gradle command line.
        // Usage: ./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4
        // Vanilla always runs without parallelism flags (it is the 1-core reference).
        // Scenario/hash keys go to BOTH runs; every other lattice.* key (carve, region, debug
        // flags) goes to the carved run only — a carve flag reaching vanilla would make every
        // gate pass trivially.
        fun isSharedKey(k: String) = k.endsWith("Scenario") || k.startsWith("lattice.hash")
        val latticeKeys = System.getProperties().stringPropertyNames().filter { it.startsWith("lattice.") }.sorted()
        val parallelArgs = latticeKeys.filter { !isSharedKey(it) }.map { "-D$it=${System.getProperty(it)}" }

        // Diagnostic per-entity dumps in both logs: ./gradlew replayDiff -Dlattice.hashVerbose=true
        val verboseArgs = System.getProperty("lattice.hashVerbose")
            ?.let { listOf("-Dlattice.hashVerbose=$it") } ?: emptyList()

        // Scenario flags that must be forwarded to BOTH vanilla and carved runs so that both
        // spawn the same entities and the only difference is the carved system behavior.
        // lattice.mergeScenario: spawns two mergable items in latticeInitScenario (B1 oracle gate).
        // lattice.multiChunkScenario: loads a second chunk + spawns an item in it (multi-chunk oracle).
        // lattice.lifecycleScenario: spawns the stationary S/G pair + discards G at tick 5
        // (§2 sub-track C entity-lifecycle-ownership oracle).
        val scenarioArgs = latticeKeys.filter { isSharedKey(it) && it != "lattice.hashVerbose" }.map { "-D$it=${System.getProperty(it)}" }

        // Vanilla baseline cache: the vanilla run is a pure function of the compiled server (main
        // + patchedMc classes, main resources), this script, the tick count and its own flags —
        // runServer deletes the world first. Keyed on all of them, so any rebuild misses.
        // -PreplayDiffFresh ignores (and refreshes) the cache.
        fun vanillaKey(args: List<String>): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update("ticks=$ticks args=$args\n".toByteArray())
            md.update(buildFile.readBytes())
            val buildDir = layout.buildDirectory.get().asFile
            listOf("classes/java/main", "classes/kotlin/main", "classes/java/patchedMc", "resources/main").forEach { rel ->
                val root = buildDir.resolve(rel)
                if (root.exists()) root.walkTopDown().filter { it.isFile }
                    .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
                    .forEach { f ->
                        md.update("$rel/${f.relativeTo(root).invariantSeparatorsPath}\n".toByteArray())
                        md.update(f.readBytes())
                    }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
        val vanillaArgs = scenarioArgs + verboseArgs
        val cacheFile = File(outputDir, "cache/vanilla-${vanillaKey(vanillaArgs)}.log")
        val vanilla = if (cacheFile.exists() && !project.hasProperty("replayDiffFresh")) {
            logger.lifecycle("[replayDiff] ▶ vanilla: cached baseline ${cacheFile.name}")
            cacheFile.copyTo(File(outputDir, "vanilla.log"), overwrite = true)
            cacheFile.readLines().filter { "[Lattice] tick=" in it && "hash=" in it }
                .map { it.substringAfter("[Lattice] ").trim() }
        } else {
            captureHashes("vanilla", vanillaArgs).also { hashes ->
                if (hashes.size.toString() == ticks) {
                    cacheFile.parentFile.mkdirs()
                    File(outputDir, "vanilla.log").copyTo(cacheFile, overwrite = true)
                }
            }
        }
        val carved  = captureHashes("carved",  listOf("-PlatticeMoveCarve", "-PlatticeAgeCarve", "-PlatticePickupCarve", "-PlatticeFireCarve", "-PlatticeHealthCarve") + parallelArgs + scenarioArgs + verboseArgs)

        check(vanilla.isNotEmpty()) {
            "[replayDiff] FAIL: vanilla run produced no hash output. " +
            "Check ${outputDir.absolutePath}/vanilla.log"
        }
        check(carved.isNotEmpty()) {
            "[replayDiff] FAIL: carved run produced no hash output. " +
            "Check ${outputDir.absolutePath}/carved.log"
        }
        check(vanilla.size == carved.size) {
            "[replayDiff] FAIL: line-count mismatch — " +
            "vanilla=${vanilla.size} carved=${carved.size}"
        }

        var pass = true
        vanilla.forEachIndexed { i, v ->
            val c = carved[i]
            if (v != c) {
                logger.error("[replayDiff] MISMATCH at line ${i + 1}:")
                logger.error("  vanilla: $v")
                logger.error("  carved:  $c")
                pass = false
            }
        }

        if (!pass) {
            throw GradleException(
                "[replayDiff] FAIL — hash sequences differ. " +
                "See ${outputDir.absolutePath}/ for full logs."
            )
        }

        val parallelLabel = parallelArgs.joinToString(" ").ifBlank { "1-core" }
        logger.lifecycle(
            "[replayDiff] PASS — ${vanilla.size}/$ticks ticks, all hashes identical ($parallelLabel).\n" +
            "  §10.5/§10.6 gate: the carved path is bit-identical to vanilla " +
            "ItemEntity.tick() on the real MC server tick loop."
        )
    }
}

tasks.register("applyPatches") {
    group = "lattice"
    description = "Extract decompiled MC sources to work/server and apply committed patches"
    dependsOn("decompile")

    doLast {
        val jar = sourcesJarFile
        require(jar.exists()) {
            "Sources JAR not found: ${jar.absolutePath}\nRun ./gradlew decompile first."
        }

        // Clean slate — reproducible working tree.
        workServerDir.deleteRecursively()
        workServerDir.mkdirs()

        logger.lifecycle("Extracting ${jar.name} to ${workServerDir.relativeTo(projectDir)}/")
        unzip(jar, workServerDir)

        // Initialise a git repo and make the vanilla base commit.
        git(workServerDir.parentFile, "init", workServerDir.name)
        git(workServerDir, "add", "-A")
        git(workServerDir, "commit", "-m",
            "Vanilla MC $mcVersion (unmodified decompile)\n\nBase commit — do not include in patches/server/.")
        git(workServerDir, "tag", "vanilla")

        // Apply patches.
        val patches = patchServerDir.listFiles()
            ?.filter { it.extension == "patch" }
            ?.sortedBy { it.name }
            .orEmpty()

        if (patches.isEmpty()) {
            logger.lifecycle("No patches — working tree is vanilla MC $mcVersion.")
        } else {
            git(workServerDir, *buildList {
                add("am"); add("--3way")
                addAll(patches.map { it.absolutePath })
            }.toTypedArray())
            logger.lifecycle("Applied ${patches.size} patch(es).")
        }

        logger.lifecycle("Patched working tree: ${workServerDir.absolutePath}")
    }
}

tasks.register("rebuildPatches") {
    group = "lattice"
    description = "Regenerate patches/server/*.patch from commits above the 'vanilla' tag"

    doLast {
        require(workServerDir.resolve(".git").exists()) {
            "work/server is not a git repo — run ./gradlew applyPatches first."
        }

        patchServerDir.listFiles()?.filter { it.extension == "patch" }?.forEach { it.delete() }

        git(workServerDir, "format-patch", "vanilla",
            "--output-directory", patchServerDir.absolutePath,
            "--zero-commit", "--full-index", "--no-signature", "--no-stat", "-N",
            "--src-prefix=a/", "--dst-prefix=b/")

        val count = patchServerDir.listFiles()?.count { it.extension == "patch" } ?: 0
        logger.lifecycle("Rebuilt $count patch(es) in patches/server/")
    }
}

// ── Test mods (§3 mod loader) ─────────────────────────────────────────────────
// Two real mod jars built from src/testmod, deliberately NOT on the test classpath: tests load
// them from the jar files through ModLoader, so packaging + the shared mod class loader are
// exercised for real. `drift` (Java) depends on `wind` (Kotlin) and uses wind's component class.
val testmodSourceSet = sourceSets.create("testmod") {
    compileClasspath += sourceSets.main.get().compileClasspath + sourceSets.main.get().output
}
fun testModJar(name: String, dir: String = "testmods") = tasks.register<Jar>("${name}ModJar") {
    archiveFileName.set("$name.jar")
    destinationDirectory.set(layout.buildDirectory.dir(dir))
    from(testmodSourceSet.output) { include("io/github/mainulf/lattice/testmods/$name/**") }
    from("src/testmod/manifests/$name")
}
val testModJars = listOf("wind", "drift").map { testModJar(it) }
// Read-only live probe for replayDiff: -Dlattice.modsDir=<abs>/build/mods-probe must still PASS.
val probeModJar = testModJar("probe", "mods-probe")
tasks.named("runServer") { dependsOn(probeModJar) }
tasks.test {
    dependsOn(testModJars)
    systemProperty("lattice.test.modJarDir", layout.buildDirectory.dir("testmods").get().asFile.absolutePath)
}
