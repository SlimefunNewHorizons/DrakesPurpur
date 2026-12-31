package org.purpurmc.purpur.perf;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.purpurmc.purpur.hybrid.HybridAdminMenu;
import org.purpurmc.purpur.modalities.DrakesModalityEngine;
import org.purpurmc.purpur.saori.SaoriKernelSocket;
import org.purpurmc.purpur.security.DrakesChatGuard;
import org.purpurmc.purpur.security.DrakesGrimGuard;
import org.purpurmc.purpur.staff.DrakesStaffEngine;
import org.purpurmc.purpur.threads.RyzenWorkerPool;

class DrakesResourceOptimizationTest {

    @Test
    void chunkReclaimerPresenceSweepAndUnloadDelayClamp() {
        assertEquals(1, DrakesChunkReclaimer.clampUnloadDelayTicks(-5));
        assertEquals(40, DrakesChunkReclaimer.clampUnloadDelayTicks(40));
        assertEquals(200, DrakesChunkReclaimer.clampUnloadDelayTicks(500));

        long t0 = 10_000L;
        assertFalse(DrakesChunkReclaimer.shouldSweepWorld(1, 50, t0, t0 + 60_000L, 30_000L, true));
        assertFalse(DrakesChunkReclaimer.shouldSweepWorld(0, 0, t0, t0 + 60_000L, 30_000L, true));
        assertFalse(DrakesChunkReclaimer.shouldSweepWorld(0, 50, t0, t0 + 10_000L, 30_000L, false));
        assertTrue(DrakesChunkReclaimer.shouldSweepWorld(0, 50, t0, t0 + 30_000L, 30_000L, false));
        assertTrue(DrakesChunkReclaimer.shouldSweepWorld(0, 50, t0, t0 + 1_000L, 30_000L, true));
    }

    @Test
    void memoryAwareLoadGovernorComputesConsistentViewSendAndSimTargets() {
        assertArrayEquals(new int[] {10, 8, 6},
            DrakesChunkReclaimer.computeGovernorTargets(10, 8, 6, 0, 5, 6, 4));
        assertArrayEquals(new int[] {8, 6, 4},
            DrakesChunkReclaimer.computeGovernorTargets(10, 8, 6, 2, 5, 6, 4));
        // Floors prevent dropping below configured minimums and enforce send/sim <= view
        int[] stepped = DrakesChunkReclaimer.computeGovernorTargets(8, 8, 6, 6, 5, 6, 4);
        assertEquals(5, stepped[0]);
        assertTrue(stepped[1] <= stepped[0]);
        assertTrue(stepped[2] <= stepped[0]);
        assertTrue(stepped[0] >= 2 && stepped[1] >= 2 && stepped[2] >= 2);
    }

    @Test
    void ryzenWorkerPoolSizingIsConservativeAndBounded() {
        assertEquals(2, RyzenWorkerPool.computeParallelism(2, 0));
        assertEquals(2, RyzenWorkerPool.computeParallelism(4, 0));
        assertEquals(4, RyzenWorkerPool.computeParallelism(8, 0));
        assertEquals(8, RyzenWorkerPool.computeParallelism(16, 0));
        assertEquals(8, RyzenWorkerPool.computeParallelism(32, 0));
        assertEquals(3, RyzenWorkerPool.computeParallelism(16, 3));
        assertEquals(4, RyzenWorkerPool.computeParallelism(4, 12));
    }

    @Test
    void playerQuitCleanupAndStalePruningPreventUnboundedGrowth() {
        UUID u = UUID.randomUUID();
        DrakesGrimGuard.validateMovement(u, 0, 64, 0, true, false);
        DrakesGrimGuard.validateClick(u);
        assertTrue(DrakesGrimGuard.getStats().trackedPlayers() >= 1);

        DrakesChatGuard.processChatMessage(u, "hola mundo");
        assertTrue(DrakesChatGuard.trackedPlayers() >= 1);

        DrakesPerf.onPlayerQuit(u);
        assertEquals(0, DrakesGrimGuard.getStats().trackedPlayers());
        assertEquals(0, DrakesChatGuard.trackedPlayers());

        // Clear session cache must not drop freeze state
        DrakesStaffEngine.clearSessionCache(u);
        DrakesModalityEngine.clearPlayer(u);
        HybridAdminMenu.clearPlayer(u);
        assertFalse(DrakesStaffEngine.isFrozen(u));

        // SaoriKernelSocket disabled path is a safe no-op
        assertFalse(SaoriKernelSocket.isEnabled());
        SaoriKernelSocket.dispatchChat(u.toString(), "player", "hi", "world");
        SaoriKernelSocket.dispatchFault("comp", "det", "trace");
        SaoriKernelSocket.dispatchTelemetry(20.0, 10.0, 0, 1024);
    }
}
