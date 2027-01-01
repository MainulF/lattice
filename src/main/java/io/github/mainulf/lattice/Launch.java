package io.github.mainulf.lattice;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Entry point of the distributable server ({@code ./gradlew dist}): reads {@code lattice.properties}
 * from the working directory into {@code lattice.*} system properties, then starts the Minecraft
 * server. Runs before any Lattice class reads its flags.
 *
 * <p>A {@code -Dlattice.<key>} on the command line wins over the file. {@code false} or an empty
 * value, in either, leaves a flag unset (flags are presence-checked). {@code 0} for {@code regions},
 * {@code schedCores} or {@code coordCores} means one per available CPU core.
 */
public final class Launch {
    private Launch() {}

    public static void main(String[] args) throws Exception {
        apply(Path.of("lattice.properties"));
        Class.forName("net.minecraft.server.Main").getMethod("main", String[].class).invoke(null, (Object) args);
    }

    static void apply(Path file) throws IOException {
        // A command-line -Dlattice.x=false (or empty) turns the flag off and still wins over the
        // file: drop it after the file pass, since a present "false" would read as on.
        java.util.List<String> off = System.getProperties().stringPropertyNames().stream()
            .filter(k -> k.startsWith("lattice.")).filter(k -> {
                String v = System.getProperty(k).trim();
                return v.isEmpty() || v.equalsIgnoreCase("false");
            }).toList();
        if (Files.isRegularFile(file)) {
            Properties p = new Properties();
            try (Reader r = Files.newBufferedReader(file)) { p.load(r); }
            for (String key : p.stringPropertyNames()) {
                String k = key.startsWith("lattice.") ? key : "lattice." + key;
                String v = p.getProperty(key).trim();
                if (System.getProperty(k) != null || v.isEmpty() || v.equalsIgnoreCase("false")) continue;
                System.setProperty(k, v);
            }
        }
        for (String k : off) System.clearProperty(k);
        for (String k : new String[] {"lattice.regions", "lattice.schedCores", "lattice.coordCores"}) {
            if ("0".equals(System.getProperty(k))) {
                System.setProperty(k, Integer.toString(Runtime.getRuntime().availableProcessors()));
            }
        }
        System.out.println("[Lattice] launch config: " + System.getProperties().stringPropertyNames().stream()
            .filter(k -> k.startsWith("lattice.")).sorted().map(k -> k + "=" + System.getProperty(k)).toList());
    }
}
