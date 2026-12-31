import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.mojang.authlib.GameProfile;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;
import org.purpurmc.purpur.hybrid.lod.HorizonLodCache;
import org.purpurmc.purpur.hybrid.lod.HorizonLodProtocol;
import org.purpurmc.purpur.profiler.DrakesProfiler;

/**
 * Banco de las piezas opcionales de perf.yml dentro del servidor. Lo lanza run.sh; nunca en un servidor con datos.
 * -Dbench.mode=pregen | run | lod, -Dbench.label=<variante>, -Dbench.out=<tsv>. Una fila por metrica: variante, metrica, valor.
 * Los jugadores son ServerPlayer reales con una conexion en memoria que descarta los paquetes: cargan y descargan chunks
 * como cualquiera, pero no hay red ni cliente.
 */
public final class PerfBench extends JavaPlugin implements Listener {
    private static final int PLAYERS = 4, LANE_CHUNKS = 40, SECONDS = 30, VIEW = 8;
    private static final double BLOCKS_PER_TICK = 24.0 / 20.0;
    private static final int LENGTH_CHUNKS = (int) (SECONDS * 24 / 16) + 2 * VIEW + 4;

    private final String label = System.getProperty("bench.label", "?");
    private final Path out = Path.of(System.getProperty("bench.out", "perf-bench.tsv"));
    private final List<ServerPlayer> players = new ArrayList<>();
    private final List<Double> ticks = new ArrayList<>();
    private volatile boolean flying;
    private int step;

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        Thread t = new Thread(this::run, "PerfBench");
        t.setDaemon(true);
        t.start();
    }

    private void run() {
        try {
            while (Bukkit.getCurrentTick() < 100) Thread.sleep(200);
            emit("arranque_s", ManagementFactory.getRuntimeMXBean().getUptime() / 1000.0);
            switch (System.getProperty("bench.mode", "run")) {
                case "pregen" -> pregen();
                case "lod" -> lod();
                default -> {
                    emptyWorld();
                    flight();
                }
            }
            emit("fin", 1);
        } catch (Throwable t) {
            getLogger().log(java.util.logging.Level.SEVERE, "banco", t);
        }
        Bukkit.getScheduler().runTask(this, Bukkit::shutdown);
    }

    private <T> T main(Callable<T> c) throws Exception {
        return Bukkit.getScheduler().callSyncMethod(this, c).get();
    }

    private static World world() {
        return Bukkit.getWorlds().getFirst();
    }

    private void pregen() throws Exception {
        for (int p = 0; p < PLAYERS; p++) {
            for (int cx = -VIEW - 2; cx < LENGTH_CHUNKS; cx++) {
                List<java.util.concurrent.CompletableFuture<?>> row = new ArrayList<>();
                for (int dz = -VIEW - 2; dz <= VIEW + 2; dz++) row.add(world().getChunkAtAsync(cx, p * LANE_CHUNKS + dz));
                for (var f : row) f.get(2, TimeUnit.MINUTES);
            }
        }
    }

    /** El muestreador de DrakesPerf arranca a los 120 s; aqui se invoca a mano con su misma cadencia de 10 s. */
    private void sample() throws Exception {
        main(() -> {
            var m = Class.forName("org.purpurmc.purpur.perf.DrakesPerf").getDeclaredMethod("sample");
            m.setAccessible(true);
            return m.invoke(null);
        });
    }

    /** 400 chunks cargados con World#loadChunk y nadie conectado: segundos hasta que Paper los descarga. */
    private void emptyWorld() throws Exception {
        int base = main(() -> world().getChunkCount());
        main(() -> {
            for (int i = 0; i < 400; i++) world().loadChunk(i % 50, i / 50 - 4); // zona pregenerada
            return null;
        });
        int loaded = main(() -> world().getChunkCount());
        emit("vacio_chunks_cargados", loaded - base);
        long t0 = System.nanoTime();
        double half = -1, all = -1;
        for (int s = 0; s < 90 && all < 0; s++) {
            if (s % 10 == 0) sample();
            int left = main(() -> world().getChunkCount()) - base;
            double secs = (System.nanoTime() - t0) / 1e9;
            if (half < 0 && left <= (loaded - base) / 2) half = secs;
            if (left <= 0) all = secs;
            Thread.sleep(1000);
        }
        emit("vacio_s_hasta_mitad", half);
        emit("vacio_s_hasta_descargar_todo", all);
    }

    private void flight() throws Exception {
        main(() -> {
            for (int i = 0; i < PLAYERS; i++) players.add(join(i));
            return null;
        });
        Thread.sleep(5000); // carga inicial alrededor de cada jugador
        long gcN = gc(true), gcMs = gc(false);
        sample();
        flying = true;
        List<Double> chunks = new ArrayList<>(), heap = new ArrayList<>();
        for (int s = 0; s < SECONDS; s++) {
            Thread.sleep(1000);
            if (s % 10 == 9) sample();
            if (s >= 12) chunks.add((double) main(() -> world().getChunkCount())); // regimen estable: ya paso el retardo de 10 s
            heap.add(usedMb());
        }
        flying = false;
        emit("vuelo_chunks_cargados_media", mean(chunks));
        emit("vuelo_heap_usado_mb_media", mean(heap));
        emit("vuelo_gc_pausas", gc(true) - gcN);
        emit("vuelo_gc_ms", gc(false) - gcMs);
        System.gc();
        emit("vuelo_heap_retenido_mb", usedMb());
        double[] t = ticks.stream().mapToDouble(d -> d).sorted().toArray();
        emit("vuelo_mspt_media", Arrays.stream(t).average().orElse(-1));
        emit("vuelo_mspt_p95", t[(int) (t.length * 0.95)]);
        double[] us = main(() -> {
            double[] r = new double[60];
            for (int i = 0; i < r.length; i++) {
                long n = System.nanoTime();
                DrakesProfiler.takeSnapshot();
                r[i] = (System.nanoTime() - n) / 1e3;
            }
            return Arrays.copyOfRange(r, 20, r.length); // sin calentamiento
        });
        Arrays.sort(us);
        emit("perfilador_us_mediana", us[us.length / 2]);
    }

    private ServerPlayer join(int i) {
        MinecraftServer srv = MinecraftServer.getServer();
        ServerLevel level = srv.overworld();
        GameProfile profile = new GameProfile(new UUID(7, i), "Bench" + i);
        ClientInformation d = ClientInformation.createDefault();
        ClientInformation info = new ClientInformation(d.language(), VIEW, d.chatVisibility(), d.chatColors(), d.modelCustomisation(),
            d.mainHand(), d.textFilteringEnabled(), d.allowsListing(), d.particleStatus());
        Connection conn = new Connection(PacketFlow.SERVERBOUND);
        new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                ReferenceCountUtil.release(msg);
                promise.trySuccess();
            }
        }, conn);
        conn.address = new InetSocketAddress("127.0.0.1", 1 + i);
        ServerPlayer sp = new ServerPlayer(srv, level, profile, info);
        srv.getPlayerList().placeNewPlayer(conn, sp, new CommonListenerCookie(profile, 0, info, false, null,
            new java.util.HashSet<>(), new io.papermc.paper.util.KeepAlive()));
        sp.getBukkitEntity().setGameMode(org.bukkit.GameMode.CREATIVE);
        sp.getBukkitEntity().setAllowFlight(true);
        sp.getBukkitEntity().setFlying(true);
        move(sp, i, 0);
        return sp;
    }

    private static void move(ServerPlayer sp, int lane, int step) {
        sp.absSnapTo(8 + step * BLOCKS_PER_TICK, 200, lane * LANE_CHUNKS * 16 + 8, -90, 0);
        sp.level().getChunkSource().move(sp);
    }

    @EventHandler
    public void onTickEnd(ServerTickEndEvent e) {
        if (!flying) return;
        ticks.add(e.getTickDuration());
        step++;
        for (int i = 0; i < players.size(); i++) move(players.get(i), i, step);
    }

    // ---- cache LOD: mismos tiles de terreno real en los tres almacenes ------------------------------------------

    private void lod() throws Exception {
        ServerLevel level = MinecraftServer.getServer().overworld();
        List<byte[]> tiles = new ArrayList<>();
        for (int i = 0; tiles.size() < HorizonLodCache.DEFAULT_MAX_ENTRIES; i += 16) {
            int from = i;
            main(() -> { // 16 chunks por tick: uno por tick tardaria minutos
                for (int j = from; j < from + 16; j++) {
                    int lane = j / (LENGTH_CHUNKS * 2 * VIEW), k = j % (LENGTH_CHUNKS * 2 * VIEW);
                    LevelChunk c = level.getChunk(k % LENGTH_CHUNKS, lane * LANE_CHUNKS - VIEW + k / LENGTH_CHUNKS);
                    byte[] b = HorizonLodProtocol.encodeReply(0, columns(c));
                    if (b.length > 2) tiles.add(b);
                }
                return null;
            });
        }
        emit("lod_tiles", tiles.size());
        emit("lod_tile_serializado_kb_medio", tiles.stream().mapToInt(b -> b.length).average().orElse(0) / 1024);
        String[] names = {"heap", "java", "nativo"};
        int first = new Random().nextInt(3);
        for (int n = 0; n < 3; n++) {
            int v = (first + n) % 3; // orden aleatorio: que nadie se quede siempre con el JIT caliente
            HorizonLodCache warm = cache(v);
            work(warm, tiles, 400);
            warm.clear();
            double before = settled();
            HorizonLodCache cache = cache(v);
            double[] ns = work(cache, tiles, tiles.size());
            double used = settled() - before;
            String p = "lod_" + names[v] + "_";
            getLogger().info(p + " almacen=" + cache.backendName());
            if (v == 2 && !cache.backendName().equals("rust-offheap")) throw new IllegalStateException("sin biblioteca Rust: " + cache.backendName());
            emit(p + "heap_mb", used);
            emit(p + "guardar_us", ns[0]);
            emit(p + "leer_us", ns[1]);
            emit(p + "tiles_retenidos", cache.size());
            if (v > 0) emit(p + "comprimido_mb", cache.usedBytes() / 1048576.0);
            cache.clear();
        }
    }

    private static HorizonLodCache cache(int v) {
        return v == 0 ? new HorizonLodCache(HorizonLodCache.DEFAULT_MAX_ENTRIES)
            : new HorizonLodCache(HorizonLodCache.DEFAULT_MAX_ENTRIES, 16L << 20, v == 2);
    }

    /** {us medianos por put, us medianos por get con acierto}. La decodificacion del origen queda fuera del cronometro. */
    private static double[] work(HorizonLodCache cache, List<byte[]> tiles, int count) {
        UUID w = new UUID(1, 2);
        double[] put = new double[count];
        for (int i = 0; i < count; i++) {
            var cols = HorizonLodProtocol.decodeReply(tiles.get(i), Integer.MAX_VALUE);
            long t = System.nanoTime();
            cache.put(w, i * 16, 0, 1, cols);
            put[i] = (System.nanoTime() - t) / 1e3;
        }
        Random r = new Random(42);
        int from = Math.max(0, count - cache.size());
        double[] get = new double[4 * count];
        for (int i = 0; i < get.length; i++) {
            int k = from + r.nextInt(count - from);
            long t = System.nanoTime();
            if (cache.get(w, k * 16, 0, 1) == null) throw new IllegalStateException("fallo inesperado en " + k);
            get[i] = (System.nanoTime() - t) / 1e3;
        }
        Arrays.sort(put);
        Arrays.sort(get);
        return new double[] {put[put.length / 2], get[get.length / 2]};
    }

    private static List<HorizonLodProtocol.Column> columns(LevelChunk c) {
        List<HorizonLodProtocol.Column> cols = new ArrayList<>(256);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int minY = c.getMinY(), maxY = c.getMaxY();
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            List<HorizonLodProtocol.Span> spans = new ArrayList<>();
            int start = minY;
            BlockState cur = c.getBlockState(pos.set(x, minY, z));
            for (int y = minY + 1; y <= maxY + 1; y++) {
                BlockState s = y > maxY ? null : c.getBlockState(pos.set(x, y, z));
                if (s == cur) continue;
                if (!cur.isAir()) spans.add(new HorizonLodProtocol.Span(start, y, Block.getId(cur), "minecraft:plains", 0));
                start = y;
                cur = s;
            }
            var top = spans.isEmpty() ? null : spans.getLast();
            cols.add(new HorizonLodProtocol.Column(top == null ? null
                : new HorizonLodProtocol.Surface(top.max(), top.state(), null, "minecraft:plains"), spans));
        }
        return cols;
    }

    // ---- utilidades --------------------------------------------------------------------------------------------

    private static double usedMb() {
        Runtime r = Runtime.getRuntime();
        return (r.totalMemory() - r.freeMemory()) / 1048576.0;
    }

    private static double settled() throws InterruptedException {
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(300);
        }
        return usedMb();
    }

    private static long gc(boolean count) {
        long v = 0;
        for (GarbageCollectorMXBean g : ManagementFactory.getGarbageCollectorMXBeans()) v += count ? g.getCollectionCount() : g.getCollectionTime();
        return v;
    }

    private static double mean(List<Double> v) {
        return v.stream().mapToDouble(d -> d).average().orElse(-1);
    }

    private void emit(String metric, double value) throws java.io.IOException {
        String row = label + "\t" + metric + "\t" + String.format(java.util.Locale.ROOT, "%.3f", value) + "\n";
        Files.writeString(out, row, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        getLogger().info(row.trim());
    }
}
