// A standalone Lattice mod. Build the API first from the Lattice repo root:
//   ./gradlew publishToMavenLocal
// then here:  ../../gradlew build   →  build/libs/regen-mod.jar  (drop it into the server's mods/)
plugins {
    java
}

repositories {
    mavenLocal()      // io.github.mainulf.lattice:lattice-api
    mavenCentral()    // kotlin-stdlib (the API's mod interfaces are Kotlin)
}

dependencies {
    compileOnly("io.github.mainulf.lattice:lattice-api:0.1.0")
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(26) }
}

tasks.jar {
    archiveFileName.set("regen-mod.jar")
}
