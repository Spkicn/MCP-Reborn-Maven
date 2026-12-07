package mcp.tools;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

public final class PackageTools {
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();

    public static void buildServerJar(Path projectDir, Path classesDir, Path serverDir) throws IOException {
        Path clientExtraJar = projectDir.resolve(".mcp").resolve("client-extra.jar");
        if (!Files.exists(clientExtraJar)) {
            throw new IllegalStateException("Missing " + clientExtraJar + ". Run `mvn validate -Psetup` first.");
        }

        Path libsDir = serverDir.resolve("libraries");
        Files.createDirectories(libsDir);

        List<String> classPathEntries;
        try (Stream<Path> s = Files.list(libsDir)) {
            classPathEntries = s.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.endsWith(".jar"))
                    .sorted()
                    .map(name -> "libraries/" + name)
                    .toList();
        }

        Manifest manifest = new Manifest();
        Attributes attrs = manifest.getMainAttributes();
        attrs.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attrs.put(Attributes.Name.MAIN_CLASS, "net.minecraft.server.Main");
        attrs.put(Attributes.Name.CLASS_PATH, String.join(" ", classPathEntries));

        Path outputJar = serverDir.resolve("server.jar");
        buildMergedJar(classesDir, clientExtraJar, outputJar, manifest);
        System.out.println("[MCP] Built runnable server jar at " + outputJar);
    }

    public static void installClient(Path projectDir, Path classesDir, String versionName, String mcDirArg) throws IOException {
        Path clientExtraJar = projectDir.resolve(".mcp").resolve("client-extra.jar");
        Path versionJsonSrc = projectDir.resolve(".mcp").resolve("version.json");
        if (!Files.exists(clientExtraJar) || !Files.exists(versionJsonSrc)) {
            throw new IllegalStateException("Missing .mcp artifacts. Run `mvn validate -Psetup` first.");
        }

        Path mcDir = resolveMinecraftDir(mcDirArg);
        Path versionDir = mcDir.resolve("versions").resolve(versionName);
        Files.createDirectories(versionDir);

        Path outputJar = versionDir.resolve(versionName + ".jar");
        buildMergedJar(classesDir, clientExtraJar, outputJar, null);

        JsonObject json = PRETTY_GSON.fromJson(Files.readString(versionJsonSrc, StandardCharsets.UTF_8), JsonObject.class);
        json.remove("downloads");
        json.addProperty("id", versionName);

        Path outputJson = versionDir.resolve(versionName + ".json");
        Files.writeString(outputJson, PRETTY_GSON.toJson(json), StandardCharsets.UTF_8);
        System.out.println("[MCP] Installed " + versionName + " into " + versionDir);
    }

    private static Path resolveMinecraftDir(String mcDirArg) {
        if (mcDirArg != null && !mcDirArg.isBlank()) {
            return Path.of(mcDirArg).toAbsolutePath().normalize();
        }
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String home = System.getProperty("user.home");
        if (os.contains("win")) {
            String appData = System.getenv("APPDATA");
            return Path.of(appData != null ? appData : home, ".minecraft");
        } else if (os.contains("mac")) {
            return Path.of(home, "Library", "Application Support", "minecraft");
        } else {
            return Path.of(home, ".minecraft");
        }
    }

    private static void buildMergedJar(Path classesDir, Path clientExtraJar, Path outputJar, Manifest manifest) throws IOException {
        Files.createDirectories(outputJar.getParent());
        Set<String> added = new HashSet<>();

        try (JarOutputStream out = manifest != null
                ? new JarOutputStream(Files.newOutputStream(outputJar), manifest)
                : new JarOutputStream(Files.newOutputStream(outputJar))) {

            if (manifest != null) {
                added.add("META-INF/MANIFEST.MF");
            }

            // 1. Add compiled classes & resources from target/classes
            if (Files.exists(classesDir)) {
                List<Path> files;
                try (Stream<Path> walk = Files.walk(classesDir)) {
                    files = walk.filter(Files::isRegularFile)
                            .sorted(Comparator.naturalOrder())
                            .toList();
                }
                for (Path file : files) {
                    String rel = classesDir.relativize(file).toString().replace('\\', '/');
                    if (added.add(rel)) {
                        out.putNextEntry(new JarEntry(rel));
                        Files.copy(file, out);
                        out.closeEntry();
                    }
                }
            }

            // 2. Add resources from client-extra.jar (excluding META-INF/**)
            try (JarFile extra = new JarFile(clientExtraJar.toFile())) {
                Enumeration<JarEntry> entries = extra.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;
                    String name = entry.getName();
                    if (name.startsWith("META-INF/")) continue;
                    if (added.add(name)) {
                        out.putNextEntry(new JarEntry(name));
                        try (InputStream is = extra.getInputStream(entry)) {
                            is.transferTo(out);
                        }
                        out.closeEntry();
                    }
                }
            }
        }
    }
}
