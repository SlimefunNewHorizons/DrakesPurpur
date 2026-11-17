package org.purpurmc.purpur.mods;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.plugin.Plugin;

/** Sirve el resource pack de los mods por HTTP y lo envía a cada jugador al entrar. */
final class ModPackServer implements Listener {
    private static final UUID PACK_ID = UUID.nameUUIDFromBytes("drakes-mods".getBytes(StandardCharsets.UTF_8));
    private static final EnumSet<PlayerResourcePackStatusEvent.Status> REJECTED = EnumSet.of(
        PlayerResourcePackStatusEvent.Status.DECLINED,
        PlayerResourcePackStatusEvent.Status.FAILED_DOWNLOAD,
        PlayerResourcePackStatusEvent.Status.INVALID_URL,
        PlayerResourcePackStatusEvent.Status.FAILED_RELOAD,
        PlayerResourcePackStatusEvent.Status.DISCARDED);

    private final byte[] hash;
    private final int port;
    private final String publicUrl;
    private final boolean required;

    private ModPackServer(byte[] hash, int port, String publicUrl, boolean required) {
        this.hash = hash;
        this.port = port;
        this.publicUrl = publicUrl;
        this.required = required;
    }

    static void start(List<RustMod> mods, YamlConfiguration cfg, Plugin plugin) {
        Map<String, byte[]> files = new TreeMap<>();
        for (RustMod m : mods) {
            files.putAll(m.registry().assets());
            files.putAll(ModPack.itemDefinitions(m.registry()));
        }
        if (files.isEmpty()) {
            return;
        }
        byte[] zip = ModPack.build(files, packFormat());
        int port = cfg.getInt("pack.port", 8765);
        try {
            HttpServer http = HttpServer.create(new InetSocketAddress(port), 0);
            http.createContext("/pack.zip", ex -> {
                ex.getResponseHeaders().add("Content-Type", "application/zip");
                ex.sendResponseHeaders(200, zip.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(zip);
                }
            });
            http.start();
        } catch (IOException e) {
            DrakesMods.LOG.log(Level.SEVERE, "[Mods] no se pudo abrir el puerto " + port + " para el resource pack", e);
            return;
        }
        ModPackServer server = new ModPackServer(ModPack.sha1(zip), port, cfg.getString("pack.public-url", ""),
            cfg.getBoolean("pack.required", true));
        Bukkit.getPluginManager().registerEvents(server, plugin);
        DrakesMods.LOG.info("[Mods] resource pack: " + files.size() + " archivos, " + zip.length / 1024 + " KiB, SHA-1 "
            + ModPack.sha1Hex(zip) + ", puerto " + port);
    }

    private String url(Player p) {
        if (publicUrl != null && !publicUrl.isBlank()) {
            return publicUrl;
        }
        InetSocketAddress vh = p.getVirtualHost();
        String host = vh != null ? vh.getHostString() : Bukkit.getIp();
        if (host == null || host.isBlank()) {
            host = "127.0.0.1";
        }
        return "http://" + host + ":" + port + "/pack.zip";
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        p.addResourcePack(PACK_ID, url(p), hash, "Texturas de los mods de DrakesPurpur (Create).", required);
    }

    @EventHandler
    public void onStatus(PlayerResourcePackStatusEvent e) {
        if (required && PACK_ID.equals(e.getID()) && REJECTED.contains(e.getStatus())) {
            e.getPlayer().kick(Component.text("Este server necesita el pack de texturas de los mods (" + e.getStatus() + ")."));
        }
    }

    /** Formato del pack de cliente de esta versión, leído del propio server para no adivinarlo. */
    static int packFormat() {
        try {
            Class<?> packType = Class.forName("net.minecraft.server.packs.PackType");
            Object client = packType.getField("CLIENT_RESOURCES").get(null);
            Object version = Class.forName("net.minecraft.SharedConstants").getMethod("getCurrentVersion").invoke(null);
            Object v = Class.forName("net.minecraft.WorldVersion").getMethod("packVersion", packType).invoke(version, client);
            return v instanceof Integer i ? i : (Integer) v.getClass().getMethod("major").invoke(v);
        } catch (ReflectiveOperationException | RuntimeException e) {
            DrakesMods.LOG.log(Level.WARNING, "[Mods] no se pudo leer el formato del pack; uso 75", e);
            return 75;
        }
    }
}
