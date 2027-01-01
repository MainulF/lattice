# Lattice 0.1.0 dedicated server

Build on Linux with JDK 26, Git and Bash. The first build needs network
access to fetch Gradle, dependencies and Minecraft Java 26.1. Use a fresh
directory. Applying patches replaces the generated work/server tree.

```sh
./gradlew applyPatches
scripts/check-server.sh
cd build/dist/lattice-server
./start.sh
```

Read the Minecraft EULA before deciding whether to set `eula=true` in the
generated eula.txt. Start the server again if you accept. Use `/lattice`
in a vanilla 26.1 client or `lattice` at the console to inspect the server.
Use `stop` before changing mods or backing up the world.

## Try the example

With the server stopped, from the project root run

```sh
cp examples/regen-mod/build/libs/regen-mod.jar build/dist/lattice-server/mods/
build/dist/lattice-server/start.sh
```

The mod adds slow regeneration for non-hostile mobs. Run `regen` at the
console. The server reports entity and region counts. Only install trusted
mods, which execute in the server JVM with the server's permissions.

## Build a mod

Run `./gradlew publishToMavenLocal` in the project root. Use
`examples/regen-mod` as a standalone project and declare the compile-only
dependency `io.github.mainulf.lattice:lattice-api:0.1.0`. Give your mod a
unique ID and edit `src/main/resources/lattice.mod.properties` to name your
entrypoint. See README.md for the Java API and KOTLIN_MODDING.md for Kotlin.
Build from the root with `./gradlew -p examples/regen-mod build`.

## Operational limits

* Parallel mob movement changes vanilla ordering. Set `parallelMobs=false`
  in lattice.properties for vanilla ordering.
* Leave experimental item systems disabled in regular worlds. Flat column
  heights do not represent every collision shape or damage interaction.
* Use a vanilla client. This release does not load client mods or Fabric or
  Forge jars. Custom mod components are in-memory and reset on restart.
* The source archive and Lattice API contain no Minecraft binaries.
  Keep the locally assembled server and patched classes on your machine.

## Release verification

The release passed 246 unit tests, 49 replay and benchmark checks including the
expected failures, and a packaged server smoke test. The smoke test loaded
`regen-mod`, ran both console commands and completed 30 live ticks. The
source ZIP and API JAR matched byte for byte after building from the ZIP.

## Verify a build

`scripts/check-server.sh` tests the engine, builds the local distribution,
checks launcher help and builds the example against a private Maven directory.
For live checks, first review the separate development server EULA under
`run/runServer` after running `./gradlew runServer`. Once accepted there,
`scripts/smoke-server.sh` runs the packaged example for 30 ticks on loopback.
`scripts/gates.sh` runs the longer replay and performance suite.
