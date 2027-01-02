package org.purpurmc.purpur.hybrid.lod;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import org.purpurmc.purpur.hybrid.OffHeapCache;

/**
 * Cache LRU acotada y segura entre hilos para tiles muestreados del canal {@code horizon:lod} v1,
 * con invalidacion O(1) por chunk modificado a traves de todas las escalas ({@code stride = 1..64}).
 * <p>
 * Cada tile de escala {@code stride} cubre {@code size = stride * 16} bloques alineados a multiplos de {@code size}.
 * Como un chunk (16x16 bloques) es divisor exacto de {@code size} para todo {@code stride >= 1}, cualquier cambio
 * de bloque o descarga/regeneracion en {@code (chunkX, chunkZ)} invalida exactamente un tile por escala en O(1).
 * <p>
 * Por defecto guarda los tiles como objetos en el heap. Con {@code native.hybrid.offheap-cache} los guarda serializados y
 * comprimidos en {@link OffHeapCache}, con tope en bytes: menos heap a cambio de decodificar en cada acierto.
 */
public final class HorizonLodCache {
    public static final int DEFAULT_MAX_ENTRIES = 2048;
    private static final int[] STRIDES = {1, 2, 4, 8, 16, 32, 64};

    public record TileKey(UUID world, int x, int z, int stride) {}

    public static final LongAdder HITS = new LongAdder();
    public static final LongAdder MISSES = new LongAdder();
    public static final LongAdder PUTS = new LongAdder();
    public static final LongAdder EVICTIONS = new LongAdder();
    public static final LongAdder INVALIDATIONS = new LongAdder();

    private static volatile HorizonLodCache global = new HorizonLodCache(DEFAULT_MAX_ENTRIES);

    private final int maxEntries;
    private final LinkedHashMap<TileKey, List<HorizonLodProtocol.Column>> lru;
    private final OffHeapCache store; // null = LRU en el heap

    public HorizonLodCache(int maxEntries) {
        this.maxEntries = Math.max(16, maxEntries);
        this.lru = new LinkedHashMap<>(128, 0.75f, true);
        this.store = null;
    }

    /** Variante comprimida, acotada por entradas y por bytes; en Rust si {@code allowNative} y la biblioteca esta activa. */
    public HorizonLodCache(int maxEntries, long maxBytes, boolean allowNative) {
        this.maxEntries = Math.max(16, maxEntries);
        this.lru = new LinkedHashMap<>();
        this.store = new OffHeapCache(maxBytes, this.maxEntries, allowNative);
    }

    public static HorizonLodCache global() {
        return global;
    }

    /** Elige el almacen de la cache global al arrancar: 0 = heap; si no, comprimida con ese tope en MiB. */
    public static synchronized void configureGlobal(int compressedMaxMb) {
        HorizonLodCache prev = global;
        global = compressedMaxMb <= 0 ? new HorizonLodCache(DEFAULT_MAX_ENTRIES)
            : new HorizonLodCache(DEFAULT_MAX_ENTRIES, Math.min(256, compressedMaxMb) * 1024L * 1024L, true);
        if (prev.store != null) prev.store.close();
    }

    private static long packKey(int x, int z, int stride) {
        return ((x & 0x0FFF_FFFFL) << 36) | ((z & 0x0FFF_FFFFL) << 8) | (stride & 0xFFL);
    }

    private List<HorizonLodProtocol.Column> fromStore(UUID world, int x, int z, int stride) {
        byte[] raw = store.get(world.getMostSignificantBits(), world.getLeastSignificantBits(), packKey(x, z, stride));
        return raw == null ? null : HorizonLodProtocol.decodeReply(raw, Integer.MAX_VALUE);
    }

    private void toStore(UUID world, int x, int z, int stride, List<HorizonLodProtocol.Column> columns) {
        byte[] encoded = HorizonLodProtocol.encodeReply(0, columns);
        if (encoded.length <= 2 || encoded[1] != 0) {
            store.remove(world.getMostSignificantBits(), world.getLeastSignificantBits(), packKey(x, z, stride));
            return;
        } // rejected update must not leave a stale tile
        long evicted = store.stats().evictions();
        if (store.put(world.getMostSignificantBits(), world.getLeastSignificantBits(), packKey(x, z, stride), encoded) > 0) PUTS.increment();
        EVICTIONS.add(store.stats().evictions() - evicted);
    }

    public synchronized List<HorizonLodProtocol.Column> get(UUID world, int x, int z, int stride) {
        List<HorizonLodProtocol.Column> cols = store == null ? lru.get(new TileKey(world, x, z, stride)) : fromStore(world, x, z, stride);
        if (cols != null) {
            HITS.increment();
            return cols;
        }
        MISSES.increment();
        return null;
    }

    public synchronized void put(UUID world, int x, int z, int stride, List<HorizonLodProtocol.Column> columns) {
        if (columns == null || columns.size() != HorizonLodProtocol.SIDE * HorizonLodProtocol.SIDE) return;
        if (store != null) {
            toStore(world, x, z, stride, columns);
            return;
        }
        TileKey key = new TileKey(world, x, z, stride);
        lru.put(key, List.copyOf(columns));
        PUTS.increment();
        while (lru.size() > maxEntries) {
            var it = lru.entrySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
                EVICTIONS.increment();
            } else {
                break;
            }
        }
    }

    /**
     * Invalida en O(1) todos los tiles (strides 1..64) que contienen el chunk {@code (chunkX, chunkZ)}.
     *
     * @return numero de tiles eliminados de la cache
     */
    public synchronized int invalidateChunk(UUID world, int chunkX, int chunkZ) {
        int blockX = chunkX << 4;
        int blockZ = chunkZ << 4;
        int removed = 0;
        for (int stride : STRIDES) {
            int size = stride * HorizonLodProtocol.SIDE;
            int tileX = Math.floorDiv(blockX, size) * size;
            int tileZ = Math.floorDiv(blockZ, size) * size;
            if (store == null ? lru.remove(new TileKey(world, tileX, tileZ, stride)) != null
                : store.remove(world.getMostSignificantBits(), world.getLeastSignificantBits(), packKey(tileX, tileZ, stride))) {
                removed++;
                INVALIDATIONS.increment();
            }
        }
        return removed;
    }

    public synchronized int invalidateWorld(UUID world) {
        int before = size();
        if (store == null) lru.keySet().removeIf(k -> k.world().equals(world));
        else store.removeByPrefix(world.getMostSignificantBits(), world.getLeastSignificantBits());
        int removed = before - size();
        if (removed > 0) INVALIDATIONS.add(removed);
        return removed;
    }

    public synchronized void clear() {
        if (store == null) lru.clear();
        else store.clear();
    }

    public synchronized int size() {
        return store == null ? lru.size() : store.size();
    }

    public int maxEntries() {
        return maxEntries;
    }

    public String backendName() {
        return store == null ? "java-heap" : store.backendName();
    }

    /** Contadores del almacen comprimido; sin el solo hay numero de entradas. */
    public OffHeapCache.Stats stats() {
        return store == null ? new OffHeapCache.Stats(size(), 0, 0, 0, 0, 0, 0, 0) : store.stats();
    }

    public long usedBytes() {
        return stats().usedBytes();
    }

    public long rawBytes() {
        return stats().rawBytes();
    }

    public String describe() {
        long h = HITS.sum(), m = MISSES.sum();
        double hitRate = (h + m) == 0 ? 0.0 : (100.0 * h / (h + m));
        String prefix = store == null ? "" : String.format("backend=%s mem=%.1f/%.1fKB ", backendName(), usedBytes() / 1024.0, rawBytes() / 1024.0);
        return prefix + String.format("entradas=%d/%d aciertos=%d fallos=%d (%.1f%%) inserciones=%d expulsiones=%d invalidaciones=%d",
            size(), maxEntries, h, m, hitRate, PUTS.sum(), EVICTIONS.sum(), INVALIDATIONS.sum());
    }
}
