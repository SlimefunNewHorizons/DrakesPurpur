package org.purpurmc.purpur.perf;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.File;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.minecraft.server.MinecraftServer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

/**
 * drakes-data/perf.yml: interruptores de rendimiento del kernel (todos con defaults seguros).
 * - status: instantanea JSON (TPS, MSPT, ping, GC, mundos) para medir antes/despues; solo lectura.
 * - load-governor: baja send-view/simulation distance de forma gradual bajo carga sostenida y la restaura
 *   con histeresis (implementacion propia; ninguna linea copiada de otros proyectos).
 * - backup: ver DrakesBackupManager (nice/ionice/hilos, aplazar si hay lag).
 */
public final class DrakesPerf {
    private static final Logger LOGGER = Logger.getLogger("DrakesPerf");
    private static final String PATH = "drakes-data/perf.yml";
    static final String DEFAULT_YML = """
        # DrakesPurpur: rendimiento. Cada bloque se puede apagar. Ver docs/RENDIMIENTO_MOTOR.md
        enabled: true
        # Instantanea JSON periodica para scripts/medir_rendimiento.sh (solo lectura, 1 archivo pequeno).
        status:
          enabled: true
          file: drakes-data/perf-status.json
          interval-seconds: 10
        # Baja la distancia de vision/envio/simulacion cuando MSPT o heap quedan altos de forma sostenida y la devuelve al bajar.
        # APAGADO por defecto: cambia lo que ven los jugadores; activalo en pruebas (VPS humilde).
        load-governor:
          enabled: false
          mspt-high: 45.0          # sobre esto durante sustain-seconds -> un paso abajo
          mspt-low: 30.0           # bajo esto durante recover-seconds -> un paso arriba
          heap-high-percent: 82.0  # tambien reduce si el heap supera este porcentaje
          heap-low-percent: 68.0
          sustain-seconds: 30
          recover-seconds: 180
          min-view-distance: 5
          min-send-view-distance: 6
          min-simulation-distance: 4
          max-steps: 6
        # Reclamador de chunks orientado a presencia de jugadores (descarga rapida al alejarse y barrido de mundos vacios).
        chunk-reclaimer:
          enabled: true
          unload-delay-ticks: 40         # 2s tras alejarse el jugador (Paper usa 200t = 10s); <= 0 respeta Paper
          empty-world-idle-seconds: 30   # segundos con 0 jugadores antes de descargar chunks sin force-load/tickets
          max-unloads-per-sweep: 64      # tope por mundo en cada barrido
        # Proteccion de memoria: poda caches/sesiones y limpia chunks de mundos vacios bajo presion de heap (sin System.gc()).
        memory-guard:
          enabled: true
          trim-heap-percent: 85.0
          cooldown-seconds: 60
        # Limite de hilos del RyzenWorkerPool (0 = automatico conservador para proteger el tick principal y Netty).
        workers:
          max-threads: 0
        # Horizon Hybrid Engine (Java + Rust). Interruptor unico del motor. Pasa a true por defecto SOLO cuando un componente
        # cumpla docs/hybrid/CRITERIOS_ESTABLE.md; hoy ninguna aceleracion nativa tiene mejora demostrada, asi que es false.
        # -Ddrakes.hybrid.engine.enabled=true lo fuerza (entornos de prueba controlados). Equivale a native.hybrid.enabled.
        hybrid:
          engine:
            enabled: false
        # Bibliotecas nativas (Rust) por Panama. APAGADO: en el benchmark (docs/NATIVO.md) Java gano en todo.
        # Si falta el .so/.dll o la ABI no coincide se usa Java sin avisar a nadie mas que el log.
        native:
          enabled: false           # interruptor maestro
          dir: natives             # tambien se busca en drakes-data/natives, -Ddrakes.native.dir y $DRAKES_NATIVE_DIR
          ring-capacity: 64        # marcas de tiempo por bloque (>= limite de pulsos largo)
          max-entries: 8192        # bloques seguidos a la vez; si se llena se deja pasar
          odysseia:
            pulses: false          # contador de pulsos de redstone
            aura: false            # aura de jefe por lotes
          slimefun:
            fill: false            # reparto EnergyNet (fillSequential/storeRemaining)
            sum: false             # suma saturada
            price: false           # precio de DrakesSlimeMarket
            tick-engine: false     # SlimefunRustEngine (solo cuenta ticks; sin logica real)
          # Horizon Hybrid Engine (EXPERIMENTAL, docs/hybrid/). Apagado: nada cambia. Java sigue siendo la autoridad del mundo.
          hybrid:
            enabled: false         # interruptor maestro del puente libdrakes_hybrid_ffi
            min-batch: 2048        # bajo este tamano de lote se usa Java (el coste de la llamada FFM no compensa)
            bits: false            # empaquetado SimpleBitStorage por lotes
            noise: false           # ruido de Perlin por lotes
            region: false          # analisis (solo lectura) de cabeceras .mca
            offheap-cache: true    # cache LRU comprimida off-heap en Rust (cuando hybrid.engine.enabled=true)
            lod-cache-max-mb: 16
            stats: false           # contadores por etapa (pack/unpack Java vs Rust) en el log del autotest
            # Prefetch direccional: solicita (async, API publica de Paper) chunks por delante de quien se mueve rapido.
            # EXPERIMENTAL: ver docs/hybrid/RESULTADOS.md antes de activarlo.
            prefetch:
              enabled: false
              min-speed: 20.0        # bloques/s para considerar que se esta "volando"
              lead-seconds: 3.0      # anticipacion
              max-lookahead-chunks: 8
              half-width-chunks: 2
              max-in-flight: 24      # presupuesto de solicitudes simultaneas
              interval-ms: 250
        # Copia de seguridad 7z: no compite con el tick ni con la red.
        backup:
          enabled: true            # false = desactiva el respaldo interno 7z (p.ej. cuando lo hace el panel/Star)
          throttle: true           # nice 19 + ionice idle + hilos limitados
          threads: 2
          defer-if-mspt-above: 35.0
          defer-minutes: 10
          max-defers: 12
          start-hour: -1           # -1 = 1 h tras arrancar (legado); 0-23 = hora local fija (p.ej. 5)
          timeout-minutes: 180
        """;

    private static final Gson GSON = new Gson();
    private static volatile YamlConfiguration cfg = new YamlConfiguration();
    private static ScheduledExecutorService ex;
    private static volatile boolean backupRunning;
    private static volatile boolean postBootDone;

    // governor & memory-guard
    private static int step;
    private static long overSince = -1, underSince = -1;
    private static long lastMemoryTrimMs;
    private static final Map<World, int[]> ORIGINAL = new IdentityHashMap<>(); // {view, send, sim}
    private static volatile double lastMspt;

    private DrakesPerf() {}

    public static YamlConfiguration cfg() {
        return cfg;
    }

    public static boolean enabled() {
        return cfg.getBoolean("enabled", true);
    }

    public static void setBackupRunning(boolean b) {
        backupRunning = b;
    }

    public static double msptNow() {
        try {
            return Bukkit.getAverageTickTime();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Carga perf.yml y arranca los muestreadores. Idempotente y a prueba de fallos. */
    public static void initialize() {
        try {
            File f = new File(PATH);
            if (!f.exists()) {
                f.getParentFile().mkdirs();
                Files.writeString(f.toPath(), DEFAULT_YML, StandardCharsets.UTF_8);
            }
            cfg = YamlConfiguration.loadConfiguration(f);
            org.purpurmc.purpur.threads.RyzenWorkerPool.configureMaxThreads(cfg.getInt("workers.max-threads", 0));
            DrakesChunkReclaimer.configure(
                cfg.getBoolean("chunk-reclaimer.enabled", true),
                cfg.getInt("chunk-reclaimer.unload-delay-ticks", 40),
                cfg.getInt("chunk-reclaimer.empty-world-idle-seconds", 30),
                cfg.getInt("chunk-reclaimer.max-unloads-per-sweep", 64)
            );
            initNative();
            if (!enabled()) {
                LOGGER.info("[Perf] desactivado en perf.yml");
                return;
            }
            ex = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "Drakes-Perf");
                t.setDaemon(true);
                return t;
            });
            int every = Math.max(2, cfg.getInt("status.interval-seconds", 10));
            ex.schedule(() -> safe(() -> onMain(DrakesPerf::postBootInit)), 15, java.util.concurrent.TimeUnit.SECONDS);
            // el muestreo de gobernador usa el mismo reloj; arranca tras 2 min para no medir el arranque
            ex.scheduleAtFixedRate(() -> safe(() -> onMain(DrakesPerf::sample)), 120, every, java.util.concurrent.TimeUnit.SECONDS);
            LOGGER.info("[Perf] status=" + cfg.getBoolean("status.enabled", true)
                + " load-governor=" + cfg.getBoolean("load-governor.enabled", false)
                + " chunk-reclaimer=" + cfg.getBoolean("chunk-reclaimer.enabled", true)
                + " memory-guard=" + cfg.getBoolean("memory-guard.enabled", true)
                + " backup-throttle=" + cfg.getBoolean("backup.throttle", true));
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[Perf] no se pudo iniciar: " + t.getMessage());
        }
    }

    /** Interruptor unico: propiedad del sistema > hybrid.engine.enabled > native.hybrid.enabled (compatibilidad). */
    private static boolean engineEnabled() {
        String p = System.getProperty("drakes.hybrid.engine.enabled");
        if (p != null) return Boolean.parseBoolean(p);
        return cfg.getBoolean("hybrid.engine.enabled", cfg.getBoolean("native.hybrid.enabled", false));
    }

    private static void initNative() {
        try {
            org.purpurmc.purpur.nativelib.DrakesNative.init(new org.purpurmc.purpur.nativelib.DrakesNative.Settings(
                cfg.getBoolean("native.enabled", false), cfg.getString("native.dir", "natives"),
                cfg.getBoolean("native.odysseia.pulses", false), cfg.getBoolean("native.odysseia.aura", false),
                cfg.getBoolean("native.slimefun.fill", false), cfg.getBoolean("native.slimefun.sum", false),
                cfg.getBoolean("native.slimefun.price", false), cfg.getBoolean("native.slimefun.tick-engine", false),
                cfg.getInt("native.ring-capacity", 64), cfg.getInt("native.max-entries", 8192)));
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[Native] init fallo (" + t + "); todo en Java.");
        }
        try {
            org.purpurmc.purpur.nativelib.HybridNative.init(new org.purpurmc.purpur.nativelib.HybridNative.Settings(
                engineEnabled(), cfg.getString("native.dir", "natives"),
                cfg.getBoolean("native.hybrid.bits", false), cfg.getBoolean("native.hybrid.noise", false),
                cfg.getBoolean("native.hybrid.region", false), cfg.getInt("native.hybrid.min-batch", 2048),
                cfg.getBoolean("native.hybrid.offheap-cache", true)));
            org.purpurmc.purpur.hybrid.lod.HorizonLodCache.configureGlobal(cfg.getInt("native.hybrid.lod-cache-max-mb", 16));
            org.purpurmc.purpur.hybrid.HybridStats.enabled = cfg.getBoolean("native.hybrid.stats", false);
            org.purpurmc.purpur.hybrid.HybridChunkPrefetch.configure(cfg.getBoolean("native.hybrid.prefetch.enabled", false),
                cfg.getDouble("native.hybrid.prefetch.min-speed", 20.0), cfg.getDouble("native.hybrid.prefetch.lead-seconds", 3.0),
                cfg.getInt("native.hybrid.prefetch.max-lookahead-chunks", 8), cfg.getInt("native.hybrid.prefetch.half-width-chunks", 2),
                cfg.getInt("native.hybrid.prefetch.max-in-flight", 24), cfg.getLong("native.hybrid.prefetch.interval-ms", 250));
            org.purpurmc.purpur.hybrid.HybridSelfTest.maybeStart(); // solo con -Ddrakes.hybrid.selftest=<radio>
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[Hybrid] init fallo (" + t + "); todo en Java.");
        }
    }

    private static void safe(Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "[Perf] " + t);
        }
    }

    private static void onMain(Runnable r) {
        MinecraftServer.getServer().execute(r);
    }

    // ---- muestreo (hilo principal) ---------------------------------------------------------

    private static void postBootInit() {
        if (postBootDone) return;
        postBootDone = true;
        DrakesChunkReclaimer.applyUnloadDelayIfConfigured();
        registerQuitCleanup();
    }

    private static void registerQuitCleanup() {
        try {
            Plugin plugin = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[] {Plugin.class}, (proxy, m, a) -> switch (m.getName()) {
                case "isEnabled" -> true;
                case "getName" -> "DrakesPerf";
                case "getLogger" -> LOGGER;
                case "toString" -> "DrakesPerfInternal";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == a[0];
                default -> {
                    Class<?> rt = m.getReturnType();
                    if (rt == boolean.class) yield false;
                    if (rt == int.class) yield 0;
                    if (rt == long.class) yield 0L;
                    if (rt == double.class) yield 0.0;
                    if (rt == float.class) yield 0f;
                    yield null;
                }
            });
            Bukkit.getPluginManager().registerEvent(PlayerQuitEvent.class, new Listener() {}, EventPriority.MONITOR, (li, e) -> {
                if (e instanceof PlayerQuitEvent q) {
                    onPlayerQuit(q.getPlayer().getUniqueId());
                }
            }, plugin);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "[Perf] no se pudo registrar limpieza de desconexion: " + t.getMessage());
        }
    }

    /** Limpia estados de sesion por jugador para evitar fugas de memoria en servidores largos. */
    public static void onPlayerQuit(UUID uuid) {
        if (uuid == null) return;
        org.purpurmc.purpur.security.DrakesGrimGuard.clearPlayer(uuid);
        org.purpurmc.purpur.security.DrakesChatGuard.clearPlayer(uuid);
        org.purpurmc.purpur.staff.DrakesStaffEngine.clearSessionCache(uuid);
        org.purpurmc.purpur.modalities.DrakesModalityEngine.clearPlayer(uuid);
        org.purpurmc.purpur.hybrid.HybridAdminMenu.clearPlayer(uuid);
        org.purpurmc.purpur.hybrid.HybridChunkPrefetch.clearPlayer(uuid);
        org.purpurmc.purpur.geyser.BedrockCompanion.unmarkBedrockPlayer(uuid);
    }

    private static double heapPercent() {
        Runtime rt = Runtime.getRuntime();
        long max = rt.maxMemory();
        if (max <= 0) return 0.0;
        long used = rt.totalMemory() - rt.freeMemory();
        return (100.0 * used) / max;
    }

    private static void sample() {
        postBootInit();
        final long now = System.currentTimeMillis();
        lastMspt = msptNow();
        final double heapPct = heapPercent();
        safe(() -> DrakesChunkReclaimer.tickSweep(now, false));
        if (cfg.getBoolean("load-governor.enabled", false)) safe(() -> govern(now, heapPct));
        if (cfg.getBoolean("memory-guard.enabled", true)) safe(() -> memoryGuard(now, heapPct));
        if (cfg.getBoolean("status.enabled", true)) {
            final String json = snapshot(heapPct);
            ex.execute(() -> write(json));
        }
    }

    private static void memoryGuard(long now, double heapPct) {
        double trimAt = cfg.getDouble("memory-guard.trim-heap-percent", 85.0);
        long cdMs = Math.max(10L, cfg.getLong("memory-guard.cooldown-seconds", 60)) * 1000L;
        if (heapPct < trimAt || now - lastMemoryTrimMs < cdMs) return;
        lastMemoryTrimMs = now;
        org.purpurmc.purpur.hybrid.lod.HorizonLodCache.global().clear();
        int pruned = org.purpurmc.purpur.security.DrakesGrimGuard.pruneStale(300_000L)
            + org.purpurmc.purpur.security.DrakesChatGuard.pruneStale(300_000L)
            + org.purpurmc.purpur.hybrid.HybridAdminMenu.pruneExpiredConfirmations();
        int reclaimed = DrakesChunkReclaimer.tickSweep(now, true);
        LOGGER.info(String.format("[MemoryGuard] Heap %.1f%% >= %.1f%%: cache LOD limpiada, %d sesiones inactivas podadas, %d chunks vacios descargados.",
            heapPct, trimAt, pruned, reclaimed));
    }

    private static void govern(long now, double heapPct) {
        double high = cfg.getDouble("load-governor.mspt-high", 45.0);
        double low = cfg.getDouble("load-governor.mspt-low", 30.0);
        double heapHigh = cfg.getDouble("load-governor.heap-high-percent", 82.0);
        double heapLow = cfg.getDouble("load-governor.heap-low-percent", 68.0);
        long sustain = cfg.getLong("load-governor.sustain-seconds", 30) * 1000L;
        long recover = cfg.getLong("load-governor.recover-seconds", 180) * 1000L;
        int maxSteps = cfg.getInt("load-governor.max-steps", 6);
        if (lastMspt > high || heapPct > heapHigh) {
            underSince = -1;
            if (overSince < 0) overSince = now;
            if (now - overSince >= sustain && step < maxSteps && apply(step + 1)) {
                step++;
                overSince = now; // nueva ventana completa antes del siguiente paso
            }
        } else if (lastMspt < low && heapPct < heapLow && step > 0) {
            overSince = -1;
            if (underSince < 0) underSince = now;
            if (now - underSince >= recover) {
                apply(step - 1);
                step--;
                underSince = now;
            }
        } else {
            overSince = -1;
            underSince = -1;
        }
    }

    /** Aplica el nivel (0 = originales). Devuelve false si ya no hay margen para bajar. */
    private static boolean apply(int level) {
        int minView = cfg.getInt("load-governor.min-view-distance", 5);
        int minSend = cfg.getInt("load-governor.min-send-view-distance", 6);
        int minSim = cfg.getInt("load-governor.min-simulation-distance", 4);
        boolean changed = false;
        for (World w : Bukkit.getWorlds()) {
            int[] o = ORIGINAL.computeIfAbsent(w, k -> new int[] {k.getViewDistance(), k.getSendViewDistance(), k.getSimulationDistance()});
            int[] targets = DrakesChunkReclaimer.computeGovernorTargets(o[0], o[1], o[2], level, minView, minSend, minSim);
            if (w.getViewDistance() != targets[0]) {
                w.setViewDistance(targets[0]);
                changed = true;
            }
            if (w.getSendViewDistance() != targets[1]) {
                w.setSendViewDistance(targets[1]);
                changed = true;
            }
            if (w.getSimulationDistance() != targets[2]) {
                w.setSimulationDistance(targets[2]);
                changed = true;
            }
        }
        if (changed) LOGGER.info("[Perf] load-governor nivel " + level + " (MSPT " + Math.round(lastMspt * 10) / 10.0 + ")");
        return changed || level == 0;
    }

    private static String snapshot(double heapPct) {
        JsonObject o = new JsonObject();
        o.addProperty("ts", System.currentTimeMillis() / 1000);
        double[] tps = Bukkit.getTPS();
        JsonArray t = new JsonArray();
        for (double v : tps) t.add(Math.round(v * 100) / 100.0);
        o.add("tps", t);
        o.addProperty("mspt", Math.round(lastMspt * 100) / 100.0);
        var online = Bukkit.getOnlinePlayers();
        List<Integer> pings = new ArrayList<>(online.size());
        long pingSum = 0;
        for (Player p : online) {
            int ping = p.getPing();
            pings.add(ping);
            pingSum += ping;
        }
        Collections.sort(pings);
        JsonObject pg = new JsonObject();
        pg.addProperty("players", pings.size());
        if (!pings.isEmpty()) {
            pg.addProperty("avg", Math.round((double) pingSum / pings.size()));
            pg.addProperty("p50", pings.get(pings.size() / 2));
            pg.addProperty("p95", pings.get(Math.min(pings.size() - 1, (int) Math.ceil(pings.size() * 0.95) - 1)));
            pg.addProperty("max", pings.get(pings.size() - 1));
        }
        o.add("ping", pg);
        Runtime rt = Runtime.getRuntime();
        o.addProperty("heap_used_mb", (rt.totalMemory() - rt.freeMemory()) >> 20);
        o.addProperty("heap_max_mb", rt.maxMemory() >> 20);
        o.addProperty("heap_percent", Math.round(heapPct * 10) / 10.0);
        long gcMs = 0, gcN = 0;
        for (GarbageCollectorMXBean g : ManagementFactory.getGarbageCollectorMXBeans()) {
            gcMs += Math.max(0, g.getCollectionTime());
            gcN += Math.max(0, g.getCollectionCount());
        }
        o.addProperty("gc_total_ms", gcMs);
        o.addProperty("gc_count", gcN);
        o.addProperty("uptime_s", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        o.addProperty("load_avg", Math.round(ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage() * 100) / 100.0);
        o.addProperty("governor_step", step);
        o.addProperty("backup_running", backupRunning);
        JsonArray ws = new JsonArray();
        for (World w : Bukkit.getWorlds()) {
            JsonObject j = new JsonObject();
            j.addProperty("name", w.getName());
            j.addProperty("view", w.getViewDistance());
            j.addProperty("send_view", w.getSendViewDistance());
            j.addProperty("simulation", w.getSimulationDistance());
            j.addProperty("chunks", w.getChunkCount());
            j.addProperty("entities", w.getEntityCount());
            j.addProperty("players", w.getPlayerCount());
            ws.add(j);
        }
        o.add("worlds", ws);
        JsonObject hy = new JsonObject(); // Horizon Hybrid Engine: estado + contadores por etapa (si native.hybrid.stats)
        hy.addProperty("status", org.purpurmc.purpur.nativelib.HybridNative.status());
        hy.addProperty("library_loaded", org.purpurmc.purpur.nativelib.HybridNative.libraryLoaded());
        for (org.purpurmc.purpur.hybrid.HybridStats.Stage st : org.purpurmc.purpur.hybrid.HybridStats.ALL) {
            JsonObject sj = new JsonObject();
            sj.addProperty("calls", st.calls.sum());
            sj.addProperty("items", st.items.sum());
            sj.addProperty("ms", st.nanos.sum() / 1e6);
            hy.add(st.name, sj);
        }
        o.add("hybrid", hy);
        JsonObject cr = new JsonObject();
        cr.addProperty("enabled", DrakesChunkReclaimer.isEnabled());
        cr.addProperty("unload_delay_ticks", DrakesChunkReclaimer.appliedUnloadDelayTicks());
        cr.addProperty("sweeps", DrakesChunkReclaimer.totalSweeps());
        cr.addProperty("reclaimed_chunks", DrakesChunkReclaimer.totalChunksReclaimed());
        cr.addProperty("last_sweep", DrakesChunkReclaimer.lastSweepReclaimed());
        o.add("chunk_reclaimer", cr);
        var lodStats = org.purpurmc.purpur.hybrid.lod.HorizonLodCache.global().stats();
        JsonObject lc = new JsonObject();
        lc.addProperty("backend", org.purpurmc.purpur.hybrid.lod.HorizonLodCache.global().backendName());
        lc.addProperty("entries", lodStats.entries());
        lc.addProperty("used_bytes", lodStats.usedBytes());
        lc.addProperty("raw_bytes", lodStats.rawBytes());
        lc.addProperty("compression_ratio", Math.round(lodStats.compressionRatio() * 1000) / 1000.0);
        o.add("lod_cache", lc);
        return GSON.toJson(o);
    }

    private static void write(String json) {
        try {
        Path p = new File(cfg.getString("status.file", "drakes-data/perf-status.json")).toPath();
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
        Files.writeString(tmp, json, StandardCharsets.UTF_8);
        Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException e) {
            LOGGER.log(Level.FINE, "[Perf] no se pudo escribir el status: " + e);
        }
    }
}
