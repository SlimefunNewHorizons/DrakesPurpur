package org.purpurmc.purpur.launcher;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Crea la estructura de carpetas y archivos de arranque necesarios para el modo y version elegidos.
 */
public final class WorkspaceProvisioner {

    /** Ajustes de la raiz que hereda un perfil la primera vez: sin ellos se perderian baneos, ops y puerto. */
    private static final List<String> INHERITED_FILES = List.of("eula.txt", "server.properties", "ops.json", "whitelist.json",
        "banned-players.json", "banned-ips.json");

    public record ProvisionResult(List<String> createdPaths, boolean newProfile) {}

    private WorkspaceProvisioner() {}

    public static ProvisionResult provision(Path baseDir, LauncherConfig cfg, CompatibilityMatrix.SupportPlan plan) throws IOException {
        List<String> created = new ArrayList<>();

        Path drakesData = baseDir.resolve("drakes-data");
        ensureDir(drakesData, baseDir, created);

        Path serverDir = cfg.serverDir(baseDir, plan);
        boolean external = plan.level() != CompatibilityMatrix.SupportLevel.NATIVE_PURPUR;
        boolean newProfile = external && !Files.exists(serverDir.resolve("server.properties"));
        ensureDir(serverDir, baseDir, created);
        if (newProfile) {
            for (String name : INHERITED_FILES) {
                Path source = baseDir.resolve(name);
                Path target = serverDir.resolve(name);
                if (Files.isRegularFile(source) && !Files.exists(target)) {
                    Files.copy(source, target);
                    created.add(baseDir.relativize(target).toString());
                }
            }
        }

        if (plan.usesModsDir()) {
            ensureDir(serverDir.resolve("mods"), baseDir, created);
            ensureDir(serverDir.resolve("config"), baseDir, created);
        }
        if (plan.usesPluginsDir()) {
            ensureDir(serverDir.resolve("plugins"), baseDir, created);
        }
        if (cfg.mode() == ServerMode.RUST_MODS) {
            ensureDir(drakesData.resolve("no-plugins"), baseDir, created);
        }
        if (plan.usesConnector()) {
            ensureDir(serverDir.resolve("mods").resolve("connector-replaced"), baseDir, created);
            ensureDir(serverDir.resolve("mods").resolve("incompatible-disabled"), baseDir, created);
        } else if (plan.usesModsDir() && cfg.autoQuarantineIncompatible()) {
            ensureDir(serverDir.resolve("mods").resolve("incompatible-disabled"), baseDir, created);
        }

        // Sin launcher.yml nadie eligio modo: se respeta el mods.yml que tenga el servidor
        if (!external && Files.exists(baseDir.resolve(LauncherConfig.DEFAULT_PATH))) {
            boolean rustEnabled = cfg.mode() == ServerMode.RUST_MODS
                || (cfg.mode() == ServerMode.MODS_AND_PLUGINS && cfg.primaryLoader() == ModLoader.RUST);
            Path modsYml = drakesData.resolve("mods.yml");
            boolean modsYmlNew = !Files.exists(modsYml);
            Files.writeString(modsYml,
                "# Mods Rust de DrakesPurpur: bibliotecas en mods/ (ver /mods).\n"
                    + "# Gestionado por el lanzador segun el modo elegido en drakes-data/launcher.yml.\n"
                    + "enabled: " + rustEnabled + "\n",
                StandardCharsets.UTF_8);
            if (modsYmlNew) {
                created.add(baseDir.relativize(modsYml).toString());
            }
        }

        Path eula = serverDir.resolve("eula.txt");
        if (!Files.exists(eula)) {
            Files.writeString(eula,
                "# By changing the setting below to TRUE you are indicating your agreement to our EULA (https://aka.ms/MinecraftEULA).\n"
                    + "eula=false\n",
                StandardCharsets.UTF_8);
            created.add(baseDir.relativize(eula).toString());
        }

        Path props = serverDir.resolve("server.properties");
        if (!Files.exists(props)) {
            String motd = "DrakesPurpur [" + cfg.mode().title() + " - MC " + cfg.version().mcVersion() + "]";
            Files.writeString(props,
                "# Generado inicialmente por DrakesPurpur Launcher\n"
                    + "motd=" + motd + "\n"
                    + "server-port=25565\n"
                    + "online-mode=true\n"
                    + "level-name=world\n",
                StandardCharsets.UTF_8);
            created.add(baseDir.relativize(props).toString());
        }

        if (external) {
            Path readme = serverDir.resolve("README.txt");
            if (!Files.exists(readme)) {
                Files.writeString(readme,
                    "Perfil de motor externo: " + plan.summary() + "\n"
                        + "Version MC: " + cfg.version().mcVersion() + "\n"
                        + "Java requerido: Java " + plan.requiredJavaMajor() + "\n"
                        + "Esta carpeta es la raiz de este servidor: aqui van sus mods/, plugins/, config/ y world/.\n"
                        + (plan.warningOrReason().isEmpty() ? "" : "Nota: " + plan.warningOrReason() + "\n"),
                    StandardCharsets.UTF_8);
                created.add(baseDir.relativize(readme).toString());
            }
        }

        return new ProvisionResult(created, newProfile);
    }

    private static void ensureDir(Path dir, Path baseDir, List<String> created) throws IOException {
        if (!Files.exists(dir)) {
            Files.createDirectories(dir);
            created.add(baseDir.relativize(dir).toString() + "/");
        }
    }
}
