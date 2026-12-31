// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.purpurmc.purpur.mods.ModRegistry;
import org.purpurmc.purpur.mods.RustBlock;
import org.purpurmc.purpur.mods.RustBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/**
 * El lado del host de las contrapciones: arma ({@code Cmd::Assemble}), guarda la pose ({@code Cmd::SetContraption}),
 * suelta ({@code Cmd::Disassemble}) y suelta por su cuenta cuando se quita el controlador. Con el presupuesto por tick
 * (una operación por tick; la primera siempre empieza) y un armado cada 10 ticks por controlador. Lo que cambia entre
 * hosts (eventos, red) va por {@link Out}. Se copia tal cual al fork.
 */
public final class ContraptionHost {
    /** Lo que cada host pone: armar eventos, encolarlos, avisar que un bloque del mod llega con datos, mandar la lista. */
    public interface Out {
        JsonObject event(String type, Level level, BlockPos pos);

        void queue(String modId, JsonObject ev);

        /** El próximo bloque del mod que entre en {@code pos} trae estos datos: el host manda {@code loaded}. */
        void loading(Level level, BlockPos pos, String data);

        /** Manda la lista al jugador en partes de a lo sumo 1048556 bytes (canal {@code drakes:contraption_list}). */
        void sendList(ServerPlayer player, long controller, int version, byte[] list);

        /** Manda el resaltado {@code {item, boxes}} al jugador (canal {@code drakes:highlight}); el pegamento lo usa. */
        default void highlight(ServerPlayer player, String json) {}

        /** Como {@link #loading(Level, BlockPos, String)}, con cómo volvió el bloque ({@code Event::Loaded.moved}). */
        default void loading(Level level, BlockPos pos, String data, JsonObject moved) {
            loading(level, pos, data);
        }

        /** Reglas de contrapción del mod en el registro del host (para soltar sin haber recibido un comando); puede ser null. */
        default ModRegistry.ContraptionRules rules(String modId) {
            return null;
        }
    }

    public static final int COOLDOWN = 10;
    public static final int MAX_NBT = 8 << 20;
    /** Tope de la lista para el cliente, sin comprimir. */
    public static final int MAX_LIST = 4 << 20;
    /** Un pedido de lista por jugador y controlador cada 5 segundos (100 ticks). */
    public static final int REQUEST_GAP = 100;
    static final String NO_CHUNK = "chunk sin cargar", NOTHING = "nada que mover", NO_CONTROLLER = "sin controlador",
        ALREADY = "ya armado", TOO_BIG = "demasiados datos", STUCK = "trabado", WAIT = "esperando",
        NO_STRUCTURE = "sin estructura", SAILS = "pocas velas", NO_CONTACTS = "sin contactos",
        TOO_MANY_CONTACTS = "demasiados contactos";
    /** Largo máximo de la soga del ascensor ({@code maxRopeLength} de Create). */
    static final int MAX_ROPE = 256;

    /** Operaciones (armar o soltar) empezadas en este tick, entre todos los controladores. */
    private static int ops;
    private record Release(ServerLevel level, BlockPos pos, String modId, ContraptionState state) {}
    private static final List<Release> releases = new ArrayList<>();
    private static final Map<String, ModRegistry.ContraptionRules> rules = new HashMap<>();
    /** Controladores armados en cada mundo (los recorre {@link #endTick}). */
    private static final Map<ServerLevel, Set<BlockPos>> armed = new HashMap<>();
    private record Asked(UUID player, long controller) {}
    /** Tiempo del juego del último pedido de lista de cada jugador y controlador. */
    private static final Map<Asked, Long> asked = new HashMap<>();

    /** Nanosegundos de la última operación por fase (para pruebas y la sonda; nada se registra en producción). */
    public static final String[] PHASE_NAMES = {"walk", "stuck", "capture", "size", "list", "remove", "notifyR", "check", "place", "notifyP"};
    public static final long[] PHASES = new long[PHASE_NAMES.length];
    static final int P_WALK = 0, P_STUCK = 1, P_CAPTURE = 2, P_SIZE = 3, P_LIST = 4, P_REMOVE = 5, P_NOTIFY_R = 6, P_CHECK = 7, P_PLACE = 8, P_NOTIFY_P = 9;

    private ContraptionHost() {}

    /** Prueba: olvida las reglas guardadas (como tras un reinicio del servidor). */
    public static void forgetRules() {
        rules.clear();
    }

    /** Prueba: ¿no queda nada en los mapas estáticos? */
    public static boolean isClear() {
        return releases.isEmpty() && armed.isEmpty() && asked.isEmpty() && rules.isEmpty() && ops == 0;
    }


    private static BlockPos pos(JsonObject p) {
        return new BlockPos(p.get("x").getAsInt(), p.get("y").getAsInt(), p.get("z").getAsInt());
    }

    private static float[] floats(JsonObject c, String key) {
        if (!c.has(key)) return new float[0];
        JsonArray a = c.getAsJsonArray(key);
        float[] v = new float[a.size()];
        for (int i = 0; i < v.length; i++) v[i] = a.get(i).getAsFloat();
        return v;
    }

    private static Predicate<BlockState> fragile(String modId, Out out) {
        ModRegistry.ContraptionRules r = rules.get(modId);
        if (r == null) r = out.rules(modId); // tras un reinicio nadie mandó reglas todavía
        return r == null ? s -> false : ContraptionWalk.matcher(r.fragile());
    }

    /** Datos del mod que guardaba la entidad de bloque en el NBT capturado ({@code drakes_data}), o {@code null}. */
    private static String data(CompoundTag nbt) {
        return nbt == null ? null : nbt.getString("drakes_data").orElse(null);
    }

    /** Bytes del NBT sin comprimir; solo los cuenta (no los guarda en ningún arreglo). */
    static int size(CompoundTag tag) {
        try (DataOutputStream out = new DataOutputStream(OutputStream.nullOutputStream())) {
            NbtIo.write(tag, out);
            return out.size();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Por tipo de entidad de bloque (su {@code id}): ¿usa el {@code getUpdateTag} de {@code BlockEntity} (siempre vacío)?
     * Entonces {@link #list} no la carga (un cofre decodifica 27 ítems solo para dar {@code {}}).
     */
    private static final Map<String, Boolean> EMPTY_UPDATE = new HashMap<>();

    private static boolean emptyUpdate(BlockEntity be) {
        try {
            return be.getClass().getMethod("getUpdateTag", HolderLookup.Provider.class).getDeclaringClass() == BlockEntity.class;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static RustBlockEntity controller(ServerLevel level, BlockPos pos) {
        return level.getBlockEntity(pos) instanceof RustBlockEntity be ? be : null;
    }

    public static void tracked(ServerLevel level, BlockPos pos, boolean on) {
        if (on) armed.computeIfAbsent(level, k -> new HashSet<>()).add(pos.immutable());
        else if (armed.containsKey(level)) armed.get(level).remove(pos);
    }

    static void touched(ServerLevel level, BlockPos pos, RustBlockEntity be) {
        be.setChanged();
        BlockState s = level.getBlockState(pos);
        level.sendBlockUpdated(pos, s, s, Block.UPDATE_CLIENTS);
    }

    // ------------------------------------------------------------------ armar

    /**
     * {@code sails}: velas de la estructura armada (el molino de create-rs saca su velocidad de ahí); {@code elevator}:
     * {@code {offset, contact, facing}} del ascensor, o null.
     */
    private record Assembled(String reason, int blocks, int sails, JsonObject elevator) {
        Assembled(String reason, int blocks) {
            this(reason, blocks, 0, null);
        }
    }

    public static void assemble(ServerLevel level, JsonObject c, String modId, ModRegistry.ContraptionRules r, Out out) {
        if (r != null) rules.put(modId, r);
        BlockPos pos = pos(c.getAsJsonObject("pos"));
        Assembled a = tryAssemble(level, pos, c, modId, r, out);
        JsonObject e = out.event("assembled", level, pos);
        e.addProperty("id", c.get("id").getAsInt());
        e.addProperty("ok", a.reason() == null);
        e.addProperty("blocks", a.blocks());
        e.addProperty("sails", a.sails());
        if (a.reason() != null) e.addProperty("reason", a.reason());
        if (a.elevator() != null) e.add("elevator", a.elevator());
        out.queue(modId, e);
    }

    private static Assembled tryAssemble(ServerLevel level, BlockPos pos, JsonObject c, String modId, ModRegistry.ContraptionRules r,
            Out out) {
        RustBlockEntity be = controller(level, pos);
        if (be == null || !(be.getBlockState().getBlock() instanceof RustBlock b) || !b.def().id().equals(c.get("block").getAsString())) {
            return new Assembled(NO_CONTROLLER, 0);
        }
        ContraptionState s = be.contraption();
        if (s.structure != null) return new Assembled(ALREADY, 0);
        long now = level.getGameTime();
        if (now - s.lastAssemble < COOLDOWN || ops > 0 || r == null) return new Assembled(WAIT, 0);
        // Un intento que llega a recorrer cuesta (recorrido y captura) aunque falle: también gasta el presupuesto y la espera.
        s.lastAssemble = now;
        ops++;
        Direction dir = Direction.byName(c.get("dir").getAsString());
        // Dirección forzada del recorrido = el movimiento (Create: null en el rodamiento, orientación o su opuesta en el pistón).
        Direction forced = c.has("motion") ? Direction.byName(c.get("motion").getAsString()) : null;
        BlockPos origin = pos(c.getAsJsonObject("origin"));
        BlockPos start = c.has("start") ? pos(c.getAsJsonObject("start")) : null;
        String kind = c.has("kind") ? c.get("kind").getAsString() : "bearing";
        boolean elevator = "elevator_pulley".equals(kind);
        if (elevator && start == null) {
            // `ElevatorPulleyBlockEntity.assemble`: la cabina es el primer bloque con colisión y no reemplazable debajo.
            for (int i = 1; i <= MAX_ROPE && start == null; i++) {
                BlockPos p = pos.below(i);
                if (level.isOutsideBuildHeight(p)) break;
                BlockState st = level.getBlockState(p);
                if (!st.getCollisionShape(level, p).isEmpty() && !st.canBeReplaced()) start = p;
            }
            if (start == null) return new Assembled(NOTHING, 0);
        }
        Direction lineDir = null;
        int lineLen = 0;
        boolean lineFails = false;
        if (c.has("line")) {
            JsonObject l = c.getAsJsonObject("line");
            lineDir = Direction.byName(l.get("dir").getAsString());
            lineLen = l.get("len").getAsInt();
            lineFails = "fail".equals(l.get("immovable").getAsString());
        }
        List<ContraptionWalk.Always> always = new ArrayList<>();
        if (c.has("always")) {
            for (JsonElement el : c.getAsJsonArray("always")) {
                JsonObject a = el.getAsJsonObject();
                always.add(new ContraptionWalk.Always(pos(a.getAsJsonObject("pos")), a.get("block").getAsString(),
                    Direction.byName(a.get("facing").getAsString()), a.get("lift").getAsBoolean()));
            }
        }
        Set<BlockPos> busy = new HashSet<>();
        if (c.has("busy")) {
            for (JsonElement el : c.getAsJsonArray("busy")) busy.add(pos(el.getAsJsonObject()));
        }
        ContraptionWalk.Request req = new ContraptionWalk.Request(pos, origin, forced, start, lineDir, lineLen, lineFails, always, busy);
        long t0 = System.nanoTime();
        ContraptionWalk.Walk w = ContraptionWalk.walk(level, level::hasChunkAt, mods(level), req, r);
        PHASES[P_WALK] = System.nanoTime() - t0;
        if (w.reason() != null) return new Assembled(w.reason(), 0);
        if (w.lift().isEmpty() && w.virtual().isEmpty()) return new Assembled(NOTHING, 0);
        // `BearingContraption.assemble`: el molino necesita las velas mínimas que manda el mod (`notEnoughSails`).
        if ("windmill".equals(kind) && w.sails() < r.minSails()) return new Assembled(SAILS, 0);
        // `ElevatorContraption.assemble`: exactamente un contacto mirando a un costado (`noContacts`, `tooManyContacts`).
        JsonObject lift = null;
        if (elevator) {
            if (w.contacts().isEmpty()) return new Assembled(NO_CONTACTS, 0);
            if (w.contacts().size() > 1) return new Assembled(TOO_MANY_CONTACTS, 0);
            BlockPos contact = w.contacts().get(0);
            lift = new JsonObject();
            lift.addProperty("offset", pos.getY() - start.getY() - 1);
            lift.add("contact", out.event("assembled", level, contact).get("pos"));
            lift.addProperty("facing", level.getBlockState(contact).getValue(BlockStateProperties.FACING).getSerializedName());
        }
        // Pistón: el primer paso no puede chocar (al salir o al volver): si choca, no se levanta nada.
        // Sin `motion` (mensajes viejos) solo se revisa en el sentido de la línea.
        Direction motion = forced != null ? forced : lineDir;
        t0 = System.nanoTime();
        if (motion != null && stuck(level, pos, w, motion)) return new Assembled(STUCK, 0);
        long t1 = System.nanoTime();
        PHASES[P_STUCK] = t1 - t0;
        CompoundTag tag = Lifter.capture(level, origin, w.lift(), w.virtual());
        if (!w.glue().isEmpty()) tag.put("glue", Glue.capture(w.glue(), origin, w.lift()));
        long t2 = System.nanoTime();
        PHASES[P_CAPTURE] = t2 - t1;
        if (size(tag) > MAX_NBT) return new Assembled(TOO_BIG, 0);
        long t3 = System.nanoTime();
        PHASES[P_SIZE] = t3 - t2;
        int version = s.version + 1;
        byte[] list = list(level, tag, version);
        PHASES[P_LIST] = System.nanoTime() - t3;
        if (list.length > MAX_LIST) return new Assembled(TOO_BIG, 0);
        // La lista sale en este tick, antes de los cambios de bloque (que van al final del tick).
        for (ServerPlayer p : following(level, pos)) out.sendList(p, pos.asLong(), version, list);
        Lifter.remove(level, w.lift(), fragile(modId, out), p -> {});
        w.glue().forEach(Glue.of(level)::remove);
        s.structure = tag;
        s.version = version;
        s.armed = true;
        s.kind = kind;
        s.offset = 0;
        s.angle = 0;
        s.axis = dir.getAxis().getSerializedName();
        s.dir = dir.getSerializedName();
        s.origin = origin.asLong();
        s.track = new float[0];
        s.angleTrack = new float[0];
        s.trackStart = now;
        s.checked = Float.NaN;
        touched(level, pos, be);
        tracked(level, pos, true);
        return new Assembled(null, w.lift().size() + w.virtual().size(), w.sails(), lift);
    }

    /**
     * Bloques del mod al soltar: el host avisa cómo volvió cada uno ({@code moved}, que queda guardado en
     * {@code drakes_moved} hasta su {@code SetData}) y manda {@code Event::Broken} con los datos de los que cayeron.
     */
    private static Lifter.ModHooks hooks(ServerLevel level, ContraptionTransform t, String modId, Out out) {
        JsonObject moved = new JsonObject();
        moved.add("center", out.event("loaded", level, t.origin()).get("pos"));
        moved.addProperty("axis", t.axis().getSerializedName());
        moved.addProperty("quarter_turns", t.quarterTurns());
        moved.addProperty("dir", (t.dir() == null ? Direction.UP : t.dir()).getSerializedName());
        moved.addProperty("shift", t.shift());
        return new Lifter.ModHooks() {
            @Override
            public void placing(BlockPos target, CompoundTag nbt) {
                JsonObject here = moved, deployer = Actors.deployerInfo(nbt);
                if (deployer != null) { // vuelve con la mano que le quedó
                    here = moved.deepCopy();
                    here.add("deployer", deployer);
                }
                if (nbt != null) nbt.putString("drakes_moved", here.toString());
                out.loading(level, target, data(nbt), here);
            }

            @Override
            public void dropped(BlockPos at, CompoundTag nbt) {
                if (modId == null) return;
                JsonObject e = out.event("broken", level, at);
                String d = data(nbt);
                if (d != null) e.addProperty("data", d);
                JsonObject deployer = Actors.deployerInfo(nbt);
                if (deployer != null) e.add("deployer", deployer);
                out.queue(modId, e);
            }
        };
    }

    /** Lo que el recorrido lee de los bloques del mod del mundo: controladores armados, grupos y datos sin confirmar. */
    private static ContraptionWalk.ModBlocks mods(ServerLevel level) {
        Glue glue = Glue.of(level);
        return new ContraptionWalk.ModBlocks() {
            @Override
            public Glue.Box glued(BlockPos p, Direction d) {
                return glue.glued(p, d);
            }

            @Override
            public boolean isMod(BlockState s) {
                return s.getBlock() instanceof RustBlock;
            }

            @Override
            public boolean armed(BlockPos p) {
                RustBlockEntity be = controller(level, p);
                return be != null && be.contraption().structure != null;
            }

            @Override
            public List<BlockPos> group(BlockPos p) {
                RustBlockEntity be = controller(level, p);
                return be == null ? List.of() : be.hostGroup();
            }

            @Override
            public boolean waiting(BlockPos p) {
                RustBlockEntity be = controller(level, p);
                return be != null && be.movedPending();
            }

            @Override
            public ContraptionWalk.ChassisReach chassis(BlockPos p) {
                RustBlockEntity be = controller(level, p);
                return be == null ? null : be.chassisReach();
            }
        };
    }

    /** ¿Algún bloque de la estructura entra, en el primer paso hacia {@code move}, a un lugar ocupado? */
    private static boolean stuck(ServerLevel level, BlockPos controller, ContraptionWalk.Walk w, Direction move) {
        Set<BlockPos> cells = new HashSet<>(w.lift());
        cells.addAll(w.virtual().keySet());
        for (BlockPos p : cells) {
            BlockPos n = p.relative(move);
            if (cells.contains(n) || n.equals(controller)) continue;
            // Un actor no choca con lo que puede romper o cosechar (`isCollidingWithWorld`): el taladro contra la piedra.
            String kind = Actors.KINDS.get(level.getBlockState(p).getBlock());
            if (kind != null && level.isInWorldBounds(n) && level.hasChunkAt(n) && Actors.clears(level, kind, n)) continue;
            if (!level.isInWorldBounds(n) || !level.hasChunkAt(n) || !level.getBlockState(n).getCollisionShape(level, n).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ lista para el cliente

    /**
     * Lo que el cliente necesita para dibujar la estructura: NBT sin comprimir {@code {version, palette, blocks: [{pos
     * (relativa al origen), state (índice), nbt?}]}}, donde {@code nbt} es el {@code getUpdateTag} de la entidad de bloque
     * (un cofre no lleva su contenido). Sale de la estructura guardada, así sirve al armar y al responder un pedido.
     */
    public static byte[] list(ServerLevel level, CompoundTag structure, int version) {
        var blockLookup = level.registryAccess().lookupOrThrow(Registries.BLOCK);
        ListTag palette = structure.getListOrEmpty("palette");
        ListTag in = structure.getListOrEmpty("blocks");
        ListTag blocks = new ListTag();
        for (int i = 0; i < in.size(); i++) {
            CompoundTag e = in.getCompoundOrEmpty(i);
            CompoundTag o = new CompoundTag();
            o.put("pos", e.get("pos"));
            int idx = e.getIntOr("state", 0);
            o.putInt("state", idx);
            CompoundTag nbt = e.getCompound("nbt").orElse(null);
            if (nbt != null) {
                String type = nbt.getString("id").orElse(null);
                if (type != null && EMPTY_UPDATE.get(type) == Boolean.TRUE) {
                    o.put("nbt", new CompoundTag());
                } else {
                    BlockState state = NbtUtils.readBlockState(blockLookup, palette.getCompoundOrEmpty(idx));
                    int[] p = e.getIntArray("pos").orElseThrow();
                    BlockEntity be = BlockEntity.loadStatic(new BlockPos(p[0], p[1], p[2]), state, nbt, level.registryAccess());
                    if (be != null && type != null) EMPTY_UPDATE.putIfAbsent(type, emptyUpdate(be));
                    CompoundTag update = be == null ? new CompoundTag() : be.getUpdateTag(level.registryAccess());
                    still(update);
                    o.put("nbt", update);
                }
            }
            blocks.add(o);
        }
        CompoundTag out = new CompoundTag();
        out.putInt("version", version);
        out.put("palette", palette.copy());
        out.put("blocks", blocks);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream d = new DataOutputStream(bytes)) {
            NbtIo.write(out, d);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    /**
     * Las máquinas del mod van quietas en la estructura (create-rs no las hace trabajar mientras viaja): sin giro
     * ({@code drakes_rpm}) ni ítems que avanzan ({@code speed} de {@code drakes_transported}). El desplegador, con sus piezas
     * de montado.
     */
    static void still(CompoundTag update) {
        if (update.contains("drakes_rpm")) update.putFloat("drakes_rpm", 0f);
        Actors.mountedParts(update);
        update.getString("drakes_transported").ifPresent(t -> {
            JsonObject o = com.google.gson.JsonParser.parseString(t).getAsJsonObject();
            o.addProperty("speed", 0f);
            update.putString("drakes_transported", o.toString());
        });
    }

    /** Lo inverso de {@link #list}. */
    public static CompoundTag readList(byte[] list) {
        try (DataInputStream d = new DataInputStream(new ByteArrayInputStream(list))) {
            return NbtIo.read(d, NbtAccounter.unlimitedHeap());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Jugadores que siguen el chunk de {@code pos} (como el envío de bloques de vanilla). */
    private static List<ServerPlayer> following(ServerLevel level, BlockPos pos) {
        return level.getChunkSource().chunkMap.getPlayers(new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4), false);
    }

    /**
     * Un cliente pide la lista de un controlador (llegó tarde o la perdió). Responde solo si sigue ese chunk, la versión
     * es la guardada y pasaron {@link #REQUEST_GAP} ticks desde su último pedido de ese controlador.
     */
    public static void request(ServerPlayer player, long controller, int version, Out out) {
        if (!(player.level() instanceof ServerLevel level)) return;
        BlockPos pos = BlockPos.of(controller);
        if (!following(level, pos).contains(player)) return;
        RustBlockEntity be = controller(level, pos);
        if (be == null || be.contraption().structure == null || be.contraption().version != version) return;
        long now = level.getGameTime();
        Asked key = new Asked(player.getUUID(), controller);
        Long last = asked.get(key);
        // now < last: otro mundo en el mismo proceso (el tiempo volvió a empezar); el pedido viejo ya no frena.
        if (last != null && now >= last && now - last < REQUEST_GAP) return;
        asked.put(key, now);
        byte[] list = list(level, be.contraption().structure, version);
        if (list.length <= MAX_LIST) out.sendList(player, controller, version, list);
    }

    // ------------------------------------------------------------------ pose

    public static void setContraption(ServerLevel level, JsonObject c) {
        BlockPos pos = pos(c.getAsJsonObject("pos"));
        RustBlockEntity be = controller(level, pos);
        if (be == null || be.contraption().structure == null) return;
        ContraptionState s = be.contraption();
        // Frenada por un actor: el host tiene la pose hasta avisar que sigue (create-rs aún no vio el `stalled`).
        if (s.stalled) return;
        s.offset = c.get("offset").getAsFloat();
        s.angle = c.get("angle").getAsFloat();
        s.axis = c.get("axis").getAsString();
        s.track = floats(c, "track");
        s.angleTrack = floats(c, "angle_track");
        s.trackStart = level.getGameTime();
        touched(level, pos, be);
    }

    // ------------------------------------------------------------------ soltar

    public static void disassemble(ServerLevel level, JsonObject c, String modId, ModRegistry.ContraptionRules r, Out out) {
        if (r != null) rules.put(modId, r);
        BlockPos pos = pos(c.getAsJsonObject("pos"));
        RustBlockEntity be = controller(level, pos);
        String why;
        Lifter.Placed placed = new Lifter.Placed(0, 0);
        if (be == null || be.contraption().structure == null) {
            why = NO_STRUCTURE;
        } else if (ops > 0) {
            why = WAIT;
        } else {
            ContraptionState s = be.contraption();
            ContraptionTransform t = new ContraptionTransform(BlockPos.of(s.origin),
                Direction.Axis.byName(c.get("axis").getAsString()), c.get("quarter_turns").getAsInt(), Direction.byName(s.dir),
                c.get("shift").getAsInt());
            long t0 = System.nanoTime();
            why = Lifter.check(level, s.structure, t);
            PHASES[P_CHECK] = System.nanoTime() - t0;
            if (why == null) {
                placed = Lifter.place(level, s.structure, t, pos, null, fragile(modId, out), hooks(level, t, modId, out));
                s.clear();
                Actors.forget(level, pos);
                touched(level, pos, be);
                tracked(level, pos, false);
                ops++;
            }
        }
        JsonObject e = out.event("disassembled", level, pos);
        e.addProperty("id", c.get("id").getAsInt());
        e.addProperty("placed", placed.placed());
        e.addProperty("dropped", placed.dropped());
        if (why != null) e.addProperty("reason", why);
        out.queue(modId, e);
    }

    /**
     * Se quita el bloque del controlador (un jugador, una explosión o el mismo mod): la estructura se suelta al final
     * del tick, en la pose de ese tick redondeada, aunque el mod esté desactivado. {@code /setblock}, {@code /fill} y
     * {@code /clone} no pasan por aquí: borran la estructura en silencio (solo operadores; vanilla pierde igual lo que
     * guarda un contenedor).
     */
    public static void controllerRemoved(ServerLevel level, BlockPos pos, RustBlockEntity be) {
        ContraptionState s = be.contraption();
        if (s.structure == null) return;
        String modId = be.getBlockState().getBlock() instanceof RustBlock b ? b.modId() : null;
        releases.add(new Release(level, pos.immutable(), modId, s));
        tracked(level, pos, false);
    }

    // ------------------------------------------------------------------ choque del pistón

    /** Posiciones relativas (a {@code origin}) de los bloques de la estructura. */
    private static List<BlockPos> cells(CompoundTag structure) {
        List<BlockPos> out = new ArrayList<>();
        var blocks = structure.getListOrEmpty("blocks");
        for (int i = 0; i < blocks.size(); i++) {
            int[] p = blocks.getCompoundOrEmpty(i).getIntArray("pos").orElseThrow();
            out.add(new BlockPos(p[0], p[1], p[2]));
        }
        return out;
    }

    private static boolean free(ServerLevel level, BlockPos p) {
        return level.isInWorldBounds(p) && level.hasChunkAt(p) && level.getBlockState(p).getCollisionShape(level, p).isEmpty();
    }

    /**
     * Un tick de un pistón armado (como {@code ContraptionCollider.collideBlocks}, por bloques): cuando la cara de
     * adelante (o la de atrás al volver, sin la celda del pistón) entra en una capa nueva, revisa esos lugares. Si alguno
     * no está libre, deja la pose en el último bloque entero sin pista y avisa {@code collided}; si están libres, al
     * salir corre las entidades que toca la cara de adelante.
     */
    private static void pistonTick(ServerLevel level, BlockPos pos, RustBlockEntity be, Out out) {
        ContraptionState s = be.contraption();
        long now = level.getGameTime();
        float p1 = s.pose(now)[0];
        // Desde la última posición que el host revisó (no la del tick anterior de la pista): un salto de pose nueva o una
        // pista rápida también cruzan capas.
        float p0 = Float.isNaN(s.checked) ? s.pose(now - 1)[0] : s.checked;
        s.checked = p1;
        if (p0 == p1) return;
        Direction dir = Direction.byName(s.dir);
        boolean forward = p1 > p0;
        int layer = forward ? (int) Math.ceil(p1) : (int) Math.floor(p1);
        int before = forward ? (int) Math.ceil(p0) : (int) Math.floor(p0);
        BlockPos origin = BlockPos.of(s.origin);
        List<BlockPos> cells = cells(s.structure);
        Set<BlockPos> set = new HashSet<>(cells);
        Direction face = forward ? dir : dir.getOpposite();
        if (layer != before) {
            int step = forward ? 1 : -1;
            for (int l = before + step; ; l += step) {
                for (BlockPos rel : cells) {
                    if (set.contains(rel.relative(face))) continue;
                    BlockPos at = origin.offset(rel).relative(dir, l);
                    if (at.equals(pos) || free(level, at) || Actors.breaks(level, pos, rel, at)) continue;
                    s.offset = forward ? l - 1 : l + 1;
                    s.checked = s.offset;
                    s.track = new float[0];
                    s.angleTrack = new float[0];
                    s.trackStart = now;
                    touched(level, pos, be);
                    if (be.getBlockState().getBlock() instanceof RustBlock b) {
                        out.queue(b.modId(), out.event("collided", level, pos));
                    }
                    return;
                }
                if (l == layer) break;
            }
        }
        if (!forward) return;
        // Empuja lo que toca la cara de adelante (Create mueve las entidades con la estructura).
        net.minecraft.world.phys.Vec3 delta = new net.minecraft.world.phys.Vec3(dir.getStepX(), dir.getStepY(), dir.getStepZ()).scale(p1 - p0);
        for (BlockPos rel : cells) {
            if (set.contains(rel.relative(dir))) continue;
            net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(origin.offset(rel)).move(
                new net.minecraft.world.phys.Vec3(dir.getStepX(), dir.getStepY(), dir.getStepZ()).scale(p1));
            for (net.minecraft.world.entity.Entity e : level.getEntities((net.minecraft.world.entity.Entity) null, box)) {
                e.move(net.minecraft.world.entity.MoverType.PISTON, delta);
            }
        }
    }

    /** Fin del tick: choque de los pistones armados, sueltas de controladores quitados y presupuesto. */
    /** {@code aboveGroundTickCount} de la conexión: privado en vanilla y en Paper, con el mismo nombre. */
    private static final java.lang.reflect.Field FLYING = flyingField();

    private static java.lang.reflect.Field flyingField() {
        try {
            java.lang.reflect.Field f = net.minecraft.server.network.ServerGamePacketListenerImpl.class.getDeclaredField("aboveGroundTickCount");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException | RuntimeException e) {
            System.getLogger("drakes").log(System.Logger.Level.WARNING, "sin aboveGroundTickCount: pararse sobre una estructura puede echar por volar", e);
            return null;
        }
    }

    /**
     * El server ve en el aire a quien está parado sobre una estructura (no está en su mundo): a los jugadores cerca no los
     * echa por volar ni les suma caída (como {@code ContraptionCollider} de Create).
     */
    private static void riders(ServerLevel level, ContraptionState s) {
        if (level.players().isEmpty()) return;
        net.minecraft.world.phys.Vec3 center = ContraptionPose.of(s, s.pose(level.getGameTime()))
            .toWorld(net.minecraft.world.phys.Vec3.atCenterOf(BlockPos.of(s.origin)));
        double r = s.radius() + 3;
        for (ServerPlayer p : level.players()) {
            if (p.connection == null || p.position().distanceToSqr(center) >= r * r) continue;
            p.resetFallDistance();
            if (FLYING == null) continue;
            try {
                FLYING.setInt(p.connection, 0);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e); // no pasa: setAccessible ya lo abrió
            }
        }
    }

    public static void endTick(Out out) {
        try {
            for (Map.Entry<ServerLevel, Set<BlockPos>> e : armed.entrySet()) {
                for (BlockPos pos : List.copyOf(e.getValue())) {
                    RustBlockEntity be = controller(e.getKey(), pos);
                    if (be == null || be.contraption().structure == null) {
                        e.getValue().remove(pos);
                        Actors.forget(e.getKey(), pos);
                        continue;
                    }
                    Actors.tick(e.getKey(), pos, be, out);
                    // Un actor pudo romper el controlador: su suelta ya está encolada.
                    if (be.isRemoved()) continue;
                    // Los lineales (pistones y polea de cuerda) chocan con el mundo al moverse.
                    String kind = be.contraption().kind;
                    if (kind.endsWith("piston") || kind.equals("rope_pulley")) pistonTick(e.getKey(), pos, be, out);
                    riders(e.getKey(), be.contraption());
                }
            }
            armed.values().removeIf(Set::isEmpty); // no retener mundos viejos (cambio de mundo en un solo jugador)
            flush(out);
        } finally {
            ops = 0;
        }
        if (asked.size() > 1024) { // pedidos viejos: ya no frenan nada
            long now = armed.keySet().stream().mapToLong(ServerLevel::getGameTime).max().orElse(0);
            asked.values().removeIf(t -> now - t >= REQUEST_GAP);
        }
    }

    /**
     * Suelta lo encolado ya. Se vacía por tandas: soltar una estructura puede romper el controlador armado de otra (cae
     * en su celda) y eso encola otra suelta mientras se recorre.
     */
    public static void flush(Out out) {
        while (!releases.isEmpty()) {
            List<Release> batch = List.copyOf(releases);
            releases.clear();
            for (Release r : batch) release(r, out);
        }
    }

    private static void release(Release r, Out out) {
        ContraptionState s = r.state();
        float[] pose = s.pose(r.level().getGameTime());
        ContraptionTransform t = new ContraptionTransform(BlockPos.of(s.origin), Direction.Axis.byName(s.axis),
            Math.floorMod(Math.round(pose[1] / 90f), 4), Direction.byName(s.dir), Math.round(pose[0]));
        Lifter.Placed p = Lifter.place(r.level(), s.structure, t, r.pos(), r.pos(), fragile(r.modId(), out),
            hooks(r.level(), t, r.modId(), out));
        s.clear();
        Actors.forget(r.level(), r.pos());
        if (r.modId() != null) {
            JsonObject e = out.event("disassembled", r.level(), r.pos());
            e.addProperty("id", 0);
            e.addProperty("placed", p.placed());
            e.addProperty("dropped", p.dropped());
            out.queue(r.modId(), e);
        }
    }

    /** El servidor se detiene: suelta lo encolado antes de guardar los mundos y deja vacíos los mapas estáticos. */
    public static void stop(Out out) {
        try {
            flush(out);
        } finally {
            releases.clear();
            armed.clear();
            asked.clear();
            rules.clear();
            EMPTY_UPDATE.clear();
            Actors.clear();
            ops = 0;
        }
    }
}
