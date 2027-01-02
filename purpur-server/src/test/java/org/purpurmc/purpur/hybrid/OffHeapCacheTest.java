package org.purpurmc.purpur.hybrid;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.purpurmc.purpur.hybrid.lod.HorizonLodCache;
import org.purpurmc.purpur.hybrid.lod.HorizonLodProtocol;
import org.purpurmc.purpur.nativelib.HybridNative;

class OffHeapCacheTest {

    private static byte[] repetitiveTerrain(int size) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) {
            b[i] = (byte) (i % 32 < 24 ? 1 : (i & 7));
        }
        return b;
    }

    private static byte[] incompressible(int size, long seed) {
        Random r = new Random(seed);
        byte[] b = new byte[size];
        r.nextBytes(b);
        return b;
    }

    private static List<HorizonLodProtocol.Column> sampleTile(int seed) {
        List<HorizonLodProtocol.Column> cols = new ArrayList<>(256);
        for (int i = 0; i < 256; i++) {
            var surf = new HorizonLodProtocol.Surface(62 + (i + seed) % 3, 9,
                i % 6 == 0 ? new HorizonLodProtocol.Water(62, 86) : null, "minecraft:plains");
            cols.add(new HorizonLodProtocol.Column(surf, List.of(
                new HorizonLodProtocol.Span(-64, 56, 1, "minecraft:plains", 0),
                new HorizonLodProtocol.Span(56, 62 + (i + seed) % 3, 9, "minecraft:plains", 15))));
        }
        return cols;
    }

    @Test
    void javaFallbackCompressionAndLruBoundsWork() {
        try (OffHeapCache cache = new OffHeapCache(4096, 16, false)) {
            assertFalse(cache.isNative());
            assertEquals("java-compressed", cache.backendName());

            // Empty and tiny payloads
            assertTrue(cache.put(1L, 1L, 0L, new byte[0]) > 0);
            assertArrayEquals(new byte[0], cache.get(1L, 1L, 0L));

            byte[] tiny = {1, 2, 3, 4, 5};
            cache.put(1L, 1L, 1L, tiny);
            assertArrayEquals(tiny, cache.get(1L, 1L, 1L));

            // Repetitive payload compresses well below 50%
            byte[] terrain = repetitiveTerrain(8192);
            int stored = cache.put(1L, 1L, 2L, terrain);
            assertTrue(stored > 0 && stored < terrain.length / 2, "stored=" + stored);
            assertArrayEquals(terrain, cache.get(1L, 1L, 2L));

            // Incompressible payload roundtrip
            byte[] rand = incompressible(1024, 7L);
            cache.put(1L, 1L, 3L, rand);
            assertArrayEquals(rand, cache.get(1L, 1L, 3L));

            // Entry-cap LRU eviction (maxEntries = 16)
            for (int i = 10; i < 30; i++) {
                cache.put(2L, 0L, i, tiny);
            }
            assertEquals(16, cache.size());
            assertTrue(cache.stats().evictions() > 0);
            assertNull(cache.get(1L, 1L, 0L));
        }

        // Byte-budget LRU eviction (min maxBytes = 4096)
        try (OffHeapCache byteBounded = new OffHeapCache(4096, 64, false)) {
            byte[] chunk1 = incompressible(1800, 1L);
            byte[] chunk2 = incompressible(1800, 2L);
            byte[] chunk3 = incompressible(1800, 3L);
            byteBounded.put(5L, 5L, 1L, chunk1);
            byteBounded.put(5L, 5L, 2L, chunk2);
            byteBounded.put(5L, 5L, 3L, chunk3);
            assertTrue(byteBounded.stats().usedBytes() <= 4096);
            assertNull(byteBounded.get(5L, 5L, 1L));
            assertArrayEquals(chunk2, byteBounded.get(5L, 5L, 2L));
            assertArrayEquals(chunk3, byteBounded.get(5L, 5L, 3L));

            assertEquals(2, byteBounded.removeByPrefix(5L, 5L));
            assertEquals(0, byteBounded.size());
        }
    }

    @Test
    void horizonLodCacheRoundtripsInvalidatesAndCompresses() {
        HorizonLodCache cache = new HorizonLodCache(32, 256 * 1024, false);
        UUID w1 = UUID.randomUUID();
        UUID w2 = UUID.randomUUID();
        List<HorizonLodProtocol.Column> tile = sampleTile(0);

        cache.put(w1, 0, 0, 1, tile);
        cache.put(w1, 0, 0, 4, tile);
        cache.put(w1, 0, 0, 16, tile);
        cache.put(w2, 0, 0, 1, tile);

        assertEquals(tile, cache.get(w1, 0, 0, 4));
        assertTrue(cache.usedBytes() > 0 && cache.rawBytes() > cache.usedBytes(),
            "used=" + cache.usedBytes() + " raw=" + cache.rawBytes());
        assertTrue(cache.stats().compressionRatio() < 0.5, "ratio=" + cache.stats().compressionRatio());

        // Chunk (2, 3) is inside stride 4 (size 64) and stride 16 (size 256), outside stride 1 (size 16)
        int removed = cache.invalidateChunk(w1, 2, 3);
        assertEquals(2, removed);
        assertNotNull(cache.get(w1, 0, 0, 1));
        assertNull(cache.get(w1, 0, 0, 4));
        assertNull(cache.get(w1, 0, 0, 16));
        assertNotNull(cache.get(w2, 0, 0, 1));

        assertEquals(1, cache.invalidateWorld(w1));
        assertEquals(1, cache.size());
        cache.clear();
        assertEquals(0, cache.size());
    }

    @Test
    void rejectedTileReplacementInvalidatesOldValue() {
        HorizonLodCache cache = new HorizonLodCache(32, 1024 * 1024, false);
        UUID world = UUID.randomUUID();
        cache.put(world, 0, 0, 1, sampleTile(0));
        assertNotNull(cache.get(world, 0, 0, 1));
        var span = new HorizonLodProtocol.Span(0, 1, 1, "minecraft:plains", 0);
        var oversized = java.util.Collections.nCopies(256,
            new HorizonLodProtocol.Column(null, java.util.Collections.nCopies(1000, span)));
        cache.put(world, 0, 0, 1, oversized);
        assertNull(cache.get(world, 0, 0, 1));
    }

    @Test
    void rustNativeOffHeapCacheMatchesJavaSemanticsWhenLibraryPresent() {
        String libDir = System.getProperty("drakes.test.hybrid.dir");
        Assumptions.assumeTrue(libDir != null && !libDir.isBlank(), "drakes.test.hybrid.dir not set");

        HybridNative.resetForTests();
        HybridNative.init(new HybridNative.Settings(true, libDir, false, false, false, 2048, true));
        try {
            assertTrue(HybridNative.offHeapCacheActive(), "Rust offheap-cache must be active: " + HybridNative.status());
            try (OffHeapCache cache = new OffHeapCache(64 * 1024, 32, true)) {
                assertTrue(cache.isNative());
                assertEquals("rust-offheap", cache.backendName());

                byte[] big = repetitiveTerrain(32 * 1024); // exceeds initial 16 KiB scratch -> tests ERR_RANGE retry
                int comp = cache.put(9L, 8L, 7L, big);
                assertTrue(comp > 0 && comp < big.length / 4);
                byte[] first = cache.get(9L, 8L, 7L);
                assertArrayEquals(big, first);
                byte[] newer = big.clone();
                newer[0] = 99;
                cache.put(9L, 8L, 7L, newer);
                assertArrayEquals(newer, cache.get(9L, 8L, 7L));
                assertArrayEquals(big, first, "previous result must not share the reusable scratch buffer");

                HorizonLodCache lod = new HorizonLodCache(32, 512 * 1024, true);
                UUID world = UUID.randomUUID();
                List<HorizonLodProtocol.Column> tile = sampleTile(3);
                lod.put(world, -64, 128, 4, tile);
                assertEquals("rust-offheap", lod.backendName());
                assertEquals(tile, lod.get(world, -64, 128, 4));
                assertEquals(1, lod.invalidateChunk(world, -4, 8));
                assertNull(lod.get(world, -64, 128, 4));
            }
        } finally {
            HybridNative.resetForTests();
        }
    }
}
