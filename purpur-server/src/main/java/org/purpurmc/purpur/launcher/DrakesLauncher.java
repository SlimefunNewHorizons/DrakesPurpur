package org.purpurmc.purpur.launcher;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.purpurmc.purpur.launcher.CompatibilityMatrix.SupportLevel;
import org.purpurmc.purpur.launcher.CompatibilityMatrix.SupportPlan;
import org.purpurmc.purpur.launcher.ModCompatibilityAnalyzer.AnalysisReport;
import org.purpurmc.purpur.launcher.ModCompatibilityAnalyzer.Finding;
import org.purpurmc.purpur.launcher.ModCompatibilityAnalyzer.Severity;

/**
 * Punto de entrada del lanzador multi-motor de DrakesPurpur.
 * <p>
 * En el primer arranque (sin {@code launcher.yml}) o con {@code --select-mode} presenta en consola
 * las 7 opciones de cargador y las versiones que existen para cada una. Despues prepara la carpeta
 * del perfil, instala el motor si falta, analiza/mitiga incompatibilidades reales de sus mods y lo
 * arranca. Si nadie responde al primer menu, arranca DrakesPurpur 26.2 nativo sin guardar nada.
 */
public final class DrakesLauncher {

    public record BootstrapOutcome(
        boolean continueNativePurpur,
        int exitCode,
        boolean disablePluginsDir,
        LauncherConfig config,
        SupportPlan plan,
        AnalysisReport report
    ) {}

    private static final int FIRST_START_WAIT_SECONDS = 60;

    private static volatile BootstrapOutcome lastOutcome;

    private DrakesLauncher() {}

    public static BootstrapOutcome lastOutcome() {
        return lastOutcome;
    }

    public static void main(String[] args) {
        boolean forceSelect = false;
        boolean skipMenu = false;
        for (String a : args) {
            if ("--select-mode".equals(a)) forceSelect = true;
            else if ("--no-launcher-menu".equals(a)) skipMenu = true;
        }
        BootstrapOutcome outcome = bootstrapFromMain(forceSelect, skipMenu, args);
        if (outcome.continueNativePurpur()) {
            System.out.println("[DrakesLauncher] El modo nativo 26.2 requiere ejecutar el jar purpur-paperclip con Java 25.");
            return;
        }
        if (outcome.exitCode() != 0) {
            System.exit(outcome.exitCode());
        }
    }

    public static BootstrapOutcome bootstrapFromMain(boolean forceSelect, boolean skipMenuArg, String[] rawArgs) {
        Path baseDir = Path.of(".");
        boolean skip = skipMenuArg
            || System.getProperty("drakes.hybrid.selftest") != null
            || Boolean.getBoolean("drakes.launcher.skip")
            || (!forceSelect && System.getenv("CI") != null);
        boolean showMenu = shouldAsk(baseDir, forceSelect, skip);
        if (showMenu && !forceSelect) {
            System.out.println("[DrakesLauncher] Primer arranque: elige como iniciar el servidor. Sin respuesta en "
                + FIRST_START_WAIT_SECONDS + " s arranca 26.2 nativo (--no-launcher-menu evita la espera).");
        }
        BufferedReader in = consoleReader(System.in, forceSelect ? 0 : FIRST_START_WAIT_SECONDS * 1000L);
        BootstrapOutcome outcome = bootstrap(baseDir, showMenu, in, System.out, rawArgs);
        lastOutcome = outcome;
        return outcome;
    }

    static boolean shouldAsk(Path baseDir, boolean forceSelect, boolean skip) {
        return !skip && (forceSelect || !Files.exists(baseDir.resolve(LauncherConfig.DEFAULT_PATH)));
    }

    /** Lector cuya primera linea se espera como mucho {@code firstLineMs} (0 = sin limite): un hosting sin nadie delante no se bloquea. */
    static BufferedReader consoleReader(InputStream console, long firstLineMs) {
        return new BufferedReader(new InputStreamReader(console, StandardCharsets.UTF_8)) {
            private boolean waiting = firstLineMs > 0;

            @Override
            public String readLine() throws IOException {
                // se sondea en vez de leer en otro hilo: ese hilo se quedaria con el primer comando de la consola del servidor
                for (long end = System.nanoTime() + firstLineMs * 1_000_000L; waiting && !ready(); ) {
                    if (System.nanoTime() >= end) return null;
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
                waiting = false;
                return super.readLine();
            }
        };
    }

    public static BootstrapOutcome bootstrap(Path baseDir, boolean showMenu, BufferedReader in, PrintStream out,
                                             String[] rawArgs) {
        Path cfgPath = baseDir.resolve(LauncherConfig.DEFAULT_PATH);
        LauncherConfig cfg = null;
        try {
            cfg = LauncherConfig.load(cfgPath);
        } catch (IOException e) {
            out.println("[DrakesLauncher] ERROR en " + cfgPath + ": " + e.getMessage());
            if (!showMenu) {
                out.println("[DrakesLauncher] Corrige el archivo o ejecuta con --select-mode.");
                return new BootstrapOutcome(false, 2, false, null, null, null);
            }
        }

        if (showMenu) {
            LauncherConfig chosen = runInteractiveMenu(in, out, cfg);
            if (chosen != null) {
                cfg = chosen;
                try {
                    cfg.save(cfgPath);
                    out.println("[DrakesLauncher] Configuracion guardada en " + cfgPath + ". Usa --select-mode para cambiarla.");
                } catch (IOException e) {
                    out.println("[DrakesLauncher] Aviso: no se pudo guardar " + cfgPath + ": " + e.getMessage());
                }
            }
        }
        if (cfg == null) {
            cfg = LauncherConfig.defaultNative();
            out.println("[DrakesLauncher] Sin perfil elegido: arranca 26.2 nativo. Usa --select-mode para elegir otro motor.");
        }

        SupportPlan plan = CompatibilityMatrix.evaluate(cfg.mode(), cfg.primaryLoader(), cfg.secondaryLoader(), cfg.version());
        if (!plan.isSupported()) {
            out.println("[DrakesLauncher] ERROR: Combinacion no soportada -> " + plan.warningOrReason());
            out.println("[DrakesLauncher] Ejecuta con --select-mode o edita " + cfgPath);
            return new BootstrapOutcome(false, 2, false, cfg, plan, null);
        }

        out.println("[DrakesLauncher] Modo: " + cfg.mode().title()
            + " | Cargador: " + formatLoader(cfg)
            + " | Version: " + cfg.version().mcVersion());
        out.println("[DrakesLauncher] Motor: " + plan.summary());
        if (!plan.warningOrReason().isEmpty()) {
            out.println("[DrakesLauncher] Nota: " + plan.warningOrReason());
        }

        try {
            var prov = WorkspaceProvisioner.provision(baseDir, cfg, plan);
            if (!prov.createdPaths().isEmpty()) {
                out.println("[DrakesLauncher] Archivos/carpetas preparados: " + String.join(", ", prov.createdPaths()));
            }
            if (prov.newProfile()) {
                out.println("[DrakesLauncher] PERFIL NUEVO en " + cfg.serverDir(baseDir, plan) + ": empieza con mundo y mods propios.");
                out.println("[DrakesLauncher] El mundo, mods/ y plugins/ de la raiz no se tocan; copia ahi lo que quieras usar en este motor.");
            }
        } catch (IOException e) {
            out.println("[DrakesLauncher] ERROR creando archivos del servidor: " + e.getMessage());
            return new BootstrapOutcome(false, 2, false, cfg, plan, null);
        }

        Path serverDir = cfg.serverDir(baseDir, plan);
        ExternalServerRunner.JavaResolution javaRes = null;
        EngineDownloader.DownloadResult engine = null;
        if (plan.level() != SupportLevel.NATIVE_PURPUR) {
            try {
                javaRes = ExternalServerRunner.resolveJavaExecutable(cfg.javaExecutable(), plan.requiredJavaMajor());
            } catch (IOException e) {
                out.println("[DrakesLauncher] ERROR: " + e.getMessage());
                return new BootstrapOutcome(false, 2, false, cfg, plan, null);
            }
            if (!javaRes.exactMatch()) {
                boolean tooOld = javaRes.detectedMajor() < plan.requiredJavaMajor();
                out.println("[DrakesLauncher] " + (tooOld ? "ERROR" : "AVISO") + ": Se requiere Java " + plan.requiredJavaMajor()
                    + " pero se detecto Java " + javaRes.detectedMajor() + " (" + javaRes.executable() + ").");
                out.println("[DrakesLauncher] Puedes indicar la ruta en drakes-data/launcher.yml -> java-executable.");
                if (tooOld) {
                    return new BootstrapOutcome(false, 2, false, cfg, plan, null);
                }
            }

            engine = EngineDownloader.ensureEngine(baseDir, cfg, plan, serverDir, javaRes.executable());
            if (!engine.ok()) {
                out.println("[DrakesLauncher] ERROR preparando motor externo: " + engine.message());
                return new BootstrapOutcome(false, 2, false, cfg, plan, null);
            }
            out.println("[DrakesLauncher] " + engine.message());
            if (!engine.loaderVersion().isBlank() && !engine.loaderVersion().equals(cfg.loaderVersion())) {
                cfg = cfg.withLoaderVersion(engine.loaderVersion());
                try {
                    LauncherConfig.pinLoaderVersion(cfgPath, cfg.loaderVersion());
                    out.println("[DrakesLauncher] Version del cargador fijada: " + cfg.loaderVersion());
                } catch (IOException e) {
                    out.println("[DrakesLauncher] Aviso: no se pudo fijar loader-version en " + cfgPath + ": " + e.getMessage());
                }
            }
        }

        AnalysisReport report = null;
        if (plan.usesModsDir()) {
            report = ModCompatibilityAnalyzer.analyzeAndMitigate(serverDir, cfg, plan);
            printAnalysisSummary(out, report);
            if (report.hasCritical() && cfg.abortOnCriticalIncompatibility()) {
                out.println("[DrakesLauncher] Arranque detenido por incompatibilidades criticas en mods/.");
                out.println("[DrakesLauncher] Revisa " + report.reportPath()
                    + " o ajusta abort-on-critical-incompatibility: false en " + cfgPath);
                return new BootstrapOutcome(false, 2, false, cfg, plan, report);
            }
        }

        if (plan.level() == SupportLevel.NATIVE_PURPUR) {
            boolean disablePlugins = cfg.mode() == ServerMode.RUST_MODS;
            if (disablePlugins) {
                System.setProperty("drakes.bundled", "false");
                out.println("[DrakesLauncher] Modo solo mods en Rust: carga de plugins desactivada.");
            }
            return new BootstrapOutcome(true, 0, disablePlugins, cfg, plan, report);
        }

        out.println("[DrakesLauncher] Lanzando motor externo con " + javaRes.executable() + "...");
        try {
            int code = ExternalServerRunner.launch(serverDir, engine.launchTarget(), cfg, javaRes, rawArgs);
            return new BootstrapOutcome(false, code, false, cfg, plan, report);
        } catch (Exception e) {
            out.println("[DrakesLauncher] ERROR ejecutando motor externo: " + e.getMessage());
            return new BootstrapOutcome(false, 2, false, cfg, plan, report);
        }
    }

    /** Perfil elegido, o {@code null} si nadie responde (se acaba la espera o la entrada esta cerrada). */
    public static LauncherConfig runInteractiveMenu(BufferedReader in, PrintStream out, LauncherConfig previous) {
        LauncherConfig base = previous != null ? previous : LauncherConfig.defaultNative();
        while (true) {
            out.println();
            out.println("====================================================================");
            out.println("  DrakesPurpur Launcher - Seleccion de Cargador y Version");
            out.println("====================================================================");
            out.println("Elige el modo de cargador (1-7):");
            for (ServerMode m : ServerMode.values()) {
                out.printf("  %d. %-45s - %s%n", m.menuNumber(), m.title(), m.description());
            }
            ServerMode mode = promptMode(in, out);
            if (mode == null) {
                out.println("[DrakesLauncher] Sin respuesta en la consola: no se cambia el perfil.");
                return null;
            }

            ModLoader primary = ModLoader.NONE;
            ModLoader secondary = ModLoader.NONE;
            switch (mode) {
                case RUST_MODS -> primary = ModLoader.RUST;
                case FORGE -> primary = ModLoader.FORGE;
                case NEOFORGE -> primary = ModLoader.NEOFORGE;
                case FABRIC -> primary = ModLoader.FABRIC;
                case PLUGINS_ONLY -> primary = ModLoader.NONE;
                case MODS_AND_PLUGINS -> {
                    out.println();
                    out.println("Elige el cargador de mods para combinar con plugins (1-4):");
                    out.println("  1. Rust (nativo en DrakesPurpur 26.2)");
                    out.println("  2. Forge (via Arclight / hibrido)");
                    out.println("  3. NeoForge (via Arclight 1.21.1 / hibrido)");
                    out.println("  4. Fabric (via Arclight / hibrido)");
                    primary = promptSingleModLoader(in, out, true);
                }
                case DUAL_MOD_LOADERS -> {
                    out.println();
                    out.println("Modo dual (reales soportados: Forge+Fabric en 1.20.1 y NeoForge+Fabric en 1.21.1 via Sinytra Connector):");
                    out.println("Elige el primer cargador:");
                    out.println("  1. Forge   2. NeoForge   3. Fabric   4. Rust");
                    primary = promptDualLoader(in, out);
                    out.println("Elige el segundo cargador (distinto al primero):");
                    out.println("  1. Forge   2. NeoForge   3. Fabric   4. Rust");
                    secondary = promptDualLoader(in, out);
                }
            }

            out.println();
            ModLoader first = primary;
            ModLoader second = secondary;
            List<GameVersion> available = Arrays.stream(GameVersion.values())
                .filter(v -> CompatibilityMatrix.evaluate(mode, first, second, v).isSupported()).toList();
            GameVersion version = GameVersion.V26_2_NATIVE;
            if (!available.isEmpty()) {
                out.println("Elige la version de Minecraft:");
                for (GameVersion v : available) {
                    String tag = v.isNativeDrakesPurpur() ? " (DrakesPurpur nativo integrado)" : " (Java " + v.requiredJavaMajor() + ")";
                    out.printf("  %d. %s%s%n", v.menuNumber(), v.mcVersion(), tag);
                }
                version = promptVersion(in, out);
            }

            SupportPlan plan = CompatibilityMatrix.evaluate(mode, primary, secondary, version);
            if (!plan.isSupported()) {
                out.println();
                out.println("[!] Combinacion no compatible: " + plan.warningOrReason());
                out.println("¿Quieres elegir otra combinacion? [S/n]:");
                out.flush();
                String ans = readLineSafe(in);
                if (ans == null || ans.isBlank() || ans.trim().toLowerCase().startsWith("s") || ans.trim().toLowerCase().startsWith("y")) {
                    continue;
                }
            } else if (!plan.warningOrReason().isEmpty()) {
                out.println();
                out.println("[Nota] " + plan.warningOrReason());
            }

            // El JAR, el Java y la version del cargador solo valen para el perfil en el que se configuraron
            boolean sameProfile = mode == base.mode() && primary == base.primaryLoader()
                && secondary == base.secondaryLoader() && version == base.version();
            if (!sameProfile && !(base.customServerJar() + base.javaExecutable() + base.loaderVersion()).isBlank()) {
                out.println("[Nota] Perfil distinto: se descartan custom-server-jar, java-executable y loader-version anteriores.");
            }
            return new LauncherConfig(
                mode, primary, secondary, version,
                sameProfile ? base.loaderVersion() : "",
                sameProfile ? base.javaExecutable() : "", base.jvmMemory(),
                base.autoDownload(), base.autoMitigate(),
                base.autoQuarantineIncompatible(), base.abortOnCriticalIncompatibility(),
                sameProfile ? base.customServerJar() : ""
            );
        }
    }

    private static ServerMode promptMode(BufferedReader in, PrintStream out) {
        while (true) {
            out.println("Opcion de cargador [1-7]:");
            out.flush();
            String line = readLineSafe(in);
            if (line == null) return null;
            ServerMode m = ServerMode.fromName(line);
            if (m != null) return m;
            out.println("Entrada invalida. Ingresa un numero del 1 al 7.");
        }
    }

    private static ModLoader promptSingleModLoader(BufferedReader in, PrintStream out, boolean allowRust) {
        while (true) {
            out.println("Cargador [1-4]:");
            out.flush();
            String line = readLineSafe(in);
            if (line == null) return allowRust ? ModLoader.RUST : ModLoader.FORGE;
            ModLoader l = ModLoader.fromString(line);
            if (l != ModLoader.NONE && (allowRust || l != ModLoader.RUST)) return l;
            out.println("Entrada invalida. Ingresa 1, 2, 3 o 4.");
        }
    }

    private static ModLoader promptDualLoader(BufferedReader in, PrintStream out) {
        while (true) {
            out.println("Cargador [1-4]:");
            out.flush();
            String line = readLineSafe(in);
            if (line == null) return ModLoader.FORGE;
            ModLoader l = switch (line.trim()) {
                case "1" -> ModLoader.FORGE;
                case "2" -> ModLoader.NEOFORGE;
                case "3" -> ModLoader.FABRIC;
                case "4" -> ModLoader.RUST;
                default -> ModLoader.fromString(line);
            };
            if (l != ModLoader.NONE) return l;
            out.println("Entrada invalida. Ingresa 1 (Forge), 2 (NeoForge), 3 (Fabric) o 4 (Rust).");
        }
    }

    private static GameVersion promptVersion(BufferedReader in, PrintStream out) {
        while (true) {
            out.println("Version [1-8]:");
            out.flush();
            String line = readLineSafe(in);
            if (line == null) return GameVersion.V26_2_NATIVE;
            GameVersion v = GameVersion.fromVersionString(line);
            if (v != null) return v;
            out.println("Entrada invalida. Ingresa un numero del 1 al 8 (ej. 1 para 1.21.1 u 8 para 26.2).");
        }
    }

    private static String readLineSafe(BufferedReader in) {
        if (in == null) return null;
        try {
            return in.readLine();
        } catch (IOException e) {
            return null;
        }
    }

    private static void printAnalysisSummary(PrintStream out, AnalysisReport report) {
        out.println("[ModAnalyzer] Mods inspeccionados: " + report.mods().size()
            + " | Mitigados: " + report.mitigatedCount()
            + " | Avisos: " + report.warningCount()
            + " | Criticos: " + report.criticalCount());
        List<Finding> list = report.findings();
        for (Finding f : list) {
            if (f.severity() == Severity.CRITICAL || f.severity() == Severity.MITIGATED) {
                out.println("  [" + f.severity() + "] " + f.modA()
                    + (f.modB().isEmpty() ? "" : " <-> " + f.modB())
                    + ": " + f.detail());
            }
        }
    }

    private static String formatLoader(LauncherConfig cfg) {
        if (cfg.mode() == ServerMode.DUAL_MOD_LOADERS) {
            return cfg.primaryLoader().displayName() + " + " + cfg.secondaryLoader().displayName();
        }
        return cfg.primaryLoader().displayName();
    }
}
