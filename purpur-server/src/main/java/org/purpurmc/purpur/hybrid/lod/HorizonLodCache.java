package org.purpurmc.purpur.hybrid.lod;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import org.purpurmc.purpur.hybrid.OffHeapCache;

/**
 * Cache LRU acotada y segura entre hilos para tiles muestreados del canal {@code horizon:lod} v1,
 * respaldada por {@link OffHeapCache} (memoria nativa comprimida en Rust cuando esta activo, o
 * buffer comprimido en Java) con invalidacion O(1) por chunk modificado a traves de todas las escalas
 * ({@code stride = 1..64}).
 * <p>
 * Al almacenar los tiles serializados y comprimidos off-heap en lugar de mantener ~2000 objetos Java
 * por tile en el heap, elimina la presion sobre el Garbage Collector y acota estrictamente la RAM.
 */
public final class HorizonLodCache {
    public static final int DEFAULT_MAX_ENTRIES = 2048;
    public static final long DEFAULT_MAX_BYTES = 16L * 1024 * 1024;
    private static final int[] STRIDES = {1, 2, 4, 8, 16, 32, 64};

    public record TileKey(UUID world, int x, int z, int stride) {}

    public static final LongAdder HITS = new LongAdder();
    public static final LongAdder MISSES = new LongAdder();
    public static final LongAdder PUTS = new LongAdder();
    public static final LongAdder EVICTIONS = new LongAdder();
    public static final LongAdder INVALIDATIONS = new LongAdder();

    private static volatile HorizonLodCache global = new HorizonLodCache(DEFAULT_MAX_ENTRIES, DEFAULT_MAX_BYTES);

    private final OffHeapCache store;

    public HorizonLodCache(int maxEntries) {
        this(maxEntries, DEFAULT_MAX_BYTES);
    }

    public HorizonLodCache(int maxEntries, long maxBytes) {
        this(maxEntries, maxBytes, true);
    }

    public HorizonLodCache(int maxEntries, long maxBytes, boolean allowNative) {
        this.store = new OffHeapCache(maxBytes, maxEntries, allowNative);
    }

    public static HorizonLodCache global() {
        return global;
    }

    /** Reconfigura el limite en MiB de la cache global al arranque (cierra la instancia previa si existe). */
    public static synchronized void configureGlobal(int maxMb) {
        int clampedMb = Math.max(1, Math.min(256, maxMb));
        long targetBytes = clampedMb * 1024L * 1024L;
        HorizonLodCache prev = global;
        if (prev != null && prev.maxBytes() == targetBytes) return;
        global = new HorizonLodCache(DEFAULT_MAX_ENTRIES, targetBytes);
        if (prev != null) {
            prev.store.close();
        }
    }

    private static long packCoordKey(int x, int z, int stride) {
        return (((long) (x & 0x0FFF_FFFF)) << 36)
            | (((long) (z & 0x0FFF_FFFF)) << 8)
            | (stride & 0xFFL);
    }

    public List<HorizonLodProtocol.Column> get(UUID world, int x, int z, int stride) {
        if (world == null) {
            MISSES.increment();
            return null;
        }
        byte[] raw = store.get(world.getMostSignificantBits(), world.getLeastSignificantBits(), packCoordKey(x, z, stride));
        if (raw == null) {
            MISSES.increment();
            return null;
        }
        List<HorizonLodProtocol.Column> cols = HorizonLodProtocol.decodeReply(raw, Integer.MAX_VALUE);
        if (cols != null) {
            HITS.increment();
            return cols;
        }
        MISSES.increment();
        return null;
    }

    public void put(UUID world, int x, int z, int stride, List<HorizonLodProtocol.Column> columns) {
        if (world == null || columns == null || columns.size() != HorizonLodProtocol.SIDE * HorizonLodProtocol.SIDE) return;
        byte[] encoded = HorizonLodProtocol.encodeReply(0, columns);
        if (encoded.length <= 2 || encoded[1] != 0) return; // rechazo: no se almacena
        long beforeEvictions = store.stats().evictions();
        int stored = store.put(world.getMostSignificantBits(), world.getLeastSignificantBits(), packCoordKey(x, z, stride), encoded);
        if (stored > 0) {
            PUTS.increment();
            long deltaEvict = store.stats().evictions() - beforeEvictions;
            if (deltaEvict > 0) EVICTIONS.add(deltaEvict);
        }
    }

    /**
     * Invalida en O(1) todos los tiles (strides 1..64) que contienen el chunk {@code (chunkX, chunkZ)}.
     *
     * @return numero de tiles eliminados de la cache
     */
    public int invalidateChunk(UUID world, int chunkX, int chunkZ) {
        if (world == null) return 0;
        long k0 = world.getMostSignificantBits();
        long k1 = world.getLeastSignificantBits();
        int blockX = chunkX << 4;
        int blockZ = chunkZ << 4;
        int removed = 0;
        for (int stride : STRIDES) {
            int size = stride * HorizonLodProtocol.SIDE;
            int tileX = Math.floorDiv(blockX, size) * size;
            int tileZ = Math.floorDiv(blockZ, size) * size;
            if (store.remove(k0, k1, packCoordKey(tileX, tileZ, stride))) {
                removed++;
                INVALIDATIONS.increment();
            }
        }
        return removed;
    }

    public int invalidateWorld(UUID world) {
        if (world == null) return 0;
        int removed = store.removeByPrefix(world.getMostSignificantBits(), world.getLeastSignificantBits());
        if (removed > 0) INVALIDATIONS.add(removed);
        return removed;
    }

    public void clear() {
        int cleared = store.clear();
        if (cleared > 0) INVALIDATIONS.add(cleared);
    }

    public int size() {
        return store.size();
    }

    public int maxEntries() {
        return store.maxEntries();
    }

    public long maxBytes() {
        return store.maxBytes();
    }

    public long usedBytes() {
        return store.stats().usedBytes();
    }

    public long rawBytes() {
        return store.stats().rawBytes();
    }

    public String backendName() {
        return store.backendName();
    }

    public OffHeapCache.Stats stats() {
        return store.stats();
    }

    public String describe() {
        var st = store.stats();
        long h = HITS.sum(), m = MISSES.sum();
        double hitRate = (h + m) == 0 ? 0.0 : (100.0 * h / (h + m));
        return String.format("backend=%s entradas=%d/%d mem=%.1f/%.1fKB (ratio=%.2f) aciertos=%d fallos=%d (%.1f%%) inserciones=%d expulsiones=%d invalidaciones=%d",
            store.backendName(), st.entries(), store.maxEntries(), st.usedBytes() / 1024.0, st.rawBytes() / 1024.0,
            st.compressionRatio(), h, m, hitRate, PUTS.sum(), EVICTIONS.sum(), INVALIDATIONS.sum());
    }
}
