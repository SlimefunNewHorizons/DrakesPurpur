package org.purpurmc.purpur.launcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Resuelve el JDK adecuado para cada version de Minecraft y ejecuta motores externos
 * (Forge, NeoForge, Fabric, Arclight, Purpur/Paper legacy o Sinytra Connector) dentro de
 * la carpeta de su perfil, donde tambien estan sus {@code libraries/}, {@code mods/} y {@code world/}.
 */
public final class ExternalServerRunner {

    public record JavaResolution(String executable, int detectedMajor, boolean exactMatch) {}

    private static final Pattern JAVA_VERSION = Pattern.compile("version \"(?:1\\.)?(\\d+)");

    private ExternalServerRunner() {}

    public static JavaResolution resolveJavaExecutable(String configuredJava, int requiredMajor) throws IOException {
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String binName = isWin ? "java.exe" : "java";

        if (configuredJava != null && !configuredJava.isBlank()) {
            Path p = Path.of(configuredJava);
            int major = Files.isRegularFile(p) ? probeMajor(p) : -1;
            if (major < 0) {
                throw new IOException("java-executable no es un Java valido: " + configuredJava);
            }
            return new JavaResolution(p.toAbsolutePath().toString(), major, major == requiredMajor);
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

        for (Path root : roots) {
            if (!Files.isDirectory(root)) continue;
            try (Stream<Path> dirs = Files.list(root)) {
                for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                    for (Path home : List.of(dir, dir.resolve("Contents").resolve("Home"))) {
                        Path cand = home.resolve("bin").resolve(binName);
                        if (Files.isRegularFile(cand) && probeMajor(cand) == requiredMajor) {
                            return new JavaResolution(cand.toAbsolutePath().toString(), requiredMajor, true);
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }

        return new JavaResolution(currentBin.toAbsolutePath().toString(), currentMajor, false);
    }

    private static int probeMajor(Path java) {
        try {
            Process p = new ProcessBuilder(java.toString(), "-version").redirectErrorStream(true).start();
            if (!p.waitFor(20, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return -1;
            }
            return parseJavaMajor(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    static int parseJavaMajor(String versionOutput) {
        Matcher m = JAVA_VERSION.matcher(versionOutput);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    public static int launch(Path serverDir, Path launchTarget, LauncherConfig cfg,
                             JavaResolution javaRes, String[] passthroughArgs) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaRes.executable());
        String mem = (cfg.jvmMemory() == null || cfg.jvmMemory().isBlank()) ? "4G" : cfg.jvmMemory().trim();
        cmd.add("-Xmx" + mem);

        String targetName = launchTarget.getFileName().toString().toLowerCase(Locale.ROOT);
        String target = toLaunchArgPath(serverDir, launchTarget);
        if (targetName.endsWith("_args.txt")) {
            cmd.add("@" + target);
        } else {
            cmd.add("-jar");
            cmd.add(target);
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
        pb.directory(serverDir.toFile());
        pb.inheritIO();
        Process p = pb.start();
        return p.waitFor();
    }

    /** Relativa a la carpeta del servidor si se puede: Java lee los @argfile en ANSI y en Windows fallan tildes y espacios. */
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
}
