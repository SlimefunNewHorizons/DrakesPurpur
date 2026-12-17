package org.purpurmc.purpur.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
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
        var cfg7 = DrakesLauncher.runInteractiveMenu(new BufferedReader(new StringReader("7\n1\n2\n2\ns\n7\n1\n3\n2\n")), out, null);
        assertEquals(ServerMode.DUAL_MOD_LOADERS, cfg7.mode());
        assertEquals(ModLoader.FORGE, cfg7.primaryLoader());
        assertEquals(ModLoader.FABRIC, cfg7.secondaryLoader());
        assertEquals(GameVersion.V1_20_1, cfg7.version());
    }

    @Test
    void configPersistenceAndWorkspaceProvisioningCreateExpectedFiles(@TempDir Path dir) throws IOException {
        LauncherConfig cfg = new LauncherConfig(
            ServerMode.RUST_MODS, ModLoader.RUST, ModLoader.NONE, GameVersion.V26_2_NATIVE,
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
            ServerMode.DUAL_MOD_LOADERS, ModLoader.FORGE, ModLoader.FABRIC, GameVersion.V1_20_1,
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
                "1.20.1", ModLoader.FORGE));
        assertEquals("https://api.papermc.io/v2/projects/paper/versions/1.12.2/builds/1620/downloads/paper-1.12.2-1620.jar",
            EngineDownloader.pickPaperLatestJarUrl("{\"builds\":[1618,1620]}", "1.12.2"));
    }

    @Test
    void externalServerRunnerRewritesRelativeLibrariesInNeoForgeArgsFile(@TempDir Path dir) throws IOException {
        Path engineDir = dir.resolve("drakes-data/engines/neoforge-1.21.1");
        Path argsFile = engineDir.resolve("libraries/net/neoforged/neoforge/21.1.268/unix_args.txt");
        Files.createDirectories(argsFile.getParent());
        Files.writeString(argsFile,
            "-p libraries/cpw/mods/bootstraplauncher/2.0.2/bootstraplauncher-2.0.2.jar:libraries/cpw/mods/securejarhandler/3.0.8/securejarhandler-3.0.8.jar\n"
                + "--add-modules ALL-MODULE-PATH\n"
                + "-DlibraryDirectory=libraries\n"
                + "-DlegacyClassPath=libraries/net/neoforged/fancymodloader/earlydisplay/4.0.45/earlydisplay-4.0.45.jar:libraries/net/neoforged/fancymodloader/loader/4.0.45/loader-4.0.45.jar:libraries/cpw/mods/modlauncher/11.0.5/modlauncher-11.0.5.jar\n"
                + "cpw.mods.bootstraplauncher.BootstrapLauncher\n",
            StandardCharsets.UTF_8);

        assertFalse(EngineDownloader.areArgsLibrariesPresent(engineDir, argsFile));

        Path resolved = ExternalServerRunner.resolveRelativeLibrariesArgsFile(dir, argsFile);
        String out = Files.readString(resolved, StandardCharsets.UTF_8);
        String expectedLib = "drakes-data/engines/neoforge-1.21.1/libraries";
        assertTrue(out.contains("-DlibraryDirectory=" + expectedLib), out);
        assertTrue(out.contains(expectedLib + "/cpw/mods/bootstraplauncher/2.0.2/bootstraplauncher-2.0.2.jar:" + expectedLib + "/cpw/mods/securejarhandler/3.0.8/securejarhandler-3.0.8.jar"), out);
        assertTrue(out.contains("-DlegacyClassPath=" + expectedLib + "/net/neoforged/fancymodloader/earlydisplay/4.0.45/earlydisplay-4.0.45.jar:"
            + expectedLib + "/net/neoforged/fancymodloader/loader/4.0.45/loader-4.0.45.jar:"
            + expectedLib + "/cpw/mods/modlauncher/11.0.5/modlauncher-11.0.5.jar"), out);
        assertFalse(out.contains(":libraries/"), out);
        assertFalse(out.contains("=libraries/"), out);
    }

    @Test
    void modAnalyzerHandlesNeoForgeRangesVersionedConflictsAndJarInJar() {
        assertTrue(ModCompatibilityAnalyzer.matchesMcVersion("[1.21,1.21.1)", "1.21.1"));
        assertTrue(ModCompatibilityAnalyzer.matchesMcVersion("[1.21,1.21z)", "1.21.1"));
        assertTrue(ModCompatibilityAnalyzer.matchesMcVersion("[1.21]", "1.21.1"));
        assertTrue(ModCompatibilityAnalyzer.matchesMcVersion("[1.21.1, 1.21.1)", "1.21.1"));
        assertFalse(ModCompatibilityAnalyzer.matchesMcVersion("[1.20.1]", "1.21.1"));

        assertFalse(ModCompatibilityAnalyzer.isVersionInConflictRange("1.13.7", "(,1.13.3]"));
        assertTrue(ModCompatibilityAnalyzer.isVersionInConflictRange("1.13.2", "(,1.13.3]"));
        assertFalse(ModCompatibilityAnalyzer.isVersionInConflictRange("1.21.1-3.15.6", "(,1.21-3.4.4]"));
        assertTrue(ModCompatibilityAnalyzer.isVersionInConflictRange("1.21-3.4.0", "(,1.21-3.4.4]"));
        assertFalse(ModCompatibilityAnalyzer.isVersionInConflictRange("4.8.4", "(,4.5]"));
    }
}
