package org.purpurmc.purpur.perf;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.File;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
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

/**
 * drakes-data/perf.yml: interruptores de rendimiento del kernel (todos con defaults seguros).
 * - status: instantanea JSON (TPS, MSPT, ping, GC, mundos) para medir antes/despues; solo lectura.
 * - load-governor: baja send-view/simulation distance de forma gradual bajo carga sostenida y la restaura
 *   con histeresis (implementacion propia; ninguna linea copiada de otros proyectos).
 * - chunk-reclaimer, memory-guard, workers: opcionales y APAGADOS; sin activarlos el servidor se comporta igual que sin ellos.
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
        # Baja la distancia de envio/simulacion cuando MSPT queda alto de forma sostenida y la devuelve al bajar.
        # Dallas performance defaults; configurable per installation.
        load-governor:
          enabled: true
          mspt-high: 45.0          # sobre esto durante sustain-seconds -> un paso abajo
          mspt-low: 30.0           # bajo esto durante recover-seconds -> un paso arriba
          sustain-seconds: 30
          recover-seconds: 180
          min-send-view-distance: 6
          min-simulation-distance: 3
          max-steps: 6
          heap-high-percent: 0.0   # 0 = solo mira MSPT; p.ej. 82.0 tambien baja un paso con el heap por encima
          heap-low-percent: 68.0   # con heap-high-percent > 0, no sube hasta que el heap baje de aqui
          min-view-distance: 0     # 0 = no toca view-distance; p.ej. 5 tambien la baja, hasta ese minimo
        # OPCIONAL. Descarga antes los chunks al alejarse el jugador y en mundos vacios. Mide antes: docs/RENDIMIENTO_MOTOR.md
        chunk-reclaimer:
          enabled: false
          unload-delay-ticks: 200        # 200 = valor de Paper (10 s); sustituye a delay-chunk-unloads-by; <= 0 no lo toca
          empty-world-idle-seconds: 30   # segundos sin jugadores antes de soltar los tickets de World#loadChunk
          max-unloads-per-sweep: 64      # tope por mundo en cada barrido
        # OPCIONAL. Con el heap por encima del umbral vacia la cache LOD y olvida sesiones inactivas (sin System.gc()).
        memory-guard:
          enabled: false
          trim-heap-percent: 85.0
          cooldown-seconds: 60
        # Hilos de RyzenWorkerPool: 0 = max(4, nucleos - 2); -1 = automatico conservador; > 0 = tope fijo.
        workers:
          max-threads: 0
        # Dallas hybrid performance defaults. Native paths retain Java fallback.
        # -Ddrakes.hybrid.engine.enabled=true lo fuerza (entornos de prueba controlados). Equivale a native.hybrid.enabled.
        hybrid:
          engine:
            enabled: true
        # Enable supported native libraries by default, retaining safe Java fallback.
        # Si falta el .so/.dll o la ABI no coincide se usa Java sin avisar a nadie mas que el log.
        native:
          enabled: true           # interruptor maestro
          dir: natives             # tambien se busca en drakes-data/natives, -Ddrakes.native.dir y $DRAKES_NATIVE_DIR
          ring-capacity: 64        # marcas de tiempo por bloque (>= limite de pulsos largo)
          max-entries: 8192        # bloques seguidos a la vez; si se llena se deja pasar
          odysseia:
            pulses: true          # contador de pulsos de redstone
            aura: true            # aura de jefe por lotes
          slimefun:
            fill: true            # reparto EnergyNet (fillSequential/storeRemaining)
            sum: true             # suma saturada
            price: true           # precio de DrakesSlimeMarket
            tick-engine: false     # SlimefunRustEngine (solo cuenta ticks; sin logica real)
          # Horizon Hybrid Engine (EXPERIMENTAL, docs/hybrid/). Java remains the fallback.
          hybrid:
            enabled: true          # interruptor maestro del puente libdrakes_hybrid_ffi (Rust permanente con fallback seguro a Java)
            min-batch: 2048        # bajo este tamano de lote se usa Java (el coste de la llamada FFM no compensa)
            bits: true            # empaquetado SimpleBitStorage por lotes
            noise: true           # ruido de Perlin por lotes
            region: true          # analisis (solo lectura) de cabeceras .mca
            offheap-cache: false  # OPCIONAL: cache LOD comprimida (Rust, o Java si no hay biblioteca) en vez de objetos en el heap
            lod-cache-max-mb: 16   # tope de la cache comprimida
            stats: true           # contadores por etapa (pack/unpack Java vs Rust) en el log del autotest
            # Prefetch direccional: solicita (async, API publica de Paper) chunks por delante de quien se mueve rapido.
            # EXPERIMENTAL: ver docs/hybrid/RESULTADOS.md antes de activarlo.
            prefetch:
              enabled: true
              min-speed: 20.0        # bloques/s para considerar que se esta "volando"
              lead-seconds: 3.0      # anticipacion
              max-lookahead-chunks: 8
              half-width-chunks: 2
              max-in-flight: 24      # presupuesto de solicitudes simultaneas
              per-player-in-flight: 6   # multijugador: presupuesto efectivo = esto x jugadores en vuelo (tope max-in-flight), repartido a partes iguales
              throttle-mspt: 38.0    # MSPT medio desde el que se usa la mitad del presupuesto
              pause-mspt: 46.0       # MSPT medio desde el que se pausa el prefetch (el tick manda)
              interval-ms: 250
        # Hilos de generacion/carga de chunks (pool de trabajo de Moonrise) con gobernador adaptativo.
        # Paper deja por defecto nucleos/4 hilos (2 en 8 CPUs) y no los cambia. Con enabled=true el tope se mueve en caliente
        # entre min y max: sube cuando el servidor esta sano (varios jugadores explorando) y baja un hilo por paso cuando el
        # MSPT o la CPU del sistema pasan los umbrales (de golpe al minimo si el tick esta en peligro).
        # max-threads: 0 = automatico = CPUs detectadas - reserve-cores. Los reserve-cores quedan libres para el hilo principal,
        # Netty, Slimefun/async, base de datos y respaldos. Mide antes de subirlo: docs/hybrid/RESULTADOS.md (Fase 7 y 8).
        threads:
          chunk-gen:
            enabled: true
            min-threads: 2
            max-threads: 0
            reserve-cores: 2
            shrink-mspt: 38.0      # MSPT medio desde el que se baja un hilo por paso
            hard-mspt: 46.0        # desde aqui se baja directamente al minimo
            shrink-cpu: 0.88       # CPU total del sistema (0-1) desde la que se baja; hard = +0.07
            grow-seconds: 4        # espera entre subidas (de un hilo en un hilo)
            shrink-seconds: 1      # espera entre bajadas
        # Mapas de exploracion (cartografo y loot con ExplorationMapFunction). La vista previa de biomas muestrea 16384
            # posiciones en el hilo principal y colgo el servidor 10 s (ticket #435); por eso treasure-maps.enabled esta en false.
            # Con step 2 o 4 se muestrea 4x o 16x menos (solo cambia el contorno de agua dibujado); la estructura y el marcador
            # "+" son iguales. 0 = sin vista previa. Mide con /drakes hybrid workers antes de activar treasure-maps.
        maps:
          biome-preview-step: 4    # 1 vanilla | 2 | 4 | 8 | 0 sin vista previa
          biome-preview-warn-ms: 50
        # Busca estructuras (/locate y mapas de exploracion) fuera del hilo principal. false = como Paper.
        async-locator:
          enabled: true
        # Datapacks: si sus funciones no caben en el presupuesto por tick, las mas caras se turnan (nunca dos ticks
        # seguidos sin correr). Misma regla para todos. Bajo el presupuesto no cambia nada.
        datapack-pacing:
          enabled: true
          budget-ms: 20.0
            # Copia de seguridad 7z: no compite con el tick ni con la red.
        backup:
          throttle: true           # nice 19 + ionice idle + hilos limitados
          threads: 2
          defer-if-mspt-above: 35.0
          defer-minutes: 10
          max-defers: 12
          start-hour: -1           # -1 = 1 h tras arrancar (legado); 0-23 = hora local fija (p.ej. 5)
          timeout-minutes: 180
        # DrakesGuard: con MSPT alto sostenido pausa la IA de los mobs que sobran en un chunk y retira flechas clavadas y
        # orbes de experiencia. La IA vuelve al recuperarse el MSPT o al poner enabled: false.
        entity-guard:
          enabled: false
          mspt-trigger: 45.0       # MSPT desde el que cuenta la saturacion
          mspt-recover: 32.0       # por debajo se devuelve la IA
          sustain-seconds: 10      # tiempo saturado antes de actuar
          cooldown-seconds: 60     # espera entre actuaciones
          chunk-mob-limit: 40      # mobs por chunk que conservan la IA
          chunk-disposable-limit: 35 # flechas, orbes (y objetos si clean-items) por chunk antes de retirarlos
          clean-items: false       # true = BORRA tambien objetos del suelo sin meta con mas de 30 s, incluidos los de una muerte
          chunk-itemframe-warn: 48 # solo avisa; los marcos nunca se borran
          notify-players: true
        """;

    private static volatile YamlConfiguration cfg = new YamlConfiguration();
    private static ScheduledExecutorService ex;
    private static volatile boolean backupRunning;

    // governor y memory-guard
    private static int step;
    private static long overSince = -1, underSince = -1;
    private static long lastMemoryTrimMs;
    private static boolean quitCleanupRegistered;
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

    // ---- mapas de exploracion (cartografo / loot): vista previa de biomas acotada ----
        private static final java.util.concurrent.atomic.LongAdder MAP_PREVIEWS = new java.util.concurrent.atomic.LongAdder(), MAP_PREVIEW_MS = new java.util.concurrent.atomic.LongAdder();
        private static volatile long mapPreviewMaxMs;

        /** maps.biome-preview-step: 1 = vanilla (128x128 muestras), 2 = 4x menos, 4 = 16x menos, 0 = sin vista previa. */
        public static int mapPreviewStep() {
            int v = cfg.getInt("maps.biome-preview-step", 4);
            return v == 0 ? 0 : (v == 2 || v == 4 || v == 8 ? v : 1);
        }

        public static void noteMapPreview(long ms) {
            MAP_PREVIEWS.increment();
            MAP_PREVIEW_MS.add(ms);
            if (ms > mapPreviewMaxMs) mapPreviewMaxMs = ms;
            if (ms >= cfg.getLong("maps.biome-preview-warn-ms", 50)) {
                LOGGER.warning("[Perf] vista previa de mapa tardo " + ms + " ms en el hilo principal (maps.biome-preview-step=" + mapPreviewStep() + ")");
            }
        }

        public static String mapPreviewStats() {
            long n = MAP_PREVIEWS.sum();
            return "mapas=" + n + " media=" + (n == 0 ? 0 : MAP_PREVIEW_MS.sum() / n) + " ms max=" + mapPreviewMaxMs + " ms step=" + mapPreviewStep();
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
            configureOptional(cfg);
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
            // el muestreo de gobernador usa el mismo reloj; arranca tras 2 min para no medir el arranque
            ex.scheduleAtFixedRate(() -> safe(() -> onMain(DrakesPerf::sample)), 120, every, java.util.concurrent.TimeUnit.SECONDS);
            LOGGER.info("[Perf] status=" + cfg.getBoolean("status.enabled", true)
                + " load-governor=" + cfg.getBoolean("load-governor.enabled", true)
                + " chunk-reclaimer=" + DrakesChunkReclaimer.isEnabled()
                + " memory-guard=" + cfg.getBoolean("memory-guard.enabled", false)
                + " backup-throttle=" + cfg.getBoolean("backup.throttle", true));
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[Perf] no se pudo iniciar: " + t.getMessage());
        }
    }

    /** Piezas opcionales. Con la plantilla, o con un perf.yml antiguo sin estas claves, todas quedan apagadas. */
    static void configureOptional(YamlConfiguration c) {
        org.purpurmc.purpur.threads.RyzenWorkerPool.configureMaxThreads(c.getInt("workers.max-threads", 0));
        DrakesChunkReclaimer.configure(c.getBoolean("chunk-reclaimer.enabled", false),
            c.getInt("chunk-reclaimer.unload-delay-ticks", 200), c.getInt("chunk-reclaimer.empty-world-idle-seconds", 30),
            c.getInt("chunk-reclaimer.max-unloads-per-sweep", 64));
        org.purpurmc.purpur.hybrid.lod.HorizonLodCache.configureGlobal(
            c.getBoolean("native.hybrid.offheap-cache", false) ? Math.max(1, c.getInt("native.hybrid.lod-cache-max-mb", 16)) : 0);
    }

    /** Interruptor unico: propiedad del sistema > hybrid.engine.enabled > native.hybrid.enabled (compatibilidad). */
    private static boolean engineEnabled() {
        String p = System.getProperty("drakes.hybrid.engine.enabled");
        if (p != null) return Boolean.parseBoolean(p);
        return cfg.getBoolean("hybrid.engine.enabled", cfg.getBoolean("native.hybrid.enabled", true));
    }

    private static void initNative() {
        try {
            org.purpurmc.purpur.nativelib.DrakesNative.init(new org.purpurmc.purpur.nativelib.DrakesNative.Settings(
                cfg.getBoolean("native.enabled", true), cfg.getString("native.dir", "natives"),
                cfg.getBoolean("native.odysseia.pulses", true), cfg.getBoolean("native.odysseia.aura", true),
                cfg.getBoolean("native.slimefun.fill", true), cfg.getBoolean("native.slimefun.sum", true),
                cfg.getBoolean("native.slimefun.price", true), cfg.getBoolean("native.slimefun.tick-engine", false),
                cfg.getInt("native.ring-capacity", 64), cfg.getInt("native.max-entries", 8192)));
        } catch (Throwable t) {
            LOGGER.log(Level.WARNING, "[Native] init fallo (" + t + "); todo en Java.");
        }
        try {
            org.purpurmc.purpur.nativelib.HybridNative.init(new org.purpurmc.purpur.nativelib.HybridNative.Settings(
                engineEnabled(), cfg.getString("native.dir", "natives"),
                cfg.getBoolean("native.hybrid.bits", true), cfg.getBoolean("native.hybrid.noise", true),
                cfg.getBoolean("native.hybrid.region", true), cfg.getInt("native.hybrid.min-batch", 2048),
                cfg.getBoolean("native.hybrid.offheap-cache", false)));
            org.purpurmc.purpur.hybrid.HybridStats.enabled = cfg.getBoolean("native.hybrid.stats", true);
            org.purpurmc.purpur.hybrid.HybridChunkPrefetch.configure(cfg.getBoolean("native.hybrid.prefetch.enabled", true),
                cfg.getDouble("native.hybrid.prefetch.min-speed", 20.0), cfg.getDouble("native.hybrid.prefetch.lead-seconds", 3.0),
                cfg.getInt("native.hybrid.prefetch.max-lookahead-chunks", 8), cfg.getInt("native.hybrid.prefetch.half-width-chunks", 2),
                cfg.getInt("native.hybrid.prefetch.max-in-flight", 24), cfg.getLong("native.hybrid.prefetch.interval-ms", 250));
            org.purpurmc.purpur.hybrid.HybridChunkPrefetch.tune(cfg.getInt("native.hybrid.prefetch.per-player-in-flight", 6),
                cfg.getDouble("native.hybrid.prefetch.throttle-mspt", 38.0), cfg.getDouble("native.hybrid.prefetch.pause-mspt", 46.0));
            org.purpurmc.purpur.hybrid.ChunkThreadGovernor.configure(cfg.getBoolean("threads.chunk-gen.enabled", true),
                cfg.getInt("threads.chunk-gen.min-threads", 2), cfg.getInt("threads.chunk-gen.max-threads", 0),
                cfg.getInt("threads.chunk-gen.reserve-cores", 2), cfg.getDouble("threads.chunk-gen.shrink-mspt", 38.0),
                cfg.getDouble("threads.chunk-gen.hard-mspt", 46.0), cfg.getDouble("threads.chunk-gen.shrink-cpu", 0.88),
                cfg.getLong("threads.chunk-gen.grow-seconds", 4), cfg.getLong("threads.chunk-gen.shrink-seconds", 1));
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
        final MinecraftServer server = MinecraftServer.getServer();
        // once the server has stopped, tasks run in place on the calling thread
        server.execute(() -> { if (server.isSameThread()) r.run(); });
    }

    // ---- muestreo (hilo principal) ---------------------------------------------------------

    private static void sample() {
        final long now = System.currentTimeMillis();
        lastMspt = msptNow();
        final double heapPct = heapPercent();
        if (cfg.getBoolean("load-governor.enabled", true)) safe(() -> govern(now, heapPct));
        safe(() -> DrakesEntityGuard.tick(now, lastMspt, cfg));
        if (cfg.getBoolean("memory-guard.enabled", false)) safe(DrakesPerf::registerQuitCleanup);
        safe(() -> reclaim(cfg, now, heapPct));
        if (cfg.getBoolean("status.enabled", true)) {
            final String json = snapshot();
            ex.execute(() -> write(json));
        }
    }

    private static double heapPercent() {
        Runtime rt = Runtime.getRuntime();
        return 100.0 * (rt.totalMemory() - rt.freeMemory()) / rt.maxMemory();
    }

    /** chunk-reclaimer y memory-guard; con ambos apagados no hace nada. */
    static void reclaim(YamlConfiguration c, long now, double heapPct) {
        DrakesChunkReclaimer.tickSweep(now, false);
        if (!c.getBoolean("memory-guard.enabled", false)) return;
        double trimAt = c.getDouble("memory-guard.trim-heap-percent", 85.0);
        if (heapPct < trimAt || now - lastMemoryTrimMs < Math.max(10L, c.getLong("memory-guard.cooldown-seconds", 60)) * 1000L) return;
        lastMemoryTrimMs = now;
        org.purpurmc.purpur.hybrid.lod.HorizonLodCache.global().clear();
        int pruned = org.purpurmc.purpur.security.DrakesGrimGuard.pruneStale(300_000L)
            + org.purpurmc.purpur.security.DrakesChatGuard.pruneStale(300_000L);
        int released = DrakesChunkReclaimer.tickSweep(now, true);
        LOGGER.info(String.format("[MemoryGuard] Heap %.1f%% >= %.1f%%: cache LOD vacia, %d registros de sesion podados, %d tickets de chunk soltados.",
            heapPct, trimAt, pruned, released));
    }

    private static void registerQuitCleanup() {
        if (quitCleanupRegistered) return;
        quitCleanupRegistered = true;
        Bukkit.getPluginManager().registerEvent(PlayerQuitEvent.class, new Listener() {}, EventPriority.MONITOR,
            (l, e) -> onPlayerQuit(((PlayerQuitEvent) e).getPlayer().getUniqueId()), new org.purpurmc.purpur.util.MinecraftInternalPlugin());
    }

    /** Suelta el estado de sesion del jugador en los modulos que no lo hacen solos (memory-guard). */
    static void onPlayerQuit(UUID uuid) {
        org.purpurmc.purpur.security.DrakesGrimGuard.clearPlayer(uuid);
        org.purpurmc.purpur.security.DrakesChatGuard.clearPlayer(uuid);
        org.purpurmc.purpur.staff.DrakesStaffEngine.clearSessionCache(uuid);
        org.purpurmc.purpur.modalities.DrakesModalityEngine.clearPlayer(uuid);
        org.purpurmc.purpur.hybrid.HybridAdminMenu.clearPlayer(uuid);
    }

    static boolean heapOver(double heapPct, double limit) {
        return limit > 0 && heapPct > limit;
    }

    private static void govern(long now, double heapPct) {
        double high = cfg.getDouble("load-governor.mspt-high", 45.0);
        double low = cfg.getDouble("load-governor.mspt-low", 30.0);
        long sustain = cfg.getLong("load-governor.sustain-seconds", 30) * 1000L;
        long recover = cfg.getLong("load-governor.recover-seconds", 180) * 1000L;
        int maxSteps = cfg.getInt("load-governor.max-steps", 6);
        double heapHigh = cfg.getDouble("load-governor.heap-high-percent", 0.0);
        boolean heapCalm = heapHigh <= 0 || heapPct < cfg.getDouble("load-governor.heap-low-percent", 68.0);
        if (lastMspt > high || heapOver(heapPct, heapHigh)) {
            underSince = -1;
            if (overSince < 0) overSince = now;
            if (now - overSince >= sustain && step < maxSteps && apply(step + 1)) {
                step++;
                overSince = now; // nueva ventana completa antes del siguiente paso
            }
        } else if (lastMspt < low && heapCalm && step > 0) {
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

    /** Distancias {view, send, sim} para un nivel. Con {@code minView <= 0} view no cambia. */
    static int[] governorTargets(int[] o, int level, int minView, int minSend, int minSim) {
        if (minView > 0) return DrakesChunkReclaimer.computeGovernorTargets(o[0], o[1], o[2], level, minView, minSend, minSim);
        if (level == 0) return o;
        return new int[] {o[0], Math.max(Math.min(minSend, o[1]), o[1] - level), Math.max(Math.min(minSim, o[2]), o[2] - level)};
    }

    /** Aplica el nivel (0 = originales). Devuelve false si ya no hay margen para bajar. */
    private static boolean apply(int level) {
        int minSend = cfg.getInt("load-governor.min-send-view-distance", 6);
        int minSim = cfg.getInt("load-governor.min-simulation-distance", 4);
        int minView = cfg.getInt("load-governor.min-view-distance", 0);
        boolean changed = false;
        for (World w : Bukkit.getWorlds()) {
            int[] o = ORIGINAL.computeIfAbsent(w, k -> new int[] {k.getViewDistance(), k.getSendViewDistance(), k.getSimulationDistance()});
            int[] target = governorTargets(o, level, minView, minSend, minSim);
            int send = target[1], sim = target[2];
            if (minView > 0 && w.getViewDistance() != target[0]) {
                w.setViewDistance(target[0]);
                changed = true;
            }
            if (w.getSendViewDistance() != send) {
                w.setSendViewDistance(send);
                changed = true;
            }
            if (w.getSimulationDistance() != sim) {
                w.setSimulationDistance(sim);
                changed = true;
            }
        }
        if (changed) LOGGER.info("[Perf] load-governor nivel " + level + " (MSPT " + Math.round(lastMspt * 10) / 10.0 + ")");
        return changed || level == 0;
    }

    private static String snapshot() {
        JsonObject o = new JsonObject();
        o.addProperty("ts", System.currentTimeMillis() / 1000);
        double[] tps = Bukkit.getTPS();
        JsonArray t = new JsonArray();
        for (double v : tps) t.add(Math.round(v * 100) / 100.0);
        o.add("tps", t);
        o.addProperty("mspt", Math.round(lastMspt * 100) / 100.0);
        List<Integer> pings = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) pings.add(p.getPing());
        Collections.sort(pings);
        JsonObject pg = new JsonObject();
        pg.addProperty("players", pings.size());
        if (!pings.isEmpty()) {
            pg.addProperty("avg", Math.round(pings.stream().mapToInt(i -> i).average().orElse(0)));
            pg.addProperty("p50", pings.get(pings.size() / 2));
            pg.addProperty("p95", pings.get(Math.min(pings.size() - 1, (int) Math.ceil(pings.size() * 0.95) - 1)));
            pg.addProperty("max", pings.get(pings.size() - 1));
        }
        o.add("ping", pg);
        Runtime rt = Runtime.getRuntime();
        o.addProperty("heap_used_mb", (rt.totalMemory() - rt.freeMemory()) >> 20);
        o.addProperty("heap_max_mb", rt.maxMemory() >> 20);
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
        if (DrakesChunkReclaimer.isEnabled()) {
            JsonObject cr = new JsonObject();
            cr.addProperty("unload_delay_ticks", DrakesChunkReclaimer.appliedUnloadDelayTicks());
            cr.addProperty("sweeps", DrakesChunkReclaimer.sweeps());
            cr.addProperty("released_chunks", DrakesChunkReclaimer.releasedChunks());
            o.add("chunk_reclaimer", cr);
        }
        if (cfg.getBoolean("native.hybrid.offheap-cache", false)) {
            var lod = org.purpurmc.purpur.hybrid.lod.HorizonLodCache.global();
            JsonObject lc = new JsonObject();
            lc.addProperty("backend", lod.backendName());
            lc.addProperty("entries", lod.size());
            lc.addProperty("used_bytes", lod.usedBytes());
            lc.addProperty("raw_bytes", lod.rawBytes());
            o.add("lod_cache", lc);
        }
        return new GsonBuilder().create().toJson(o);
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
