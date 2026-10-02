package io.github.mainulf.lattice.mod;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

/**
 * A mod's identity, read from {@code lattice.mod.properties} at the jar root:
 * <pre>
 * id=examplemod          # [a-z][a-z0-9_]*, the stable key for ordering and namespacing
 * version=1.0.0
 * entrypoint=com.example.ExampleMod
 * depends=othermod,third # optional, comma-separated mod ids
 * </pre>
 */
public record ModManifest(String id, String version, String entrypoint, List<String> depends, Path source) {

    public static final String FILE = "lattice.mod.properties";
    static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]*");

    public ModManifest {
        if (id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Bad mod id '" + id + "' in " + source + " (want " + ID + ")");
        }
        if (entrypoint == null || entrypoint.isBlank()) {
            throw new IllegalArgumentException("Mod '" + id + "' has no entrypoint (" + source + ")");
        }
        depends = List.copyOf(depends);
    }

    public static ModManifest read(Path jar) {
        try (JarFile jf = new JarFile(jar.toFile())) {
            var entry = jf.getEntry(FILE);
            if (entry == null) throw new IllegalArgumentException(jar + " has no " + FILE);
            Properties p = new Properties();
            try (InputStream in = jf.getInputStream(entry)) { p.load(in); }
            return of(p, jar);
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read mod jar " + jar, e);
        }
    }

    public static ModManifest of(Properties p, Path source) {
        String deps = p.getProperty("depends", "").trim();
        List<String> depends = deps.isEmpty() ? List.of()
            : Arrays.stream(deps.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        return new ModManifest(p.getProperty("id"), p.getProperty("version", "0"),
            p.getProperty("entrypoint"), depends, source);
    }
}
