package mcp.tools;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.codechicken.diffpatch.cli.CliOperation;
import io.codechicken.diffpatch.cli.PatchOperation;
import io.codechicken.diffpatch.util.Input;
import io.codechicken.diffpatch.util.LogLevel;
import io.codechicken.diffpatch.util.Output;
import io.codechicken.diffpatch.util.PatchMode;
import io.codechicken.diffpatch.util.archiver.ArchiveFormat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class McpSetupPipeline {
    private static final String MOJANG_MANIFEST_URL = "https://launchermeta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String FORGE_MAVEN = "https://maven.minecraftforge.net/";
    private static final Gson GSON = new Gson();

    private final Path projectDir;
    private final String mcVersion;
    private final String mcpVersion;
    private final Path localRepo;
    private final Path mcpDir;
    private final Path cacheDir;
    private final Path workDir;
    private final HttpClient http;

    public McpSetupPipeline(Path projectDir, String mcVersion, String mcpVersion, Path localRepo) {
        this.projectDir = projectDir;
        this.mcVersion = mcVersion;
        this.mcpVersion = mcpVersion;
        this.localRepo = localRepo;
        this.mcpDir = projectDir.resolve(".mcp");
        this.cacheDir = mcpDir.resolve("cache");
        this.workDir = mcpDir.resolve("work");
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(30))
                .build();
    }

    public void runSetup() throws Exception {
        System.out.println("=== MCP-Reborn Maven Setup (Minecraft " + mcVersion + ", MCP " + mcpVersion + ") ===");
        Files.createDirectories(cacheDir);
        Files.createDirectories(workDir);
        Files.createDirectories(projectDir.resolve("run"));
        Files.createDirectories(projectDir.resolve("runserver"));

        // 1. Download mcp_config zip
        String mcpCoord = mcVersion + "-" + mcpVersion;
        Path mcpConfigZip = cacheDir.resolve("mcp_config-" + mcpCoord + ".zip");
        downloadFile(
                FORGE_MAVEN + "de/oceanlabs/mcp/mcp_config/" + mcpCoord + "/mcp_config-" + mcpCoord + ".zip",
                mcpConfigZip,
                null
        );

        JsonObject mcpConfig;
        Set<String> classWhitelist;
        try (ZipFile zf = new ZipFile(mcpConfigZip.toFile())) {
            mcpConfig = GSON.fromJson(readZipText(zf, "config.json"), JsonObject.class);
            String mappingsEntry = mcpConfig.getAsJsonObject("data").get("mappings").getAsString();
            classWhitelist = parseClassWhitelist(zf, mappingsEntry);
        }
        System.out.println("[MCP] Loaded mcp_config (spec " + mcpConfig.get("spec").getAsInt()
                + ", whitelist classes: " + classWhitelist.size() + ")");

        // 2. Download version manifest & version.json
        Path manifestFile = cacheDir.resolve("version_manifest_v2.json");
        downloadFile(MOJANG_MANIFEST_URL, manifestFile, null);
        JsonObject manifest = GSON.fromJson(Files.readString(manifestFile), JsonObject.class);

        String versionUrl = null;
        String versionSha1 = null;
        for (JsonElement elem : manifest.getAsJsonArray("versions")) {
            JsonObject obj = elem.getAsJsonObject();
            if (mcVersion.equals(obj.get("id").getAsString())) {
                versionUrl = obj.get("url").getAsString();
                versionSha1 = obj.has("sha1") ? obj.get("sha1").getAsString() : null;
                break;
            }
        }
        if (versionUrl == null) {
            throw new IllegalStateException("Minecraft version " + mcVersion + " not found in Mojang manifest!");
        }

        Path versionJsonFile = mcpDir.resolve("version.json");
        downloadFile(versionUrl, versionJsonFile, versionSha1);
        JsonObject versionJson = GSON.fromJson(Files.readString(versionJsonFile), JsonObject.class);

        // 3. Download client.jar and server.jar
        JsonObject downloads = versionJson.getAsJsonObject("downloads");
        JsonObject clientDl = downloads.getAsJsonObject("client");
        JsonObject serverDl = downloads.getAsJsonObject("server");

        Path clientJar = cacheDir.resolve("client-" + mcVersion + ".jar");
        Path serverJar = cacheDir.resolve("server-" + mcVersion + ".jar");
        downloadFile(clientDl.get("url").getAsString(), clientJar, clientDl.get("sha1").getAsString());
        downloadFile(serverDl.get("url").getAsString(), serverJar, serverDl.get("sha1").getAsString());

        // 4. Download MCP tool jars from config.json functions
        JsonObject functions = mcpConfig.getAsJsonObject("functions");
        Path installerToolsJar = downloadMavenTool(functions.getAsJsonObject("bundleExtractJar"));
        Path mergeToolJar = downloadMavenTool(functions.getAsJsonObject("merge"));
        Path vineflowerJar = downloadMavenTool(functions.getAsJsonObject("decompile"));

        // 5. Extract server jar from bundler
        Path extractedServerJar = workDir.resolve("server-extracted.jar");
        if (!Files.exists(extractedServerJar)) {
            System.out.println("[MCP] Extracting bundled server jar...");
            runJavaTool(installerToolsJar, List.of(), List.of(
                    "--task", "bundler_extract",
                    "--input", serverJar.toString(),
                    "--output", extractedServerJar.toString(),
                    "--jar-only"
            ));
        }

        // 6. Strip client & server jars + build client-extra.jar
        Path stripClientJar = workDir.resolve("client-stripped.jar");
        Path stripServerJar = workDir.resolve("server-stripped.jar");
        Path clientExtraJar = mcpDir.resolve("client-extra.jar");
        System.out.println("[MCP] Stripping client and server jars & creating client-extra.jar...");
        stripJar(clientJar, stripClientJar, clientExtraJar, classWhitelist);
        stripJar(extractedServerJar, stripServerJar, null, classWhitelist);

        // Install client-extra.jar into active Maven local repository
        installClientExtraToLocalRepo(clientExtraJar);

        // 7. Merge client & server jars
        Path mergedJar = workDir.resolve("merged.jar");
        if (!Files.exists(mergedJar)) {
            System.out.println("[MCP] Merging client and server jars...");
            runJavaTool(mergeToolJar, List.of(), List.of(
                    "--client", stripClientJar.toString(),
                    "--server", stripServerJar.toString(),
                    "--ann", mcVersion,
                    "--output", mergedJar.toString(),
                    "--inject", "false",
                    "--keep-data"
            ));
        }

        // 8. Build libraries.cfg for Vineflower
        Path librariesCfg = workDir.resolve("libraries.cfg");
        buildLibrariesConfig(versionJson, mcpConfig, librariesCfg);

        // 9. Decompile merged.jar with Vineflower
        Path decompiledJar = workDir.resolve("decompiled.jar");
        if (!Files.exists(decompiledJar)) {
            System.out.println("[MCP] Decompiling Minecraft " + mcVersion + " with Vineflower (this may take a few minutes)...");
            runJavaTool(vineflowerJar, List.of("-Xmx6g"), List.of(
                    "--decompile-inner",
                    "--remove-bridge",
                    "--decompile-generics",
                    "--ascii-strings",
                    "--remove-synthetic",
                    "--include-classpath",
                    "--ignore-invalid-bytecode",
                    "--bytecode-source-mapping",
                    "--dump-code-lines",
                    "--indent-string=    ",
                    "--log-level=WARN",
                    "-cfg", librariesCfg.toString(),
                    mergedJar.toString(),
                    decompiledJar.toString()
            ));
        } else {
            System.out.println("[MCP] Reusing cached decompiled.jar");
        }

        // 10. Apply MCPConfig patches/joined/
        Path patchedJar = workDir.resolve("patched.jar");
        Path rejectsJar = workDir.resolve("rejects.jar");
        System.out.println("[MCP] Applying MCPConfig patches...");
        CliOperation.Result<PatchOperation.PatchesSummary> patchResult = PatchOperation.builder()
                .logTo(System.out)
                .level(LogLevel.WARN)
                .baseInput(Input.MultiInput.archive(ArchiveFormat.ZIP, decompiledJar))
                .patchesInput(Input.MultiInput.archive(ArchiveFormat.ZIP, mcpConfigZip))
                .patchesPrefix("patches/joined")
                .patchedOutput(Output.MultiOutput.archive(ArchiveFormat.ZIP, patchedJar))
                .rejectsOutput(Output.MultiOutput.archive(ArchiveFormat.ZIP, rejectsJar))
                .aPrefix("a/")
                .bPrefix("b/")
                .mode(PatchMode.OFFSET)
                .summary(true)
                .build()
                .operate();
        if (patchResult.exit != 0) {
            throw new IllegalStateException("Patching failed with exit code " + patchResult.exit + "! See " + rejectsJar);
        }

        // 11. Extract patched sources to src/main/java
        Path srcMainJava = projectDir.resolve("src").resolve("main").resolve("java");
        System.out.println("[MCP] Extracting patched sources to " + srcMainJava + "...");
        extractSources(patchedJar, srcMainJava);

        // 12. Generate mcp.client.Start helper class
        String assetIndexId = versionJson.getAsJsonObject("assetIndex").get("id").getAsString();
        generateStartClass(srcMainJava, assetIndexId);

        // 13. Download and copy assets into run/assets
        new AssetDownloader(projectDir, mcVersion).downloadAndCopyAssets(versionJson);

        System.out.println("=== MCP-Reborn Maven Setup Complete! ===");
        System.out.println("Next steps:");
        System.out.println("  Compile:     mvn compile");
        System.out.println("  Run client:  mvn process-classes -Prunclient");
        System.out.println("  Run server:  mvn process-classes -Prunserver");
    }

    private Path downloadMavenTool(JsonObject func) throws Exception {
        String versionCoord = func.get("version").getAsString();
        String repo = func.has("repo") ? func.get("repo").getAsString() : FORGE_MAVEN;
        if (!repo.endsWith("/")) repo += "/";

        String[] parts = versionCoord.split(":");
        String groupPath = parts[0].replace('.', '/');
        String artifact = parts[1];
        String version = parts[2];
        String classifier = parts.length > 3 ? "-" + parts[3] : "";
        String fileName = artifact + "-" + version + classifier + ".jar";
        String url = repo + groupPath + "/" + artifact + "/" + version + "/" + fileName;

        Path target = cacheDir.resolve("tools").resolve(fileName);
        downloadFile(url, target, null);
        return target;
    }

    private void buildLibrariesConfig(JsonObject versionJson, JsonObject mcpConfig, Path cfgPath) throws Exception {
        List<String> lines = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        Path libsCache = cacheDir.resolve("libraries");
        Files.createDirectories(libsCache);

        // Libraries from version.json
        for (JsonElement elem : versionJson.getAsJsonArray("libraries")) {
            JsonObject lib = elem.getAsJsonObject();
            JsonObject downloads = lib.getAsJsonObject("downloads");
            if (downloads == null || !downloads.has("artifact")) continue;
            JsonObject artifact = downloads.getAsJsonObject("artifact");
            String path = artifact.get("path").getAsString();
            String url = artifact.get("url").getAsString();
            String sha1 = artifact.has("sha1") ? artifact.get("sha1").getAsString() : null;

            if (path.contains("natives-")) continue; // Vineflower doesn't need native DLL/SO jars
            if (!seen.add(path)) continue;

            Path jarPath = resolveOrDownloadLib(path, url, sha1, libsCache);
            lines.add("-e=" + jarPath.toAbsolutePath());
        }

        // Extra libraries from mcp_config libraries.joined
        JsonArray joinedLibs = mcpConfig.getAsJsonObject("libraries").getAsJsonArray("joined");
        for (JsonElement elem : joinedLibs) {
            String coord = elem.getAsString();
            String[] parts = coord.split(":");
            String relPath = parts[0].replace('.', '/') + "/" + parts[1] + "/" + parts[2] + "/" + parts[1] + "-" + parts[2] + ".jar";
            if (!seen.add(relPath)) continue;

            Path m2Path = localRepo.resolve(relPath);
            if (Files.exists(m2Path)) {
                lines.add("-e=" + m2Path.toAbsolutePath());
            } else {
                Path cached = libsCache.resolve(relPath);
                try {
                    downloadFile(FORGE_MAVEN + relPath, cached, null);
                } catch (Exception e) {
                    downloadFile("https://repo.maven.apache.org/maven2/" + relPath, cached, null);
                }
                lines.add("-e=" + cached.toAbsolutePath());
            }
        }

        Files.write(cfgPath, lines, StandardCharsets.UTF_8);
    }

    private Path resolveOrDownloadLib(String relPath, String url, String sha1, Path libsCache) throws Exception {
        Path m2Path = localRepo.resolve(relPath);
        if (Files.exists(m2Path)) {
            return m2Path;
        }
        Path cached = libsCache.resolve(relPath);
        downloadFile(url, cached, sha1);
        return cached;
    }

    private void stripJar(Path inputJar, Path outputClassesJar, Path outputExtraJar, Set<String> whitelist) throws IOException {
        try (JarFile in = new JarFile(inputJar.toFile());
             JarOutputStream classesOut = new JarOutputStream(Files.newOutputStream(outputClassesJar));
             JarOutputStream extraOut = outputExtraJar != null ? new JarOutputStream(Files.newOutputStream(outputExtraJar)) : null) {
            Enumeration<JarEntry> entries = in.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (name.endsWith(".class")) {
                    String className = name.substring(0, name.length() - 6);
                    if (whitelist.contains(className)) {
                        copyJarEntry(in, entry, classesOut);
                    }
                } else if (extraOut != null) {
                    if (name.equals("META-INF/MANIFEST.MF")
                            || name.startsWith("META-INF/") && (name.endsWith(".SF") || name.endsWith(".DSA") || name.endsWith(".RSA") || name.endsWith(".EC"))) {
                        continue;
                    }
                    copyJarEntry(in, entry, extraOut);
                }
            }
        }
    }

    private static void copyJarEntry(JarFile in, JarEntry entry, JarOutputStream out) throws IOException {
        JarEntry copy = new JarEntry(entry.getName());
        copy.setTime(entry.getTime());
        out.putNextEntry(copy);
        try (InputStream is = in.getInputStream(entry)) {
            is.transferTo(out);
        }
        out.closeEntry();
    }

    private void installClientExtraToLocalRepo(Path clientExtraJar) throws IOException {
        Path artifactDir = localRepo.resolve("net").resolve("minecraft").resolve("client-extra").resolve(mcVersion);
        Files.createDirectories(artifactDir);

        Path targetJar = artifactDir.resolve("client-extra-" + mcVersion + ".jar");
        Files.copy(clientExtraJar, targetJar, StandardCopyOption.REPLACE_EXISTING);

        String pomXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>net.minecraft</groupId>
                    <artifactId>client-extra</artifactId>
                    <version>%s</version>
                    <packaging>jar</packaging>
                </project>
                """.formatted(mcVersion);
        Files.writeString(artifactDir.resolve("client-extra-" + mcVersion + ".pom"), pomXml, StandardCharsets.UTF_8);
        System.out.println("[MCP] Installed net.minecraft:client-extra:" + mcVersion + " to " + artifactDir);
    }

    private void extractSources(Path patchedJar, Path targetDir) throws IOException {
        Files.createDirectories(targetDir);
        int count = 0;
        try (ZipFile zf = new ZipFile(patchedJar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().endsWith(".java")) continue;
                Path outFile = targetDir.resolve(entry.getName()).normalize();
                if (!outFile.startsWith(targetDir)) {
                    throw new IOException("Unsafe zip entry: " + entry.getName());
                }
                Files.createDirectories(outFile.getParent());
                try (InputStream is = zf.getInputStream(entry)) {
                    Files.copy(is, outFile, StandardCopyOption.REPLACE_EXISTING);
                }
                count++;
            }
        }
        System.out.println("[MCP] Extracted " + count + " Java source files.");
    }

    private void generateStartClass(Path srcMainJava, String assetIndexId) throws IOException {
        Path startFile = srcMainJava.resolve("mcp").resolve("client").resolve("Start.java");
        Files.createDirectories(startFile.getParent());
        String code = """
                package mcp.client;

                import java.util.Arrays;
                import net.minecraft.client.main.Main;

                public class Start {
                    public static void main(String[] args) {
                        Main.main(concat(new String[]{
                                "--version", "%s",
                                "--accessToken", "0",
                                "--assetsDir", "assets",
                                "--assetIndex", "%s"
                        }, args));
                    }

                    private static <T> T[] concat(T[] first, T[] second) {
                        T[] result = Arrays.copyOf(first, first.length + second.length);
                        System.arraycopy(second, 0, result, first.length, second.length);
                        return result;
                    }
                }
                """.formatted(mcVersion, assetIndexId);
        Files.writeString(startFile, code, StandardCharsets.UTF_8);
    }

    private Set<String> parseClassWhitelist(ZipFile zf, String entryName) throws IOException {
        Set<String> classes = new HashSet<>();
        ZipEntry entry = zf.getEntry(entryName);
        if (entry == null) {
            throw new IOException("Missing mappings entry in mcp_config: " + entryName);
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(zf.getInputStream(entry), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || line.startsWith("\t") || line.startsWith(" ")) continue;
                String[] parts = line.split(" ");
                if (parts.length >= 1) {
                    classes.add(parts[0]);
                }
            }
        }
        return classes;
    }

    private static String readZipText(ZipFile zf, String entryName) throws IOException {
        ZipEntry entry = zf.getEntry(entryName);
        if (entry == null) throw new IOException("Missing zip entry: " + entryName);
        try (InputStream is = zf.getInputStream(entry)) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void runJavaTool(Path jar, List<String> jvmArgs, List<String> toolArgs) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java").toString();

        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.addAll(jvmArgs);
        cmd.add("-jar");
        cmd.add(jar.toString());
        cmd.addAll(toolArgs);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.inheritIO();
        Process proc = pb.start();
        int exit = proc.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("Tool " + jar.getFileName() + " exited with code " + exit);
        }
    }

    private void downloadFile(String url, Path target, String expectedSha1) throws Exception {
        if (Files.exists(target)) {
            if (expectedSha1 == null || sha1(target).equalsIgnoreCase(expectedSha1)) {
                return;
            }
        }
        Files.createDirectories(target.getParent());
        System.out.println("[MCP] Downloading " + url);
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(5))
                .GET()
                .build();
        Path tmp = target.resolveSibling(target.getFileName() + ".part");
        HttpResponse<Path> resp = http.send(req, HttpResponse.BodyHandlers.ofFile(tmp));
        if (resp.statusCode() != 200) {
            Files.deleteIfExists(tmp);
            throw new IOException("Failed to download " + url + " (HTTP " + resp.statusCode() + ")");
        }
        if (expectedSha1 != null && !sha1(tmp).equalsIgnoreCase(expectedSha1)) {
            Files.deleteIfExists(tmp);
            throw new IOException("SHA-1 mismatch for " + url);
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    static String sha1(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        try (InputStream is = Files.newInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
