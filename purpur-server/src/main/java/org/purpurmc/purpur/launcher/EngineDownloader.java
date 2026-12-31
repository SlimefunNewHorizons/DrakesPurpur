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
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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
    private static final Pattern ARGS_LIBRARY = Pattern.compile("libraries[/\\\\][^\\s;:\"]+\\.jar");
    private static final String FABRIC_LOADERS = "https://meta.fabricmc.net/v2/versions/loader";
    private static final String FORGE_MAVEN = "https://maven.minecraftforge.net/net/minecraftforge/forge/";
    private static final String ARCLIGHT_RELEASES = "https://api.github.com/repos/IzzelAliz/Arclight/releases?per_page=100";

    public record ModrinthFile(String url, String filename) {}

    public record DownloadResult(boolean ok, Path launchTarget, String loaderVersion, String message) {
        public static DownloadResult ok(Path target, String loaderVersion, String msg) {
            return new DownloadResult(true, target, loaderVersion, msg);
        }

        public static DownloadResult fail(String msg) {
            return new DownloadResult(false, null, "", msg);
        }
    }

    private EngineDownloader() {}

    public static DownloadResult ensureEngine(Path baseDir, LauncherConfig cfg, CompatibilityMatrix.SupportPlan plan,
                                              Path engineDir, String javaBin) {
        Path custom = null;
        if (cfg.customServerJar() != null && !cfg.customServerJar().isBlank()) {
            custom = baseDir.resolve(cfg.customServerJar()).normalize();
            if (!Files.isRegularFile(custom)) {
                return DownloadResult.fail("custom-server-jar no existe: " + custom);
            }
        }

        HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();
        boolean canDownload = cfg.autoDownload() && plan.level() == CompatibilityMatrix.SupportLevel.MANAGED_DOWNLOAD;
        boolean hasLoader = plan.engine() != CompatibilityMatrix.EngineKind.PURPUR_OR_PAPER_EXTERNAL;
        String version = hasLoader ? cfg.loaderVersion() : "";
        try {
            Files.createDirectories(engineDir);
            if (plan.usesConnector() && cfg.autoDownload()) {
                ensureConnectorMods(http, engineDir, cfg);
            }
            if (custom != null) {
                return DownloadResult.ok(custom, version, "Usando custom-server-jar: " + custom);
            }
            if (canDownload) {
                try {
                    version = chooseLoaderVersion(http, plan, cfg, engineDir);
                } catch (Exception e) {
                    if (findInstalledLaunchTarget(engineDir, version) == null) throw e;
                    System.out.println("[DrakesLauncher] AVISO: no se pudieron consultar las versiones publicadas (" + e.getMessage()
                        + "); se usa la instalada.");
                }
            }

            Path installed = findInstalledLaunchTarget(engineDir, version);
            if (installed != null && canDownload && installed.toString().endsWith("_args.txt")
                && !areArgsLibrariesPresent(engineDir, installed)) {
                System.out.println("[DrakesLauncher] Instalacion incompleta en " + engineDir + " (faltan librerias); se completara.");
                installed = null;
            }
            if (installed != null) {
                return DownloadResult.ok(installed, version, "Motor ya instalado en " + installed);
            }
            if (plan.level() == CompatibilityMatrix.SupportLevel.MANUAL_JAR_ONLY) {
                return DownloadResult.fail(plan.summary() + " requiere colocacion manual del JAR. "
                    + plan.warningOrReason() + " Ruta sugerida en drakes-data/launcher.yml -> custom-server-jar.");
            }
            if (!canDownload) {
                return DownloadResult.fail("auto-download=false y no hay motor " + version + " instalado en " + engineDir
                    + ". Activa auto-download o configura custom-server-jar.");
            }

            Path target = install(http, plan, cfg, engineDir, version, javaBin);
            if (target == null) {
                return DownloadResult.fail("No se encontro descarga oficial de " + plan.summary() + " " + version
                    + ". Revisa loader-version o indica custom-server-jar en drakes-data/launcher.yml.");
            }
            return DownloadResult.ok(target, version, "Motor instalado en " + target);
        } catch (Exception e) {
            return DownloadResult.fail("Error descargando/instalando " + plan.summary() + ": " + e.getMessage()
                + ". Puedes colocar el JAR manualmente y configurar custom-server-jar.");
        }
    }

    /** Mantiene la version actual (o la ultima) si todos los mods la aceptan; si no, la publicada que aceptan mas mods. */
    private static String chooseLoaderVersion(HttpClient http, CompatibilityMatrix.SupportPlan plan, LauncherConfig cfg,
                                              Path serverDir) throws Exception {
        String current = cfg.loaderVersion().isBlank() ? latestLoaderVersion(http, plan, cfg) : cfg.loaderVersion();
        List<String> ranges = ModCompatibilityAnalyzer.loaderRanges(serverDir, cfg, plan);
        long rejected = rejections(current, ranges);
        if (rejected == 0) return current;

        List<String> candidates = new ArrayList<>(List.of(current));
        candidates.addAll(publishedLoaderVersions(http, plan, cfg.version().mcVersion()));
        String best = bestLoaderVersion(candidates, ranges);
        System.out.println("[DrakesLauncher] " + rejected + " mod(s) no aceptan la version " + current + " del cargador: "
            + (best.equals(current) ? "ninguna publicada sirve a mas mods, se mantiene."
                : "se usa " + best + " (la rechazan " + rejections(best, ranges) + ")."));
        return best;
    }

    /** La version que aceptan mas mods; en empate, la primera de la lista. */
    static String bestLoaderVersion(List<String> candidates, List<String> ranges) {
        return candidates.stream().reduce((a, b) -> rejections(b, ranges) < rejections(a, ranges) ? b : a).orElseThrow();
    }

    private static long rejections(String version, List<String> ranges) {
        return ranges.stream().filter(r -> !ModCompatibilityAnalyzer.isVersionInRange(version, r)).count();
    }

    private static List<String> publishedLoaderVersions(HttpClient http, CompatibilityMatrix.SupportPlan plan, String mc) throws Exception {
        return switch (plan.engine()) {
            case FABRIC -> fabricVersions(getString(http, FABRIC_LOADERS));
            case FORGE, CONNECTOR_FORGE_FABRIC -> mavenVersions(getString(http, FORGE_MAVEN + "maven-metadata.xml"), mc + "-");
            case NEOFORGE, CONNECTOR_NEOFORGE_FABRIC ->
                mavenVersions(getString(http, neoForgeMaven(mc) + "/maven-metadata.xml"), neoForgePrefix(mc));
            default -> List.of();
        };
    }

    /** Version del cargador a instalar cuando loader-version esta vacio; "" si el motor no tiene cargador (Purpur/Paper). */
    private static String latestLoaderVersion(HttpClient http, CompatibilityMatrix.SupportPlan plan, LauncherConfig cfg) throws Exception {
        String mc = cfg.version().mcVersion();
        String version = switch (plan.engine()) {
            case FABRIC -> pickFabricLoaderVersion(getString(http, FABRIC_LOADERS));
            case FORGE, CONNECTOR_FORGE_FABRIC ->
                pickForgeBuild(getString(http, "https://files.minecraftforge.net/net/minecraftforge/forge/promotions_slim.json"), mc);
            case NEOFORGE, CONNECTOR_NEOFORGE_FABRIC ->
                pickNeoForgeVersion(getString(http, neoForgeMaven(mc) + "/maven-metadata.xml"), mc);
            case ARCLIGHT -> {
                String url = pickArclightAssetUrl(getString(http, ARCLIGHT_RELEASES), mc, cfg.primaryLoader(), "");
                yield url == null ? null : arclightVersion(url, mc, cfg.primaryLoader());
            }
            default -> "";
        };
        if (version == null) {
            throw new IOException("no hay build publicado para Minecraft " + mc);
        }
        return version;
    }

    private static Path install(HttpClient http, CompatibilityMatrix.SupportPlan plan, LauncherConfig cfg, Path engineDir,
                                String version, String javaBin) throws Exception {
        String mc = cfg.version().mcVersion();
        return switch (plan.engine()) {
            case FABRIC -> installFabric(http, engineDir, mc, version);
            case FORGE, CONNECTOR_FORGE_FABRIC -> installForge(http, engineDir, mc, version, javaBin);
            case NEOFORGE, CONNECTOR_NEOFORGE_FABRIC -> installNeoForge(http, engineDir, mc, version, javaBin);
            case PURPUR_OR_PAPER_EXTERNAL -> installPurpurOrPaper(http, engineDir, mc);
            case ARCLIGHT -> installArclight(http, engineDir, mc, cfg.primaryLoader(), version);
            default -> null;
        };
    }

    /** Busca el motor instalado de esa version del cargador, o cualquiera si {@code version} esta vacia. */
    static Path findInstalledLaunchTarget(Path engineDir, String version) throws IOException {
        if (!Files.isDirectory(engineDir)) return null;
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String argsName = isWin ? "win_args.txt" : "unix_args.txt";

        Path libraries = engineDir.resolve("libraries");
        if (Files.isDirectory(libraries)) {
            try (Stream<Path> walk = Files.walk(libraries, 6)) {
                Path args = walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().equals(argsName))
                    .filter(p -> version.isBlank() || ("-" + p.getParent().getFileName()).endsWith("-" + version))
                    .findFirst().orElse(null);
                if (args != null) return args;
            }
        }
        Path serverJar = engineDir.resolve("server.jar");
        if (version.isBlank() && Files.isRegularFile(serverJar)) return serverJar;

        Pattern ofVersion = Pattern.compile(".*-" + Pattern.quote(version) + "(-universal)?\\.jar", Pattern.CASE_INSENSITIVE);
        try (Stream<Path> files = Files.list(engineDir)) {
            return files.filter(p -> Files.isRegularFile(p))
                .filter(p -> {
                    String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                    // minecraft_server.*.jar es el vanilla que Forge 1.12.2 deja al lado: arrancaria sin mods
                    return n.endsWith(".jar") && !n.endsWith("-installer.jar") && !n.startsWith("minecraft_server")
                        && (version.isBlank() || ofVersion.matcher(n).matches());
                })
                .findFirst().orElse(null);
        }
    }

    private static Path installFabric(HttpClient http, Path engineDir, String mc, String loaderVer) throws Exception {
        String installerVer = pickFabricInstallerVersion(getString(http, "https://meta.fabricmc.net/v2/versions/installer"));
        if (installerVer == null) return null;
        String url = "https://meta.fabricmc.net/v2/versions/loader/" + mc + "/" + loaderVer + "/" + installerVer + "/server/jar";
        Path out = engineDir.resolve("fabric-server-" + mc + "-" + loaderVer + ".jar");
        downloadFile(http, url, out);
        return out;
    }

    private static Path installForge(HttpClient http, Path engineDir, String mc, String build, String javaBin) throws Exception {
        String fullVer = mc + "-" + build;
        String url = FORGE_MAVEN + fullVer + "/forge-" + fullVer + "-installer.jar";
        Path installer = engineDir.resolve("forge-" + fullVer + "-installer.jar");
        downloadFile(http, url, installer);
        runInstaller(engineDir, javaBin, installer);
        return findInstalledLaunchTarget(engineDir, build);
    }

    /** NeoForge 1.20.1 se publico como {@code forge} con version {@code 1.20.1-47.1.x}; despues paso a {@code neoforge}. */
    private static String neoForgeMaven(String mc) {
        return "https://maven.neoforged.net/releases/net/neoforged/" + (mc.equals("1.20.1") ? "forge" : "neoforge");
    }

    private static Path installNeoForge(HttpClient http, Path engineDir, String mc, String ver, String javaBin) throws Exception {
        String fullVer = mc.equals("1.20.1") ? mc + "-" + ver : ver;
        String jar = (mc.equals("1.20.1") ? "forge-" : "neoforge-") + fullVer + "-installer.jar";
        Path installer = engineDir.resolve(jar);
        downloadFile(http, neoForgeMaven(mc) + "/" + fullVer + "/" + jar, installer);
        runInstaller(engineDir, javaBin, installer);
        return findInstalledLaunchTarget(engineDir, ver);
    }

    private static Path installPurpurOrPaper(HttpClient http, Path engineDir, String mc) throws Exception {
        Path purpurOut = engineDir.resolve("purpur-" + mc + ".jar");
        try {
            downloadFile(http, "https://api.purpurmc.org/v2/purpur/" + mc + "/latest/download", purpurOut);
            return purpurOut;
        } catch (IOException ignored) {
            Files.deleteIfExists(purpurOut);
        }
        String paperUrl = pickPaperLatestJarUrl(getString(http, "https://fill.papermc.io/v3/projects/paper/versions/" + mc + "/builds/latest"));
        if (paperUrl == null) return null;
        Path paperOut = engineDir.resolve("paper-" + mc + ".jar");
        downloadFile(http, paperUrl, paperOut);
        return paperOut;
    }

    private static Path installArclight(HttpClient http, Path engineDir, String mc, ModLoader loader, String version) throws Exception {
        String url = pickArclightAssetUrl(getString(http, ARCLIGHT_RELEASES), mc, loader, version);
        if (url == null) return null;
        String fn = url.substring(url.lastIndexOf('/') + 1);
        Path out = engineDir.resolve(fn);
        downloadFile(http, url, out);
        return out;
    }

    private static void ensureConnectorMods(HttpClient http, Path serverDir, LauncherConfig cfg) throws Exception {
        Path modsDir = serverDir.resolve("mods");
        Files.createDirectories(modsDir);
        boolean hasConnector = false;
        boolean hasForgified = false;
        try (Stream<Path> files = Files.list(modsDir)) {
            for (Path p : files.filter(Files::isRegularFile).toList()) {
                var desc = ModCompatibilityAnalyzer.inspectFile(p, Set.of());
                if (desc != null) {
                    if (desc.isSinytraConnector()) hasConnector = true;
                    if (desc.isForgifiedFabricApi()) hasForgified = true;
                }
            }
        }
        String mc = cfg.version().mcVersion();
        String loader = cfg.primaryLoader() == ModLoader.FABRIC ? cfg.secondaryLoader().id() : cfg.primaryLoader().id();
        if (!hasConnector) {
            ModrinthFile f = fetchModrinth(http, "connector", mc, loader);
            downloadFile(http, f.url(), modsDir.resolve(f.filename()));
        }
        if (!hasForgified) {
            ModrinthFile f = fetchModrinth(http, "forgified-fabric-api", mc, loader);
            downloadFile(http, f.url(), modsDir.resolve(f.filename()));
        }
    }

    private static ModrinthFile fetchModrinth(HttpClient http, String slug, String mc, String loader) throws Exception {
        String qLoaders = URLEncoder.encode("[\"" + loader + "\"]", StandardCharsets.UTF_8);
        String qMc = URLEncoder.encode("[\"" + mc + "\"]", StandardCharsets.UTF_8);
        String json = getString(http, "https://api.modrinth.com/v2/project/" + slug + "/version?loaders=" + qLoaders + "&game_versions=" + qMc);
        ModrinthFile file = pickModrinthPrimaryFile(json, mc, loader);
        if (file == null) {
            throw new IOException("Modrinth no tiene " + slug + " para " + loader + " " + mc);
        }
        return file;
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
        return mavenVersions(mavenMetadataXml, neoForgePrefix(mcVersion)).stream().findFirst().orElse(null);
    }

    /** 1.21.1 -> 21.1.x | 26.4 -> 26.4.0.x | 26.1.2 -> 26.1.2.x | 1.20.1 -> 1.20.1-47.1.x */
    private static String neoForgePrefix(String mc) {
        return mc.equals("1.20.1") ? "1.20.1-"
            : mc.startsWith("1.") ? mc.substring(2) + "."
            : mc.indexOf('.') == mc.lastIndexOf('.') ? mc + ".0." : mc + ".";
    }

    /** Versiones con ese prefijo, estables primero y de nueva a vieja. Un prefijo {@code <mc>-} no es parte de la version y se quita. */
    static List<String> mavenVersions(String mavenMetadataXml, String prefix) {
        return XML_VERSION.matcher(mavenMetadataXml).results().map(m -> m.group(1).trim())
            .filter(v -> v.startsWith(prefix))
            .map(v -> prefix.endsWith("-") ? v.substring(prefix.length()) : v)
            .sorted(Comparator.<String, Boolean>comparing(v -> v.contains("-")) // -beta, -alpha
                .thenComparing((a, b) -> ModCompatibilityAnalyzer.compareVersions(b, a)))
            .toList();
    }

    /** Fabric ya publica la lista de nueva a vieja. */
    static List<String> fabricVersions(String loaderVersionsJson) {
        return JsonParser.parseString(loaderVersionsJson).getAsJsonArray().asList().stream()
            .map(el -> el.getAsJsonObject().get("version").getAsString()).toList();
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

    static boolean areArgsLibrariesPresent(Path engineDir, Path argsFile) throws IOException {
        Matcher m = ARGS_LIBRARY.matcher(Files.readString(argsFile, StandardCharsets.UTF_8));
        while (m.find()) {
            if (!Files.isRegularFile(engineDir.resolve(m.group().replace('\\', '/')))) {
                return false;
            }
        }
        return true;
    }

    /** Los JAR se llaman {@code arclight-<cargador>-<mc>-<version>.jar}. */
    private static String arclightPrefix(String mcVersion, ModLoader loader) {
        return "arclight-" + loader.id() + "-" + mcVersion + "-";
    }

    public static String arclightVersion(String assetUrl, String mcVersion, ModLoader loader) {
        String name = assetUrl.substring(assetUrl.lastIndexOf('/') + 1);
        return name.substring(arclightPrefix(mcVersion, loader).length(), name.length() - ".jar".length());
    }

    /** Primer JAR (el mas reciente) para ese cargador y Minecraft; con {@code version}, exactamente ese. */
    public static String pickArclightAssetUrl(String releasesJson, String mcVersion, ModLoader loader, String version) {
        String prefix = arclightPrefix(mcVersion, loader);
        for (JsonElement el : JsonParser.parseString(releasesJson).getAsJsonArray()) {
            JsonObject rel = el.getAsJsonObject();
            if (!rel.has("assets") || !rel.get("assets").isJsonArray()) continue;
            for (JsonElement ae : rel.getAsJsonArray("assets")) {
                JsonObject ao = ae.getAsJsonObject();
                String name = ao.get("name").getAsString();
                if (version.isBlank() ? name.startsWith(prefix) && name.endsWith(".jar") : name.equals(prefix + version + ".jar")) {
                    return ao.get("browser_download_url").getAsString();
                }
            }
        }
        return null;
    }

    public static String pickPaperLatestJarUrl(String buildJson) {
        JsonObject build = JsonParser.parseString(buildJson).getAsJsonObject();
        JsonObject downloads = build.has("downloads") ? build.getAsJsonObject("downloads") : new JsonObject();
        return downloads.has("server:default") ? downloads.getAsJsonObject("server:default").get("url").getAsString() : null;
    }

    private static boolean containsIgnoreCase(JsonArray arr, String target) {
        for (JsonElement el : arr) {
            if (el.isJsonPrimitive() && el.getAsString().equalsIgnoreCase(target)) return true;
        }
        return false;
    }
}
