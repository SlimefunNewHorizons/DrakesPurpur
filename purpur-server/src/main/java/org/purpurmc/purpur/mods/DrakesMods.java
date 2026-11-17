package org.purpurmc.purpur.mods;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.purpurmc.purpur.util.MinecraftInternalPlugin;

/**
 * Cargador de mods Rust (estilo PumpkinMC). Los mods viven en {@code mods/} como un solo archivo
 * ({@code .so}, {@code .dll} o {@code .dylib}) y se cargan al arrancar, antes que los plugins.
 * No pasan por el PluginManager de Bukkit: se listan con {@code /mods}.
 */
public final class DrakesMods {
    static final Logger LOG = Logger.getLogger("DrakesMods");
    private static final List<RustMod> MODS = new ArrayList<>();
    private static YamlConfiguration config;
    private static boolean loaded;
    private static boolean enabled;

    private DrakesMods() {}

    /** Fase 1, al arrancar (antes de los plugins y de los mundos): abre las bibliotecas y llama a on_load. */
    public static synchronized void load() {
        if (loaded) {
            return;
        }
        loaded = true;
        config = loadConfig();
        if (!config.getBoolean("enabled", true)) {
            LOG.info("[Mods] desactivados en drakes-data/mods.yml");
            return;
        }
        Path dir = Path.of("mods");
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "[Mods] no se pudo crear mods/", e);
            return;
        }
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : files.filter(DrakesMods::isLibrary).sorted().toList()) {
                RustMod m = RustMod.open(p);
                MODS.add(m);
                LOG.info(m.active()
                    ? "[Mods] " + m.id() + " " + m.version() + " cargado (" + m.registry().blocks().size() + " bloques, "
                        + m.registry().items().size() + " items)"
                    : "[Mods] " + p.getFileName() + " no cargado: " + m.reason());
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "[Mods] no se pudo leer mods/", e);
        }
    }

    /** Fase 2, con Bukkit listo: comando /mods, eventos, recetas, tick y resource pack. */
    public static synchronized void enable() {
        if (enabled) {
            return;
        }
        enabled = true;
        load();
        Bukkit.getCommandMap().register("drakes", new ModsCommand());
        List<RustMod> active = MODS.stream().filter(RustMod::active).toList();
        if (active.isEmpty()) {
            return;
        }
        MinecraftInternalPlugin plugin = new MinecraftInternalPlugin();
        ModWorld world = new ModWorld(active);
        Bukkit.getPluginManager().registerEvents(world, plugin);
        world.registerRecipes();
        Bukkit.getScheduler().runTask(plugin, world::loadExistingChunks);
        Bukkit.getScheduler().runTaskTimer(plugin, world::tick, 1L, 1L);
        ModPackServer.start(active, config, plugin);
    }

    public static synchronized List<RustMod> mods() {
        return List.copyOf(MODS);
    }

    private static boolean isLibrary(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        return Files.isRegularFile(p) && (n.endsWith(".so") || n.endsWith(".dll") || n.endsWith(".dylib"));
    }

    private static YamlConfiguration loadConfig() {
        File file = new File("drakes-data", "mods.yml");
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(file);
        cfg.addDefault("enabled", true);
        cfg.addDefault("pack.port", 8765);
        cfg.addDefault("pack.public-url", "");
        cfg.addDefault("pack.required", true);
        cfg.options().copyDefaults(true);
        cfg.options().setHeader(List.of(
            "Mods Rust de DrakesPurpur: bibliotecas en mods/ (ver /mods).",
            "pack.public-url vacio: se usa http://<host al que se conecto el jugador>:<pack.port>/pack.zip"));
        try {
            file.getParentFile().mkdirs();
            cfg.save(file);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "[Mods] no se pudo guardar drakes-data/mods.yml", e);
        }
        return cfg;
    }
}
