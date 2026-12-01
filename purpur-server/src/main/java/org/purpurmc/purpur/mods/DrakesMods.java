package org.purpurmc.purpur.mods;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import net.minecraft.server.MinecraftServer;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.purpurmc.purpur.util.MinecraftInternalPlugin;

/**
 * Cargador de mods Rust (estilo PumpkinMC) con bloques reales. Los mods viven en {@code mods/} como un solo archivo
 * ({@code .so}, {@code .dll} o {@code .dylib}). Orden de arranque:
 * <ol>
 *   <li>{@link #load()} (Main, antes de los plugins): abre los mods y escribe su data pack en el mundo.</li>
 *   <li>{@link #registerContent()} (Bootstrap, antes de congelar los registros): bloques, ítems y block entity.</li>
 *   <li>{@link #enable()} (con Bukkit listo): {@code /mods}, tick de los mods y handshake con el cliente.</li>
 * </ol>
 * Los jugadores necesitan Fabric 26.2 + Drakes Rust Loader con los mismos mods (lo comprueba {@link Handshake}).
 */
public final class DrakesMods {
    static final Logger LOG = Logger.getLogger("DrakesMods");
    private static final List<RustMod> MODS = new ArrayList<>();
    private static boolean loaded;
    private static boolean registered;
    private static boolean enabled;

    private DrakesMods() {}

    public static synchronized void load() {
        if (loaded) {
            return;
        }
        loaded = true;
        YamlConfiguration config = loadConfig();
        if (!config.getBoolean("enabled", true)) {
            LOG.info("[Mods] desactivados en drakes-data/mods.yml");
            return;
        }
        Path dir = Path.of("mods");
        try {
            Files.createDirectories(dir);
            try (Stream<Path> files = Files.list(dir)) {
                for (Path p : files.filter(DrakesMods::isLibrary).toList()) {
                    RustMod m = RustMod.open(p);
                    MODS.add(m);
                    LOG.info(m.active()
                        ? "[Mods] " + m.id() + " " + m.version() + " cargado (" + m.registry().blocks().size() + " bloques, "
                            + m.registry().items().size() + " items)"
                        : "[Mods] " + p.getFileName() + " no cargado: " + m.reason());
                }
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, "[Mods] no se pudo leer mods/", e);
        }
        // Mismo orden que el Drakes Rust Loader de Fabric: por id.
        MODS.sort(Comparator.comparing(RustMod::id));
        writeDataPack();
    }

    /** Se llama desde Bootstrap, justo antes de que Minecraft congele los registros. */
    public static synchronized void registerContent() {
        if (registered) {
            return;
        }
        registered = true;
        load();
        List<RustMod> active = active();
        if (!active.isEmpty()) {
            Registration.registerAll(active);
            LOG.info("[Mods] contenido registrado de " + active.size() + " mod(s)");
        }
    }

    public static synchronized void enable() {
        if (enabled) {
            return;
        }
        enabled = true;
        Bukkit.getCommandMap().register("drakes", new ModsCommand());
        Bukkit.getCommandMap().register("drakes", new ContraptionProbeCommand());
        List<RustMod> active = active();
        if (active.isEmpty() || Registration.blockEntityType() == null) {
            return;
        }
        MinecraftInternalPlugin plugin = new MinecraftInternalPlugin();
        try {
            RustBlockState.register();
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.log(java.util.logging.Level.SEVERE, "[Mods] no se pudo registrar el estado de Bukkit de los bloques: romperlos va a fallar", e);
        }
        ModWorld.init(active);
        // Tablero de valores: el cliente Fabric manda drakes:value (JSON {x,y,z,row,value}); ModWorld lo valida.
        Bukkit.getMessenger().registerIncomingPluginChannel(plugin, "drakes:value", (channel, player, message) ->
            ModWorld.get().value(((org.bukkit.craftbukkit.entity.CraftPlayer) player).getHandle(),
                new String(message, java.nio.charset.StandardCharsets.UTF_8)));
        // Pedido de la lista de una contrapción (long controlador, int versión; los bytes de ContraptionRequestPayload.CODEC).
        Bukkit.getMessenger().registerIncomingPluginChannel(plugin, "drakes:contraption_request", (channel, player, message) -> {
            if (message.length == 12) {
                java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(message);
                ModWorld.get().contraptionRequest(((org.bukkit.craftbukkit.entity.CraftPlayer) player).getHandle(), b.getLong(), b.getInt());
            }
        });
        Bukkit.getScheduler().runTaskTimer(plugin, () -> ModWorld.get().tick(MinecraftServer.getServer()), 1L, 1L);
        Handshake.register(plugin, Registration.fingerprint());
        // Ítems que marcan bloques (el brazo): el clic avisa al mod en vez de usar el bloque.
        Bukkit.getPluginManager().registerEvents(new Selects(), plugin);
        Bukkit.getPluginManager().registerEvents(new ContraptionTicks(), plugin);
    }

    /** Contrapciones: fin real del tick y antes de guardar un mundo (también al apagar: guarda los mundos con WorldSaveEvent). */
    public static final class ContraptionTicks implements org.bukkit.event.Listener {
        @org.bukkit.event.EventHandler
        public void onTickEnd(com.destroystokyo.paper.event.server.ServerTickEndEvent e) {
            ModWorld.get().endTick();
        }

        @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.LOWEST)
        public void onSave(org.bukkit.event.world.WorldSaveEvent e) {
            ModWorld.get().flush();
        }
    }

    public static synchronized List<RustMod> mods() {
        return List.copyOf(MODS);
    }

    private static List<RustMod> active() {
        return MODS.stream().filter(RustMod::active).toList();
    }

    private static boolean isLibrary(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        return Files.isRegularFile(p) && (n.endsWith(".so") || n.endsWith(".dll") || n.endsWith(".dylib"));
    }

    /** Loot tables y recetas como data pack del mundo; Minecraft activa solo los packs nuevos al cargar el mundo. */
    private static void writeDataPack() {
        List<RustMod> active = active();
        Path pack = Path.of(levelName(), "datapacks", "drakes_rust_mods");
        try {
            if (Files.exists(pack)) {
                try (Stream<Path> walk = Files.walk(pack)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        Files.delete(p);
                    }
                }
            }
            if (active.isEmpty()) {
                return;
            }
            Files.createDirectories(pack);
            int[] f = dataPackFormat();
            String fmt = "[" + f[0] + "," + f[1] + "]";
            Files.writeString(pack.resolve("pack.mcmeta"),
                "{\"pack\":{\"description\":\"Mods Rust de DrakesPurpur\",\"min_format\":" + fmt + ",\"max_format\":" + fmt + "}}");
            for (RustMod m : active) {
                for (Map.Entry<String, byte[]> e : m.registry().data().entrySet()) {
                    Path out = pack.resolve(e.getKey());
                    Files.createDirectories(out.getParent());
                    Files.write(out, e.getValue());
                }
            }
        } catch (IOException e) {
            LOG.log(Level.SEVERE, "[Mods] no se pudo escribir el data pack de los mods", e);
        }
    }

    private static String levelName() {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of("server.properties"))) {
            props.load(in);
        } catch (IOException ignored) {
            // primer arranque: server.properties todavía no existe
        }
        return props.getProperty("level-name", "world");
    }

    /** Formato (mayor, menor) de data pack de esta versión, leído del propio server. */
    private static int[] dataPackFormat() {
        try {
            Object v = net.minecraft.SharedConstants.getCurrentVersion().packVersion(net.minecraft.server.packs.PackType.SERVER_DATA);
            if (v instanceof Integer i) {
                return new int[] {i, 0};
            }
            int major = (Integer) v.getClass().getMethod("major").invoke(v);
            int minor = (Integer) v.getClass().getMethod("minor").invoke(v);
            return new int[] {major, minor};
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOG.log(Level.WARNING, "[Mods] no se pudo leer el formato de data pack", e);
            return new int[] {100, 0};
        }
    }

    private static YamlConfiguration loadConfig() {
        File file = new File("drakes-data", "mods.yml");
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(file);
        cfg.addDefault("enabled", true);
        cfg.options().copyDefaults(true);
        cfg.options().setHeader(List.of("Mods Rust de DrakesPurpur: bibliotecas en mods/ (ver /mods).",
            "Los jugadores necesitan Fabric 26.2 + Drakes Rust Loader con los mismos mods."));
        try {
            file.getParentFile().mkdirs();
            cfg.save(file);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "[Mods] no se pudo guardar drakes-data/mods.yml", e);
        }
        return cfg;
    }
}
