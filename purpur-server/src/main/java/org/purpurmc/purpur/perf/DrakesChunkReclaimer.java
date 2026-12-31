package org.purpurmc.purpur.perf;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import io.papermc.paper.FeatureHooks;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;

/**
 * Reclamador de chunks orientado a presencia de jugadores (inspirado en el principio de bajo
 * consumo de memoria de servidores minimalistas como irongingot).
 * <p>
 * - Reduce el retardo de descarga de chunks tras alejarse el jugador ({@code unload-delay-ticks},
 *   por defecto 40 ticks = 2 s en lugar de 10 s de Paper) una vez arrancados los mundos.
 * - Reclama chunks sin jugadores ni tickets de plugins/force-load en mundos inactivos tras
 *   {@code empty-world-idle-seconds} (o de inmediato bajo presion de heap).
 */
public final class DrakesChunkReclaimer {
    private static final Logger LOGGER = Logger.getLogger("DrakesPerf");

    private static volatile boolean enabled = true;
    private static volatile int unloadDelayTicks = 40;
    private static volatile long emptyWorldIdleMs = 30_000L;
    private static volatile int maxUnloadsPerSweep = 64;
    private static volatile int appliedUnloadDelayTicks = -1;
    private static final AtomicBoolean DELAY_APPLIED = new AtomicBoolean();

    private static final Map<UUID, Long> EMPTY_SINCE = new ConcurrentHashMap<>();
    private static final LongAdder TOTAL_SWEEPS = new LongAdder();
    private static final LongAdder TOTAL_RECLAIMED = new LongAdder();
    private static volatile int lastSweepReclaimed;

    private DrakesChunkReclaimer() {}

    public static void configure(boolean isEnabled, int unloadDelay, int emptyIdleSeconds, int maxUnloads) {
        enabled = isEnabled;
        unloadDelayTicks = unloadDelay;
        emptyWorldIdleMs = Math.max(5, emptyIdleSeconds) * 1000L;
        maxUnloadsPerSweep = Math.max(8, Math.min(512, maxUnloads));
    }

    /** Aplica el retardo de descarga en Moonrise tras cargar los mundos (idempotente). */
    public static void applyUnloadDelayIfConfigured() {
        if (!enabled || unloadDelayTicks <= 0) return;
        if (!DELAY_APPLIED.compareAndSet(false, true)) return;
        int clamped = clampUnloadDelayTicks(unloadDelayTicks);
        try {
            FeatureHooks.setPlayerChunkUnloadDelay(clamped);
            appliedUnloadDelayTicks = clamped;
            LOGGER.info("[ChunkReclaimer] Retardo de descarga por jugador ajustado a " + clamped + " ticks.");
        } catch (Throwable t) {
            DELAY_APPLIED.set(false);
            LOGGER.log(Level.WARNING, "[ChunkReclaimer] No se pudo ajustar unload-delay-ticks: " + t.getMessage());
        }
    }

    /**
     * Ejecuta un barrido incremental en el hilo principal sobre mundos sin jugadores.
     *
     * @return numero aproximado de chunks descargados en este barrido
     */
    public static int tickSweep(long nowMs, boolean forceImmediate) {
        if (!enabled) return 0;
        int reclaimedTotal = 0;
        var worlds = Bukkit.getWorlds();
        for (World w : worlds) {
            UUID id = w.getUID();
            int players = w.getPlayerCount();
            if (players > 0) {
                EMPTY_SINCE.remove(id);
                continue;
            }
            Long prev = EMPTY_SINCE.putIfAbsent(id, nowMs);
            long emptySince = prev == null ? nowMs : prev;
            int chunks = w.getChunkCount();
            if (!shouldSweepWorld(players, chunks, emptySince, nowMs, emptyWorldIdleMs, forceImmediate)) {
                continue;
            }
            if (!(w instanceof CraftWorld cw)) continue;
            reclaimedTotal += reclaimWorld(cw.getHandle(), maxUnloadsPerSweep);
        }
        // Evitar retener UUIDs de mundos descargados
        if (EMPTY_SINCE.size() > worlds.size()) {
            EMPTY_SINCE.keySet().removeIf(uid -> Bukkit.getWorld(uid) == null);
        }
        if (reclaimedTotal > 0) {
            TOTAL_SWEEPS.increment();
            TOTAL_RECLAIMED.add(reclaimedTotal);
            lastSweepReclaimed = reclaimedTotal;
        }
        return reclaimedTotal;
    }

    private static int reclaimWorld(ServerLevel level, int budget) {
        ServerChunkCache cache = level.getChunkSource();
        int before = cache.getFullChunksCount();
        if (before <= 0) return 0;

        cache.purgeUnload();
        int afterPurge = cache.getFullChunksCount();
        if (afterPurge <= 0) {
            return Math.max(0, before - afterPurge);
        }

        LongSet forced = level.getForceLoadedChunks();
        int requested = 0;
        for (PrimitiveIterator.OfLong it = cache.fullChunks.keyIterator(); it.hasNext() && requested < budget;) {
            long key = it.nextLong();
            int cx = CoordinateUtils.getChunkX(key);
            int cz = CoordinateUtils.getChunkZ(key);
            if (forced.contains(ChunkPos.pack(cx, cz))) continue;
            if (!FeatureHooks.getPluginChunkTickets(level, cx, cz).isEmpty()) continue;
            cache.removeTicketWithRadius(TicketType.PLUGIN, new ChunkPos(cx, cz), 1);
            requested++;
        }
        if (requested > 0) {
            cache.purgeUnload();
        }
        int after = cache.getFullChunksCount();
        return Math.max(0, before - after);
    }

    // ---- Funciones puras para pruebas unitarias ----------------------------------------------

    public static int clampUnloadDelayTicks(int configured) {
        return Math.max(1, Math.min(200, configured));
    }

    public static boolean shouldSweepWorld(int playerCount, int chunkCount, long emptySinceMs,
                                           long nowMs, long idleMs, boolean forceImmediate) {
        if (playerCount > 0 || chunkCount <= 0) return false;
        if (forceImmediate) return true;
        return (nowMs - emptySinceMs) >= idleMs;
    }

    /**
     * Calcula los objetivos {view, send, sim} para el gobernador de carga.
     * Garantiza {@code send <= view}, {@code sim <= view} y limites minimos seguros (&gt;= 2).
     */
    public static int[] computeGovernorTargets(int origView, int origSend, int origSim,
                                               int level, int minView, int minSend, int minSim) {
        if (level <= 0) {
            return new int[] {origView, origSend, origSim};
        }
        int floorView = Math.max(2, Math.min(minView, origView));
        int floorSend = Math.max(2, Math.min(minSend, origSend));
        int floorSim = Math.max(2, Math.min(minSim, origSim));
        int view = Math.max(floorView, origView - level);
        int send = Math.min(view, Math.max(floorSend, origSend - level));
        int sim = Math.min(view, Math.max(floorSim, origSim - level));
        return new int[] {view, send, sim};
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static int appliedUnloadDelayTicks() {
        return appliedUnloadDelayTicks;
    }

    public static long totalChunksReclaimed() {
        return TOTAL_RECLAIMED.sum();
    }

    public static long totalSweeps() {
        return TOTAL_SWEEPS.sum();
    }

    public static int lastSweepReclaimed() {
        return lastSweepReclaimed;
    }

    public static String describe() {
        return String.format("enabled=%s unload-delay=%dt (aplicado=%dt) idle=%ds budget=%d | barridos=%d descargados=%d ultimo=%d",
            enabled, unloadDelayTicks, appliedUnloadDelayTicks, emptyWorldIdleMs / 1000L, maxUnloadsPerSweep,
            TOTAL_SWEEPS.sum(), TOTAL_RECLAIMED.sum(), lastSweepReclaimed);
    }
}
