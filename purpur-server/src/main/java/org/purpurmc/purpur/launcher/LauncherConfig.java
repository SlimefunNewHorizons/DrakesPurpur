package org.purpurmc.purpur.launcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Configuracion persistente del lanzador en {@code drakes-data/launcher.yml}.
 */
public record LauncherConfig(
    ServerMode mode,
    ModLoader primaryLoader,
    ModLoader secondaryLoader,
    GameVersion version,
    String javaExecutable,
    String jvmMemory,
    boolean autoDownload,
    boolean autoMitigate,
    boolean autoQuarantineIncompatible,
    boolean abortOnCriticalIncompatibility,
    String customServerJar
) {
    public static final Path DEFAULT_PATH = Path.of("drakes-data", "launcher.yml");

    public static LauncherConfig defaultNative() {
        return new LauncherConfig(
            ServerMode.MODS_AND_PLUGINS,
            ModLoader.RUST,
            ModLoader.NONE,
            GameVersion.V26_2_NATIVE,
            "",
            "4G",
            true,
            true,
            false,
            true,
            ""
        );
    }

    public static LauncherConfig load(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return null;
        }
        Map<String, String> yml = readFlatYaml(path);
        ServerMode mode = ServerMode.fromName(yml.get("mode"));
        if (mode == null) {
            mode = ServerMode.MODS_AND_PLUGINS;
        }
        ModLoader primary = ModLoader.fromString(yml.getOrDefault("primary-loader", "rust"));
        ModLoader secondary = ModLoader.fromString(yml.getOrDefault("secondary-loader", "none"));
        GameVersion version = GameVersion.fromVersionString(yml.getOrDefault("version", "26.2"));
        if (version == null) {
            version = GameVersion.V26_2_NATIVE;
        }
        return new LauncherConfig(
            mode,
            primary,
            secondary,
            version,
            yml.getOrDefault("java-executable", ""),
            yml.getOrDefault("jvm-memory", "4G"),
            parseBool(yml.get("auto-download"), true),
            parseBool(yml.get("auto-mitigate"), true),
            parseBool(yml.get("auto-quarantine-incompatible"), false),
            parseBool(yml.get("abort-on-critical-incompatibility"), true),
            yml.getOrDefault("custom-server-jar", "")
        );
    }

    public void save(Path path) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("# Configuracion del lanzador multi-motor de DrakesPurpur.\n");
        sb.append("# Para volver a abrir el menu interactivo ejecuta el servidor con --select-mode o borra este archivo.\n");
        sb.append("# Opciones de mode: RUST_MODS, FORGE, NEOFORGE, FABRIC, PLUGINS_ONLY, MODS_AND_PLUGINS, DUAL_MOD_LOADERS\n");
        sb.append("# Versiones soportadas: 1.21.1, 1.20.1, 1.12.2, 26.1.2, 1.18.2, 1.19.2, 26.4, 26.2\n");
        sb.append("mode: ").append(mode.name()).append('\n');
        sb.append("primary-loader: ").append(primaryLoader.id()).append('\n');
        sb.append("secondary-loader: ").append(secondaryLoader.id()).append('\n');
        sb.append("version: ").append(quoteYaml(version.mcVersion())).append('\n');
        sb.append("java-executable: ").append(quoteYaml(javaExecutable == null ? "" : javaExecutable)).append('\n');
        sb.append("jvm-memory: ").append(quoteYaml(jvmMemory == null || jvmMemory.isBlank() ? "4G" : jvmMemory)).append('\n');
        sb.append("auto-download: ").append(autoDownload).append('\n');
        sb.append("auto-mitigate: ").append(autoMitigate).append('\n');
        sb.append("auto-quarantine-incompatible: ").append(autoQuarantineIncompatible).append('\n');
        sb.append("abort-on-critical-incompatibility: ").append(abortOnCriticalIncompatibility).append('\n');
        sb.append("custom-server-jar: ").append(quoteYaml(customServerJar == null ? "" : customServerJar)).append('\n');
        Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
    }

    private static Map<String, String> readFlatYaml(Path path) {
        Map<String, String> map = new LinkedHashMap<>();
        try {
            for (String raw : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String k = line.substring(0, colon).trim();
                String v = line.substring(colon + 1).trim();
                if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                    v = v.length() >= 2 ? v.substring(1, v.length() - 1) : "";
                }
                map.put(k, v);
            }
        } catch (IOException ignored) {
        }
        return map;
    }

    private static boolean parseBool(String v, boolean def) {
        if (v == null || v.isBlank()) return def;
        return Boolean.parseBoolean(v.trim());
    }

    private static String quoteYaml(String s) {
        if (s == null || s.isEmpty()) return "\"\"";
        return "'" + s.replace("'", "''") + "'";
    }
}
