package mcp.tools;

import java.nio.file.Path;

public final class McpToolMain {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: McpToolMain <setup|copyAssets|serverJar|installClient> <args...>");
            System.exit(1);
        }

        String command = args[0];
        Path projectDir = Path.of(args[1]).toAbsolutePath().normalize();

        switch (command) {
            case "setup" -> {
                String mcVersion = args.length > 2 ? args[2] : "26.3";
                String mcpVersion = args.length > 3 ? args[3] : "20260918.230105";
                Path localRepo = args.length > 4 && !args[4].isBlank()
                        ? Path.of(args[4])
                        : Path.of(System.getProperty("user.home"), ".m2", "repository");
                new McpSetupPipeline(projectDir, mcVersion, mcpVersion, localRepo).runSetup();
            }
            case "copyAssets" -> {
                String mcVersion = args.length > 2 ? args[2] : "26.3";
                new AssetDownloader(projectDir, mcVersion).downloadAndCopyAssets();
            }
            case "serverJar" -> {
                Path classesDir = Path.of(args[2]).toAbsolutePath().normalize();
                Path serverDir = Path.of(args[3]).toAbsolutePath().normalize();
                PackageTools.buildServerJar(projectDir, classesDir, serverDir);
            }
            case "installClient" -> {
                Path classesDir = Path.of(args[2]).toAbsolutePath().normalize();
                String versionName = args.length > 3 && !args[3].isBlank() ? args[3] : "26.3-mcp";
                String mcDirArg = args.length > 4 ? args[4] : "";
                PackageTools.installClient(projectDir, classesDir, versionName, mcDirArg);
            }
            default -> {
                System.err.println("Unknown command: " + command);
                System.exit(1);
            }
        }
    }
}
