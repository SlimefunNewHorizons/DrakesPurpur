package org.purpurmc.purpur.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.purpurmc.purpur.launcher.CompatibilityMatrix.EngineKind;
import org.purpurmc.purpur.launcher.CompatibilityMatrix.SupportLevel;
import org.purpurmc.purpur.launcher.ModCompatibilityAnalyzer.Severity;

class DrakesLauncherTest {

    private static void writeJar(Path path, Map<String, String> entries) throws IOException {
        Files.createDirectories(path.getParent());
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
    }

    @Test
    void compatibilityMatrixCoversAllSevenModesAndRequestedVersions() {
        // 1. Mods en Rust -> nativo en 26.2, no en otras
        var rustNative = CompatibilityMatrix.evaluate(ServerMode.RUST_MODS, ModLoader.RUST, ModLoader.NONE, GameVersion.V26_2_NATIVE);
        assertEquals(SupportLevel.NATIVE_PURPUR, rustNative.level());
        assertTrue(rustNative.usesModsDir());
        assertFalse(rustNative.usesPluginsDir());
        assertFalse(CompatibilityMatrix.evaluate(ServerMode.RUST_MODS, ModLoader.RUST, ModLoader.NONE, GameVersion.V1_20_1).isSupported());

        // 2. Forge -> soportado en 1.12.2, 1.18.2, 1.19.2, 1.20.1, 1.21.1, 26.1.2, 26.4
        for (GameVersion v : GameVersion.values()) {
            var fp = CompatibilityMatrix.evaluate(ServerMode.FORGE, ModLoader.FORGE, ModLoader.NONE, v);
            assertEquals(SupportLevel.MANAGED_DOWNLOAD, fp.level());
            assertEquals(EngineKind.FORGE, fp.engine());
        }

        // 3. NeoForge -> soportado desde 1.20.1, no en 1.12.2/1.18.2/1.19.2
        assertTrue(CompatibilityMatrix.evaluate(ServerMode.NEOFORGE, ModLoader.NEOFORGE, ModLoader.NONE, GameVersion.V1_21_1).isSupported());
        assertFalse(CompatibilityMatrix.evaluate(ServerMode.NEOFORGE, ModLoader.NEOFORGE, ModLoader.NONE, GameVersion.V1_12_2).isSupported());
        assertFalse(CompatibilityMatrix.evaluate(ServerMode.NEOFORGE, ModLoader.NEOFORGE, ModLoader.NONE, GameVersion.V1_18_2).isSupported());
        assertFalse(CompatibilityMatrix.evaluate(ServerMode.NEOFORGE, ModLoader.NEOFORGE, ModLoader.NONE, GameVersion.V1_19_2).isSupported());

        // 4. Fabric -> gestionado en 1.18.2..26.4, manual en 1.12.2
        assertEquals(SupportLevel.MANAGED_DOWNLOAD,
            CompatibilityMatrix.evaluate(ServerMode.FABRIC, ModLoader.FABRIC, ModLoader.NONE, GameVersion.V26_1_2).level());
        assertEquals(SupportLevel.MANUAL_JAR_ONLY,
            CompatibilityMatrix.evaluate(ServerMode.FABRIC, ModLoader.FABRIC, ModLoader.NONE, GameVersion.V1_12_2).level());

        // 5. Solo plugins -> nativo 26.2, gestionado en el resto
        assertEquals(SupportLevel.NATIVE_PURPUR,
            CompatibilityMatrix.evaluate(ServerMode.PLUGINS_ONLY, ModLoader.NONE, ModLoader.NONE, GameVersion.V26_2_NATIVE).level());
        assertEquals(SupportLevel.MANAGED_DOWNLOAD,
            CompatibilityMatrix.evaluate(ServerMode.PLUGINS_ONLY, ModLoader.NONE, ModLoader.NONE, GameVersion.V1_21_1).level());

        // 6. Mods + plugins
        var rustPlugins = CompatibilityMatrix.evaluate(ServerMode.MODS_AND_PLUGINS, ModLoader.RUST, ModLoader.NONE, GameVersion.V26_2_NATIVE);
        assertEquals(SupportLevel.NATIVE_PURPUR, rustPlugins.level());
        assertTrue(rustPlugins.usesModsDir() && rustPlugins.usesPluginsDir());
        assertEquals(EngineKind.ARCLIGHT,
            CompatibilityMatrix.evaluate(ServerMode.MODS_AND_PLUGINS, ModLoader.FORGE, ModLoader.NONE, GameVersion.V1_20_1).engine());
        assertEquals(EngineKind.ARCLIGHT,
            CompatibilityMatrix.evaluate(ServerMode.MODS_AND_PLUGINS, ModLoader.NEOFORGE, ModLoader.NONE, GameVersion.V1_21_1).engine());

        // 7. Dual loaders -> Forge+Fabric 1.20.1 y NeoForge+Fabric 1.21.1 via Connector; otros imposibles
        var ff = CompatibilityMatrix.evaluate(ServerMode.DUAL_MOD_LOADERS, ModLoader.FORGE, ModLoader.FABRIC, GameVersion.V1_20_1);
        assertTrue(ff.isSupported() && ff.usesConnector());
        var nf = CompatibilityMatrix.evaluate(ServerMode.DUAL_MOD_LOADERS, ModLoader.NEOFORGE, ModLoader.FABRIC, GameVersion.V1_21_1);
        assertTrue(nf.isSupported() && nf.usesConnector());
        assertFalse(CompatibilityMatrix.evaluate(ServerMode.DUAL_MOD_LOADERS, ModLoader.FORGE, ModLoader.NEOFORGE, GameVersion.V1_20_1).isSupported());
    }

    @Test
    void interactiveMenuHandlesAllChoicesAndRetriesUnsupportedCombinations() {
        var out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

        // Opcion 1 (Rust) + version 8 (26.2)
        var cfg1 = DrakesLauncher.runInteractiveMenu(new BufferedReader(new StringReader("1\n8\n")), out, null);
        assertEquals(ServerMode.RUST_MODS, cfg1.mode());
        assertEquals(ModLoader.RUST, cfg1.primaryLoader());
        assertEquals(GameVersion.V26_2_NATIVE, cfg1.version());

        // Opcion 6 (Mods + plugins) -> Forge (2) -> version 2 (1.20.1)
        var cfg6 = DrakesLauncher.runInteractiveMenu(new BufferedReader(new StringReader("6\n2\n2\n")), out, null);
        assertEquals(ServerMode.MODS_AND_PLUGINS, cfg6.mode());
        assertEquals(ModLoader.FORGE, cfg6.primaryLoader());
        assertEquals(GameVersion.V1_20_1, cfg6.version());

        // Opcion 7 con combo invalido (Forge+NeoForge en 1.20.1) -> reintentar (s) -> Forge+Fabric en 1.20.1
        var cfg7 = DrakesLauncher.runInteractiveMenu(new BufferedReader(new StringReader("7\n1\n2\ns\n7\n1\n3\n2\n")), out, null);
        assertEquals(ServerMode.DUAL_MOD_LOADERS, cfg7.mode());
        assertEquals(ModLoader.FORGE, cfg7.primaryLoader());
        assertEquals(ModLoader.FABRIC, cfg7.secondaryLoader());
        assertEquals(GameVersion.V1_20_1, cfg7.version());
    }

    @Test
    void configPersistenceAndWorkspaceProvisioningCreateExpectedFiles(@TempDir Path dir) throws IOException {
        LauncherConfig cfg = new LauncherConfig(
            ServerMode.RUST_MODS, ModLoader.RUST, ModLoader.NONE, GameVersion.V26_2_NATIVE, "",
            "", "4G", true, true, false, true, "");
        Path cfgPath = dir.resolve("drakes-data").resolve("launcher.yml");
        cfg.save(cfgPath);
        LauncherConfig loaded = LauncherConfig.load(cfgPath);
        assertNotNull(loaded);
        assertEquals(ServerMode.RUST_MODS, loaded.mode());
        assertEquals(GameVersion.V26_2_NATIVE, loaded.version());

        var plan = CompatibilityMatrix.evaluate(loaded.mode(), loaded.primaryLoader(), loaded.secondaryLoader(), loaded.version());
        WorkspaceProvisioner.provision(dir, loaded, plan);

        assertTrue(Files.isDirectory(dir.resolve("mods")));
        assertTrue(Files.isDirectory(dir.resolve("drakes-data").resolve("no-plugins")));
        assertTrue(Files.isRegularFile(dir.resolve("eula.txt")));
        assertTrue(Files.isRegularFile(dir.resolve("server.properties")));
        assertTrue(Files.readString(dir.resolve("drakes-data").resolve("mods.yml")).contains("enabled: true"));
    }

    @Test
    void analyzerMitigatesDualLoaderAndReportsExactIncompatibilities(@TempDir Path dir) throws Exception {
        LauncherConfig cfg = new LauncherConfig(
            ServerMode.DUAL_MOD_LOADERS, ModLoader.FORGE, ModLoader.FABRIC, GameVersion.V1_20_1, "",
            "", "4G", true, true, false, true, "");
        var plan = CompatibilityMatrix.evaluate(cfg.mode(), cfg.primaryLoader(), cfg.secondaryLoader(), cfg.version());
        WorkspaceProvisioner.provision(dir, cfg, plan);

        // 1. Vanilla fabric-api (debe ser reubicado a mods/connector-replaced/ automaticamente)
        writeJar(dir.resolve("mods/fabric-api-0.92.jar"), Map.of(
            "fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"fabric-api\",\"version\":\"0.92.0\",\"depends\":{\"minecraft\":\"~1.20.1\"}}"
        ));
        // 2. Mod Fabric compatible con Mixin en clase no critica (debe entrar en config/connector.json)
        writeJar(dir.resolve("mods/fabric-coolmod.jar"), Map.of(
            "fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"coolmod\",\"version\":\"1.0.0\",\"mixins\":[\"coolmod.mixins.json\"],\"depends\":{\"minecraft\":\"1.20.1\",\"fabric-api\":\"*\"}}",
            "coolmod.mixins.json", "{\"package\":\"com.example.cool\",\"refmap\":\"coolmod.refmap.json\"}",
            "coolmod.refmap.json", "{\"mappings\":{\"com/example/cool/MixinEntity\":{\"tick\":\"Lnet/minecraft/world/entity/Entity;tick()V\"}}}"
        ));
        // 3. Mod Forge para version equivocada (1.19.2) y dependencia faltante -> CRITICAL
        writeJar(dir.resolve("mods/forge-old.jar"), Map.of(
            "META-INF/mods.toml", "modLoader=\"javafml\"\n[[mods]]\nmodId=\"oldforge\"\nversion=\"1.0\"\n[[dependencies.oldforge]]\nmodId=\"minecraft\"\nmandatory=true\nversionRange=\"[1.19.2]\"\nside=\"BOTH\"\n[[dependencies.oldforge]]\nmodId=\"missing_core_lib\"\nmandatory=true\nversionRange=\"[1.0,)\"\nside=\"BOTH\"\n"
        ));
        // 4. Mod Forge con colision Mixin critica contra otro Fabric en ServerLevel
        writeJar(dir.resolve("mods/fabric-worldtweak.jar"), Map.of(
            "fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"worldtweak\",\"version\":\"1.0\",\"mixins\":[\"wt.mixins.json\"],\"depends\":{\"minecraft\":\"1.20.1\"}}",
            "wt.mixins.json", "{\"package\":\"com.wt\",\"refmap\":\"wt.refmap.json\"}",
            "wt.refmap.json", "{\"mappings\":{\"com/wt/MixinLvl\":{\"a\":\"Lnet/minecraft/server/level/ServerLevel;tick()V\"}}}"
        ));
        writeJar(dir.resolve("mods/forge-worldtweak.jar"), Map.of(
            "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nMixinConfigs: fw.mixins.json\n",
            "META-INF/mods.toml", "modLoader=\"javafml\"\n[[mods]]\nmodId=\"forgewt\"\nversion=\"1.0\"\n[[dependencies.forgewt]]\nmodId=\"minecraft\"\nmandatory=true\nversionRange=\"[1.20.1]\"\nside=\"BOTH\"\n",
            "fw.mixins.json", "{\"package\":\"com.fw\",\"refmap\":\"fw.refmap.json\"}",
            "fw.refmap.json", "{\"mappings\":{\"com/fw/MixinLvl\":{\"b\":\"Lnet/minecraft/server/level/ServerLevel;tick()V\"}}}"
        ));
        // 5. Conflicto explicito
        writeJar(dir.resolve("mods/fabric-conflict.jar"), Map.of(
            "fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"conflictor\",\"version\":\"1.0\",\"breaks\":{\"coolmod\":\"*\"},\"depends\":{\"minecraft\":\"1.20.1\"}}"
        ));

        var report = ModCompatibilityAnalyzer.analyzeAndMitigate(dir, cfg, plan);
        assertFalse(Files.exists(dir.resolve("mods/fabric-api-0.92.jar")));
        assertTrue(Files.exists(dir.resolve("mods/connector-replaced/fabric-api-0.92.jar.disabled")));
        assertTrue(Files.isRegularFile(dir.resolve("config/connector.json")));
        assertTrue(Files.readString(dir.resolve("config/connector.json")).contains("coolmod"));
        assertTrue(Files.isRegularFile(report.reportPath()));

        assertTrue(report.findings().stream().anyMatch(f -> f.severity() == Severity.MITIGATED && f.category().equals("CONNECTOR_REWRITE")));
        assertTrue(report.findings().stream().anyMatch(f -> f.severity() == Severity.CRITICAL && f.category().equals("MC_VERSION_MISMATCH")));
        assertTrue(report.findings().stream().anyMatch(f -> f.severity() == Severity.CRITICAL && f.category().equals("MISSING_DEPENDENCY")));
        assertTrue(report.findings().stream().anyMatch(f -> f.severity() == Severity.CRITICAL && f.category().equals("EXPLICIT_CONFLICT")));
        assertTrue(report.findings().stream().anyMatch(f -> f.severity() == Severity.CRITICAL && f.category().equals("MIXIN_TARGET_COLLISION")));
    }

    @Test
    void engineDownloaderMetadataParsersHandleOfficialPayloads() {
        assertEquals("0.16.9", EngineDownloader.pickFabricLoaderVersion(
            "[{\"loader\":{\"version\":\"0.17.0-beta\",\"stable\":false}},{\"loader\":{\"version\":\"0.16.9\",\"stable\":true}}]"));
        assertEquals("1.0.1", EngineDownloader.pickFabricInstallerVersion(
            "[{\"version\":\"1.0.1\",\"stable\":true},{\"version\":\"0.11.2\",\"stable\":true}]"));
        assertEquals("47.3.0", EngineDownloader.pickForgeBuild(
            "{\"promos\":{\"1.20.1-latest\":\"47.3.10\",\"1.20.1-recommended\":\"47.3.0\"}}", "1.20.1"));
        assertEquals("21.1.72", EngineDownloader.pickNeoForgeVersion(
            "<metadata><versioning><versions><version>21.1.70</version><version>21.1.72</version><version>21.1.73-beta</version></versions></versioning></metadata>",
            "1.21.1"));
        var mf = EngineDownloader.pickModrinthPrimaryFile(
            "[{\"game_versions\":[\"1.20.1\"],\"loaders\":[\"forge\"],\"files\":[{\"url\":\"https://cdn.modrinth.com/connector.jar\",\"filename\":\"Connector-1.0.0.jar\",\"primary\":true}]}]",
            "1.20.1", "forge");
        assertNotNull(mf);
        assertEquals("Connector-1.0.0.jar", mf.filename());
        assertEquals("https://github.com/IzzelAliz/Arclight/releases/download/v1/arclight-forge-1.20.1-1.0.6.jar",
            EngineDownloader.pickArclightAssetUrl(
                "[{\"assets\":[{\"name\":\"arclight-forge-1.20.10-1.0.9.jar\",\"browser_download_url\":\"https://github.com/IzzelAliz/Arclight/releases/download/v2/arclight-forge-1.20.10-1.0.9.jar\"},{\"name\":\"arclight-forge-1.20.1-1.0.6.jar\",\"browser_download_url\":\"https://github.com/IzzelAliz/Arclight/releases/download/v1/arclight-forge-1.20.1-1.0.6.jar\"}]}]",
                "1.20.1", ModLoader.FORGE, ""));
        assertEquals("https://fill-data.papermc.io/v1/objects/3a20/paper-1.12.2-1620.jar",
            EngineDownloader.pickPaperLatestJarUrl("{\"id\":1620,\"downloads\":{\"server:default\":{\"name\":\"paper-1.12.2-1620.jar\",\"url\":\"https://fill-data.papermc.io/v1/objects/3a20/paper-1.12.2-1620.jar\"}}}"));
    }

    @Test
    void modAnalyzerHandlesNeoForgeRangesVersionedConflictsAndJarInJar() {
        assertTrue(ModCompatibilityAnalyzer.matchesMcVersion("[1.21,1.21.1)", "1.21.1"));
        assertTrue(ModCompatibilityAnalyzer.matchesMcVersion("[1.21,1.21z)", "1.21.1"));
        assertTrue(ModCompatibilityAnalyzer.matchesMcVersion("[1.21]", "1.21.1"));
        assertTrue(ModCompatibilityAnalyzer.matchesMcVersion("[1.21.1, 1.21.1)", "1.21.1"));
        assertFalse(ModCompatibilityAnalyzer.matchesMcVersion("[1.20.1]", "1.21.1"));

        assertFalse(ModCompatibilityAnalyzer.isVersionInRange("1.13.7", "(,1.13.3]"));
        assertTrue(ModCompatibilityAnalyzer.isVersionInRange("1.13.2", "(,1.13.3]"));
        assertFalse(ModCompatibilityAnalyzer.isVersionInRange("1.21.1-3.15.6", "(,1.21-3.4.4]"));
        assertTrue(ModCompatibilityAnalyzer.isVersionInRange("1.21-3.4.0", "(,1.21-3.4.4]"));
        assertFalse(ModCompatibilityAnalyzer.isVersionInRange("4.8.4", "(,4.5]"));
    }

    /** Servidor falso: deja constancia de en que carpeta y con que argumentos arranco. */
    public static final class EchoServer {
        public static void main(String[] args) throws IOException {
            Files.writeString(Path.of("launched.txt"), String.join(" ", args));
        }
    }

    private static final String ECHO_CLASS = EchoServer.class.getName();

    private static void writeEchoJar(Path path) throws IOException {
        String entry = ECHO_CLASS.replace('.', '/') + ".class";
        Files.createDirectories(path.getParent());
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(path));
             var in = DrakesLauncherTest.class.getClassLoader().getResourceAsStream(entry)) {
            zos.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            zos.write(("Manifest-Version: 1.0\nMain-Class: " + ECHO_CLASS + "\n\n").getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry(entry));
            zos.write(in.readAllBytes());
            zos.closeEntry();
        }
    }

    private static String currentJava() {
        boolean win = System.getProperty("os.name").toLowerCase().contains("win");
        return Path.of(System.getProperty("java.home"), "bin", win ? "java.exe" : "java").toString();
    }

    private static LauncherConfig config(ServerMode mode, ModLoader primary, GameVersion version, String loaderVersion) {
        return new LauncherConfig(mode, primary, ModLoader.NONE, version, loaderVersion,
            currentJava(), "256M", false, true, false, true, "");
    }

    private static CompatibilityMatrix.SupportPlan planOf(LauncherConfig cfg) {
        return CompatibilityMatrix.evaluate(cfg.mode(), cfg.primaryLoader(), cfg.secondaryLoader(), cfg.version());
    }

    private static final PrintStream SILENT = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

    private static Path writeConfig(Path base, String... lines) throws IOException {
        Path yml = base.resolve(LauncherConfig.DEFAULT_PATH);
        Files.createDirectories(yml.getParent());
        return Files.writeString(yml, String.join("\n", lines) + "\n");
    }

    @Test
    void externalEngineRunsInItsOwnFolderAndLeavesTheRootWorldAlone(@TempDir Path tmp) throws IOException {
        Path base = tmp.resolve("Organización de prueba"); // tildes y espacios, como en Windows real
        writeEchoJar(base.resolve("echo.jar"));
        Files.createDirectories(base.resolve("world"));
        Files.writeString(base.resolve("world/level.dat"), "mundo 26.2");
        Files.writeString(base.resolve("server.properties"), "motd=raiz\n");
        Files.writeString(base.resolve("banned-players.json"), "[1]");
        writeConfig(base, "mode: FORGE", "version: '1.21.1'", "java-executable: '" + currentJava() + "'",
            "jvm-memory: 256M", "auto-download: false", "custom-server-jar: echo.jar");

        var outcome = DrakesLauncher.bootstrap(base, false, null, SILENT, new String[0]);

        Path profile = base.resolve("drakes-data/engines/forge-1.21.1");
        assertEquals(0, outcome.exitCode());
        assertEquals("--nogui", Files.readString(profile.resolve("launched.txt")));
        assertFalse(Files.exists(base.resolve("launched.txt")));
        assertEquals("mundo 26.2", Files.readString(base.resolve("world/level.dat")));
        assertFalse(Files.exists(profile.resolve("world")));
        assertTrue(Files.isDirectory(profile.resolve("mods")));
        assertFalse(Files.exists(base.resolve("mods")));
        assertEquals("motd=raiz\n", Files.readString(profile.resolve("server.properties")));
        assertEquals("[1]", Files.readString(profile.resolve("banned-players.json")));
    }

    @Test
    void installedArgsFileRunsWithItsOriginalRelativeLibraries(@TempDir Path tmp) throws IOException {
        Path base = tmp.resolve("Organización de prueba");
        Path profile = base.resolve("drakes-data/engines/neoforge-1.21.1");
        writeEchoJar(profile.resolve("libraries/echo.jar"));
        for (String name : new String[] {"win_args.txt", "unix_args.txt"}) {
            Path args = profile.resolve("libraries/net/neoforged/neoforge/21.1.5/" + name);
            Files.createDirectories(args.getParent());
            Files.writeString(args, "-cp libraries/echo.jar\n" + ECHO_CLASS + "\n");
        }
        writeConfig(base, "mode: NEOFORGE", "version: '1.21.1'", "loader-version: 21.1.5",
            "java-executable: '" + currentJava() + "'", "jvm-memory: 256M", "auto-download: false");

        var outcome = DrakesLauncher.bootstrap(base, false, null, SILENT, new String[0]);

        assertEquals(0, outcome.exitCode());
        assertTrue(Files.exists(profile.resolve("launched.txt")));
    }

    @Test
    void eachLoaderHasItsOwnFolderAndNativeStaysInTheRoot() {
        Path base = Path.of("base");
        var forge = config(ServerMode.MODS_AND_PLUGINS, ModLoader.FORGE, GameVersion.V1_21_1, "");
        var fabric = config(ServerMode.MODS_AND_PLUGINS, ModLoader.FABRIC, GameVersion.V1_21_1, "");
        assertNotEquals(forge.serverDir(base, planOf(forge)), fabric.serverDir(base, planOf(fabric)));
        var rust = config(ServerMode.RUST_MODS, ModLoader.RUST, GameVersion.V26_2_NATIVE, "");
        assertEquals(base, rust.serverDir(base, planOf(rust)));
    }

    @Test
    void installedEngineIsFoundByItsLoaderVersion(@TempDir Path dir) throws IOException {
        String argsName = System.getProperty("os.name").toLowerCase().contains("win") ? "win_args.txt" : "unix_args.txt";
        Path forge = dir.resolve("forge");
        for (String v : new String[] {"1.20.1-47.4.3", "1.20.1-47.4.32"}) {
            Path args = forge.resolve("libraries/net/minecraftforge/forge/" + v + "/" + argsName);
            Files.createDirectories(args.getParent());
            Files.writeString(args, "Main\n");
        }
        assertTrue(EngineDownloader.findInstalledLaunchTarget(forge, "47.4.3").toString().contains("1.20.1-47.4.3" + java.io.File.separator));
        assertTrue(EngineDownloader.findInstalledLaunchTarget(forge, "47.4.32").toString().contains("1.20.1-47.4.32"));
        assertNull(EngineDownloader.findInstalledLaunchTarget(forge, "47.4.0"));

        Path legacy = Files.createDirectories(dir.resolve("legacy"));
        Files.writeString(legacy.resolve("minecraft_server.1.12.2.jar"), "vanilla");
        assertNull(EngineDownloader.findInstalledLaunchTarget(legacy, ""));
        Files.writeString(legacy.resolve("forge-1.12.2-14.23.5.2859.jar"), "forge");
        assertEquals("forge-1.12.2-14.23.5.2859.jar",
            EngineDownloader.findInstalledLaunchTarget(legacy, "14.23.5.2859").getFileName().toString());
    }

    @Test
    void installWithMissingLibrariesIsIncomplete(@TempDir Path dir) throws IOException {
        Path args = Files.writeString(dir.resolve("args.txt"), "-cp libraries/a/b.jar:libraries/c.jar\n-DlibraryDirectory=libraries\nMain\n");
        assertFalse(EngineDownloader.areArgsLibrariesPresent(dir, args));
        Files.createDirectories(dir.resolve("libraries/a"));
        Files.writeString(dir.resolve("libraries/a/b.jar"), "");
        assertFalse(EngineDownloader.areArgsLibrariesPresent(dir, args));
        Files.writeString(dir.resolve("libraries/c.jar"), "");
        assertTrue(EngineDownloader.areArgsLibrariesPresent(dir, args));
    }

    @Test
    void invalidLauncherConfigStopsTheBoot(@TempDir Path dir) throws IOException {
        for (String bad : new String[] {
            "mode: FORGE\nversion: 1.20.4", "mode: FORGE", "mode: FORJE\nversion: '1.20.1'", "version: '1.20.1'",
            "mode: MODS_AND_PLUGINS\nversion: '1.20.1'\nprimary-loader: forg", "mode: FORGE\nversion: '1.20.1'\nauto-download: si"}) {
            Path yml = writeConfig(dir, bad);
            assertThrows(IOException.class, () -> LauncherConfig.load(yml), bad);
            var outcome = DrakesLauncher.bootstrap(dir, false, null, SILENT, new String[0]);
            assertFalse(outcome.continueNativePurpur(), bad);
            assertEquals(2, outcome.exitCode(), bad);
        }
    }

    @Test
    void launcherConfigAcceptsCommentsAndKeepsApostrophes(@TempDir Path dir) throws IOException {
        var cfg = LauncherConfig.load(writeConfig(dir, "mode: FORGE # motor", "version: '1.20.1' # mi server", "loader-version: \"47.4.32\"  # fijada"));
        assertEquals(GameVersion.V1_20_1, cfg.version());
        assertEquals("47.4.32", cfg.loaderVersion());

        Path saved = dir.resolve("saved.yml");
        new LauncherConfig(ServerMode.FORGE, ModLoader.FORGE, ModLoader.NONE, GameVersion.V1_20_1, "47.4.32",
            "C:\\Users\\O'Brien\\java.exe", "4G", true, true, false, true, "").save(saved);
        assertEquals("C:\\Users\\O'Brien\\java.exe", LauncherConfig.load(saved).javaExecutable());
        assertEquals("47.4.32", LauncherConfig.load(saved).loaderVersion());
    }

    @Test
    void pinningTheLoaderVersionKeepsTheRestOfTheFile(@TempDir Path dir) throws IOException {
        Path yml = writeConfig(dir, "# nota mia", "mode: FORGE", "version: '1.20.1'");
        LauncherConfig.pinLoaderVersion(yml, "47.4.3");
        LauncherConfig.pinLoaderVersion(yml, "47.4.32");
        assertEquals("# nota mia\nmode: FORGE\nversion: '1.20.1'\nloader-version: '47.4.32'\n", Files.readString(yml).replace("\r\n", "\n"));
    }

    @Test
    void menuDropsJarJavaAndLoaderVersionOnlyWhenTheProfileChanges() {
        var old = new LauncherConfig(ServerMode.FABRIC, ModLoader.FABRIC, ModLoader.NONE, GameVersion.V1_12_2, "0.16.9",
            "C:/jdk8/java.exe", "6G", true, true, false, true, "legacy-fabric.jar");

        var other = DrakesLauncher.runInteractiveMenu(new BufferedReader(new StringReader("3\n1\n")), SILENT, old);
        assertEquals("", other.customServerJar());
        assertEquals("", other.javaExecutable());
        assertEquals("", other.loaderVersion());
        assertEquals("6G", other.jvmMemory());

        var same = DrakesLauncher.runInteractiveMenu(new BufferedReader(new StringReader("4\n3\n")), SILENT, old);
        assertEquals(old, same);
    }

    @Test
    void menuOnlyListsVersionsThatExistForTheChosenMode() {
        var bytes = new ByteArrayOutputStream();
        DrakesLauncher.runInteractiveMenu(new BufferedReader(new StringReader("3\n1\n")),
            new PrintStream(bytes, true, StandardCharsets.UTF_8), null);
        String shown = bytes.toString(StandardCharsets.UTF_8);
        assertTrue(shown.contains("1. 1.21.1"), shown);
        assertFalse(shown.contains("3. 1.12.2"), shown);
    }

    @Test
    void skippingTheMenuBootsNativeAndNeverAsks(@TempDir Path dir) throws IOException {
        Files.createDirectories(dir.resolve("drakes-data"));
        Files.writeString(dir.resolve("drakes-data/mods.yml"), "enabled: false\n");
        var in = new BufferedReader(new StringReader("3\n1\n"));

        var outcome = DrakesLauncher.bootstrap(dir, false, in, SILENT, new String[0]);

        assertTrue(outcome.continueNativePurpur());
        assertEquals("3", in.readLine(), "el lanzador no debe leer la consola");
        assertFalse(Files.exists(dir.resolve(LauncherConfig.DEFAULT_PATH)));
        assertEquals("enabled: false\n", Files.readString(dir.resolve("drakes-data/mods.yml")));
    }

    @Test
    void firstStartShowsTheMenuAndRemembersTheAnswer(@TempDir Path dir) throws IOException {
        assertTrue(DrakesLauncher.shouldAsk(dir, false, false));
        assertFalse(DrakesLauncher.shouldAsk(dir, false, true));
        var bytes = new ByteArrayOutputStream();
        var in = DrakesLauncher.consoleReader(new ByteArrayInputStream("5\n8\n".getBytes(StandardCharsets.UTF_8)), 5_000);

        var outcome = DrakesLauncher.bootstrap(dir, true, in, new PrintStream(bytes, true, StandardCharsets.UTF_8), new String[0]);

        assertTrue(bytes.toString(StandardCharsets.UTF_8).contains("Elige el modo de cargador (1-7):"));
        assertTrue(outcome.continueNativePurpur());
        assertEquals(ServerMode.PLUGINS_ONLY, LauncherConfig.load(dir.resolve(LauncherConfig.DEFAULT_PATH)).mode());
        assertFalse(DrakesLauncher.shouldAsk(dir, false, false), "ya eligio: no se pregunta otra vez");
        assertTrue(DrakesLauncher.shouldAsk(dir, true, false), "--select-mode siempre pregunta");
    }

    @Test
    void unansweredMenuBootsNativeAndAsksAgainNextTime(@TempDir Path dir) throws IOException {
        try (var silent = new PipedOutputStream(); var console = new PipedInputStream(silent)) { // consola abierta en la que nadie escribe
            var outcome = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), () ->
                DrakesLauncher.bootstrap(dir, true, DrakesLauncher.consoleReader(console, 300), SILENT, new String[0]));
            assertTrue(outcome.continueNativePurpur());
            assertTrue(DrakesLauncher.shouldAsk(dir, false, false));

            silent.write("list\n".getBytes(StandardCharsets.UTF_8));
            assertEquals("list", new BufferedReader(new java.io.InputStreamReader(console, StandardCharsets.UTF_8)).readLine(),
                "lo que se escriba despues es para la consola del servidor");
        }
    }

    @Test
    void configuredJavaIsCheckedByRunningIt() throws IOException {
        int real = Runtime.version().feature();
        var wrong = ExternalServerRunner.resolveJavaExecutable(currentJava(), 8);
        assertEquals(real, wrong.detectedMajor());
        assertFalse(wrong.exactMatch());
        assertTrue(ExternalServerRunner.resolveJavaExecutable(currentJava(), real).exactMatch());
        assertThrows(IOException.class, () -> ExternalServerRunner.resolveJavaExecutable("no/existe/java", real));

        assertEquals(8, ExternalServerRunner.parseJavaMajor("java version \"1.8.0_402\""));
        assertEquals(21, ExternalServerRunner.parseJavaMajor("Picked up JAVA_TOOL_OPTIONS: -Xmx1G\nopenjdk version \"21.0.12\" 2026-07-21 LTS"));
        assertEquals(25, ExternalServerRunner.parseJavaMajor("openjdk version \"25\" 2025-09-16"));
        assertEquals(-1, ExternalServerRunner.parseJavaMajor("no soy java"));
    }

    @Test
    void downloadSourcesResolveTheRightBuildForEachMinecraftVersion() {
        assertEquals("47.1.106", EngineDownloader.pickNeoForgeVersion(
            "<version>1.20.1-47.1.105</version><version>1.20.1-47.1.106</version>", "1.20.1"));
        assertEquals("26.4.0.34-beta", EngineDownloader.pickNeoForgeVersion(
            "<version>26.4.0.34-beta</version><version>26.4.1.7-beta</version>", "26.4"));
        assertEquals("26.1.2.130", EngineDownloader.pickNeoForgeVersion(
            "<version>26.1.2.130</version><version>26.1.1.99</version>", "26.1.2"));

        String releases = "[{\"assets\":[" + String.join(",",
            asset("arclight-neoforge-1.21.1-1.0.1-8ec9529.jar"), asset("arclight-forge-1.21.1-1.0.1-8ec9529.jar"),
            asset("arclight-forge-1.21.1-1.0.0.jar")) + "]}]";
        String forge = EngineDownloader.pickArclightAssetUrl(releases, "1.21.1", ModLoader.FORGE, "");
        assertEquals("https://x/arclight-forge-1.21.1-1.0.1-8ec9529.jar", forge);
        assertEquals("1.0.1-8ec9529", EngineDownloader.arclightVersion(forge, "1.21.1", ModLoader.FORGE));
        assertEquals("https://x/arclight-forge-1.21.1-1.0.0.jar",
            EngineDownloader.pickArclightAssetUrl(releases, "1.21.1", ModLoader.FORGE, "1.0.0"));

        assertEquals(SupportLevel.MANUAL_JAR_ONLY, CompatibilityMatrix.evaluate(
            ServerMode.MODS_AND_PLUGINS, ModLoader.FABRIC, ModLoader.NONE, GameVersion.V1_20_1).level());
    }

    private static String asset(String name) {
        return "{\"name\":\"" + name + "\",\"browser_download_url\":\"https://x/" + name + "\"}";
    }

    private static Set<String> criticalsFor(Path dir, LauncherConfig cfg, Map<String, String> modJar) throws IOException {
        Path base = Files.createTempDirectory(dir, "srv");
        writeJar(base.resolve("mods/mod.jar"), modJar);
        var report = ModCompatibilityAnalyzer.analyzeAndMitigate(base, cfg, planOf(cfg));
        return report.findings().stream().filter(f -> f.severity() == Severity.CRITICAL)
            .map(ModCompatibilityAnalyzer.Finding::category).collect(java.util.stream.Collectors.toSet());
    }

    private static String toml(String loaderDep, String loaderRange, String mcRange) {
        return "[[mods]]\nmodId=\"m\"\nversion=\"1.0\"\n"
            + "[[dependencies.m]]\nmodId=\"" + loaderDep + "\"\nmandatory=true\ntype=\"required\"\nversionRange=\"" + loaderRange + "\"\n"
            + "[[dependencies.m]]\nmodId=\"minecraft\"\nmandatory=true\ntype=\"required\"\nversionRange=\"" + mcRange + "\"\n";
    }

    @Test
    void analyzerReadsTheMetadataOfTheActiveLoader(@TempDir Path dir) throws IOException {
        var universal = Map.of(
            "META-INF/neoforge.mods.toml", toml("neoforge", "[21.1,)", "[1.21.1]"),
            "fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"m\",\"version\":\"1.0\",\"depends\":{\"minecraft\":\"1.21.1\"}}");
        assertEquals(Set.of(), criticalsFor(dir, config(ServerMode.FABRIC, ModLoader.FABRIC, GameVersion.V1_21_1, ""), universal));
        assertEquals(Set.of(), criticalsFor(dir, config(ServerMode.NEOFORGE, ModLoader.NEOFORGE, GameVersion.V1_21_1, ""), universal));
        assertEquals(Set.of("LOADER_MISMATCH"), criticalsFor(dir, config(ServerMode.FORGE, ModLoader.FORGE, GameVersion.V1_21_1, ""), universal));
        assertEquals(Set.of(), criticalsFor(dir, config(ServerMode.NEOFORGE, ModLoader.NEOFORGE, GameVersion.V1_20_1, ""),
            Map.of("META-INF/mods.toml", toml("forge", "[47,)", "[1.20.1]"))));
    }

    @Test
    void analyzerComparesTheInstalledLoaderVersion(@TempDir Path dir) throws IOException {
        var neo = Map.of("META-INF/neoforge.mods.toml", toml("neoforge", "[21.1.200,)", "[1.21.1]"));
        assertEquals(Set.of("LOADER_VERSION_MISMATCH"),
            criticalsFor(dir, config(ServerMode.NEOFORGE, ModLoader.NEOFORGE, GameVersion.V1_21_1, "21.1.72"), neo));
        assertEquals(Set.of(), criticalsFor(dir, config(ServerMode.NEOFORGE, ModLoader.NEOFORGE, GameVersion.V1_21_1, "21.1.269"), neo));
        assertEquals(Set.of(), criticalsFor(dir, config(ServerMode.NEOFORGE, ModLoader.NEOFORGE, GameVersion.V1_21_1, ""), neo));

        // Sin corchetes es una version recomendada y NeoForge acepta cualquiera (EnderIO 8.2.12); con corchetes es exacta
        var neo269 = config(ServerMode.NEOFORGE, ModLoader.NEOFORGE, GameVersion.V1_21_1, "21.1.269");
        assertEquals(Set.of(), criticalsFor(dir, neo269, Map.of("META-INF/neoforge.mods.toml", toml("neoforge", "21.1.216", "1.21"))));
        assertEquals(Set.of("LOADER_VERSION_MISMATCH"),
            criticalsFor(dir, neo269, Map.of("META-INF/neoforge.mods.toml", toml("neoforge", "[21.1.216]", "[1.21.1]"))));

        // El cargador ignora las dependencias que no van a nombre de un modId del archivo (do-a-barrel-roll / do_a_barrel_roll)
        String impossible = toml("neoforge", "[99,)", "[1.99]");
        assertEquals(Set.of(), criticalsFor(dir, neo269,
            Map.of("META-INF/neoforge.mods.toml", impossible.replace("[[dependencies.m]]", "[[dependencies.m-otro]]"))));
        assertEquals(Set.of("LOADER_VERSION_MISMATCH", "MC_VERSION_MISMATCH"), criticalsFor(dir, neo269,
            Map.of("META-INF/neoforge.mods.toml", impossible.replace("[[dependencies.m]]", "[[dependencies.\"m\"]] # nota"))));

        // Las versiones 26.x de NeoForge tienen 4 numeros y el ultimo es el que cambia
        var neo26 = Map.of("META-INF/neoforge.mods.toml", toml("neoforge", "[26.1.2.100,)", "[26.1.2]"));
        assertEquals(Set.of("LOADER_VERSION_MISMATCH"),
            criticalsFor(dir, config(ServerMode.NEOFORGE, ModLoader.NEOFORGE, GameVersion.V26_1_2, "26.1.2.5"), neo26));

        var fabric = Map.of("fabric.mod.json", "{\"schemaVersion\":1,\"id\":\"m\",\"version\":\"1.0\",\"depends\":{\"fabricloader\":\">=0.16.10\"}}");
        assertEquals(Set.of("LOADER_VERSION_MISMATCH"),
            criticalsFor(dir, config(ServerMode.FABRIC, ModLoader.FABRIC, GameVersion.V1_21_1, "0.16.9"), fabric));

        // La version de Arclight no es la de Forge: no se puede comparar
        var forge = Map.of("META-INF/mods.toml", toml("forge", "[47.2,)", "[1.20.1]"));
        assertEquals(Set.of(), criticalsFor(dir, config(ServerMode.MODS_AND_PLUGINS, ModLoader.FORGE, GameVersion.V1_20_1, "1.0.6"), forge));
    }

    @Test
    void publishedLoaderVersionsAreSortedStableFirstAndNewestFirst() {
        // El maven de Forge no publica la lista en orden
        String forge = "<version>1.20.1-47.4.5</version><version>1.21.1-52.1.2</version><version>1.20.1-47.4.32</version><version>1.20.1-47.4.4</version>";
        assertEquals(List.of("47.4.32", "47.4.5", "47.4.4"), EngineDownloader.mavenVersions(forge, "1.20.1-"));
        String neo = "<version>21.1.9</version><version>21.1.219-beta</version><version>21.10.1</version><version>21.1.72</version>";
        assertEquals(List.of("21.1.72", "21.1.9", "21.1.219-beta"), EngineDownloader.mavenVersions(neo, "21.1."));
        assertEquals(List.of("0.20.1", "0.16.9"),
            EngineDownloader.fabricVersions("[{\"version\":\"0.20.1\",\"stable\":true},{\"version\":\"0.16.9\",\"stable\":false}]"));
    }

    @Test
    void loaderVersionIsTheOneMostModsAccept(@TempDir Path dir) throws IOException {
        writeJar(dir.resolve("mods/a.jar"), Map.of("META-INF/neoforge.mods.toml", toml("neoforge", "[21.1.100,)", "[1.21.1]")));
        writeJar(dir.resolve("mods/b.jar"), Map.of("META-INF/neoforge.mods.toml", toml("neoforge", "[21.1,21.1.200)", "[1.21.1]")));
        writeJar(dir.resolve("mods/c.jar"), Map.of("META-INF/neoforge.mods.toml", toml("neoforge", "21.1.216", "[1.21.1]")));
        var cfg = config(ServerMode.NEOFORGE, ModLoader.NEOFORGE, GameVersion.V1_21_1, "");
        List<String> ranges = ModCompatibilityAnalyzer.loaderRanges(dir, cfg, planOf(cfg));
        assertEquals(List.of("*", "[21.1,21.1.200)", "[21.1.100,)"), ranges.stream().sorted().toList());

        // La mas nueva que cumple con todos
        assertEquals("21.1.199", EngineDownloader.bestLoaderVersion(List.of("21.1.269", "21.1.200", "21.1.199", "21.1.100"), ranges));
        // Ninguna cumple con todos: en empate gana la primera, que es la que ya esta en uso
        assertEquals("21.1.72", EngineDownloader.bestLoaderVersion(List.of("21.1.72", "21.1.269", "21.1.50"), ranges));
        assertEquals("21.1.269", EngineDownloader.bestLoaderVersion(List.of("21.1.269", "21.1.199"), List.of()));

        // Rangos dobles de Maven
        assertFalse(ModCompatibilityAnalyzer.isVersionInRange("21.1.269", "(,20],[21.1.300,)"));
        assertTrue(ModCompatibilityAnalyzer.isVersionInRange("21.1.269", "(,20], [21.1.200,)"));
    }

    @Test
    void legacyMcmodInfoNeverBlocksA1_12_2Server(@TempDir Path dir) throws IOException {
        var forge = config(ServerMode.FORGE, ModLoader.FORGE, GameVersion.V1_12_2, "14.23.5.2859");
        for (String extra : new String[] {"\"mcversion\":\"1.12\"", "\"mcversion\":\"${mcversion}\"",
            "\"mcversion\":\"1.12.2\",\"requiredMods\":[\"Forge@[14.23.5.2768,)\",\"otromod\"]"}) {
            assertEquals(Set.of(), criticalsFor(dir, forge, Map.of("mcmod.info", "[{\"modid\":\"m\",\"version\":\"1\"," + extra + "}]")), extra);
        }
    }
}
