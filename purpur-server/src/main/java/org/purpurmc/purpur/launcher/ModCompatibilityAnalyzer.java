package org.purpurmc.purpur.launcher;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Analizador estatico real de mods en {@code mods/} y mitigador automatico para la opcion 7
 * (mezcla de cargadores via Sinytra Connector).
 * <p>
 * Inspecciona metadatos reales dentro de cada JAR ({@code fabric.mod.json}, {@code META-INF/mods.toml},
 * {@code META-INF/neoforge.mods.toml}, {@code mcmod.info}, {@code MANIFEST.MF}, {@code *.mixins.json}
 * y refmaps) para detectar y mitigar o reportar incompatibilidades antes de arrancar el servidor.
 */
public final class ModCompatibilityAnalyzer {

    private static final Gson GSON_PRETTY = new GsonBuilder().setPrettyPrinting().create();
    private static final Pattern JVM_CLASS_REF = Pattern.compile("L([a-zA-Z0-9_$/]+);");
    private static final Pattern TOML_DEPENDENCY = Pattern.compile("\\[\\[dependencies\\.\\s*[\"']?([^\"'\\]]+?)[\"']?\\s*]]");

    private static final Set<String> KNOWN_CLIENT_ONLY_IDS = Set.of(
        "sodium", "iris", "optifine", "oculus", "embeddium", "rubidium",
        "modmenu", "immediatelyfast", "entityculling", "notenoughanimations",
        "blur", "lambdynamiclights", "dynamiclights"
    );

    private static final Set<String> HARD_CLIENT_CRASHERS = Set.of(
        "optifine", "iris", "oculus", "sodium", "embeddium", "rubidium"
    );

    private static final Set<String> UNBRIDGEABLE_CROSS_LOADER_IDS = Set.of(
        "optifine", "performant", "essential", "multiconnect", "viafabric"
    );

    private static final Set<String> FRAGILE_MIXIN_CORE_CLASSES = Set.of(
        "net.minecraft.server.MinecraftServer",
        "net.minecraft.server.level.ServerLevel",
        "net.minecraft.server.level.ChunkMap",
        "net.minecraft.world.level.chunk.PalettedContainer",
        "net.minecraft.network.Connection",
        "net.minecraft.server.players.PlayerList"
    );

    private static final Set<String> BUILTIN_VIRTUAL_IDS = Set.of(
        "java", "minecraft", "forge", "neoforge", "fml", "javafml", "lowcodefml",
        "fabricloader", "fabric-loader"
    );

    public enum Severity {
        MITIGATED,
        WARNING,
        CRITICAL
    }

    public record ModDescriptor(
        Path file,
        String modId,
        String name,
        String version,
        ModLoader loader,
        String mcVersionConstraint,
        boolean clientOnly,
        Map<String, String> requiredDeps,
        Map<String, String> conflicts,
        Set<String> bundledModIds,
        Set<String> mixinConfigs,
        Set<String> mixinTargets,
        boolean isForgifiedFabricApi,
        boolean isVanillaFabricApi,
        boolean isSinytraConnector
    ) {
        public String fileName() {
            return file == null || file.getFileName() == null ? "unknown" : file.getFileName().toString();
        }
    }

    public record Finding(
        Severity severity,
        String modA,
        String modB,
        String category,
        String detail,
        String recommendation
    ) {}

    public record AnalysisReport(
        List<ModDescriptor> mods,
        List<Finding> findings,
        Path reportPath
    ) {
        public boolean hasCritical() {
            return findings.stream().anyMatch(f -> f.severity() == Severity.CRITICAL);
        }

        public long criticalCount() {
            return findings.stream().filter(f -> f.severity() == Severity.CRITICAL).count();
        }

        public long warningCount() {
            return findings.stream().filter(f -> f.severity() == Severity.WARNING).count();
        }

        public long mitigatedCount() {
            return findings.stream().filter(f -> f.severity() == Severity.MITIGATED).count();
        }

        public String formatReport() {
            StringBuilder sb = new StringBuilder();
            sb.append("=== DrakesPurpur Mod Compatibility Report ===\n");
            sb.append("Mods inspeccionados: ").append(mods.size())
              .append(" | Mitigados: ").append(mitigatedCount())
              .append(" | Avisos: ").append(warningCount())
              .append(" | Criticos: ").append(criticalCount()).append('\n');
            if (!mods.isEmpty()) {
                sb.append("\n-- Mods detectados --\n");
                for (ModDescriptor m : mods) {
                    sb.append(String.format("  - [%s] %s (%s v%s) mc=%s mixins=%d targets=%d%n",
                        m.loader().id(), m.fileName(), m.modId(), m.version(),
                        m.mcVersionConstraint().isEmpty() ? "*" : m.mcVersionConstraint(),
                        m.mixinConfigs().size(), m.mixinTargets().size()));
                }
            }
            if (!findings.isEmpty()) {
                sb.append("\n-- Hallazgos --\n");
                for (Finding f : findings) {
                    sb.append(String.format("  [%s] (%s) %s%s: %s -> %s%n",
                        f.severity(), f.category(), f.modA(),
                        f.modB() == null || f.modB().isEmpty() ? "" : " <-> " + f.modB(),
                        f.detail(), f.recommendation()));
                }
            } else {
                sb.append("\nSin incompatibilidades detectadas.\n");
            }
            return sb.toString();
        }
    }

    private ModCompatibilityAnalyzer() {}

    public static AnalysisReport analyzeAndMitigate(Path baseDir, LauncherConfig cfg, CompatibilityMatrix.SupportPlan plan) {
        Path modsDir = baseDir.resolve("mods");
        Path reportPath = baseDir.resolve("drakes-data").resolve("mod-compatibility-report.txt");
        List<ModDescriptor> mods = new ArrayList<>();
        List<Finding> findings = new ArrayList<>();
        Set<ModLoader> allowedLoaders = allowedLoaders(cfg, plan);

        if (Files.isDirectory(modsDir)) {
            try (Stream<Path> stream = Files.list(modsDir)) {
                List<Path> files = stream.filter(Files::isRegularFile).sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
                for (Path p : files) {
                    String fn = p.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (fn.endsWith(".jar") || fn.endsWith(".dll") || fn.endsWith(".so") || fn.endsWith(".dylib")) {
                        ModDescriptor desc = inspectFile(p, allowedLoaders);
                        if (desc != null) {
                            mods.add(desc);
                        } else {
                            findings.add(new Finding(Severity.WARNING, fn, "", "METADATA",
                                "No se encontraron metadatos de cargador en " + fn,
                                "Verifica que el archivo sea un mod valido para el cargador seleccionado."));
                        }
                    }
                }
            } catch (IOException e) {
                findings.add(new Finding(Severity.WARNING, "mods/", "", "IO",
                    "Error leyendo directorio mods/: " + e.getMessage(), "Verifica permisos del directorio."));
            }
        }

        // 1. Mitigacion automatica en Modo 7 (Sinytra Connector): reemplazar fabric-api vanilla si existe
        Set<Path> relocatedVanillaFabricApi = new HashSet<>();
        if (plan.usesConnector()) {
            for (ModDescriptor m : mods) {
                if (m.isVanillaFabricApi()) {
                    if (cfg.autoMitigate()) {
                        Path destDir = modsDir.resolve("connector-replaced");
                        try {
                            Files.createDirectories(destDir);
                            Path dest = destDir.resolve(m.fileName() + ".disabled");
                            Files.move(m.file(), dest, StandardCopyOption.REPLACE_EXISTING);
                            relocatedVanillaFabricApi.add(m.file());
                            findings.add(new Finding(Severity.MITIGATED, m.fileName(), "forgified-fabric-api", "CONNECTOR_REWRITE",
                                "Vanilla fabric-api movido a mods/connector-replaced/ para evitar crash con Sinytra Connector.",
                                "Se usara Forgified Fabric API automaticamente."));
                        } catch (IOException e) {
                            findings.add(new Finding(Severity.CRITICAL, m.fileName(), "sinytra-connector", "CONNECTOR_REWRITE",
                                "No se pudo mover fabric-api vanilla (" + e.getMessage() + ").",
                                "Elimina manualmente fabric-api vanilla de mods/ y deja solo Forgified Fabric API."));
                        }
                    } else {
                        findings.add(new Finding(Severity.CRITICAL, m.fileName(), "sinytra-connector", "CONNECTOR_CONFLICT",
                            "fabric-api vanilla choca con Sinytra Connector / Forgified Fabric API.",
                            "Activa auto-mitigate o reemplaza fabric-api por Forgified Fabric API."));
                    }
                }
            }
        }

        // Lista activa tras reubicar fabric-api vanilla
        List<ModDescriptor> activeMods = new ArrayList<>();
        for (ModDescriptor m : mods) {
            if (!relocatedVanillaFabricApi.contains(m.file())) {
                activeMods.add(m);
            }
        }

        // 2. Verificar cargador permitido, version MC, client-only y mods irreconciliables
        List<ModDescriptor> remainingAfterQuarantine = new ArrayList<>();
        for (ModDescriptor m : activeMods) {
            if (!allowedLoaders.contains(m.loader())) {
                findings.add(new Finding(Severity.CRITICAL, m.fileName(), "", "LOADER_MISMATCH",
                    "El mod '" + m.modId() + "' requiere cargador " + m.loader().displayName()
                        + ", pero el perfil actual usa " + formatLoaders(allowedLoaders) + ".",
                    "Retira " + m.fileName() + " de mods/ o cambia el modo de cargador."));
            }

            if (!m.mcVersionConstraint().isEmpty() && !matchesMcVersion(m.mcVersionConstraint(), cfg.version().mcVersion())) {
                findings.add(new Finding(metadataSeverity(cfg, m), m.fileName(), "", "MC_VERSION_MISMATCH",
                    "El mod '" + m.modId() + "' requiere Minecraft '" + m.mcVersionConstraint()
                        + "', incompatible con " + cfg.version().mcVersion() + ".",
                    "Descarga la version del mod para Minecraft " + cfg.version().mcVersion() + "."));
            }

            boolean isClient = m.clientOnly() || KNOWN_CLIENT_ONLY_IDS.contains(m.modId().toLowerCase(Locale.ROOT));
            if (isClient) {
                if (cfg.autoQuarantineIncompatible()) {
                    Path qDir = modsDir.resolve("incompatible-disabled");
                    try {
                        Files.createDirectories(qDir);
                        Files.move(m.file(), qDir.resolve(m.fileName() + ".disabled"), StandardCopyOption.REPLACE_EXISTING);
                        findings.add(new Finding(Severity.MITIGATED, m.fileName(), "", "CLIENT_ONLY",
                            "Mod exclusivo de cliente '" + m.modId() + "' aislado en mods/incompatible-disabled/.",
                            "Solo debe instalarse en el cliente."));
                        continue;
                    } catch (IOException ignored) {
                    }
                }
                Severity sev = HARD_CLIENT_CRASHERS.contains(m.modId().toLowerCase(Locale.ROOT)) ? Severity.CRITICAL : Severity.WARNING;
                findings.add(new Finding(sev, m.fileName(), "", "CLIENT_ONLY",
                    "El mod '" + m.modId() + "' es exclusivo de cliente y puede impedir arrancar un servidor dedicado.",
                    "Retira " + m.fileName() + " del servidor (o activa auto-quarantine-incompatible)."));
            }

            if (plan.usesConnector() && UNBRIDGEABLE_CROSS_LOADER_IDS.contains(m.modId().toLowerCase(Locale.ROOT))) {
                findings.add(new Finding(Severity.CRITICAL, m.fileName(), "sinytra-connector", "UNBRIDGEABLE_MOD",
                    "El mod '" + m.modId() + "' realiza parches de bajo nivel imposibles de reescribir entre Forge/NeoForge y Fabric.",
                    "No es posible mantenerlo en modo dual; retiralo de mods/."));
            }

            remainingAfterQuarantine.add(m);
        }

        // 3. Mod IDs duplicados
        Map<String, List<ModDescriptor>> byId = new LinkedHashMap<>();
        for (ModDescriptor m : remainingAfterQuarantine) {
            if (!m.modId().isBlank()) {
                byId.computeIfAbsent(m.modId().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(m);
            }
        }
        for (var e : byId.entrySet()) {
            if (e.getValue().size() > 1) {
                ModDescriptor a = e.getValue().get(0);
                ModDescriptor b = e.getValue().get(1);
                findings.add(new Finding(Severity.CRITICAL, a.fileName(), b.fileName(), "DUPLICATE_MOD_ID",
                    "Ambos JAR declaran el mismo modId '" + e.getKey() + "'.",
                    "Conserva solo una copia o version del mod."));
            }
        }

        // 4. Conflictos/breaks explicitos (respetando rangos de version incompatibles)
        Set<String> presentIds = new HashSet<>(byId.keySet());
        for (ModDescriptor m : remainingAfterQuarantine) {
            for (var ce : m.conflicts().entrySet()) {
                String cLow = ce.getKey().toLowerCase(Locale.ROOT);
                String conflictRange = ce.getValue();
                if (presentIds.contains(cLow)) {
                    ModDescriptor other = byId.get(cLow).get(0);
                    if (isVersionInRange(other.version(), conflictRange)) {
                        findings.add(new Finding(Severity.CRITICAL, m.fileName(), other.fileName(), "EXPLICIT_CONFLICT",
                            "'" + m.modId() + "' declara incompatibilidad/break explicito con '" + other.modId()
                                + "' (rango " + (conflictRange == null || conflictRange.isBlank() ? "*" : conflictRange)
                                + ", instalada v" + other.version() + ").",
                            "Elimina uno de los dos mods o actualiza la version en conflicto."));
                    }
                }
            }
        }

        // 5. Dependencias obligatorias faltantes (incluye mods embebidos via JarInJar / Fabric JiJ)
        Set<String> satisfied = new HashSet<>(BUILTIN_VIRTUAL_IDS);
        satisfied.addAll(presentIds);
        for (ModDescriptor m : remainingAfterQuarantine) {
            for (String bundled : m.bundledModIds()) {
                satisfied.add(bundled.toLowerCase(Locale.ROOT));
            }
        }
        if (plan.usesConnector()) {
            if (presentIds.contains("forgified_fabric_api") || presentIds.contains("fabric_api") || cfg.autoDownload()) {
                satisfied.add("fabric");
                satisfied.add("fabric-api");
                satisfied.add("fabric_api");
                satisfied.add("forgified_fabric_api");
            }
            if (cfg.autoDownload()) {
                satisfied.add("connector");
                satisfied.add("sinytra-connector");
            }
        }
        Set<String> loaderIds = loaderDependencyIds(plan, allowedLoaders);
        for (ModDescriptor m : remainingAfterQuarantine) {
            for (var dep : m.requiredDeps().entrySet()) {
                String depId = dep.getKey().toLowerCase(Locale.ROOT);
                if (loaderIds.contains(depId) && !isVersionInRange(cfg.loaderVersion(), dep.getValue())) {
                    findings.add(new Finding(metadataSeverity(cfg, m), m.fileName(), depId, "LOADER_VERSION_MISMATCH",
                        "'" + m.modId() + "' requiere " + dep.getKey() + " " + dep.getValue() + " y esta instalado " + cfg.loaderVersion() + ".",
                        "El lanzador ya usa la version que aceptan mas mods: cambia la version de este mod (con auto-download: false, revisa loader-version)."));
                }
                if (depId.startsWith("fabric-")) {
                    if (satisfied.contains("fabric-api") || satisfied.contains("forgified_fabric_api")) {
                        continue;
                    }
                }
                if (!satisfied.contains(depId)) {
                    findings.add(new Finding(metadataSeverity(cfg, m), m.fileName(), depId, "MISSING_DEPENDENCY",
                        "'" + m.modId() + "' requiere el mod obligatorio '" + dep.getKey() + "' (" + dep.getValue() + ") que no esta en mods/.",
                        "Instala '" + dep.getKey() + "' en mods/ o retira " + m.fileName() + "."));
                }
            }
        }

        // 6. Colisiones de Mixin targets entre cargadores distintos (Modo 7) + generacion de config/connector.json
        if (plan.usesConnector()) {
            List<String> bridgedFabricIdsWithMixins = new ArrayList<>();
            Map<String, List<ModDescriptor>> targetOwners = new HashMap<>();
            for (ModDescriptor m : remainingAfterQuarantine) {
                if (m.loader() == ModLoader.FABRIC && !m.mixinConfigs().isEmpty()) {
                    bridgedFabricIdsWithMixins.add(m.modId());
                }
                for (String tgt : m.mixinTargets()) {
                    targetOwners.computeIfAbsent(tgt, k -> new ArrayList<>()).add(m);
                }
            }
            for (var e : targetOwners.entrySet()) {
                List<ModDescriptor> owners = e.getValue();
                if (owners.size() < 2) continue;
                boolean hasFabric = owners.stream().anyMatch(x -> x.loader() == ModLoader.FABRIC);
                boolean hasForgeLike = owners.stream().anyMatch(x -> x.loader() == ModLoader.FORGE || x.loader() == ModLoader.NEOFORGE);
                if (hasFabric && hasForgeLike) {
                    ModDescriptor fMod = owners.stream().filter(x -> x.loader() == ModLoader.FABRIC).findFirst().orElseThrow();
                    ModDescriptor jMod = owners.stream().filter(x -> x.loader() != ModLoader.FABRIC).findFirst().orElseThrow();
                    boolean fragile = FRAGILE_MIXIN_CORE_CLASSES.contains(e.getKey());
                    findings.add(new Finding(fragile ? Severity.CRITICAL : Severity.WARNING,
                        fMod.fileName(), jMod.fileName(), "MIXIN_TARGET_COLLISION",
                        "Ambos mods (Fabric y " + jMod.loader().displayName() + ") modifican con Mixin la misma clase '" + e.getKey() + "'.",
                        fragile
                            ? "Colision critica en clase nucleo de Minecraft; estos mods son imposibles de mantener juntos."
                            : "Prueba la compatibilidad en runtime o retira uno si ocurre MixinApplyError."));
                }
            }

            if (cfg.autoMitigate() && !bridgedFabricIdsWithMixins.isEmpty()) {
                Path connectorCfg = baseDir.resolve("config").resolve("connector.json");
                try {
                    Files.createDirectories(connectorCfg.getParent());
                    writeConnectorConfig(connectorCfg, bridgedFabricIdsWithMixins);
                    findings.add(new Finding(Severity.MITIGATED, "config/connector.json", "", "CONNECTOR_REWRITE",
                        "Configurado puente Sinytra Connector para " + bridgedFabricIdsWithMixins.size() + " mod(s) Fabric con Mixins: " + bridgedFabricIdsWithMixins,
                        "Permite aplicar transformaciones Mixin cruzadas al arrancar."));
                } catch (IOException e) {
                    findings.add(new Finding(Severity.WARNING, "config/connector.json", "", "CONNECTOR_REWRITE",
                        "No se pudo escribir config/connector.json: " + e.getMessage(),
                        "Revisa permisos de config/."));
                }
            }
        }

        AnalysisReport report = new AnalysisReport(mods, findings, reportPath);
        try {
            Files.createDirectories(reportPath.getParent());
            Files.writeString(reportPath, report.formatReport(), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
        return report;
    }

    /** Forge 1.12.2 no valida mcmod.info y muchos mods lo dejan mal escrito: ahi solo se avisa. */
    private static Severity metadataSeverity(LauncherConfig cfg, ModDescriptor m) {
        return cfg.version() == GameVersion.V1_12_2 && m.loader() == ModLoader.FORGE ? Severity.WARNING : Severity.CRITICAL;
    }

    /** Lo que cada mod de {@code mods/} exige a la version del cargador. */
    static List<String> loaderRanges(Path serverDir, LauncherConfig cfg, CompatibilityMatrix.SupportPlan plan) throws IOException {
        Path modsDir = serverDir.resolve("mods");
        Set<ModLoader> allowed = allowedLoaders(cfg, plan);
        Set<String> loaderIds = loaderDependencyIds(plan, allowed);
        if (loaderIds.isEmpty() || !Files.isDirectory(modsDir)) return List.of();
        try (Stream<Path> files = Files.list(modsDir)) {
            return files.map(p -> inspectFile(p, allowed)).filter(m -> m != null && allowed.contains(m.loader()))
                .flatMap(m -> m.requiredDeps().entrySet().stream())
                .filter(d -> loaderIds.contains(d.getKey().toLowerCase(Locale.ROOT)))
                .map(Map.Entry::getValue).toList();
        }
    }

    /** Ids con los que un mod declara la version del cargador. */
    private static Set<String> loaderDependencyIds(CompatibilityMatrix.SupportPlan plan, Set<ModLoader> allowed) {
        // La version de Arclight no dice que Forge/Fabric lleva dentro
        if (plan.engine() == CompatibilityMatrix.EngineKind.ARCLIGHT) return Set.of();
        boolean fabricOnly = allowed.equals(Set.of(ModLoader.FABRIC));
        return fabricOnly ? Set.of("fabricloader", "fabric-loader") : Set.of("forge", "neoforge");
    }

    private static Set<ModLoader> allowedLoaders(LauncherConfig cfg, CompatibilityMatrix.SupportPlan plan) {
        Set<ModLoader> s = new LinkedHashSet<>();
        if (plan.usesConnector()) {
            s.add(cfg.primaryLoader());
            s.add(cfg.secondaryLoader());
            return s;
        }
        switch (cfg.mode()) {
            case RUST_MODS -> s.add(ModLoader.RUST);
            case FORGE -> s.add(ModLoader.FORGE);
            case NEOFORGE -> {
                s.add(ModLoader.NEOFORGE);
                // NeoForge 1.20.1 aun usa mods.toml y carga mods de Forge
                if (cfg.version() == GameVersion.V1_20_1) s.add(ModLoader.FORGE);
            }
            case FABRIC -> s.add(ModLoader.FABRIC);
            case MODS_AND_PLUGINS -> s.add(cfg.primaryLoader());
            default -> { }
        }
        return s;
    }

    private static String formatLoaders(Set<ModLoader> loaders) {
        if (loaders.isEmpty()) return "ninguno";
        return String.join(" + ", loaders.stream().map(ModLoader::displayName).toList());
    }

    private static void writeConnectorConfig(Path path, List<String> globalModMixins) throws IOException {
        JsonObject root = new JsonObject();
        if (Files.isRegularFile(path)) {
            try {
                JsonElement parsed = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8));
                if (parsed.isJsonObject()) {
                    root = parsed.getAsJsonObject();
                }
            } catch (Exception ignored) {
            }
        }
        if (!root.has("version")) root.addProperty("version", 1);
        if (!root.has("hiddenMods")) root.add("hiddenMods", new JsonArray());
        JsonArray mixinsArr = new JsonArray();
        Set<String> dedup = new LinkedHashSet<>(globalModMixins);
        if (root.has("globalModMixins") && root.get("globalModMixins").isJsonArray()) {
            for (JsonElement el : root.getAsJsonArray("globalModMixins")) {
                if (el.isJsonPrimitive()) dedup.add(el.getAsString());
            }
        }
        for (String id : dedup) mixinsArr.add(id);
        root.add("globalModMixins", mixinsArr);
        Files.writeString(path, GSON_PRETTY.toJson(root) + "\n", StandardCharsets.UTF_8);
    }

    // ---- Inspeccion real de archivos JAR y nativos -----------------------------------------

    /** Un JAR universal trae metadatos de varios cargadores: se leen los de uno de {@code active} si los tiene. */
    public static ModDescriptor inspectFile(Path file, Set<ModLoader> active) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".dll") || name.endsWith(".so") || name.endsWith(".dylib")) {
            String base = file.getFileName().toString().replaceFirst("\\.(dll|so|dylib)$", "");
            return new ModDescriptor(file, base, base, "native", ModLoader.RUST, "26.2",
                false, Map.of(), Map.of(), Set.of(), Set.of(), Set.of(), false, false, false);
        }
        if (!name.endsWith(".jar")) {
            return null;
        }
        try (ZipFile zip = new ZipFile(file.toFile(), StandardCharsets.UTF_8)) {
            ZipEntry neoToml = zip.getEntry("META-INF/neoforge.mods.toml");
            ZipEntry forgeToml = zip.getEntry("META-INF/mods.toml");
            ZipEntry fabricJson = zip.getEntry("fabric.mod.json");
            ZipEntry mcmodInfo = zip.getEntry("mcmod.info");

            boolean anyActive = (neoToml != null && active.contains(ModLoader.NEOFORGE))
                || (forgeToml != null && active.contains(ModLoader.FORGE))
                || (fabricJson != null && active.contains(ModLoader.FABRIC));
            if (neoToml != null && (!anyActive || active.contains(ModLoader.NEOFORGE))) {
                return parseTomlMod(file, zip, neoToml, ModLoader.NEOFORGE);
            }
            if (forgeToml != null && (!anyActive || active.contains(ModLoader.FORGE))) {
                return parseTomlMod(file, zip, forgeToml, ModLoader.FORGE);
            }
            if (fabricJson != null && (!anyActive || active.contains(ModLoader.FABRIC))) {
                return parseFabricMod(file, zip, fabricJson);
            }
            if (mcmodInfo != null) {
                return parseLegacyMcModInfo(file, zip, mcmodInfo);
            }
            // Fallback: contenedores Jar-in-Jar (ej. kotlinforforge-*-all.jar)
            return parseJarInJarContainer(file, zip);
        } catch (IOException e) {
            return null;
        }
    }

    private static ModDescriptor parseFabricMod(Path file, ZipFile zip, ZipEntry entry) throws IOException {
        JsonObject obj;
        try (InputStream in = zip.getInputStream(entry)) {
            obj = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
        String id = str(obj, "id", file.getFileName().toString());
        String name = str(obj, "name", id);
        String ver = str(obj, "version", "?");
        String env = str(obj, "environment", "*");
        boolean clientOnly = "client".equalsIgnoreCase(env);

        String mcConstraint = "";
        Map<String, String> reqDeps = new LinkedHashMap<>();
        if (obj.has("depends") && obj.get("depends").isJsonObject()) {
            for (var dep : obj.getAsJsonObject("depends").entrySet()) {
                String k = dep.getKey();
                String v = dep.getValue().isJsonPrimitive() ? dep.getValue().getAsString() : "*";
                if ("minecraft".equalsIgnoreCase(k)) {
                    mcConstraint = v;
                } else {
                    reqDeps.put(k, v);
                }
            }
        }
        Map<String, String> conflicts = new LinkedHashMap<>();
        for (String key : List.of("breaks", "conflicts")) {
            if (obj.has(key) && obj.get(key).isJsonObject()) {
                for (var ce : obj.getAsJsonObject(key).entrySet()) {
                    String cv = ce.getValue().isJsonPrimitive() ? ce.getValue().getAsString() : "*";
                    conflicts.put(ce.getKey(), cv);
                }
            }
        }
        Set<String> bundled = extractFabricNestedModIds(zip, obj);
        Set<String> mixinConfigs = new LinkedHashSet<>();
        if (obj.has("mixins") && obj.get("mixins").isJsonArray()) {
            for (JsonElement el : obj.getAsJsonArray("mixins")) {
                if (el.isJsonPrimitive()) {
                    mixinConfigs.add(el.getAsString());
                } else if (el.isJsonObject() && el.getAsJsonObject().has("config")) {
                    mixinConfigs.add(el.getAsJsonObject().get("config").getAsString());
                }
            }
        }
        Set<String> targets = extractMixinTargets(zip, mixinConfigs);
        boolean isVanillaFabricApi = "fabric-api".equalsIgnoreCase(id) || "fabric".equalsIgnoreCase(id);
        return new ModDescriptor(file, id, name, ver, ModLoader.FABRIC, mcConstraint, clientOnly,
            reqDeps, conflicts, bundled, mixinConfigs, targets, false, isVanillaFabricApi, false);
    }

    private static ModDescriptor parseTomlMod(Path file, ZipFile zip, ZipEntry entry, ModLoader loader) throws IOException {
        String text;
        try (InputStream in = zip.getInputStream(entry)) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String id = "";
        String displayName = "";
        String ver = "?";
        boolean clientOnly = false;
        String mcConstraint = "";
        Map<String, String> reqDeps = new LinkedHashMap<>();
        Map<String, String> conflicts = new LinkedHashMap<>();
        Set<String> extraModIds = new LinkedHashSet<>();

        String currentSection = "";
        String depModId = null;
        String depRange = "*";
        boolean depRequired = false;
        String depSide = "BOTH";
        boolean depIncompatible = false;

        for (String rawLine : text.split("\\R")) {
            String line = stripTomlComment(rawLine).trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("[")) {
                if (currentSection.startsWith("[[dependencies")) {
                    flushTomlDep(depModId, depRange, depRequired, depSide, depIncompatible, reqDeps, conflicts);
                    if ("minecraft".equalsIgnoreCase(depModId) && !depRange.isEmpty()) {
                        mcConstraint = depRange;
                    }
                }
                // El cargador solo lee las dependencias a nombre de un modId del archivo
                Matcher owner = TOML_DEPENDENCY.matcher(line);
                boolean ignored = owner.matches() && !owner.group(1).equals(id) && !extraModIds.contains(owner.group(1));
                currentSection = ignored ? "" : line;
                depModId = null;
                depRange = "*";
                depRequired = false;
                depSide = "BOTH";
                depIncompatible = false;
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String k = line.substring(0, eq).trim();
            String v = unquoteToml(line.substring(eq + 1).trim());

            if ("[[mods]]".equals(currentSection)) {
                switch (k) {
                    case "modId" -> {
                        if (id.isEmpty()) id = v;
                        else extraModIds.add(v);
                    }
                    case "displayName" -> { if (displayName.isEmpty()) displayName = v; }
                    case "version" -> { if (ver.equals("?")) ver = v; }
                    case "clientSideOnly" -> clientOnly = "true".equalsIgnoreCase(v);
                    default -> { }
                }
            } else if (currentSection.startsWith("[[dependencies")) {
                switch (k) {
                    case "modId" -> depModId = v;
                    // Maven: sin corchetes es solo la version recomendada, Forge/NeoForge aceptan cualquiera
                    case "versionRange" -> depRange = v.startsWith("[") || v.startsWith("(") ? v : "*";
                    case "mandatory" -> depRequired = "true".equalsIgnoreCase(v);
                    case "type" -> {
                        depRequired = "required".equalsIgnoreCase(v);
                        depIncompatible = "incompatible".equalsIgnoreCase(v);
                    }
                    case "side" -> depSide = v;
                    default -> { }
                }
            }
        }
        if (currentSection.startsWith("[[dependencies") && depModId != null) {
            if ("minecraft".equalsIgnoreCase(depModId) && !depRange.isEmpty()) {
                mcConstraint = depRange;
            } else {
                flushTomlDep(depModId, depRange, depRequired, depSide, depIncompatible, reqDeps, conflicts);
            }
        }

        if (id.isEmpty()) id = file.getFileName().toString();
        if (displayName.isEmpty()) displayName = id;
        ver = resolveModVersion(ver, zip, file);

        Set<String> bundled = new LinkedHashSet<>(extraModIds);
        bundled.addAll(extractJarInJarModIds(zip));

        Set<String> mixinConfigs = readManifestMixins(zip);
        Set<String> targets = extractMixinTargets(zip, mixinConfigs);
        boolean isForgified = "fabric_api".equalsIgnoreCase(id) || "forgified_fabric_api".equalsIgnoreCase(id);
        boolean isConnector = "connector".equalsIgnoreCase(id) || "sinytra-connector".equalsIgnoreCase(id);
        return new ModDescriptor(file, id, displayName, ver, loader, mcConstraint, clientOnly,
            reqDeps, conflicts, bundled, mixinConfigs, targets, isForgified, false, isConnector);
    }

    private static void flushTomlDep(String depModId, String depRange, boolean depRequired, String depSide,
                                     boolean depIncompatible, Map<String, String> reqDeps, Map<String, String> conflicts) {
        if (depModId == null || "minecraft".equalsIgnoreCase(depModId)) return;
        if (depIncompatible && !"CLIENT".equalsIgnoreCase(depSide)) {
            conflicts.put(depModId, depRange == null || depRange.isBlank() ? "*" : depRange);
        } else if (depRequired && !"CLIENT".equalsIgnoreCase(depSide)) {
            reqDeps.put(depModId, depRange);
        }
    }

    private static ModDescriptor parseLegacyMcModInfo(Path file, ZipFile zip, ZipEntry entry) throws IOException {
        JsonElement el;
        try (InputStream in = zip.getInputStream(entry)) {
            el = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
        JsonObject first = null;
        if (el.isJsonArray() && !el.getAsJsonArray().isEmpty()) {
            first = el.getAsJsonArray().get(0).getAsJsonObject();
        } else if (el.isJsonObject() && el.getAsJsonObject().has("modList")) {
            JsonArray arr = el.getAsJsonObject().getAsJsonArray("modList");
            if (!arr.isEmpty()) first = arr.get(0).getAsJsonObject();
        }
        if (first == null) return null;
        String id = str(first, "modid", file.getFileName().toString());
        String name = str(first, "name", id);
        String ver = resolveModVersion(str(first, "version", "?"), zip, file);
        String mc = str(first, "mcversion", "");
        if (mc.contains("${")) mc = ""; // plantilla sin rellenar al compilar el mod
        Map<String, String> reqDeps = new LinkedHashMap<>();
        if (first.has("requiredMods") && first.get("requiredMods").isJsonArray()) {
            for (JsonElement d : first.getAsJsonArray("requiredMods")) {
                if (!d.isJsonPrimitive()) continue;
                String[] idAndRange = d.getAsString().split("@", 2); // "Forge@[14.23.5.2768,)"
                reqDeps.put(idAndRange[0], idAndRange.length > 1 ? idAndRange[1] : "*");
            }
        }
        Set<String> mixinConfigs = readManifestMixins(zip);
        Set<String> targets = extractMixinTargets(zip, mixinConfigs);
        return new ModDescriptor(file, id, name, ver, ModLoader.FORGE, mc, false,
            reqDeps, Map.of(), Set.of(), mixinConfigs, targets, false, false, false);
    }

    private static ModDescriptor parseJarInJarContainer(Path file, ZipFile zip) {
        ZipEntry jijMeta = zip.getEntry("META-INF/jarjar/metadata.json");
        if (jijMeta == null) return null;
        List<EmbeddedModInfo> embedded = scanJarInJarEntries(zip, jijMeta);
        if (embedded.isEmpty()) return null;
        EmbeddedModInfo primary = embedded.get(0);
        Set<String> bundled = new LinkedHashSet<>();
        for (EmbeddedModInfo e : embedded) {
            bundled.add(e.modId());
        }
        String ver = resolveModVersion("?", zip, file);
        return new ModDescriptor(file, primary.modId(), primary.modId(), ver, primary.loader(), "", false,
            Map.of(), Map.of(), bundled, Set.of(), Set.of(), false, false, false);
    }

    private record EmbeddedModInfo(String modId, ModLoader loader) {}

    private static Set<String> extractJarInJarModIds(ZipFile zip) {
        ZipEntry jijMeta = zip.getEntry("META-INF/jarjar/metadata.json");
        if (jijMeta == null) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        for (EmbeddedModInfo e : scanJarInJarEntries(zip, jijMeta)) {
            out.add(e.modId());
        }
        return out;
    }

    private static List<EmbeddedModInfo> scanJarInJarEntries(ZipFile zip, ZipEntry jijMeta) {
        List<EmbeddedModInfo> found = new ArrayList<>();
        try (InputStream in = zip.getInputStream(jijMeta)) {
            JsonObject root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!root.has("jars") || !root.get("jars").isJsonArray()) return found;
            for (JsonElement el : root.getAsJsonArray("jars")) {
                if (!el.isJsonObject()) continue;
                String jarPath = str(el.getAsJsonObject(), "path", "");
                if (jarPath.isEmpty()) continue;
                ZipEntry nestedEntry = zip.getEntry(jarPath);
                if (nestedEntry == null) continue;
                scanNestedJarStream(zip, nestedEntry, found);
            }
        } catch (Exception ignored) {
        }
        return found;
    }

    private static Set<String> extractFabricNestedModIds(ZipFile zip, JsonObject fabricRoot) {
        if (!fabricRoot.has("jars") || !fabricRoot.get("jars").isJsonArray()) return Set.of();
        List<EmbeddedModInfo> found = new ArrayList<>();
        for (JsonElement el : fabricRoot.getAsJsonArray("jars")) {
            if (!el.isJsonObject()) continue;
            String jarPath = str(el.getAsJsonObject(), "file", "");
            if (jarPath.isEmpty()) continue;
            ZipEntry nestedEntry = zip.getEntry(jarPath);
            if (nestedEntry != null) {
                scanNestedJarStream(zip, nestedEntry, found);
            }
        }
        Set<String> out = new LinkedHashSet<>();
        for (EmbeddedModInfo e : found) out.add(e.modId());
        return out;
    }

    private static void scanNestedJarStream(ZipFile outerZip, ZipEntry nestedJarEntry, List<EmbeddedModInfo> out) {
        try (InputStream raw = outerZip.getInputStream(nestedJarEntry);
             ZipInputStream zis = new ZipInputStream(raw, StandardCharsets.UTF_8)) {
            ZipEntry inner;
            while ((inner = zis.getNextEntry()) != null) {
                String n = inner.getName();
                if ("META-INF/neoforge.mods.toml".equals(n) || "META-INF/mods.toml".equals(n)) {
                    ModLoader ldr = n.contains("neoforge") ? ModLoader.NEOFORGE : ModLoader.FORGE;
                    String toml = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                    extractTomlModIds(toml, ldr, out);
                } else if ("fabric.mod.json".equals(n)) {
                    String json = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                    JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                    String mid = str(obj, "id", "");
                    if (!mid.isEmpty()) out.add(new EmbeddedModInfo(mid, ModLoader.FABRIC));
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void extractTomlModIds(String toml, ModLoader loader, List<EmbeddedModInfo> out) {
        String section = "";
        for (String rawLine : toml.split("\\R")) {
            String line = stripTomlComment(rawLine).trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("[")) {
                section = line;
                continue;
            }
            if ("[[mods]]".equals(section)) {
                int eq = line.indexOf('=');
                if (eq > 0 && "modId".equals(line.substring(0, eq).trim())) {
                    String v = unquoteToml(line.substring(eq + 1).trim());
                    if (!v.isEmpty()) out.add(new EmbeddedModInfo(v, loader));
                }
            }
        }
    }

    private static String resolveModVersion(String rawVer, ZipFile zip, Path file) {
        if (rawVer != null && !rawVer.isBlank() && !"?".equals(rawVer) && !rawVer.contains("${")) {
            return rawVer;
        }
        ZipEntry mf = zip.getEntry("META-INF/MANIFEST.MF");
        if (mf != null) {
            try (InputStream in = zip.getInputStream(mf)) {
                Manifest manifest = new Manifest(in);
                String impl = manifest.getMainAttributes().getValue("Implementation-Version");
                if (impl != null && !impl.isBlank() && !impl.contains("${")) {
                    return impl.trim();
                }
            } catch (IOException ignored) {
            }
        }
        String fn = file.getFileName().toString().replaceFirst("\\.jar$", "");
        Matcher m = Pattern.compile("(\\d+\\.\\d+(?:\\.\\d+)*)").matcher(fn);
        String last = "?";
        while (m.find()) {
            last = m.group(1);
        }
        return last;
    }

    private static Set<String> readManifestMixins(ZipFile zip) {
        Set<String> out = new LinkedHashSet<>();
        ZipEntry mf = zip.getEntry("META-INF/MANIFEST.MF");
        if (mf != null) {
            try (InputStream in = zip.getInputStream(mf)) {
                Manifest manifest = new Manifest(in);
                String val = manifest.getMainAttributes().getValue("MixinConfigs");
                if (val != null && !val.isBlank()) {
                    for (String part : val.split(",")) {
                        String trimmed = part.trim();
                        if (!trimmed.isEmpty()) out.add(trimmed);
                    }
                }
            } catch (IOException ignored) {
            }
        }
        // Fallback: descubrir *.mixins.json en la raiz si el manifest no los lista
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            String n = entries.nextElement().getName();
            if (!n.contains("/") && n.endsWith(".mixins.json")) {
                out.add(n);
            }
        }
        return out;
    }

    private static Set<String> extractMixinTargets(ZipFile zip, Set<String> mixinConfigs) {
        Set<String> targets = new LinkedHashSet<>();
        for (String cfgName : mixinConfigs) {
            ZipEntry e = zip.getEntry(cfgName);
            if (e == null) continue;
            try (InputStream in = zip.getInputStream(e)) {
                JsonObject obj = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
                String refmapName = str(obj, "refmap", "");
                if (!refmapName.isEmpty()) {
                    ZipEntry re = zip.getEntry(refmapName);
                    if (re != null) {
                        try (InputStream rin = zip.getInputStream(re)) {
                            JsonObject ref = JsonParser.parseReader(new InputStreamReader(rin, StandardCharsets.UTF_8)).getAsJsonObject();
                            collectRefmapTargets(ref, targets);
                        }
                    }
                }
                if (obj.has("targets") && obj.get("targets").isJsonArray()) {
                    for (JsonElement t : obj.getAsJsonArray("targets")) {
                        if (t.isJsonPrimitive()) targets.add(t.getAsString().replace('/', '.'));
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return targets;
    }

    private static void collectRefmapTargets(JsonObject refmap, Set<String> targets) {
        if (refmap.has("mappings") && refmap.get("mappings").isJsonObject()) {
            scanMappingObject(refmap.getAsJsonObject("mappings"), targets);
        }
        if (refmap.has("data") && refmap.get("data").isJsonObject()) {
            for (var entry : refmap.getAsJsonObject("data").entrySet()) {
                if (entry.getValue().isJsonObject()) {
                    scanMappingObject(entry.getValue().getAsJsonObject(), targets);
                }
            }
        }
    }

    private static void scanMappingObject(JsonObject mappings, Set<String> targets) {
        for (var owner : mappings.entrySet()) {
            if (!owner.getValue().isJsonObject()) continue;
            for (var pair : owner.getValue().getAsJsonObject().entrySet()) {
                if (!pair.getValue().isJsonPrimitive()) continue;
                String val = pair.getValue().getAsString();
                Matcher m = JVM_CLASS_REF.matcher(val);
                if (m.find()) {
                    String cls = m.group(1).replace('/', '.');
                    if (cls.startsWith("net.minecraft.")) {
                        targets.add(cls);
                    }
                }
            }
        }
    }

    // ---- Emparejador de rangos de version MC (Fabric SemVer + Forge Maven) --------------------

    public static boolean matchesMcVersion(String constraint, String targetMc) {
        if (constraint == null || constraint.isBlank() || "*".equals(constraint.trim())) {
            return true;
        }
        String c = constraint.trim();
        // Rangos Maven de Forge/NeoForge: [1.20.1], [1.20,1.21), (1.19.4,1.20.2]
        if ((c.startsWith("[") || c.startsWith("(")) && (c.endsWith("]") || c.endsWith(")"))) {
            if (matchesMavenRange(c, targetMc)) {
                return true;
            }
            // NeoForge 1.21.1 acepta oficialmente mods declarados para 1.21 (ej. [1.21], [1.21,1.21.1))
            // y rangos degenerados [1.21.1,1.21.1) escritos por error en metadatos de mods 1.21.1.
            if ("1.21.1".equals(targetMc)) {
                if (matchesMavenRange(c, "1.21")) {
                    return true;
                }
                String inner = c.substring(1, c.length() - 1).trim();
                int comma = inner.indexOf(',');
                if (comma > 0) {
                    String lo = inner.substring(0, comma).trim();
                    String hi = inner.substring(comma + 1).trim();
                    if (compareVersions(lo, "1.21.1") == 0 && compareVersions(hi, "1.21.1") == 0) {
                        return true;
                    }
                }
            }
            return false;
        }
        // Alternativas Fabric OR ("||")
        for (String alt : c.split("\\|\\|")) {
            if (matchesSingleFabricExpr(alt.trim(), targetMc)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isVersionInRange(String installedVersion, String range) {
        if (range == null || range.isBlank() || "*".equals(range.trim())) {
            return true;
        }
        if (installedVersion == null || installedVersion.isBlank() || "?".equals(installedVersion.trim())) {
            return true;
        }
        String r = range.trim();
        String normInstalled = stripMcPrefix(installedVersion.trim());
        if ((r.startsWith("[") || r.startsWith("(")) && (r.endsWith("]") || r.endsWith(")"))) {
            // Maven admite varios rangos: (,20],[21.1.200,)
            return Arrays.stream(r.split("(?<=[\\])])\\s*,\\s*(?=[\\[(])")).anyMatch(part -> matchesMavenModRange(part, normInstalled));
        }
        for (String alt : r.split("\\|\\|")) {
            if (matchesSingleFabricExpr(alt.trim(), normInstalled)) {
                return true;
            }
        }
        return false;
    }

    private static String stripMcPrefix(String v) {
        // Convierte versiones como "1.21-3.4.4" o "1.21.1-3.15.6" -> "3.4.4" / "3.15.6"
        Matcher m = Pattern.compile("^1\\.\\d+(?:\\.\\d+)?[-+](.+)$").matcher(v);
        if (m.matches()) {
            return m.group(1);
        }
        return v;
    }

    private static boolean matchesMavenModRange(String range, String installedNorm) {
        boolean incLo = range.startsWith("[");
        boolean incHi = range.endsWith("]");
        String inner = range.substring(1, range.length() - 1).trim();
        int comma = inner.indexOf(',');
        if (comma < 0) {
            return compareVersions(installedNorm, stripMcPrefix(inner)) == 0;
        }
        String lo = inner.substring(0, comma).trim();
        String hi = inner.substring(comma + 1).trim();
        if (!lo.isEmpty()) {
            int cmp = compareVersions(installedNorm, stripMcPrefix(lo));
            if (incLo ? cmp < 0 : cmp <= 0) return false;
        }
        if (!hi.isEmpty()) {
            int cmp = compareVersions(installedNorm, stripMcPrefix(hi));
            if (incHi ? cmp > 0 : cmp >= 0) return false;
        }
        return true;
    }

    private static boolean matchesMavenRange(String range, String targetMc) {
        boolean incLo = range.startsWith("[");
        boolean incHi = range.endsWith("]");
        String inner = range.substring(1, range.length() - 1).trim();
        int comma = inner.indexOf(',');
        if (comma < 0) {
            return compareVersions(targetMc, inner) == 0;
        }
        String lo = inner.substring(0, comma).trim();
        String hi = inner.substring(comma + 1).trim();
        if (!lo.isEmpty()) {
            int cmp = compareVersions(targetMc, lo);
            if (incLo ? cmp < 0 : cmp <= 0) return false;
        }
        if (!hi.isEmpty()) {
            int cmp = compareVersions(targetMc, hi);
            if (incHi ? cmp > 0 : cmp >= 0) return false;
        }
        return true;
    }

    private static boolean matchesSingleFabricExpr(String expr, String targetMc) {
        if (expr.isEmpty() || "*".equals(expr)) return true;
        for (String token : expr.split("\\s+")) {
            if (token.isEmpty() || "*".equals(token)) continue;
            if (token.endsWith(".x") || token.endsWith(".*")) {
                String prefix = token.substring(0, token.length() - 2);
                if (!targetMc.equals(prefix) && !targetMc.startsWith(prefix + ".")) return false;
            } else if (token.startsWith(">=")) {
                if (compareVersions(targetMc, token.substring(2)) < 0) return false;
            } else if (token.startsWith("<=")) {
                if (compareVersions(targetMc, token.substring(2)) > 0) return false;
            } else if (token.startsWith(">")) {
                if (compareVersions(targetMc, token.substring(1)) <= 0) return false;
            } else if (token.startsWith("<")) {
                if (compareVersions(targetMc, token.substring(1)) >= 0) return false;
            } else if (token.startsWith("~")) {
                String base = token.substring(1);
                int[] b = parseParts(base);
                int[] hi = new int[] {b[0], b[1] + 1, 0, 0};
                if (compareParts(parseParts(targetMc), b) < 0 || compareParts(parseParts(targetMc), hi) >= 0) return false;
            } else if (token.startsWith("^")) {
                String base = token.substring(1);
                int[] b = parseParts(base);
                int[] hi = new int[] {b[0] + 1, 0, 0, 0};
                if (compareParts(parseParts(targetMc), b) < 0 || compareParts(parseParts(targetMc), hi) >= 0) return false;
            } else if (token.startsWith("=")) {
                if (compareVersions(targetMc, token.substring(1)) != 0) return false;
            } else {
                if (compareVersions(targetMc, token) != 0) return false;
            }
        }
        return true;
    }

    static int compareVersions(String a, String b) {
        return compareParts(parseParts(a), parseParts(b));
    }

    private static int[] parseParts(String v) {
        String clean = v.split("[-+]")[0];
        String[] s = clean.split("\\.");
        int[] out = new int[4]; // NeoForge 26.x y Forge 1.12.2 usan 4 numeros
        for (int i = 0; i < Math.min(4, s.length); i++) {
            String seg = s[i];
            boolean trailingHighQualifier = seg.matches("\\d+[a-zA-Z]+");
            String digits = seg.replaceAll("[^0-9]", "");
            try {
                if (!digits.isEmpty()) {
                    out[i] = Integer.parseInt(digits);
                }
            } catch (NumberFormatException ignored) {
            }
            // Ej. "1.21z" en rangos Maven [1.21,1.21z) significa cualquier patch 1.21.*
            if (trailingHighQualifier && i + 1 < 4) {
                out[i + 1] = Integer.MAX_VALUE;
            }
        }
        return out;
    }

    private static int compareParts(int[] a, int[] b) {
        for (int i = 0; i < 4; i++) {
            if (a[i] != b[i]) return Integer.compare(a[i], b[i]);
        }
        return 0;
    }

    private static String stripTomlComment(String line) {
        boolean inQuote = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"' && (i == 0 || line.charAt(i - 1) != '\\')) {
                inQuote = !inQuote;
            } else if (c == '#' && !inQuote) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static String unquoteToml(String s) {
        if ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'"))) {
            return s.length() >= 2 ? s.substring(1, s.length() - 1) : s;
        }
        return s;
    }

    private static String str(JsonObject obj, String key, String def) {
        return obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsString() : def;
    }
}
