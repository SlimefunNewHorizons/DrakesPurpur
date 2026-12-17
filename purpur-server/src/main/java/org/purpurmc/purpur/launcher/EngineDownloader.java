package org.purpurmc.purpur.launcher;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Descarga e instala binarios oficiales de motores externos (Fabric, Forge, NeoForge, Purpur/Paper,
 * Arclight) y dependencias puente de Modo 7 (Sinytra Connector + Forgified Fabric API).
 */
public final class EngineDownloader {

    private static final String USER_AGENT = "DrakesPurpur-Launcher/26.2 (https://github.com/SlimefunNewHorizons/DrakesPurpur)";
    private static final Pattern XML_VERSION = Pattern.compile("<version>([^<]+)</version>");

    public record ModrinthFile(String url, String filename) {}

    public record DownloadResult(boolean ok, Path launchTarget, String message) {
        public static DownloadResult ok(Path target, String msg) {
            return new DownloadResult(true, target, msg);
        }

        public static DownloadResult fail(String msg) {
            return new DownloadResult(false, null, msg);
        }
    }

    private EngineDownloader() {}

    public static DownloadResult ensureEngine(Path baseDir, LauncherConfig cfg, CompatibilityMatrix.SupportPlan plan,
                                              Path engineDir, String javaBin) {
        if (cfg.customServerJar() != null && !cfg.customServerJar().isBlank()) {
            Path custom = Path.of(cfg.customServerJar());
            if (!custom.isAbsolute()) {
                custom = baseDir.resolve(custom).normalize();
            }
            if (Files.isRegularFile(custom)) {
                if (plan.usesConnector() && cfg.autoDownload()) {
                    ensureConnectorMods(baseDir, cfg);
                }
                return DownloadResult.ok(custom, "Usando custom-server-jar: " + custom);
            }
            return DownloadResult.fail("custom-server-jar no existe: " + custom);
        }

        try {
            Files.createDirectories(engineDir);
            Path existing = findInstalledLaunchTarget(engineDir);
            if (existing != null) {
                if (plan.usesConnector() && cfg.autoDownload()) {
                    ensureConnectorMods(baseDir, cfg);
                }
                return DownloadResult.ok(existing, "Motor ya instalado en " + existing);
            }
        } catch (IOException e) {
            return DownloadResult.fail("No se pudo inspeccionar " + engineDir + ": " + e.getMessage());
        }

        if (plan.level() == CompatibilityMatrix.SupportLevel.MANUAL_JAR_ONLY) {
            return DownloadResult.fail(plan.summary() + " requiere colocacion manual del JAR. "
                + plan.warningOrReason() + " Ruta sugerida en drakes-data/launcher.yml -> custom-server-jar.");
        }
        if (!cfg.autoDownload()) {
            return DownloadResult.fail("auto-download=false y no hay JAR instalado en " + engineDir
                + ". Activa auto-download o configura custom-server-jar.");
        }

        HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

        String mc = cfg.version().mcVersion();
        try {
            Path target = switch (plan.engine()) {
                case FABRIC -> installFabric(http, engineDir, mc);
                case FORGE -> installForge(http, engineDir, mc, javaBin);
                case NEOFORGE -> installNeoForge(http, engineDir, mc, javaBin);
                case PURPUR_OR_PAPER_EXTERNAL -> installPurpurOrPaper(http, engineDir, mc);
                case ARCLIGHT -> installArclight(http, engineDir, mc, cfg.primaryLoader());
                case CONNECTOR_FORGE_FABRIC -> {
                    Path t = installForge(http, engineDir, mc, javaBin);
                    ensureConnectorMods(http, baseDir, cfg);
                    yield t;
                }
                case CONNECTOR_NEOFORGE_FABRIC -> {
                    Path t = installNeoForge(http, engineDir, mc, javaBin);
                    ensureConnectorMods(http, baseDir, cfg);
                    yield t;
                }
                default -> null;
            };
            if (target == null) {
                return DownloadResult.fail("No se encontro descarga oficial automatica para " + plan.summary()
                    + ". Indica custom-server-jar en drakes-data/launcher.yml.");
            }
            return DownloadResult.ok(target, "Motor instalado en " + target);
        } catch (Exception e) {
            return DownloadResult.fail("Error descargando/instalando " + plan.summary() + ": " + e.getMessage()
                + ". Puedes colocar el JAR manualmente y configurar custom-server-jar.");
        }
    }

    static Path findInstalledLaunchTarget(Path engineDir) throws IOException {
        if (!Files.isDirectory(engineDir)) return null;
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String argsName = isWin ? "win_args.txt" : "unix_args.txt";

        Path libraries = engineDir.resolve("libraries");
        if (Files.isDirectory(libraries)) {
            try (Stream<Path> walk = Files.walk(libraries, 6)) {
                Path args = walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().equals(argsName))
                    .findFirst().orElse(null);
                if (args != null) {
                    if (areArgsLibrariesPresent(engineDir, args)) {
                        return args;
                    }
                    System.out.println("[DrakesLauncher] Instalacion incompleta detectada en " + engineDir
                        + " (faltan librerias de " + argsName + "); se completara automaticamente.");
                    return null;
                }
            }
        }
        Path serverJar = engineDir.resolve("server.jar");
        if (Files.isRegularFile(serverJar)) return serverJar;

        try (Stream<Path> files = Files.list(engineDir)) {
            return files.filter(p -> Files.isRegularFile(p))
                .filter(p -> {
                    String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                    return n.endsWith(".jar") && !n.endsWith("-installer.jar");
                })
                .findFirst().orElse(null);
        }
    }

    private static Path installFabric(HttpClient http, Path engineDir, String mc) throws Exception {
        String loaders = getString(http, "https://meta.fabricmc.net/v2/versions/loader");
        String installers = getString(http, "https://meta.fabricmc.net/v2/versions/installer");
        String loaderVer = pickFabricLoaderVersion(loaders);
        String installerVer = pickFabricInstallerVersion(installers);
        if (loaderVer == null || installerVer == null) return null;
        String url = "https://meta.fabricmc.net/v2/versions/loader/" + mc + "/" + loaderVer + "/" + installerVer + "/server/jar";
        Path out = engineDir.resolve("fabric-server-" + mc + "-" + loaderVer + ".jar");
        downloadFile(http, url, out);
        return out;
    }

    private static Path installForge(HttpClient http, Path engineDir, String mc, String javaBin) throws Exception {
        String promoJson = getString(http, "https://files.minecraftforge.net/net/minecraftforge/forge/promotions_slim.json");
        String build = pickForgeBuild(promoJson, mc);
        if (build == null) return null;
        String fullVer = mc + "-" + build;
        String url = "https://maven.minecraftforge.net/net/minecraftforge/forge/" + fullVer + "/forge-" + fullVer + "-installer.jar";
        Path installer = engineDir.resolve("forge-" + fullVer + "-installer.jar");
        downloadFile(http, url, installer);
        runInstaller(engineDir, javaBin, installer);
        return findInstalledLaunchTarget(engineDir);
    }

    private static Path installNeoForge(HttpClient http, Path engineDir, String mc, String javaBin) throws Exception {
        String xml = getString(http, "https://maven.neoforged.net/releases/net/neoforged/neoforge/maven-metadata.xml");
        String ver = pickNeoForgeVersion(xml, mc);
        if (ver == null) return null;
        String url = "https://maven.neoforged.net/releases/net/neoforged/neoforge/" + ver + "/neoforge-" + ver + "-installer.jar";
        Path installer = engineDir.resolve("neoforge-" + ver + "-installer.jar");
        downloadFile(http, url, installer);
        runInstaller(engineDir, javaBin, installer);
        return findInstalledLaunchTarget(engineDir);
    }

    private static Path installPurpurOrPaper(HttpClient http, Path engineDir, String mc) throws Exception {
        Path purpurOut = engineDir.resolve("purpur-" + mc + ".jar");
        try {
            downloadFile(http, "https://api.purpurmc.org/v2/purpur/" + mc + "/latest/download", purpurOut);
            return purpurOut;
        } catch (IOException ignored) {
            Files.deleteIfExists(purpurOut);
        }
        String paperMeta = getString(http, "https://api.papermc.io/v2/projects/paper/versions/" + mc);
        String paperUrl = pickPaperLatestJarUrl(paperMeta, mc);
        if (paperUrl == null) return null;
        Path paperOut = engineDir.resolve("paper-" + mc + ".jar");
        downloadFile(http, paperUrl, paperOut);
        return paperOut;
    }

    private static Path installArclight(HttpClient http, Path engineDir, String mc, ModLoader loader) throws Exception {
        String releases = getString(http, "https://api.github.com/repos/IzzelAliz/Arclight/releases?per_page=20");
        String url = pickArclightAssetUrl(releases, mc, loader);
        if (url == null) return null;
        String fn = url.substring(url.lastIndexOf('/') + 1);
        Path out = engineDir.resolve(fn);
        downloadFile(http, url, out);
        return out;
    }

    private static void ensureConnectorMods(Path baseDir, LauncherConfig cfg) {
        HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();
        try {
            ensureConnectorMods(http, baseDir, cfg);
        } catch (Exception ignored) {
        }
    }

    private static void ensureConnectorMods(HttpClient http, Path baseDir, LauncherConfig cfg) throws Exception {
        Path modsDir = baseDir.resolve("mods");
        Files.createDirectories(modsDir);
        boolean hasConnector = false;
        boolean hasForgified = false;
        try (Stream<Path> files = Files.list(modsDir)) {
            for (Path p : files.filter(Files::isRegularFile).toList()) {
                var desc = ModCompatibilityAnalyzer.inspectFile(p);
                if (desc != null) {
                    if (desc.isSinytraConnector()) hasConnector = true;
                    if (desc.isForgifiedFabricApi()) hasForgified = true;
                }
            }
        }
        String mc = cfg.version().mcVersion();
        String loader = cfg.primaryLoader() == ModLoader.FABRIC ? cfg.secondaryLoader().id() : cfg.primaryLoader().id();
        if (!hasConnector) {
            ModrinthFile f = fetchModrinth(http, "sinytra-connector", mc, loader);
            if (f != null) downloadFile(http, f.url(), modsDir.resolve(f.filename()));
        }
        if (!hasForgified) {
            ModrinthFile f = fetchModrinth(http, "forgified-fabric-api", mc, loader);
            if (f != null) downloadFile(http, f.url(), modsDir.resolve(f.filename()));
        }
    }

    private static ModrinthFile fetchModrinth(HttpClient http, String slug, String mc, String loader) throws Exception {
        String qLoaders = URLEncoder.encode("[\"" + loader + "\"]", StandardCharsets.UTF_8);
        String qMc = URLEncoder.encode("[\"" + mc + "\"]", StandardCharsets.UTF_8);
        String json = getString(http, "https://api.modrinth.com/v2/project/" + slug + "/version?loaders=" + qLoaders + "&game_versions=" + qMc);
        return pickModrinthPrimaryFile(json, mc, loader);
    }

    private static void runInstaller(Path engineDir, String javaBin, Path installerJar) throws Exception {
        System.out.println("[DrakesLauncher] Instalacion inicial de " + installerJar.getFileName()
            + " (solo ocurre la primera vez: descarga server.jar + librerias y parchea binarios; puede tardar 1-3 min)...");
        System.out.flush();
        ProcessBuilder pb = new ProcessBuilder(javaBin, "-jar", installerJar.toAbsolutePath().toString(), "--installServer");
        pb.directory(engineDir.toFile());
        pb.inheritIO();
        int code = pb.start().waitFor();
        if (code != 0) {
            throw new IOException("El instalador " + installerJar.getFileName() + " fallo con codigo " + code);
        }
    }

    private static String getString(HttpClient http, String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
            .header("User-Agent", USER_AGENT)
            .timeout(Duration.ofSeconds(25))
            .GET()
            .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("HTTP " + resp.statusCode() + " al consultar " + url);
        }
        return resp.body();
    }

    private static void downloadFile(HttpClient http, String url, Path dest) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
            .header("User-Agent", USER_AGENT)
            .timeout(Duration.ofMinutes(3))
            .GET()
            .build();
        HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("HTTP " + resp.statusCode() + " descargando " + url);
        }
        Path tmp = dest.resolveSibling(dest.getFileName().toString() + ".tmp");
        try (InputStream in = resp.body()) {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
    }

    // ---- Parsers puros de metadatos oficiales (testeables sin red) -------------------------

    public static String pickFabricLoaderVersion(String loaderVersionsJson) {
        JsonArray arr = JsonParser.parseString(loaderVersionsJson).getAsJsonArray();
        String fallback = null;
        for (JsonElement el : arr) {
            JsonObject obj = el.getAsJsonObject();
            JsonObject loader = obj.has("loader") && obj.get("loader").isJsonObject() ? obj.getAsJsonObject("loader") : obj;
            String ver = loader.get("version").getAsString();
            if (fallback == null) fallback = ver;
            if (loader.has("stable") && loader.get("stable").getAsBoolean()) return ver;
        }
        return fallback;
    }

    public static String pickFabricInstallerVersion(String installerVersionsJson) {
        JsonArray arr = JsonParser.parseString(installerVersionsJson).getAsJsonArray();
        String fallback = null;
        for (JsonElement el : arr) {
            JsonObject obj = el.getAsJsonObject();
            String ver = obj.get("version").getAsString();
            if (fallback == null) fallback = ver;
            if (obj.has("stable") && obj.get("stable").getAsBoolean()) return ver;
        }
        return fallback;
    }

    public static String pickForgeBuild(String promotionsSlimJson, String mcVersion) {
        JsonObject root = JsonParser.parseString(promotionsSlimJson).getAsJsonObject();
        if (!root.has("promos") || !root.get("promos").isJsonObject()) return null;
        JsonObject promos = root.getAsJsonObject("promos");
        String rec = mcVersion + "-recommended";
        if (promos.has(rec)) return promos.get(rec).getAsString();
        String lat = mcVersion + "-latest";
        if (promos.has(lat)) return promos.get(lat).getAsString();
        return null;
    }

    public static String pickNeoForgeVersion(String mavenMetadataXml, String mcVersion) {
        String prefix = switch (mcVersion) {
            case "1.21.1" -> "21.1.";
            case "1.20.1" -> "47.1.";
            case "26.1.2" -> "26.1.";
            case "26.2" -> "26.2.";
            case "26.4" -> "26.4.";
            default -> mcVersion + ".";
        };
        Matcher m = XML_VERSION.matcher(mavenMetadataXml);
        String bestStable = null;
        String bestAny = null;
        while (m.find()) {
            String v = m.group(1).trim();
            if (v.startsWith(prefix)) {
                bestAny = v;
                if (!v.contains("-beta") && !v.contains("-alpha") && !v.contains("aprilfools")) {
                    bestStable = v;
                }
            }
        }
        return bestStable != null ? bestStable : bestAny;
    }

    public static ModrinthFile pickModrinthPrimaryFile(String versionsJson, String mcVersion, String loader) {
        JsonArray versions = JsonParser.parseString(versionsJson).getAsJsonArray();
        for (JsonElement el : versions) {
            JsonObject v = el.getAsJsonObject();
            if (mcVersion != null && !mcVersion.isBlank() && v.has("game_versions")) {
                if (!containsIgnoreCase(v.getAsJsonArray("game_versions"), mcVersion)) continue;
            }
            if (loader != null && !loader.isBlank() && v.has("loaders")) {
                if (!containsIgnoreCase(v.getAsJsonArray("loaders"), loader)) continue;
            }
            if (!v.has("files") || !v.get("files").isJsonArray()) continue;
            JsonArray files = v.getAsJsonArray("files");
            ModrinthFile firstJar = null;
            for (JsonElement fe : files) {
                JsonObject fo = fe.getAsJsonObject();
                String fn = fo.get("filename").getAsString();
                if (!fn.toLowerCase(Locale.ROOT).endsWith(".jar")) continue;
                ModrinthFile mf = new ModrinthFile(fo.get("url").getAsString(), fn);
                if (firstJar == null) firstJar = mf;
                if (fo.has("primary") && fo.get("primary").getAsBoolean()) return mf;
            }
            if (firstJar != null) return firstJar;
        }
        return null;
    }

    static boolean areArgsLibrariesPresent(Path engineDir, Path argsFile) {
        try {
            String content = Files.readString(argsFile, StandardCharsets.UTF_8);
            int checked = 0;
            for (String rawLine : content.split("\\R")) {
                String trimmed = rawLine.trim();
                if (trimmed.startsWith("-DlegacyClassPath=")) {
                    String val = trimmed.substring("-DlegacyClassPath=".length());
                    if (val.isEmpty()) continue;
                    String sep = val.contains(";") ? ";" : ":";
                    for (String entry : val.split(Pattern.quote(sep))) {
                        if (entry.isBlank()) continue;
                        checked++;
                        Path p = Path.of(entry);
                        if (!p.isAbsolute()) p = engineDir.resolve(p).normalize();
                        if (!Files.isRegularFile(p)) {
                            return false;
                        }
                    }
                }
            }
            return checked == 0 || checked > 0;
        } catch (IOException e) {
            return false;
        }
    }

    public static String pickArclightAssetUrl(String releasesJson, String mcVersion, ModLoader loader) {
        JsonArray releases = JsonParser.parseString(releasesJson).getAsJsonArray();
        String loaderTok = loader.id().toLowerCase(Locale.ROOT);
        Pattern mcPattern = Pattern.compile("(^|[^0-9.])" + Pattern.quote(mcVersion.toLowerCase(Locale.ROOT)) + "($|[^0-9.])");
        for (JsonElement el : releases) {
            JsonObject rel = el.getAsJsonObject();
            if (!rel.has("assets") || !rel.get("assets").isJsonArray()) continue;
            List<String> urls = new ArrayList<>();
            for (JsonElement ae : rel.getAsJsonArray("assets")) {
                JsonObject ao = ae.getAsJsonObject();
                String name = ao.get("name").getAsString().toLowerCase(Locale.ROOT);
                if (!name.endsWith(".jar") || name.contains("sources") || name.contains("javadoc")) continue;
                if (mcPattern.matcher(name).find() && name.contains(loaderTok)) {
                    urls.add(ao.get("browser_download_url").getAsString());
                }
            }
            if (!urls.isEmpty()) return urls.get(0);
        }
        return null;
    }

    public static String pickPaperLatestJarUrl(String projectVersionJson, String mcVersion) {
        JsonObject obj = JsonParser.parseString(projectVersionJson).getAsJsonObject();
        if (!obj.has("builds") || !obj.get("builds").isJsonArray()) return null;
        JsonArray builds = obj.getAsJsonArray("builds");
        if (builds.isEmpty()) return null;
        int latest = builds.get(builds.size() - 1).getAsInt();
        return "https://api.papermc.io/v2/projects/paper/versions/" + mcVersion + "/builds/" + latest
            + "/downloads/paper-" + mcVersion + "-" + latest + ".jar";
    }

    private static boolean containsIgnoreCase(JsonArray arr, String target) {
        for (JsonElement el : arr) {
            if (el.isJsonPrimitive() && el.getAsString().equalsIgnoreCase(target)) return true;
        }
        return false;
    }
}
