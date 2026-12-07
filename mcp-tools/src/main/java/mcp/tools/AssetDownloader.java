package mcp.tools;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

public final class AssetDownloader {
    private static final String MOJANG_MANIFEST_URL = "https://launchermeta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String RESOURCES_BASE_URL = "https://resources.download.minecraft.net/";
    private static final Gson GSON = new Gson();

    private final Path projectDir;
    private final String mcVersion;
    private final HttpClient http;

    public AssetDownloader(Path projectDir, String mcVersion) {
        this.projectDir = projectDir;
        this.mcVersion = mcVersion;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(30))
                .build();
    }

    public void downloadAndCopyAssets() throws Exception {
        Path versionJsonFile = projectDir.resolve(".mcp").resolve("version.json");
        JsonObject versionJson;
        if (Files.exists(versionJsonFile)) {
            versionJson = GSON.fromJson(Files.readString(versionJsonFile), JsonObject.class);
        } else {
            HttpRequest manifestReq = HttpRequest.newBuilder(URI.create(MOJANG_MANIFEST_URL)).GET().build();
            String manifestStr = http.send(manifestReq, HttpResponse.BodyHandlers.ofString()).body();
            JsonObject manifest = GSON.fromJson(manifestStr, JsonObject.class);
            String versionUrl = null;
            for (JsonElement elem : manifest.getAsJsonArray("versions")) {
                JsonObject obj = elem.getAsJsonObject();
                if (mcVersion.equals(obj.get("id").getAsString())) {
                    versionUrl = obj.get("url").getAsString();
                    break;
                }
            }
            if (versionUrl == null) {
                throw new IllegalStateException("Minecraft version " + mcVersion + " not found in manifest");
            }
            String vStr = http.send(HttpRequest.newBuilder(URI.create(versionUrl)).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            Files.createDirectories(versionJsonFile.getParent());
            Files.writeString(versionJsonFile, vStr);
            versionJson = GSON.fromJson(vStr, JsonObject.class);
        }
        downloadAndCopyAssets(versionJson);
    }

    public void downloadAndCopyAssets(JsonObject versionJson) throws Exception {
        JsonObject assetIndex = versionJson.getAsJsonObject("assetIndex");
        String indexId = assetIndex.get("id").getAsString();
        String indexUrl = assetIndex.get("url").getAsString();
        String indexSha1 = assetIndex.get("sha1").getAsString();

        Path assetsDir = projectDir.resolve("run").resolve("assets");
        Path indexesDir = assetsDir.resolve("indexes");
        Path objectsDir = assetsDir.resolve("objects");
        Files.createDirectories(indexesDir);
        Files.createDirectories(objectsDir);

        Path indexFile = indexesDir.resolve(indexId + ".json");
        downloadWithSha1(indexUrl, indexFile, indexSha1);

        JsonObject indexJson = GSON.fromJson(Files.readString(indexFile), JsonObject.class);
        JsonObject objects = indexJson.getAsJsonObject("objects");

        List<String> hashes = new ArrayList<>();
        for (Map.Entry<String, JsonElement> entry : objects.entrySet()) {
            hashes.add(entry.getValue().getAsJsonObject().get("hash").getAsString());
        }
        // Deduplicate hashes
        List<String> uniqueHashes = hashes.stream().distinct().toList();
        int total = uniqueHashes.size();
        System.out.println("[MCP] Syncing " + total + " asset objects into " + assetsDir + "...");

        AtomicInteger completed = new AtomicInteger();
        AtomicInteger downloaded = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Callable<Void>> tasks = new ArrayList<>(total);
            for (String hash : uniqueHashes) {
                tasks.add(() -> {
                    String prefix = hash.substring(0, 2);
                    Path target = objectsDir.resolve(prefix).resolve(hash);
                    if (!Files.exists(target) || !McpSetupPipeline.sha1(target).equalsIgnoreCase(hash)) {
                        downloadWithSha1(RESOURCES_BASE_URL + prefix + "/" + hash, target, hash);
                        downloaded.incrementAndGet();
                    }
                    int done = completed.incrementAndGet();
                    if (done % 500 == 0 || done == total) {
                        System.out.println("[MCP] Assets progress: " + done + "/" + total + " (downloaded " + downloaded.get() + ")");
                    }
                    return null;
                });
            }
            List<Future<Void>> futures = pool.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdown();
        }
        System.out.println("[MCP] Assets ready in " + assetsDir);
    }

    private void downloadWithSha1(String url, Path target, String expectedSha1) throws Exception {
        if (Files.exists(target) && McpSetupPipeline.sha1(target).equalsIgnoreCase(expectedSha1)) {
            return;
        }
        Files.createDirectories(target.getParent());
        Exception lastErr = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(60))
                        .GET()
                        .build();
                Path tmp = target.resolveSibling(target.getFileName() + ".part");
                HttpResponse<Path> resp = http.send(req, HttpResponse.BodyHandlers.ofFile(tmp));
                if (resp.statusCode() != 200) {
                    Files.deleteIfExists(tmp);
                    throw new IOException("HTTP " + resp.statusCode() + " for " + url);
                }
                if (expectedSha1 != null && !McpSetupPipeline.sha1(tmp).equalsIgnoreCase(expectedSha1)) {
                    Files.deleteIfExists(tmp);
                    throw new IOException("SHA-1 mismatch for " + url);
                }
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (Exception e) {
                lastErr = e;
            }
        }
        throw new IOException("Failed to download " + url + " after 3 attempts", lastErr);
    }
}
