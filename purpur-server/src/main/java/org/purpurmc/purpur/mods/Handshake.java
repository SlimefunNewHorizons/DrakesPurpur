package org.purpurmc.purpur.mods;

import io.papermc.paper.connection.PlayerConfigurationConnection;
import io.papermc.paper.connection.PlayerConnection;
import io.papermc.paper.event.connection.configuration.AsyncPlayerConnectionConfigureEvent;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

/**
 * Durante la configuración (antes de mandar chunks) comprueba que el cliente tenga el Drakes Rust Loader con los
 * mismos mods: el cliente anuncia el canal {@code drakes:rustmods}, recibe la huella del server y responde con la suya.
 */
final class Handshake implements Listener, PluginMessageListener {
    static final String CHANNEL = "drakes:rustmods";
    private static final String NEEDS_MOD = "Este server usa mods en Rust. Entra con Fabric 26.2 + Drakes Rust Loader y los mismos mods (create_rs).";
    private static final String MISMATCH = "Tus mods en Rust no coinciden con los del server (otra versión, o un mod que agrega bloques).";

    private final Plugin plugin;
    private final String expected;
    private final Map<UUID, CompletableFuture<String>> pending = new ConcurrentHashMap<>();

    private Handshake(Plugin plugin, String expected) {
        this.plugin = plugin;
        this.expected = expected;
    }

    static void register(Plugin plugin, String expected) {
        Handshake h = new Handshake(plugin, expected);
        Bukkit.getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        Bukkit.getMessenger().registerIncomingPluginChannel(plugin, CHANNEL, h);
        Bukkit.getPluginManager().registerEvents(h, plugin);
        DrakesMods.LOG.info("[Mods] handshake activo, huella " + expected.substring(0, 12));
    }

    @EventHandler
    public void onConfigure(AsyncPlayerConnectionConfigureEvent e) {
        PlayerConfigurationConnection c = e.getConnection();
        UUID id = c.getProfile().getId();
        try {
            CompletableFuture<String> reply = new CompletableFuture<>();
            pending.put(id, reply);
            // Directo por la conexión: Fabric no anuncia sus canales a un server Paper, así que sendPluginMessage
            // (que exige el anuncio) no lo enviaría. Un cliente sin el mod ignora el paquete y no responde.
            sendRaw(c, expected.getBytes(StandardCharsets.UTF_8));
            String got = reply.get(5, TimeUnit.SECONDS);
            if (!expected.equals(got)) {
                DrakesMods.LOG.warning("[Mods] " + c.getProfile().getName() + ": huella distinta (" + got + ")");
                c.disconnect(Component.text(MISMATCH));
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            c.disconnect(Component.text(NEEDS_MOD));
        } catch (Exception ex) {
            c.disconnect(Component.text(NEEDS_MOD));
        } finally {
            pending.remove(id);
        }
    }

    private static void sendRaw(PlayerConfigurationConnection c, byte[] data) throws ReflectiveOperationException {
        java.lang.reflect.Field f = io.papermc.paper.connection.PaperCommonConnection.class.getDeclaredField("packetListener");
        f.setAccessible(true);
        var listener = (net.minecraft.server.network.ServerCommonPacketListenerImpl) f.get(c);
        listener.send(new net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket(
            new net.minecraft.network.protocol.common.custom.DiscardedPayload(net.minecraft.resources.Identifier.parse(CHANNEL), data)));
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        // En juego no se usa: el handshake es solo durante la configuración.
    }

    @Override
    public void onPluginMessageReceived(String channel, PlayerConnection connection, byte[] message) {
        if (connection instanceof PlayerConfigurationConnection c) {
            CompletableFuture<String> f = pending.get(c.getProfile().getId());
            if (f != null) {
                f.complete(new String(message, StandardCharsets.UTF_8));
            }
        }
    }
}
