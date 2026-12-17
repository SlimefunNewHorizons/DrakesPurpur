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

    public record ProvisionResult(List<String> createdPaths, Path engineDir) {}

    private WorkspaceProvisioner() {}

    public static ProvisionResult provision(Path baseDir, LauncherConfig cfg, CompatibilityMatrix.SupportPlan plan) throws IOException {
        List<String> created = new ArrayList<>();

        Path drakesData = baseDir.resolve("drakes-data");
        ensureDir(drakesData, baseDir, created);

        if (plan.usesModsDir()) {
            ensureDir(baseDir.resolve("mods"), baseDir, created);
            ensureDir(baseDir.resolve("config"), baseDir, created);
        }
        if (plan.usesPluginsDir()) {
            ensureDir(baseDir.resolve("plugins"), baseDir, created);
        }
        if (cfg.mode() == ServerMode.RUST_MODS) {
            ensureDir(drakesData.resolve("no-plugins"), baseDir, created);
        }
        if (plan.usesConnector()) {
            ensureDir(baseDir.resolve("mods").resolve("connector-replaced"), baseDir, created);
            ensureDir(baseDir.resolve("mods").resolve("incompatible-disabled"), baseDir, created);
        } else if (plan.usesModsDir() && cfg.autoQuarantineIncompatible()) {
            ensureDir(baseDir.resolve("mods").resolve("incompatible-disabled"), baseDir, created);
        }

        // Configurar drakes-data/mods.yml para que DrakesMods solo cargue Rust en modos con Rust activo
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

        Path eula = baseDir.resolve("eula.txt");
        if (!Files.exists(eula)) {
            Files.writeString(eula,
                "# By changing the setting below to TRUE you are indicating your agreement to our EULA (https://aka.ms/MinecraftEULA).\n"
                    + "eula=false\n",
                StandardCharsets.UTF_8);
            created.add("eula.txt");
        }

        Path props = baseDir.resolve("server.properties");
        if (!Files.exists(props)) {
            String motd = "DrakesPurpur [" + cfg.mode().title() + " - MC " + cfg.version().mcVersion() + "]";
            Files.writeString(props,
                "# Generado inicialmente por DrakesPurpur Launcher\n"
                    + "motd=" + motd + "\n"
                    + "server-port=25565\n"
                    + "online-mode=true\n"
                    + "level-name=world\n",
                StandardCharsets.UTF_8);
            created.add("server.properties");
        }

        Path engineDir = null;
        if (plan.level() != CompatibilityMatrix.SupportLevel.NATIVE_PURPUR) {
            engineDir = drakesData.resolve("engines").resolve(plan.engine().key() + "-" + cfg.version().mcVersion());
            ensureDir(engineDir, baseDir, created);
            Path readme = engineDir.resolve("README.txt");
            if (!Files.exists(readme)) {
                Files.writeString(readme,
                    "Perfil de motor externo: " + plan.summary() + "\n"
                        + "Version MC: " + cfg.version().mcVersion() + "\n"
                        + "Java requerido: Java " + plan.requiredJavaMajor() + "\n"
                        + "Directorio raiz del servidor (mods/, plugins/, world/): " + baseDir.toAbsolutePath() + "\n"
                        + (plan.warningOrReason().isEmpty() ? "" : "Nota: " + plan.warningOrReason() + "\n"),
                    StandardCharsets.UTF_8);
                created.add(baseDir.relativize(readme).toString());
            }
        }

        return new ProvisionResult(created, engineDir);
    }

    private static void ensureDir(Path dir, Path baseDir, List<String> created) throws IOException {
        if (!Files.exists(dir)) {
            Files.createDirectories(dir);
            created.add(baseDir.relativize(dir).toString() + "/");
        }
    }
}
