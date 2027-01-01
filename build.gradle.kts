import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    java
    `maven-publish`
    kotlin("jvm") version "2.2.0"
    id("org.spongepowered.gradle.vanilla") version "0.3.2"
}

group = "io.github.mainulf.lattice"
version = "0.1.0"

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
        .apply {
            // Keep generated base commits local without requiring global Git configuration.
            environment().putIfAbsent("GIT_COMMITTER_NAME", "Lattice Patch Builder")
            environment().putIfAbsent("GIT_COMMITTER_EMAIL", "patch-builder@localhost")
            if (args.firstOrNull() == "commit") {
                environment().putIfAbsent("GIT_AUTHOR_NAME", "Lattice Patch Builder")
                environment().putIfAbsent("GIT_AUTHOR_EMAIL", "patch-builder@localhost")
            }
        }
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
            val target = destDir.resolve(entry.name).normalize()
            require(target.startsWith(destDir)) { "Source entry escapes the workspace: ${entry.name}" }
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
        "net/minecraft/world/level/Level.java",
        "net/minecraft/world/entity/Entity.java",
        "net/minecraft/world/entity/ai/behavior/ShufflingList.java",
        "net/minecraft/world/level/ServerExplosion.java",
        "net/minecraft/server/level/ServerChunkCache.java",
        "net/minecraft/world/entity/LivingEntity.java"
        // Add more files here as we patch them (one per line, comma-separated).
    )
    compileClasspath += sourceSets.main.get().compileClasspath + sourceSets.main.get().output
}

// Gradle otherwise silently packages an empty patch jar on a fresh checkout.
tasks.named<JavaCompile>(patchedMcSourceSet.compileJavaTaskName) {
    mustRunAfter("applyPatches")
}
val verifyPatchedSources = tasks.register("verifyPatchedSources") {
    mustRunAfter("applyPatches")
    doLast {
        val missing = patchedMcSourceSet.java.includes.filterNot { workServerDir.resolve(it).isFile }
        check(missing.isEmpty()) {
            "Missing patched Minecraft sources: ${missing.joinToString()}. Run ./gradlew applyPatches first."
        }
    }
}
tasks.named(patchedMcSourceSet.compileJavaTaskName) { dependsOn(verifyPatchedSources) }

// Prepend patchedMc output so our patched classes take precedence over the MC jar.
tasks.named<JavaExec>("runServer") {
    classpath = files(patchedMcSourceSet.output.classesDirs) + classpath
    dependsOn(patchedMcSourceSet.compileJavaTaskName)

    // Baseline capture mode: ./gradlew runServer -PlatticeTickLimit=100
    // Add -PlatticeMoveCarve to also enable the MovementSystem carve for replay-diff testing.
    // Use a disposable fixed-seed world. Never clear a developer server for a replay.
    val tickLimit = project.findProperty("latticeTickLimit") as String?
    // -PlatticeJfr=<file.jfr>: record a JFR profile of the server run (profiling, off-tick only).
    (project.findProperty("latticeJfr") as String?)?.let { jvmArgs("-XX:StartFlightRecording=filename=$it,settings=profile") }
    val moveCarve    = project.findProperty("latticeMoveCarve")
    val ageCarve     = project.findProperty("latticeAgeCarve")
    val pickupCarve  = project.findProperty("latticePickupCarve")
    if (tickLimit != null) {
        jvmArgs("-Dlattice.tickLimit=$tickLimit")
        doFirst {
            val eula = layout.projectDirectory.file("run/runServer/eula.txt").asFile
            check(eula.isFile && eula.useLines { lines -> lines.any { it.trim() == "eula=true" } }) {
                "Review the Minecraft EULA in run/runServer/eula.txt before running server tests."
            }
            val root = layout.buildDirectory.dir("fixture-servers").get().asFile
            root.mkdirs()
            val fixture = Files.createTempDirectory(root.toPath(), "tick-").toFile()
            workingDir(fixture)
            eula.copyTo(fixture.resolve("eula.txt"))
            fixture.resolve("server.properties").writeText(
                """
                level-seed=1337lattice
                level-type=flat
                generate-structures=false
                gamemode=creative
                server-ip=127.0.0.1
                server-port=0
                enable-rcon=false
                """.trimIndent() + "\n"
            )
            logger.lifecycle("[Lattice] isolated fixture: $fixture, tick limit = $tickLimit")
        }
        doLast {
            val root = layout.buildDirectory.dir("fixture-servers").get().asFile
            if (workingDir.parentFile == root && workingDir.name.startsWith("tick-")) {
                delete(workingDir)
            }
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
            check(exitCode == 0) { "[replayDiff] $label exited $exitCode — see $logFile" }
            return hashes
        }

        // Forward lattice parallelism flags to the carved run if provided on the Gradle command line.
        // Usage: ./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4
        // Vanilla always runs without parallelism flags (it is the 1-core reference).
        // Scenario/hash keys go to BOTH runs; every other lattice.* key (carve, region, debug
        // flags) goes to the carved run only — a carve flag reaching vanilla would make every
        // gate pass trivially.
        fun isSharedKey(k: String) = k.endsWith("Scenario") || k.startsWith("lattice.hash") || k == "lattice.sharedModsDir"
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
        // runServer creates an isolated world. Keyed on all of them, so any rebuild misses.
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

        for ((label, sequence) in listOf("vanilla" to vanilla, "carved" to carved)) {
            check(sequence.size == ticks.toInt() && sequence.isNotEmpty()) {
                "[replayDiff] FAIL: $label produced ${sequence.size}/$ticks hashes — see $outputDir/$label.log"
            }
            sequence.forEachIndexed { i, line ->
                check(line.startsWith("tick=${i + 1} hash=")) {
                    "[replayDiff] FAIL: $label expected tick ${i + 1}, got $line"
                }
            }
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
// Behaviour-changing live mod for the §3 entity-API gates (-Dlattice.sharedModsDir=<abs>/build/mods-herd).
val herdModJar = testModJar("herd", "mods-herd")
tasks.named("runServer") { dependsOn(probeModJar) }
tasks.test {
    dependsOn(testModJars)
    systemProperty("lattice.test.modJarDir", layout.buildDirectory.dir("testmods").get().asFile.absolutePath)
}

// ── Dev kit + distributable server (M4) ─────────────────────────────────────────
// `./gradlew publishToMavenLocal` → io.github.mainulf.lattice:lattice-api:<version> in ~/.m2, the
// jar mods compile against (see examples/regen-mod). The jar is the whole main source set; mods
// only touch the MC-free `ecs`/`mod`/`math` packages, so the pom depends on kotlin-stdlib only.
val apiSourcesJar = tasks.register<Jar>("apiSourcesJar") {
    archiveClassifier.set("sources")
    from(sourceSets.main.get().allSource)
}
publishing {
    publications {
        create<MavenPublication>("api") {
            artifactId = "lattice-api"
            pom.licenses {
                license {
                    name.set("LGPL-3.0-or-later")
                    url.set("https://www.gnu.org/licenses/lgpl-3.0.html")
                }
            }
            artifact(tasks.jar)
            artifact(apiSourcesJar)
            pom.withXml {
                val dep = asNode().appendNode("dependencies").appendNode("dependency")
                dep.appendNode("groupId", "org.jetbrains.kotlin")
                dep.appendNode("artifactId", "kotlin-stdlib")
                dep.appendNode("version", "2.2.0")
                dep.appendNode("scope", "compile")
            }
        }
    }
}

// `./gradlew dist` → build/dist/lattice-server/: start.sh, lattice.properties, mods/, lib/ (MC +
// libraries + Lattice), patches/ (patched MC classes, ahead of MC on the classpath). Re-running
// refreshes lib/ and patches/ only; world, mods, eula and an edited lattice.properties are kept.
// For your own machine only: lib/ contains the Minecraft server, which must not be redistributed.
val patchesJar = tasks.register<Jar>("patchesJar") {
    archiveFileName.set("lattice-patches.jar")
    destinationDirectory.set(layout.buildDirectory.dir("dist-staging"))
    from(patchedMcSourceSet.output)
}
tasks.register<Copy>("dist") {
    group = "lattice"
    description = "Assemble a runnable Lattice server directory in build/dist/lattice-server."
    val out = layout.buildDirectory.dir("dist/lattice-server")
    // provider {} (not tasks.named(...).map) so dist doesn't depend on — and start — runServer.
    val runCp = provider { tasks.getByName<JavaExec>("runServer").classpath }
    into(out)
    from(patchesJar) { into("patches") }
    from(tasks.jar) { into("lib") }
    from(runCp.map { cp -> cp.filter { it.isFile && it.name.endsWith(".jar") } }) { into("lib") }
    from("dist") {
        // Keep a lattice.properties the user has edited.
        exclude { it.name == "lattice.properties" && out.get().file("lattice.properties").asFile.exists() }
        filesMatching("start.sh") { permissions { unix("rwxr-xr-x") } }
    }
    doFirst {
        delete(out.get().dir("lib"), out.get().dir("patches"))
    }
    doLast {
        out.get().dir("mods").asFile.mkdirs()
        logger.lifecycle("[Lattice] server ready: ${out.get().asFile} — run ./start.sh (accept eula.txt on first run)")
    }
}

// ── M5 live benchmark ──────────────────────────────────────────────────────────
// ./gradlew liveBench [-PbenchCores=1,2,4,8] [-PbenchTicks=300] [-Dlattice.benchMobs=2000] ...
// Runs the real server tick loop (live path) once per core count on the bench fixture with the
// `swarm` mod (expensive per-mob steering system) and all item carves on, prints average MSPT,
// Lattice's share and the parallel step, and FAILS unless every core count produced the same
// per-tick world hash sequence.
val swarmModJar = testModJar("swarm", "mods-swarm")
tasks.register("liveBench") {
    group = "lattice"
    description = "M5: live MSPT vs scheduler cores on a mob-heavy fixture; asserts identical hashes."
    dependsOn(patchedMcSourceSet.compileJavaTaskName, "classes", swarmModJar)
    doLast {
        val cores = ((project.findProperty("benchCores") as String?) ?: "1,2,4,8").split(",").map { it.trim().toInt() }
        val ticks = (project.findProperty("benchTicks") as String?) ?: "300"
        val gradlew = File(project.rootDir, "gradlew").absolutePath
        // -PbenchNoMods: no mods (measures vanilla content alone, e.g. with -Dlattice.parallelMobs).
        val modsDir = layout.buildDirectory.dir(if (project.hasProperty("benchNoMods")) "mods-empty" else "mods-swarm")
            .get().asFile.also { it.mkdirs() }.absolutePath
        val outDir = layout.buildDirectory.dir("liveBench").get().asFile.also { it.mkdirs() }
        val passThrough = System.getProperties().stringPropertyNames().filter { it.startsWith("lattice.") }
            .sorted().map { "-D$it=${System.getProperty(it)}" }
        val rows = mutableListOf<Pair<Int, String>>()
        var reference: List<String>? = null
        for ((idx, n) in cores.withIndex()) {
            logger.lifecycle("[liveBench] ▶ schedCores=$n …")
            // -PbenchVanilla: no carves (with -PbenchNoMods and parallelMobs off this is the vanilla baseline).
            val carves = if (project.hasProperty("benchVanilla")) emptyList() else listOf("-PlatticeMoveCarve",
                "-PlatticeAgeCarve", "-PlatticePickupCarve", "-PlatticeFireCarve", "-PlatticeHealthCarve")
            val cmd = listOf(gradlew, "--no-daemon", "runServer", "-PlatticeTickLimit=$ticks") + carves + listOf(
                "-Dlattice.benchScenario=true", "-Dlattice.modsDir=$modsDir", "-Dlattice.schedCores=$n") + passThrough
            val proc = ProcessBuilder(cmd).directory(project.rootDir).redirectErrorStream(true).start()
            val log = StringBuilder()
            val hashes = mutableListOf<String>()
            var report = "(no report)"
            proc.inputStream.bufferedReader().forEachLine { line ->
                log.appendLine(line)
                if ("[Lattice] tick=" in line && "hash=" in line) hashes.add(line.substringAfter("[Lattice] ").trim())
                if ("[Lattice] bench ticks=" in line) report = line.substringAfter("[Lattice] bench ").trim()
                if ("[Lattice] sanity " in line) report += " | " + line.substringAfter("[Lattice] sanity ").trim()
            }
            val exitCode = proc.waitFor()
            File(outDir, "cores-$n.log").writeText(log.toString())
            File(outDir, "run-$idx.log").writeText(log.toString()) // repeated core counts (1,1,1) keep each run
            check(exitCode == 0) { "[liveBench] schedCores=$n exited $exitCode — see $outDir/run-$idx.log" }
            check(hashes.size == ticks.toInt()) { "[liveBench] schedCores=$n produced ${hashes.size}/$ticks hashes — see ${outDir}/cores-$n.log" }
            val stuck = Regex("stuck=(\\d+)").find(report)?.groupValues?.get(1)?.toInt() ?: 0
            // benchMixed+benchVaried puts wide mobs (horses, golems, camels) beside the 1-block features,
            // and vanilla itself leaves ~24 of them in walls there — the hash comparison still covers them.
            check(stuck == 0 || (System.getProperty("lattice.benchMixed") != null && System.getProperty("lattice.benchVaried") != null)) { "[liveBench] FAIL: schedCores=$n left $stuck mobs suffocating in blocks" }
            val ref = reference
            if (ref == null) reference = hashes
            else {
                val i = ref.indices.firstOrNull { ref[it] != hashes[it] }
                check(i == null) { "[liveBench] FAIL: schedCores=$n diverges from schedCores=${cores[0]} at ${hashes[i!!]} (ref ${ref[i]})" }
            }
            rows.add(n to report)
            logger.lifecycle("[liveBench]   $report")
        }
        logger.lifecycle("[liveBench] PASS — ${cores.size} core counts, $ticks ticks each, identical hash sequences (final ${reference!!.last()})")
        logger.lifecycle("[liveBench] cores | " + rows.joinToString("\n[liveBench]       | ") { (n, r) -> "$n: $r" })
    }
}

val licenseFiles = files("LICENSE", "COPYING", "COPYING.LESSER")
tasks.withType<Jar>().configureEach {
    exclude("**/.claude-flow/**", "**/.claude/**", "**/*.db", "**/*.log")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(licenseFiles) { into("META-INF") }
}

tasks.register<Zip>("sourceRelease") {
    group = "distribution"
    description = "Package Lattice sources, patches and build tools without generated Minecraft files."
    archiveFileName.set("lattice-$version-source.zip")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    exclude("**/.claude-flow/**", "**/.claude/**", "**/*.db", "**/*.log")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    into("lattice-$version") {
        // Preserve author credit without bundling personal email addresses or session links.
        filesMatching("patches/server/*.patch") {
            filteringCharset = "UTF-8"
            filter { line: String ->
                if (line.startsWith("From: ")) line.substringBefore("<") + "<author@lattice.invalid>"
                else line
            }
        }
        from(projectDir) {
            include("LICENSE", "COPYING", "COPYING.LESSER", "RELEASE.md", "README.md",
                "HANDOFF.md", "DECISIONS.md", "KOTLIN_MODDING.md", "lattice-design.md",
                ".gitignore", ".github/workflows/server.yml", "build.gradle.kts", "settings.gradle.kts",
                "gradle.properties", "gradlew", "gradlew.bat", "gradle/wrapper/**",
                "src/**", "patches/server/*.patch", "dist/start.sh", "dist/lattice.properties",
                "scripts/*.sh", "examples/regen-mod/src/**", "examples/regen-mod/*.gradle.kts",
                "docs/poc/**", "tools/plot_poc.py")
            filesMatching(listOf("gradlew", "scripts/*.sh", "dist/start.sh")) {
                permissions { unix("rwxr-xr-x") }
            }
        }
    }
}
