package org.purpurmc.purpur.perf;

import io.papermc.paper.FeatureHooks;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;

/**
 * Reclamador de chunks por presencia de jugadores (idea de irongingot; implementacion propia). APAGADO por defecto.
 * <ul>
 *   <li>Ajusta el retardo de descarga al alejarse un jugador ({@code unload-delay-ticks}). Es global y sustituye a
 *       {@code chunks.delay-chunk-unloads-by} de Paper mientras este activo.</li>
 *   <li>En mundos sin jugadores suelta antes de tiempo los tickets {@code PLUGIN} ({@code World#loadChunk}), que
 *       Bukkit deja caducar solo tras {@code chunk-gc.period-in-ticks} (600 por defecto). Los chunks con force-load o con
 *       {@code addPluginChunkTicket} usan otro tipo de ticket y siguen cargados.</li>
 * </ul>
 * La descarga en si la hace Paper en los ticks siguientes.
 */
public final class DrakesChunkReclaimer {
    private static final Logger LOGGER = Logger.getLogger("DrakesPerf");

    private static volatile boolean enabled;
    private static volatile int unloadDelayTicks = 200;
    private static volatile long emptyWorldIdleMs = 30_000L;
    private static volatile int maxUnloadsPerSweep = 64;
    private static volatile int appliedUnloadDelayTicks = -1;

    private static final Map<UUID, Long> EMPTY_SINCE = new ConcurrentHashMap<>();
    private static volatile long sweeps, released;

    private DrakesChunkReclaimer() {}

    public static void configure(boolean isEnabled, int unloadDelay, int emptyIdleSeconds, int maxUnloads) {
        enabled = isEnabled;
        unloadDelayTicks = unloadDelay;
        emptyWorldIdleMs = Math.max(5, emptyIdleSeconds) * 1000L;
        maxUnloadsPerSweep = Math.max(8, Math.min(512, maxUnloads));
    }

    /**
     * Barrido en el hilo principal sobre los mundos sin jugadores.
     *
     * @return numero de chunks a los que se quito el ticket de plugin (Paper los descarga despues)
     */
    static int tickSweep(long nowMs, boolean forceImmediate) {
        if (!enabled) return 0;
        applyUnloadDelay();
        int total = 0;
        for (World w : Bukkit.getWorlds()) {
            int players = w.getPlayerCount();
            if (players > 0) {
                EMPTY_SINCE.remove(w.getUID());
                continue;
            }
            Long prev = EMPTY_SINCE.putIfAbsent(w.getUID(), nowMs);
            if (shouldSweepWorld(players, w.getChunkCount(), prev == null ? nowMs : prev, nowMs, emptyWorldIdleMs, forceImmediate)) {
                total += releasePluginTickets(((CraftWorld) w).getHandle(), maxUnloadsPerSweep);
            }
        }
        EMPTY_SINCE.keySet().removeIf(id -> Bukkit.getWorld(id) == null);
        if (total > 0) {
            sweeps++;
            released += total;
        }
        return total;
    }

    /** En cada barrido: Paper reescribe este valor global cada vez que carga la configuracion de un mundo. */
    private static void applyUnloadDelay() {
        if (unloadDelayTicks <= 0) return;
        int ticks = clampUnloadDelayTicks(unloadDelayTicks);
        FeatureHooks.setPlayerChunkUnloadDelay(ticks);
        if (appliedUnloadDelayTicks != ticks) {
            appliedUnloadDelayTicks = ticks;
            LOGGER.info("[ChunkReclaimer] Retardo de descarga por jugador: " + ticks + " ticks.");
        }
    }

    private static int releasePluginTickets(ServerLevel level, int budget) {
        var holders = level.moonrise$getChunkTaskScheduler().chunkHolderManager;
        int ticketLevel = ChunkLevel.byStatus(FullChunkStatus.FULL) - 1; // el que pone CraftWorld#loadChunk (radio 1)
        int count = 0;
        for (PrimitiveIterator.OfLong it = level.getChunkSource().fullChunks.keyIterator(); it.hasNext() && count < budget;) {
            if (holders.removeTicketAtLevel(TicketType.PLUGIN, it.nextLong(), ticketLevel, null)) count++;
        }
        return count;
    }

    // ---- funciones puras (con pruebas) -------------------------------------------------------

    static int clampUnloadDelayTicks(int configured) {
        return Math.max(1, Math.min(200, configured));
    }

    static boolean shouldSweepWorld(int playerCount, int chunkCount, long emptySinceMs,
                                    long nowMs, long idleMs, boolean forceImmediate) {
        if (playerCount > 0 || chunkCount <= 0) return false;
        return forceImmediate || nowMs - emptySinceMs >= idleMs;
    }

    /** Objetivos {view, send, sim} del gobernador de carga: send y sim nunca superan a view y nada baja de 2. */
    static int[] computeGovernorTargets(int origView, int origSend, int origSim,
                                        int level, int minView, int minSend, int minSim) {
        if (level <= 0) return new int[] {origView, origSend, origSim};
        int view = Math.max(Math.max(2, Math.min(minView, origView)), origView - level);
        int send = Math.min(view, Math.max(Math.max(2, Math.min(minSend, origSend)), origSend - level));
        int sim = Math.min(view, Math.max(Math.max(2, Math.min(minSim, origSim)), origSim - level));
        return new int[] {view, send, sim};
    }

    public static boolean isEnabled() {
        return enabled;
    }

    /** Retardo aplicado, o -1 si no se ha tocado el de Paper. */
    public static int appliedUnloadDelayTicks() {
        return appliedUnloadDelayTicks;
    }

    public static long sweeps() {
        return sweeps;
    }

    public static long releasedChunks() {
        return released;
    }

    public static String describe() {
        return String.format("enabled=%s unload-delay=%dt (aplicado=%dt) idle=%ds budget=%d | barridos=%d tickets-soltados=%d",
            enabled, unloadDelayTicks, appliedUnloadDelayTicks, emptyWorldIdleMs / 1000L, maxUnloadsPerSweep, sweeps, released);
    }
}
