package org.purpurmc.purpur.launcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Resuelve el JDK adecuado para cada version de Minecraft y ejecuta motores externos
 * (Forge, NeoForge, Fabric, Arclight, Purpur/Paper legacy o Sinytra Connector) en el mismo
 * directorio raiz del servidor para reutilizar {@code mods/}, {@code plugins/}, {@code world/} y {@code server.properties}.
 */
public final class ExternalServerRunner {

    public record JavaResolution(String executable, int detectedMajor, boolean exactMatch) {}

    private ExternalServerRunner() {}

    public static JavaResolution resolveJavaExecutable(String configuredJava, int requiredMajor) {
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String binName = isWin ? "java.exe" : "java";

        if (configuredJava != null && !configuredJava.isBlank()) {
            Path p = Path.of(configuredJava);
            if (Files.isRegularFile(p)) {
                return new JavaResolution(p.toAbsolutePath().toString(), requiredMajor, true);
            }
        }

        int currentMajor = Runtime.version().feature();
        Path currentBin = Path.of(System.getProperty("java.home"), "bin", binName);
        if (currentMajor == requiredMajor && Files.isRegularFile(currentBin)) {
            return new JavaResolution(currentBin.toAbsolutePath().toString(), currentMajor, true);
        }

        List<Path> roots = new ArrayList<>();
        if (isWin) {
            roots.add(Path.of("C:\\Program Files\\Java"));
            roots.add(Path.of("C:\\Program Files\\Eclipse Adoptium"));
            roots.add(Path.of("C:\\Program Files\\Microsoft"));
            String home = System.getProperty("user.home", "");
            if (!home.isBlank()) {
                roots.add(Path.of(home, ".gradle", "jdks"));
            }
        } else {
            roots.add(Path.of("/usr/lib/jvm"));
            roots.add(Path.of("/Library/Java/JavaVirtualMachines"));
        }

        String tokenA = "jdk-" + requiredMajor;
        String tokenB = "java-" + requiredMajor;
        String tokenC = "-" + requiredMajor + ".";
        String tokenD = "_" + requiredMajor + ".";
        for (Path root : roots) {
            if (!Files.isDirectory(root)) continue;
            try (Stream<Path> dirs = Files.list(root)) {
                for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                    String n = dir.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (n.contains(tokenA) || n.contains(tokenB) || n.contains(tokenC) || n.contains(tokenD)) {
                        Path cand = dir.resolve("bin").resolve(binName);
                        if (Files.isRegularFile(cand)) {
                            return new JavaResolution(cand.toAbsolutePath().toString(), requiredMajor, true);
                        }
                        Path macCand = dir.resolve("Contents").resolve("Home").resolve("bin").resolve(binName);
                        if (Files.isRegularFile(macCand)) {
                            return new JavaResolution(macCand.toAbsolutePath().toString(), requiredMajor, true);
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }

        return new JavaResolution(currentBin.toAbsolutePath().toString(), currentMajor, false);
    }

    public static int launch(Path baseDir, Path launchTarget, LauncherConfig cfg,
                             JavaResolution javaRes, String[] passthroughArgs) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaRes.executable());
        String mem = (cfg.jvmMemory() == null || cfg.jvmMemory().isBlank()) ? "4G" : cfg.jvmMemory().trim();
        cmd.add("-Xmx" + mem);

        String targetName = launchTarget.getFileName().toString().toLowerCase(Locale.ROOT);
        if (targetName.endsWith("_args.txt")) {
            Path resolvedArgs = resolveRelativeLibrariesArgsFile(baseDir, launchTarget);
            String argsRef = toLaunchArgPath(baseDir, resolvedArgs);
            int[] counts = verifyArgsFileLibraries(baseDir, resolvedArgs);
            System.out.println("[DrakesLauncher] Args resueltos: " + argsRef
                + " (" + counts[0] + "/" + counts[1] + " librerias verificadas)");
            System.out.flush();
            cmd.add("@" + argsRef);
        } else {
            cmd.add("-jar");
            cmd.add(launchTarget.toAbsolutePath().toString());
        }

        boolean hasNogui = false;
        if (passthroughArgs != null) {
            for (String a : passthroughArgs) {
                if ("--select-mode".equals(a) || "--no-launcher-menu".equals(a)) continue;
                if ("--nogui".equals(a) || "nogui".equals(a)) hasNogui = true;
                cmd.add(a);
            }
        }
        if (!hasNogui) {
            cmd.add("--nogui");
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(baseDir.toFile());
        pb.inheritIO();
        Process p = pb.start();
        return p.waitFor();
    }

    /**
     * Forge y NeoForge escriben rutas relativas ({@code libraries/...}) dentro de {@code unix_args.txt} /
     * {@code win_args.txt}. Como el servidor corre con directorio de trabajo en {@code baseDir}
     * (para compartir {@code mods/}, {@code world/} y {@code server.properties}) mientras el motor vive en
     * {@code drakes-data/engines/<motor>/}, reescribimos esas rutas a rutas relativas desde {@code baseDir}
     * (o absolutas si el motor esta fuera de {@code baseDir}) en {@code drakes_resolved_args.txt}.
     * Usar rutas relativas desde {@code baseDir} evita espacios, tildes/UTF-8 en Windows (@argfile usa ANSI)
     * y mantiene lineas compactas.
     */
    static Path resolveRelativeLibrariesArgsFile(Path argsFile) throws IOException {
        return resolveRelativeLibrariesArgsFile(null, argsFile);
    }

    static Path resolveRelativeLibrariesArgsFile(Path baseDir, Path argsFile) throws IOException {
        Path absArgs = argsFile.toAbsolutePath().normalize();
        Path librariesDir = findAncestorNamed(absArgs, "libraries");
        if (librariesDir == null) {
            return absArgs;
        }
        String libRef = toLaunchArgPath(baseDir, librariesDir);
        String content = Files.readString(absArgs, StandardCharsets.UTF_8);
        String rewritten = rewriteArgsContent(content, libRef);
        Path out = absArgs.resolveSibling("drakes_resolved_args.txt");
        Files.writeString(out, rewritten, StandardCharsets.UTF_8);
        return out;
    }

    static String toLaunchArgPath(Path baseDir, Path target) {
        Path absTarget = target.toAbsolutePath().normalize();
        if (baseDir != null) {
            Path absBase = baseDir.toAbsolutePath().normalize();
            if (absTarget.startsWith(absBase) && !absTarget.equals(absBase)) {
                return absBase.relativize(absTarget).toString().replace('\\', '/');
            }
        }
        return absTarget.toString().replace('\\', '/');
    }

    static int[] verifyArgsFileLibraries(Path baseDir, Path resolvedArgsFile) {
        int found = 0;
        int total = 0;
        try {
            Path absBase = baseDir != null ? baseDir.toAbsolutePath().normalize() : Path.of(".").toAbsolutePath().normalize();
            String content = Files.readString(resolvedArgsFile, StandardCharsets.UTF_8);
            for (String rawLine : content.split("\\R")) {
                String trimmed = rawLine.trim();
                if (trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length() >= 2) {
                    trimmed = trimmed.substring(1, trimmed.length() - 1);
                }
                if (trimmed.startsWith("-DlegacyClassPath=")) {
                    String val = trimmed.substring("-DlegacyClassPath=".length());
                    if (val.isEmpty()) continue;
                    String sep = val.contains(";") ? ";" : ":";
                    for (String entry : val.split(java.util.regex.Pattern.quote(sep))) {
                        if (entry.isBlank()) continue;
                        total++;
                        Path p = Path.of(entry);
                        if (!p.isAbsolute()) p = absBase.resolve(p).normalize();
                        if (Files.isRegularFile(p)) found++;
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return new int[]{found, total};
    }

    static String rewriteArgsContent(String content, String absLibrariesPath) {
        String lib = absLibrariesPath.endsWith("/") ? absLibrariesPath.substring(0, absLibrariesPath.length() - 1) : absLibrariesPath;
        StringBuilder out = new StringBuilder(content.length() + 512);
        for (String rawLine : content.split("\\R", -1)) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                out.append(rawLine).append('\n');
                continue;
            }
            String[] tokens = trimmed.split("\\s+");
            StringBuilder lineOut = new StringBuilder(rawLine.length() + 64);
            for (int i = 0; i < tokens.length; i++) {
                if (i > 0) lineOut.append(' ');
                lineOut.append(rewriteArgsToken(tokens[i], lib));
            }
            out.append(lineOut).append('\n');
        }
        return out.toString();
    }

    private static String rewriteArgsToken(String token, String lib) {
        if (token.startsWith("-")) {
            int eq = token.indexOf('=');
            if (eq > 0) {
                String prefix = token.substring(0, eq + 1);
                String value = token.substring(eq + 1);
                if (containsRelativeLibrariesRef(value)) {
                    return quoteIfSpaces(prefix + rewritePathList(value, lib));
                }
                return token;
            }
        }
        if (containsRelativeLibrariesRef(token)) {
            return quoteIfSpaces(rewritePathList(token, lib));
        }
        return token;
    }

    private static boolean containsRelativeLibrariesRef(String value) {
        return "libraries".equals(value)
            || value.startsWith("libraries/")
            || value.startsWith("libraries\\")
            || value.contains(":libraries/")
            || value.contains(":libraries\\")
            || value.contains(";libraries/")
            || value.contains(";libraries\\");
    }

    private static String rewritePathList(String value, String lib) {
        if ("libraries".equals(value)) {
            return lib;
        }
        String sep = value.contains(";") ? ";" : ":";
        String[] parts = value.split(java.util.regex.Pattern.quote(sep), -1);
        StringBuilder joined = new StringBuilder(value.length() + parts.length * lib.length());
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) joined.append(sep);
            String p = parts[i];
            if ("libraries".equals(p)) {
                joined.append(lib);
            } else if (p.startsWith("libraries/") || p.startsWith("libraries\\")) {
                joined.append(lib).append('/').append(p.substring("libraries/".length()).replace('\\', '/'));
            } else {
                joined.append(p);
            }
        }
        return joined.toString();
    }

    private static String quoteIfSpaces(String token) {
        if (token.indexOf(' ') >= 0 && !(token.startsWith("\"") && token.endsWith("\""))) {
            return "\"" + token + "\"";
        }
        return token;
    }

    private static Path findAncestorNamed(Path p, String name) {
        Path cur = p.getParent();
        while (cur != null) {
            if (cur.getFileName() != null && cur.getFileName().toString().equals(name)) {
                return cur;
            }
            cur = cur.getParent();
        }
        return null;
    }
}
