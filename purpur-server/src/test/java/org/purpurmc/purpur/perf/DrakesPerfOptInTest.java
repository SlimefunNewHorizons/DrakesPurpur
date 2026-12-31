package org.purpurmc.purpur.perf;

import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.purpurmc.purpur.hybrid.lod.HorizonLodCache;
import org.purpurmc.purpur.hybrid.lod.HorizonLodProtocol;
import org.purpurmc.purpur.security.DrakesChatGuard;
import org.purpurmc.purpur.threads.RyzenWorkerPool;

import static org.junit.jupiter.api.Assertions.*;

/** Las piezas opcionales vienen apagadas y, apagadas, el servidor se comporta como produccion. */
class DrakesPerfOptInTest {
    private static final UUID WORLD = UUID.randomUUID();

    private static YamlConfiguration template() throws Exception {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.loadFromString(DrakesPerf.DEFAULT_YML);
        return cfg;
    }

    private static List<HorizonLodProtocol.Column> tile() {
        var column = new HorizonLodProtocol.Column(new HorizonLodProtocol.Surface(63, 9, null, "minecraft:plains"),
            List.of(new HorizonLodProtocol.Span(-64, 63, 1, "minecraft:plains", 0)));
        return Collections.nCopies(HorizonLodProtocol.SIDE * HorizonLodProtocol.SIDE, column);
    }

    @AfterEach
    void restoreDefaults() {
        DrakesPerf.configureOptional(new YamlConfiguration());
        HorizonLodCache.global().clear();
    }

    @Test
    void templateShipsEveryOptionalPieceDisabled() throws Exception {
        YamlConfiguration cfg = template();
        assertTrue(cfg.isBoolean("chunk-reclaimer.enabled"));
        assertFalse(cfg.getBoolean("chunk-reclaimer.enabled"));
        assertEquals(200, cfg.getInt("chunk-reclaimer.unload-delay-ticks"));
        assertTrue(cfg.isBoolean("memory-guard.enabled"));
        assertFalse(cfg.getBoolean("memory-guard.enabled"));
        assertTrue(cfg.isBoolean("native.hybrid.offheap-cache"));
        assertFalse(cfg.getBoolean("native.hybrid.offheap-cache"));
        assertTrue(cfg.isInt("workers.max-threads"));
        assertEquals(0, cfg.getInt("workers.max-threads"));
        assertEquals(0.0, cfg.getDouble("load-governor.heap-high-percent", -1));
        assertEquals(0, cfg.getInt("load-governor.min-view-distance", -1));
    }

    @Test
    void templateAndOldFileWithoutTheNewKeysBothKeepProductionState() throws Exception {
        for (YamlConfiguration cfg : List.of(template(), new YamlConfiguration())) {
            DrakesPerf.configureOptional(cfg);
            assertFalse(DrakesChunkReclaimer.isEnabled());
            assertTrue(DrakesChunkReclaimer.describe().contains("unload-delay=200t"), DrakesChunkReclaimer.describe());
            assertEquals(Math.max(4, Runtime.getRuntime().availableProcessors() - 2), RyzenWorkerPool.getParallelism());
            assertEquals("java-heap", HorizonLodCache.global().backendName());
            assertEquals(HorizonLodCache.DEFAULT_MAX_ENTRIES, HorizonLodCache.global().maxEntries());
        }
    }

    @Test
    void disabledPiecesTouchNeitherUnloadDelayNorCachesNorSessionsUnderFullHeap() {
        List<HorizonLodProtocol.Column> tile = tile();
        HorizonLodCache.global().put(WORLD, 0, 0, 1, tile);
        UUID player = UUID.randomUUID();
        DrakesChatGuard.processChatMessage(player, "hola");
        try {
            YamlConfiguration off = new YamlConfiguration();
            DrakesPerf.reclaim(off, Long.MAX_VALUE / 2, 100.0); // sin servidor: tocar Bukkit aqui lanzaria una excepcion
            assertEquals(-1, DrakesChunkReclaimer.appliedUnloadDelayTicks());
            assertSame(tile.getFirst(), HorizonLodCache.global().get(WORLD, 0, 0, 1).getFirst());
            assertEquals(1, DrakesChatGuard.trackedPlayers());
        } finally {
            DrakesChatGuard.clearPlayer(player);
        }
    }

    @Test
    void memoryGuardTrimsOnlyWhenEnabledAndAboveTheThreshold() {
        HorizonLodCache.global().put(WORLD, 0, 0, 1, tile());
        YamlConfiguration on = new YamlConfiguration();
        on.set("memory-guard.enabled", true);
        long now = System.currentTimeMillis();
        DrakesPerf.reclaim(on, now, 84.9);
        assertEquals(1, HorizonLodCache.global().size());
        DrakesPerf.reclaim(on, now, 85.0);
        assertEquals(0, HorizonLodCache.global().size());
    }

    @Test
    void governorKeepsProductionTargetsAndTriggerUnlessOptedIn() {
        int[] original = {10, 8, 6}; // {view, send, sim}
        assertArrayEquals(new int[] {10, 6, 4}, DrakesPerf.governorTargets(original, 2, 0, 6, 4));
        assertArrayEquals(new int[] {10, 6, 3}, DrakesPerf.governorTargets(original, 6, 0, 6, 3));
        assertArrayEquals(new int[] {4, 12, 6}, DrakesPerf.governorTargets(new int[] {4, 12, 6}, 0, 0, 6, 4));
        assertArrayEquals(new int[] {4, 11, 5}, DrakesPerf.governorTargets(new int[] {4, 12, 6}, 1, 0, 6, 4));
        assertArrayEquals(new int[] {8, 6, 4}, DrakesPerf.governorTargets(original, 2, 5, 6, 4));

        assertFalse(DrakesPerf.heapOver(100.0, 0.0));
        assertTrue(DrakesPerf.heapOver(83.0, 82.0));
    }
}
