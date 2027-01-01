package io.github.mainulf.lattice;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class LaunchTest {

    private static final String[] KEYS = {"lattice.launchTestA", "lattice.launchTestB", "lattice.launchTestC"};

    @AfterEach
    void clear() {
        for (String k : KEYS) System.clearProperty(k);
    }

    /**
     * Flags are presence-checked, so {@code -Dlattice.x=false} on the command line must unset the
     * flag — and win over the file — rather than leave a present "false" that reads as on.
     */
    @Test
    void commandLineFalseUnsetsFlag(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("lattice.properties");
        Files.writeString(file, "launchTestA=true\nlaunchTestB=true\n");
        System.setProperty("lattice.launchTestA", "false");
        System.setProperty("lattice.launchTestC", "");
        Launch.apply(file);
        assertNull(System.getProperty("lattice.launchTestA"), "-D false must win over the file and unset the flag");
        assertEquals("true", System.getProperty("lattice.launchTestB"));
        assertNull(System.getProperty("lattice.launchTestC"), "-D with an empty value must unset the flag");
    }

    /**
     * The shipped {@code dist/lattice.properties} must not enable any item carve: the item systems
     * are exact only on open ground (they model the column's surface height, not block collision,
     * and seed health/fire once then overwrite vanilla's damage). {@code -Dlattice.terrainScenario}
     * is the replayDiff fixture that shows the gap — it must pass before a carve ships on again.
     */
    @Test
    void distDefaultsLeaveItemCarvesOff() throws IOException {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(Path.of("dist/lattice.properties"))) { p.load(r); }
        for (String key : p.stringPropertyNames()) {
            if (!key.endsWith("Carved")) continue;
            String v = p.getProperty(key).trim();
            assertTrue(v.isEmpty() || v.equalsIgnoreCase("false"), key + "=" + v + " ships an inexact item carve");
        }
    }
}
