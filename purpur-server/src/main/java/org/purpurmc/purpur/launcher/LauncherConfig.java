package org.purpurmc.purpur.launcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.purpurmc.purpur.launcher.CompatibilityMatrix.EngineKind;

/**
 * Configuracion persistente del lanzador en {@code drakes-data/launcher.yml}.
 */
public record LauncherConfig(
    ServerMode mode,
    ModLoader primaryLoader,
    ModLoader secondaryLoader,
    GameVersion version,
    String loaderVersion,
    String javaExecutable,
    String jvmMemory,
    boolean autoDownload,
    boolean autoMitigate,
    boolean autoQuarantineIncompatible,
    boolean abortOnCriticalIncompatibility,
    String customServerJar
) {
    public static final Path DEFAULT_PATH = Path.of("drakes-data", "launcher.yml");
    private static final Pattern QUOTED = Pattern.compile("([\"'])(.*?)\\1\\s*(?:#.*)?");

    public static LauncherConfig defaultNative() {
        return new LauncherConfig(
            ServerMode.MODS_AND_PLUGINS,
            ModLoader.RUST,
            ModLoader.NONE,
            GameVersion.V26_2_NATIVE,
            "",
            "",
            "4G",
            true,
            true,
            false,
            true,
            ""
        );
    }

    /** Devuelve null si no hay archivo. Un valor invalido es un error: adivinar la version podria convertir el mundo. */
    public static LauncherConfig load(Path path) throws IOException {
        if (path == null || !Files.isRegularFile(path)) {
            return null;
        }
        Map<String, String> yml = readFlatYaml(path);
        return new LauncherConfig(
            valid(yml, "mode", ServerMode.fromName(yml.get("mode"))),
            parseLoader(yml, "primary-loader", ModLoader.RUST),
            parseLoader(yml, "secondary-loader", ModLoader.NONE),
            valid(yml, "version", GameVersion.fromVersionString(yml.get("version"))),
            yml.getOrDefault("loader-version", ""),
            yml.getOrDefault("java-executable", ""),
            yml.getOrDefault("jvm-memory", "4G"),
            parseBool(yml, "auto-download", true),
            parseBool(yml, "auto-mitigate", true),
            parseBool(yml, "auto-quarantine-incompatible", false),
            parseBool(yml, "abort-on-critical-incompatibility", true),
            yml.getOrDefault("custom-server-jar", "")
        );
    }

    public LauncherConfig withLoaderVersion(String newLoaderVersion) {
        return new LauncherConfig(mode, primaryLoader, secondaryLoader, version, newLoaderVersion, javaExecutable, jvmMemory,
            autoDownload, autoMitigate, autoQuarantineIncompatible, abortOnCriticalIncompatibility, customServerJar);
    }

    /**
     * Raiz del servidor: {@code baseDir} en nativo; en motores externos, una carpeta propia por motor, cargador y version,
     * para que ninguno abra el mundo o los mods de otro.
     */
    public Path serverDir(Path baseDir, CompatibilityMatrix.SupportPlan plan) {
        if (plan.level() == CompatibilityMatrix.SupportLevel.NATIVE_PURPUR) {
            return baseDir;
        }
        boolean engineHasManyLoaders = plan.engine() == EngineKind.ARCLIGHT || plan.engine() == EngineKind.CUSTOM_JAR;
        return baseDir.resolve("drakes-data").resolve("engines").resolve(plan.engine().key()
            + (engineHasManyLoaders ? "-" + primaryLoader.id() : "") + "-" + version.mcVersion());
    }

    /** Cambia solo la linea loader-version, para no perder comentarios del usuario. */
    static void pinLoaderVersion(Path path, String loaderVersion) throws IOException {
        String pinned = "loader-version: " + quoteYaml(loaderVersion);
        List<String> lines = new ArrayList<>(Files.readAllLines(path, StandardCharsets.UTF_8));
        lines.replaceAll(l -> l.startsWith("loader-version:") ? pinned : l);
        if (!lines.contains(pinned)) {
            lines.add(pinned);
        }
        Files.writeString(path, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
    }

    public void save(Path path) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("# Configuracion del lanzador multi-motor de DrakesPurpur.\n");
        sb.append("# Para volver a abrir el menu interactivo ejecuta el servidor con --select-mode.\n");
        sb.append("# Opciones de mode: RUST_MODS, FORGE, NEOFORGE, FABRIC, PLUGINS_ONLY, MODS_AND_PLUGINS, DUAL_MOD_LOADERS\n");
        sb.append("# Versiones soportadas: 1.21.1, 1.20.1, 1.12.2, 26.1.2, 1.18.2, 1.19.2, 26.4, 26.2\n");
        sb.append("# loader-version vacio: instala la que aceptan mas mods y la guarda aqui. Vacialo otra vez para actualizar.\n");
        sb.append("# Si mas adelante algun mod no acepta la guardada, se cambia sola (con auto-download: false no se toca).\n");
        sb.append("mode: ").append(mode.name()).append('\n');
        sb.append("primary-loader: ").append(primaryLoader.id()).append('\n');
        sb.append("secondary-loader: ").append(secondaryLoader.id()).append('\n');
        sb.append("version: ").append(quoteYaml(version.mcVersion())).append('\n');
        sb.append("loader-version: ").append(quoteYaml(loaderVersion)).append('\n');
        sb.append("java-executable: ").append(quoteYaml(javaExecutable == null ? "" : javaExecutable)).append('\n');
        sb.append("jvm-memory: ").append(quoteYaml(jvmMemory == null || jvmMemory.isBlank() ? "4G" : jvmMemory)).append('\n');
        sb.append("auto-download: ").append(autoDownload).append('\n');
        sb.append("auto-mitigate: ").append(autoMitigate).append('\n');
        sb.append("auto-quarantine-incompatible: ").append(autoQuarantineIncompatible).append('\n');
        sb.append("abort-on-critical-incompatibility: ").append(abortOnCriticalIncompatibility).append('\n');
        sb.append("custom-server-jar: ").append(quoteYaml(customServerJar == null ? "" : customServerJar)).append('\n');
        Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
    }

    private static Map<String, String> readFlatYaml(Path path) throws IOException {
        Map<String, String> map = new LinkedHashMap<>();
        for (String raw : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String v = line.substring(colon + 1).trim();
            Matcher quoted = QUOTED.matcher(v);
            if (quoted.matches()) {
                v = quoted.group(1).equals("'") ? quoted.group(2).replace("''", "'") : quoted.group(2);
            } else {
                v = v.replaceFirst("(^|\\s+)#.*$", "");
            }
            map.put(line.substring(0, colon).trim(), v);
        }
        return map;
    }

    private static <T> T valid(Map<String, String> yml, String key, T parsed) throws IOException {
        if (parsed == null) {
            throw new IOException("valor invalido o ausente en '" + key + "': '" + yml.getOrDefault(key, "") + "'");
        }
        return parsed;
    }

    private static ModLoader parseLoader(Map<String, String> yml, String key, ModLoader def) throws IOException {
        String raw = yml.getOrDefault(key, "");
        if (raw.isBlank()) return def;
        ModLoader loader = ModLoader.fromString(raw);
        return valid(yml, key, loader == ModLoader.NONE && !raw.equalsIgnoreCase("none") ? null : loader);
    }

    private static boolean parseBool(Map<String, String> yml, String key, boolean def) throws IOException {
        String raw = yml.getOrDefault(key, "").toLowerCase(java.util.Locale.ROOT);
        return raw.isBlank() ? def : valid(yml, key, raw.equals("true") ? Boolean.TRUE : raw.equals("false") ? Boolean.FALSE : null);
    }

    private static String quoteYaml(String s) {
        if (s == null || s.isEmpty()) return "\"\"";
        return "'" + s.replace("'", "''") + "'";
    }
}
