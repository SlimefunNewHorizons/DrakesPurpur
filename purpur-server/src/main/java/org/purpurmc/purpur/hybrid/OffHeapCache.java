package org.purpurmc.purpur.hybrid;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.purpurmc.purpur.nativelib.HybridNative;

/**
 * Cache LRU acotada por bytes comprimidos y entradas, con respaldo nativo off-heap en Rust
 * ({@code libdrakes_hybrid_ffi}) y fallback puro en Java usando exactamente el mismo formato LZ77.
 * <p>
 * Segura entre hilos. Si el motor nativo se activa tras la construccion (como ocurre con singletons
 * estaticos inicializados antes de {@code DrakesPerf.initialize()}), enlaza el handle Rust de forma
 * perezosa en el primer uso mientras el mapa Java siga vacio.
 */
public final class OffHeapCache implements AutoCloseable {
    public static final int MAX_ENTRY_BYTES = 8 * 1024 * 1024;
    private static final int SCRATCH_INIT = 16 * 1024;
    private static final int SCRATCH_MAX_RETAIN = 128 * 1024;

    public record Stats(int entries, long usedBytes, long rawBytes, long hits, long misses,
                        long puts, long evictions, long invalidations) {
        public double compressionRatio() {
            return rawBytes <= 0 ? 1.0 : (double) usedBytes / rawBytes;
        }
    }

    private record Key3(long k0, long k1, long k2) {}

    private static final class Entry {
        byte[] compressed;
        int rawLen;

        Entry(byte[] compressed, int rawLen) {
            this.compressed = compressed;
            this.rawLen = rawLen;
        }
    }

    private final long maxBytes;
    private final int maxEntries;
    private final boolean allowNative;
    private final Object lock = new Object();

    // Estado nativo (Rust off-heap)
    private volatile long nativeHandle = -1L;
    private volatile boolean closed;

    // Estado fallback Java (comprimido)
    private final LinkedHashMap<Key3, Entry> javaMap;
    private long javaUsedBytes;
    private long javaRawBytes;
    private long javaHits, javaMisses, javaPuts, javaEvictions, javaInvalidations;

    private static final ThreadLocal<byte[]> SCRATCH = ThreadLocal.withInitial(() -> new byte[SCRATCH_INIT]);

    public OffHeapCache(long maxBytes, int maxEntries) {
        this(maxBytes, maxEntries, true);
    }

    public OffHeapCache(long maxBytes, int maxEntries, boolean allowNative) {
        this.maxBytes = Math.max(4096L, maxBytes);
        this.maxEntries = Math.max(16, maxEntries);
        this.allowNative = allowNative;
        this.javaMap = new LinkedHashMap<>(Math.min(256, this.maxEntries), 0.75f, true);
    }

    private long resolveNativeHandle() {
        if (closed || !allowNative) return -1L;
        long h = nativeHandle;
        if (h > 0 && HybridNative.offHeapCacheActive()) return h;
        if (h <= 0 && HybridNative.offHeapCacheActive()) {
            synchronized (lock) {
                if (!closed && nativeHandle <= 0 && HybridNative.offHeapCacheActive() && javaMap.isEmpty()) {
                    long created = HybridNative.cacheCreate(maxBytes, maxEntries);
                    if (created > 0) {
                        nativeHandle = created;
                        return created;
                    }
                }
            }
        }
        return -1L;
    }

    public boolean isNative() {
        return resolveNativeHandle() > 0;
    }

    public String backendName() {
        return isNative() ? "rust-offheap" : "java-compressed";
    }

    public long maxBytes() {
        return maxBytes;
    }

    public int maxEntries() {
        return maxEntries;
    }

    /** Comprime y guarda {@code raw} bajo {@code (k0, k1, k2)}. Devuelve bytes comprimidos almacenados (0 si se omite). */
    public int put(long k0, long k1, long k2, byte[] raw) {
        if (raw == null || raw.length > MAX_ENTRY_BYTES) return 0;
        long h = resolveNativeHandle();
        if (h > 0) {
            int r = HybridNative.cachePut(h, k0, k1, k2, raw, raw.length);
            if (r >= 0) return r;
        }
        return putJava(new Key3(k0, k1, k2), raw);
    }

    /** Obtiene y descomprime la entrada {@code (k0, k1, k2)}, o {@code null} si no existe. */
    public byte[] get(long k0, long k1, long k2) {
        long h = resolveNativeHandle();
        if (h > 0) {
            byte[] buf = SCRATCH.get();
            int[] needed = new int[1];
            int r = HybridNative.cacheGet(h, k0, k1, k2, buf, needed);
            if (r >= 0) {
                return r == 0 ? new byte[0] : Arrays.copyOf(buf, r);
            }
            if (r == HybridNative.ERR_NOT_FOUND) {
                return null;
            }
            if (r == HybridNative.ERR_RANGE && needed[0] > 0 && needed[0] <= MAX_ENTRY_BYTES) {
                int req = needed[0];
                byte[] big = new byte[req];
                if (req <= SCRATCH_MAX_RETAIN) SCRATCH.set(big);
                int r2 = HybridNative.cacheGet(h, k0, k1, k2, big, needed);
                if (r2 >= 0) {
                    return r2 == 0 ? new byte[0] : (r2 == big.length ? big : Arrays.copyOf(big, r2));
                }
                if (r2 == HybridNative.ERR_NOT_FOUND) {
                    return null;
                }
            }
        }
        return getJava(new Key3(k0, k1, k2));
    }

    public boolean remove(long k0, long k1, long k2) {
        long h = resolveNativeHandle();
        if (h > 0) {
            int r = HybridNative.cacheRemove(h, k0, k1, k2);
            if (r >= 0) return r > 0;
        }
        synchronized (lock) {
            Entry prev = javaMap.remove(new Key3(k0, k1, k2));
            if (prev == null) return false;
            javaUsedBytes -= prev.compressed.length;
            javaRawBytes -= prev.rawLen;
            javaInvalidations++;
            return true;
        }
    }

    public int removeByPrefix(long k0, long k1) {
        long h = resolveNativeHandle();
        if (h > 0) {
            int r = HybridNative.cacheRemoveByPrefix(h, k0, k1);
            if (r >= 0) return r;
        }
        synchronized (lock) {
            int removed = 0;
            var it = javaMap.entrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                if (e.getKey().k0() == k0 && e.getKey().k1() == k1) {
                    javaUsedBytes -= e.getValue().compressed.length;
                    javaRawBytes -= e.getValue().rawLen;
                    it.remove();
                    removed++;
                }
            }
            javaInvalidations += removed;
            return removed;
        }
    }

    public int clear() {
        long h = resolveNativeHandle();
        if (h > 0) {
            int r = HybridNative.cacheClear(h);
            if (r >= 0) return r;
        }
        synchronized (lock) {
            int n = javaMap.size();
            javaMap.clear();
            javaUsedBytes = 0;
            javaRawBytes = 0;
            javaInvalidations += n;
            return n;
        }
    }

    public int size() {
        return stats().entries();
    }

    public Stats stats() {
        long h = resolveNativeHandle();
        if (h > 0) {
            long[] out = new long[8];
            if (HybridNative.cacheStats(h, out)) {
                return new Stats((int) out[0], out[1], out[2], out[3], out[4], out[5], out[6], out[7]);
            }
        }
        synchronized (lock) {
            return new Stats(javaMap.size(), javaUsedBytes, javaRawBytes,
                javaHits, javaMisses, javaPuts, javaEvictions, javaInvalidations);
        }
    }

    @Override
    public void close() {
        closed = true;
        long h;
        synchronized (lock) {
            h = nativeHandle;
            nativeHandle = -1L;
            javaMap.clear();
            javaUsedBytes = 0;
            javaRawBytes = 0;
        }
        if (h > 0) {
            HybridNative.cacheFree(h);
        }
    }

    // ---- Implementacion Java fallback ---------------------------------------------------------

    private int putJava(Key3 key, byte[] raw) {
        byte[] comp = JavaLz.compress(raw);
        if (comp.length > maxBytes) {
            synchronized (lock) {
                Entry prev = javaMap.remove(key);
                if (prev != null) {
                    javaUsedBytes -= prev.compressed.length;
                    javaRawBytes -= prev.rawLen;
                    javaInvalidations++;
                }
            }
            return 0;
        }
        synchronized (lock) {
            Entry existing = javaMap.get(key);
            if (existing != null) {
                javaUsedBytes = javaUsedBytes - existing.compressed.length + comp.length;
                javaRawBytes = javaRawBytes - existing.rawLen + raw.length;
                existing.compressed = comp;
                existing.rawLen = raw.length;
                evictExcessJava(1);
                javaPuts++;
                return comp.length;
            }
            while (javaUsedBytes + comp.length > maxBytes || javaMap.size() >= maxEntries) {
                if (!evictOneJava()) break;
            }
            javaMap.put(key, new Entry(comp, raw.length));
            javaUsedBytes += comp.length;
            javaRawBytes += raw.length;
            javaPuts++;
            return comp.length;
        }
    }

    private void evictExcessJava(int minKeep) {
        while ((javaUsedBytes > maxBytes || javaMap.size() > maxEntries) && javaMap.size() > minKeep) {
            if (!evictOneJava()) break;
        }
    }

    private boolean evictOneJava() {
        var it = javaMap.entrySet().iterator();
        if (!it.hasNext()) return false;
        var oldest = it.next();
        javaUsedBytes -= oldest.getValue().compressed.length;
        javaRawBytes -= oldest.getValue().rawLen;
        it.remove();
        javaEvictions++;
        return true;
    }

    private byte[] getJava(Key3 key) {
        byte[] comp;
        synchronized (lock) {
            Entry e = javaMap.get(key);
            if (e == null) {
                javaMisses++;
                return null;
            }
            javaHits++;
            comp = e.compressed;
        }
        return JavaLz.decompress(comp);
    }

    /** Codec LZ77 identico al de {@code offheap_cache.rs}. */
    static final class JavaLz {
        private static final int CODEC_RAW = 0x00;
        private static final int CODEC_LZ77 = 0x01;
        private static final int HASH_SIZE = 1 << 12;

        private JavaLz() {}

        static byte[] compress(byte[] raw) {
            if (raw.length < 24 || raw.length > MAX_ENTRY_BYTES) {
                byte[] out = new byte[1 + raw.length];
                out[0] = CODEC_RAW;
                System.arraycopy(raw, 0, out, 1, raw.length);
                return out;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(5 + raw.length);
            out.write(CODEC_LZ77);
            int rl = raw.length;
            out.write(rl & 0xFF);
            out.write((rl >>> 8) & 0xFF);
            out.write((rl >>> 16) & 0xFF);
            out.write((rl >>> 24) & 0xFF);

            int[] table = new int[HASH_SIZE];
            Arrays.fill(table, -1);
            int pos = 0;
            int litStart = 0;
            int limit = raw.length - 3;

            while (pos < limit) {
                int v = (raw[pos] & 0xFF)
                    | ((raw[pos + 1] & 0xFF) << 8)
                    | ((raw[pos + 2] & 0xFF) << 16)
                    | ((raw[pos + 3] & 0xFF) << 24);
                int h = (v * 0x9E3779B1) >>> 20;
                int cand = table[h];
                table[h] = pos;

                if (cand >= 0) {
                    int offset = pos - cand;
                    if (offset >= 1 && offset <= 65535
                        && raw[cand] == raw[pos] && raw[cand + 1] == raw[pos + 1]
                        && raw[cand + 2] == raw[pos + 2] && raw[cand + 3] == raw[pos + 3]) {
                        int maxExt = Math.min(131, raw.length - pos);
                        int mlen = 4;
                        while (mlen < maxExt && raw[cand + mlen] == raw[pos + mlen]) {
                            mlen++;
                        }
                        if (litStart < pos) {
                            flushLiterals(raw, litStart, pos, out);
                        }
                        out.write(0x80 | (mlen - 4));
                        out.write(offset & 0xFF);
                        out.write((offset >>> 8) & 0xFF);
                        pos += mlen;
                        litStart = pos;
                        if (out.size() >= 1 + raw.length) {
                            return passthrough(raw);
                        }
                        continue;
                    }
                }
                pos++;
            }

            if (litStart < raw.length) {
                flushLiterals(raw, litStart, raw.length, out);
            }
            if (out.size() >= 1 + raw.length) {
                return passthrough(raw);
            }
            return out.toByteArray();
        }

        private static byte[] passthrough(byte[] raw) {
            byte[] fb = new byte[1 + raw.length];
            fb[0] = CODEC_RAW;
            System.arraycopy(raw, 0, fb, 1, raw.length);
            return fb;
        }

        private static void flushLiterals(byte[] raw, int start, int end, ByteArrayOutputStream out) {
            while (start < end) {
                int len = Math.min(128, end - start);
                out.write(len - 1);
                out.write(raw, start, len);
                start += len;
            }
        }

        static byte[] decompress(byte[] comp) {
            if (comp == null || comp.length == 0) return null;
            int mode = comp[0] & 0xFF;
            if (mode == CODEC_RAW) {
                return Arrays.copyOfRange(comp, 1, comp.length);
            }
            if (mode != CODEC_LZ77 || comp.length < 5) return null;
            int rawLen = (comp[1] & 0xFF)
                | ((comp[2] & 0xFF) << 8)
                | ((comp[3] & 0xFF) << 16)
                | ((comp[4] & 0xFF) << 24);
            if (rawLen < 0 || rawLen > MAX_ENTRY_BYTES) return null;
            byte[] out = new byte[rawLen];
            int i = 5;
            int written = 0;
            while (i < comp.length) {
                int tag = comp[i++] & 0xFF;
                if (tag < 128) {
                    int litLen = tag + 1;
                    if (i + litLen > comp.length || written + litLen > rawLen) return null;
                    System.arraycopy(comp, i, out, written, litLen);
                    i += litLen;
                    written += litLen;
                } else {
                    int mlen = (tag & 0x7F) + 4;
                    if (i + 2 > comp.length) return null;
                    int offset = (comp[i] & 0xFF) | ((comp[i + 1] & 0xFF) << 8);
                    i += 2;
                    if (offset == 0 || offset > written || written + mlen > rawLen) return null;
                    for (int k = 0; k < mlen; k++) {
                        out[written] = out[written - offset];
                        written++;
                    }
                }
            }
            return written == rawLen ? out : null;
        }
    }
}
