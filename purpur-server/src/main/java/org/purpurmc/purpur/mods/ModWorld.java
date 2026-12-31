package org.purpurmc.purpur.mods;

import com.google.gson.JsonArray;
import org.purpurmc.purpur.mods.contraption.ContraptionHost;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.Container;
import net.minecraft.world.WorldlyContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Puente entre el mundo y los mods Rust: junta los eventos del tick, llama a cada mod una vez por tick del server
 * y aplica sus comandos. Misma ABI v1 que DrakesPurpur.
 */
public final class ModWorld {
    private static ModWorld instance;

    private final List<RustMod> mods;
    private final Map<String, JsonArray> pending = new HashMap<>();
    private final Set<Pos> fluidDirty = new HashSet<>();
    private final Map<Pos, String> lastFluid = new HashMap<>();
    /** Zonas de ítems que pidió cada bloque ({@code watch_items}). */
    private final Map<Pos, Map<Integer, AABB>> zones = new HashMap<>();
    private final List<Scan> scans = new ArrayList<>();

    private record Scan(Pos pos, Direction from, int len) {}
    /** Datos de los bloques que pone {@code set_blocks}: {@code entered} los manda como {@code loaded}. */
    private final Map<Pos, String> placing = new HashMap<>();
    /** Cómo volvieron de una estructura los bloques que pone el host ({@code Event::Loaded.moved}), como JSON. */
    private final Map<Pos, String> movedBy = new HashMap<>();
    /** Eventos {@code placed} de este tick, para sumarles {@code sneaking} desde {@code setPlacedBy}. */
    private final Map<Pos, JsonObject> justPlaced = new HashMap<>();
    /** Sin memoria de la última señal: el mod ignora la misma señal repetida. */
    private final Set<Pos> redstoneDirty = new HashSet<>();
    private long tick;
    /** Lo que el host de contrapciones necesita de este host: eventos, datos de los bloques que pone, la lista. */
    private final ContraptionHost.Out contraptionOut = new ContraptionHost.Out() {
        @Override
        public JsonObject event(String type, Level level, BlockPos pos) {
            return ModWorld.event(type, level, pos);
        }

        @Override
        public void queue(String modId, JsonObject ev) {
            ModWorld.this.queue(modId, ev);
        }

        @Override
        public void loading(Level level, BlockPos pos, String data) {
            if (data != null) {
                placing.put(new Pos(world(level), pos.immutable()), data);
            }
        }

        @Override
        public void loading(Level level, BlockPos pos, String data, JsonObject moved) {
            loading(level, pos, data);
            if (data != null && moved != null) {
                movedBy.put(new Pos(world(level), pos.immutable()), moved.toString());
            }
        }

        @Override
        public void sendList(ServerPlayer player, long controller, int version, byte[] list) {
            ModWorld.sendList(player, controller, version, list);
        }

        @Override
        public void highlight(ServerPlayer player, String json) {
            player.connection.send(new net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket(
                new net.minecraft.network.protocol.common.custom.DiscardedPayload(Identifier.parse("drakes:highlight"),
                    json.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        }

        @Override
        public ModRegistry.ContraptionRules rules(String modId) {
            return ModWorld.this.rules(modId);
        }
    };

    /**
     * Fin real del tick del servidor ({@code ServerTickEndEvent}): choque de pistones, sueltas y presupuesto del host de
     * contrapciones, aunque el mod esté desactivado. {@link #tick} corre al principio del tick siguiente (tarea del
     * scheduler), así que desde ahí el "fin del tick" llegaba un tick tarde, después del guardado automático.
     */
    public void endTick() {
        ContraptionHost.endTick(contraptionOut);
    }

    /** Antes de guardar un mundo ({@code WorldSaveEvent}): suelta lo encolado para que el guardado no pierda estructuras. */
    public void flush() {
        ContraptionHost.flush(contraptionOut);
    }

    /** Un cliente pidió la lista de una contrapción ({@code drakes:contraption_request}). */
    public void contraptionRequest(ServerPlayer player, long controller, int version) {
        ContraptionHost.request(player, controller, version, contraptionOut);
    }

    /** La lista en partes que caben en un paquete; los bytes son los de {@code ContraptionListPayload.CODEC} del loader. */
    public static void sendList(ServerPlayer player, long controller, int version, byte[] list) {
        var parts = org.purpurmc.purpur.mods.contraption.ListParts.split(list, 1048556);
        for (int i = 0; i < parts.size(); i++) {
            java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(20 + parts.get(i).length);
            b.putLong(controller).putInt(version).putInt(i).putInt(parts.size()).put(parts.get(i));
            player.connection.send(new net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket(
                new net.minecraft.network.protocol.common.custom.DiscardedPayload(Identifier.parse("drakes:contraption_list"),
                    b.array())));
        }
    }

    private record Pos(String world, BlockPos pos) {}

    private ModWorld(List<RustMod> mods) {
        this.mods = mods;
    }

    static void init(List<RustMod> mods) {
        instance = new ModWorld(mods);
    }

    public static ModWorld get() {
        return instance;
    }

    // ---------------------------------------------------------------- eventos

    private static String world(Level level) {
        return level.dimension().identifier().toString();
    }

    private static JsonObject event(String type, Level level, BlockPos p) {
        JsonObject pos = new JsonObject();
        pos.addProperty("world", world(level));
        pos.addProperty("x", p.getX());
        pos.addProperty("y", p.getY());
        pos.addProperty("z", p.getZ());
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.add("pos", pos);
        return o;
    }

    private synchronized void queue(String modId, JsonObject ev) {
        pending.computeIfAbsent(modId, k -> new JsonArray()).add(ev);
    }

    private static RustBlock block(RustBlockEntity be) {
        return be.getBlockState().getBlock() instanceof RustBlock b ? b : null;
    }

    /** El bloque entra al mundo: recién colocado (sin datos) o cargado desde disco (con los datos que guardó el mod). */
    void entered(RustBlockEntity be) {
        RustBlock b = block(be);
        if (b == null) {
            return;
        }
        Level level = be.getLevel();
        JsonObject ev;
        Pos key = new Pos(world(level), be.getBlockPos().immutable());
        String given = placing.remove(key);
        String movedHere = movedBy.remove(key);
        if (movedHere != null) {
            be.moved = movedHere;
        }
        if (be.data == null && given != null) {
            be.data = given;
        }
        if (be.data == null) {
            ev = event("placed", level, be.getBlockPos());
            ev.addProperty("face", be.getBlockState().getValue(RustBlock.FACING).getSerializedName());
            ev.addProperty("player", "");
            ev.addProperty("sneaking", false);
            justPlaced.put(key, ev);
        } else {
            ev = event("loaded", level, be.getBlockPos());
            ev.addProperty("data", be.data);
            // Volvió de una estructura y create-rs todavía no confirmó: también tras recargar (quedó en `drakes_moved`).
            if (be.moved != null) {
                ev.add("moved", com.google.gson.JsonParser.parseString(be.moved));
            }
            // Un controlador con estructura guardada: create-rs se pone armado en esta pose (Ciclo de mensajes, 6).
            var cs = be.contraption();
            if (cs.structure != null) {
                float[] pose = cs.pose(level.getGameTime());
                JsonObject st = new JsonObject();
                st.addProperty("version", cs.version);
                st.addProperty("offset", pose[0]);
                st.addProperty("angle", pose[1]);
                st.addProperty("blocks", cs.structure.getListOrEmpty("blocks").size());
                ev.add("structure", st);
            }
        }
        ev.addProperty("block", b.def().id());
        queue(b.modId(), ev);
        if (b.def().sensesFluid()) {
            fluidChanged(level, be.getBlockPos());
        }
        if (b.def().sensesRedstone()) {
            redstoneChanged(level, be.getBlockPos());
        }
    }

    /** Quien lo colocó estaba agachado (el embudo recolecta en vez de sacar); {@code player}: su nombre o "". */
    void placedBy(RustBlockEntity be, boolean sneaking, Direction look, String player) {
        JsonObject ev = justPlaced.remove(new Pos(world(be.getLevel()), be.getBlockPos().immutable()));
        if (ev != null) {
            ev.addProperty("sneaking", sneaking);
            ev.addProperty("player", player);
            if (look != null) {
                ev.addProperty("look", look.getSerializedName());
            }
        }
    }

    void broken(RustBlockEntity be) {
        RustBlock b = block(be);
        zones.remove(new Pos(world(be.getLevel()), be.getBlockPos()));
        Deployers.forget(be.getLevel(), world(be.getLevel()) + be.getBlockPos());
        if (b != null) {
            queue(b.modId(), event("broken", be.getLevel(), be.getBlockPos()));
        }
    }

    void unloaded(RustBlockEntity be) {
        RustBlock b = block(be);
        zones.remove(new Pos(world(be.getLevel()), be.getBlockPos()));
        Deployers.forget(be.getLevel(), world(be.getLevel()) + be.getBlockPos());
        if (b != null) {
            queue(b.modId(), event("unloaded", be.getLevel(), be.getBlockPos()));
        }
    }

    void interact(Level level, BlockPos pos, RustBlock b, Player player, ItemStack held, Direction face, Vec3 hit) {
        JsonObject ev = event("interact", level, pos);
        if (face != null) {
            ev.addProperty("face", face.getSerializedName());
        }
        if (hit != null) {
            JsonArray h = new JsonArray();
            h.add(hit.x - pos.getX());
            h.add(hit.y - pos.getY());
            h.add(hit.z - pos.getZ());
            ev.add("hit", h);
        }
        ev.addProperty("player", player.getName().getString());
        ev.addProperty("sneaking", player.isSecondaryUseActive());
        if (!held.isEmpty()) {
            JsonObject h = new JsonObject();
            h.addProperty("id", BuiltInRegistries.ITEM.getKey(held.getItem()).toString());
            h.addProperty("count", held.getCount());
            addComponents(h, held, level.registryAccess());
            ev.add("held", h);
        }
        queue(b.modId(), ev);
    }

    /** Clic con un ítem que marca bloques (el brazo) en uno de los bloques que marca: solo avisa al mod del ítem. */
    public void select(Level level, BlockPos pos, Player player, Direction face, String blockId, String modId) {
        JsonObject ev = event("select", level, pos);
        ev.addProperty("player", player.getName().getString());
        ev.addProperty("block", blockId);
        ev.addProperty("face", face.getSerializedName());
        queue(modId, ev);
    }

    synchronized void redstoneChanged(Level level, BlockPos pos) {
        redstoneDirty.add(new Pos(world(level), pos.immutable()));
    }

    synchronized void fluidChanged(Level level, BlockPos pos) {
        fluidDirty.add(new Pos(world(level), pos.immutable()));
    }

    // ---------------------------------------------------------------- tick

    private static ServerLevel level(MinecraftServer server, String world) {
        return server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(world)));
    }

    private static String flowing(Level level, BlockPos pos) {
        for (Direction d : Direction.values()) {
            FluidState f = level.getFluidState(pos.relative(d));
            if (f.is(FluidTags.WATER) && !f.isSource()) {
                return d.getSerializedName();
            }
        }
        return null;
    }

    public void tick(MinecraftServer server) {
        tick++;
        justPlaced.clear();
        Set<Pos> dirty;
        synchronized (this) {
            dirty = new HashSet<>(fluidDirty);
            fluidDirty.clear();
        }
        for (Pos p : dirty) {
            ServerLevel level = level(server, p.world());
            if (level == null || !(level.getBlockState(p.pos()).getBlock() instanceof RustBlock b)) {
                continue;
            }
            String f = flowing(level, p.pos());
            if (!lastFluid.containsKey(p) || !Objects.equals(lastFluid.get(p), f)) {
                lastFluid.put(p, f);
                JsonObject ev = event("fluid", level, p.pos());
                if (f != null) {
                    ev.addProperty("flowing", f);
                }
                queue(b.modId(), ev);
            }
        }
        Set<Pos> powered;
        synchronized (this) {
            powered = new HashSet<>(redstoneDirty);
            redstoneDirty.clear();
        }
        for (Pos p : powered) {
            ServerLevel level = level(server, p.world());
            if (level != null && level.getBlockState(p.pos()).getBlock() instanceof RustBlock b) {
                JsonObject ev = event("redstone", level, p.pos());
                ev.addProperty("power", level.getBestNeighborSignal(p.pos()));
                queue(b.modId(), ev);
            }
        }
        reportZones(server);
        List<Scan> todo = new ArrayList<>(scans);
        scans.clear();
        for (Scan s : todo) {
            ServerLevel level = level(server, s.pos().world());
            if (level != null && level.getBlockState(s.pos().pos()).getBlock() instanceof RustBlock b) {
                JsonArray blocks = new JsonArray();
                for (int i = 1; i <= s.len(); i++) {
                    blocks.add(lineBlock(level, s.pos().pos().relative(s.from(), i)));
                }
                JsonObject ev = event("line", level, s.pos().pos());
                ev.add("blocks", blocks);
                queue(b.modId(), ev);
            }
        }
        for (RustMod m : mods) {
            JsonArray events;
            synchronized (this) {
                events = pending.remove(m.id());
            }
            if (m.active()) {
                apply(server, m.id(), m.step(tick, events == null ? new JsonArray() : events));
            }
        }
        org.purpurmc.purpur.mods.contraption.Glue.tick(server, contraptionOut);
        // Las sueltas del host de contrapciones y el fin del presupuesto van en endTick() (ServerTickEndEvent).
    }

    /** Manda {@code items} por cada zona que tenga ítems vivos. */
    private void reportZones(MinecraftServer server) {
        for (Map.Entry<Pos, Map<Integer, AABB>> z : zones.entrySet()) {
            ServerLevel level = level(server, z.getKey().world());
            if (level == null || !(level.getBlockState(z.getKey().pos()).getBlock() instanceof RustBlock b)) {
                continue;
            }
            for (Map.Entry<Integer, AABB> e : z.getValue().entrySet()) {
                List<ItemEntity> found = level.getEntitiesOfClass(ItemEntity.class, e.getValue(), Entity::isAlive);
                if (found.isEmpty()) {
                    continue;
                }
                JsonArray items = new JsonArray();
                for (ItemEntity ie : found) {
                    JsonObject o = new JsonObject();
                    o.addProperty("entity", ie.getUUID().toString());
                    o.addProperty("id", BuiltInRegistries.ITEM.getKey(ie.getItem().getItem()).toString());
                    o.addProperty("count", ie.getItem().getCount());
                    o.addProperty("x", ie.getX());
                    o.addProperty("y", ie.getY());
                    o.addProperty("z", ie.getZ());
                    o.addProperty("on_ground", ie.onGround());
                    addComponents(o, ie.getItem(), level.registryAccess());
                    items.add(o);
                }
                JsonObject ev = event("items", level, z.getKey().pos());
                ev.addProperty("id", e.getKey());
                ev.add("items", items);
                queue(b.modId(), ev);
            }
        }
    }

    /** Lo que ve la corriente de un ventilador en un bloque: fluido, {@code solid} o el id del bloque. */
    private static String lineBlock(Level level, BlockPos p) {
        FluidState f = level.getFluidState(p);
        if (f.is(FluidTags.WATER)) {
            return "minecraft:water";
        }
        if (f.is(FluidTags.LAVA)) {
            return "minecraft:lava";
        }
        BlockState st = level.getBlockState(p);
        if (st.isCollisionShapeFullBlock(level, p)) {
            return "solid";
        }
        if (st.hasProperty(BlockStateProperties.LIT) && !st.getValue(BlockStateProperties.LIT)) {
            return "minecraft:air";
        }
        return BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
    }

    private static AABB aabb(JsonObject a) {
        JsonArray min = a.getAsJsonArray("min");
        JsonArray max = a.getAsJsonArray("max");
        return new AABB(min.get(0).getAsDouble(), min.get(1).getAsDouble(), min.get(2).getAsDouble(),
            max.get(0).getAsDouble(), max.get(1).getAsDouble(), max.get(2).getAsDouble());
    }

    private static Entity entity(ServerLevel level, JsonObject c) {
        try {
            return level.getEntity(UUID.fromString(c.get("entity").getAsString()));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static <T extends Recipe<SingleRecipeInput>> ItemStack first(ServerLevel level, RecipeType<T> type, ItemStack in) {
        SingleRecipeInput input = new SingleRecipeInput(in.copyWithCount(1));
        return level.getServer().getRecipeManager().getRecipeFor(type, input, level)
            .map(h -> h.value().assemble(input))
            .orElse(ItemStack.EMPTY);
    }

    /** Resultado de la receta vanilla para todo el stack (shortcut: lo que pase de una pila se pierde). */
    private static ItemStack perStack(ItemStack result, ItemStack in) {
        return result.isEmpty() ? result : result.copyWithCount(Math.min(result.getCount() * in.getCount(), result.getMaxStackSize()));
    }

    private static ItemStack cook(ServerLevel level, ItemStack in, String kind) {
        ItemStack out = switch (kind) {
            case "smoking" -> first(level, RecipeType.SMOKING, in);
            case "blasting" -> {
                ItemStack b = first(level, RecipeType.BLASTING, in);
                yield b.isEmpty() ? first(level, RecipeType.SMELTING, in) : b;
            }
            default -> first(level, RecipeType.SMELTING, in);
        };
        return perStack(out, in);
    }

    private static double cap(double v) {
        return Math.max(-5, Math.min(5, v));
    }

    /** El jugador eligió un valor en el tablero (paquete {@code drakes:value}); se valida antes de pasárselo al mod. */
    public void value(ServerPlayer player, String json) {
        try {
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            BlockPos pos = new BlockPos(o.get("x").getAsInt(), o.get("y").getAsInt(), o.get("z").getAsInt());
            int row = o.get("row").getAsInt();
            int v = o.get("value").getAsInt();
            Level level = player.level();
            if (player.distanceToSqr(Vec3.atCenterOf(pos)) > 64 || !(level.getBlockState(pos).getBlock() instanceof RustBlock b)) {
                return;
            }
            ModRegistry.ValueDef def = b.def().value();
            if (def == null || row < 0 || row >= def.rows().size() || v < 0 || v > def.max()) {
                return;
            }
            JsonObject ev = event("value", level, pos);
            ev.addProperty("player", player.getName().getString());
            ev.addProperty("row", row);
            ev.addProperty("value", v);
            queue(b.modId(), ev);
        } catch (RuntimeException e) {
            // Paquete mal formado: se ignora.
        }
    }

    // ---------------------------------------------------------------- comandos

    private static ItemStack stack(String id, int count) {
        return BuiltInRegistries.ITEM.getOptional(Identifier.parse(id)).map(i -> new ItemStack(i, count)).orElse(ItemStack.EMPTY);
    }

    /** {@code [x, y, z]} del JSON como punto del mundo. */
    private static Vec3 vec(JsonArray a) {
        return new Vec3(a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble());
    }

    private static BlockPos xyz(JsonObject o) {
        return new BlockPos(o.get("x").getAsInt(), o.get("y").getAsInt(), o.get("z").getAsInt());
    }

    /** Lo inverso de {@link #stackJson}; null es la mano vacía. */
    public static ItemStack readStack(JsonObject o, net.minecraft.core.HolderLookup.Provider ra) {
        return o == null ? ItemStack.EMPTY : withComponents(stack(o.get("id").getAsString(), o.get("count").getAsInt()), o, ra);
    }

    public static JsonObject stackJson(ItemStack s, net.minecraft.core.HolderLookup.Provider ra) {
        JsonObject o = new JsonObject();
        o.addProperty("id", BuiltInRegistries.ITEM.getKey(s.getItem()).toString());
        o.addProperty("count", s.getCount());
        addComponents(o, s, ra);
        return o;
    }

    /** Componentes del stack (encantamientos, desgaste, nombre) como JSON en {@code components}; nada si no tiene. */
    static void addComponents(JsonObject o, ItemStack s, net.minecraft.core.HolderLookup.Provider ra) {
        net.minecraft.core.component.DataComponentPatch patch = s.getComponentsPatch();
        if (patch.isEmpty()) {
            return;
        }
        net.minecraft.core.component.DataComponentPatch.CODEC
            .encodeStart(net.minecraft.resources.RegistryOps.create(com.mojang.serialization.JsonOps.INSTANCE, ra), patch)
            .result().ifPresent(j -> o.addProperty("components", j.toString()));
    }

    /** Aplica los {@code components} del comando (si hay) al stack. Texto inválido: se ignora. */
    static ItemStack withComponents(ItemStack s, JsonObject c, net.minecraft.core.HolderLookup.Provider ra) {
        if (s.isEmpty() || !c.has("components") || c.get("components").isJsonNull()) {
            return s;
        }
        net.minecraft.core.component.DataComponentPatch.CODEC
            .parse(net.minecraft.resources.RegistryOps.create(com.mojang.serialization.JsonOps.INSTANCE, ra),
                JsonParser.parseString(c.get("components").getAsString()))
            .resultOrPartial(e -> DrakesMods.LOG.fine("[Mods] componentes inválidos: " + e))
            .ifPresent(s::applyComponents);
        return s;
    }

    /** Reemplazable, o un bloque del mismo mod (se quita sin avisarle). */
    private static boolean settable(ServerLevel level, BlockPos q, String modId) {
        BlockState st = level.getBlockState(q);
        return level.isLoaded(q) && (st.canBeReplaced() || st.getBlock() instanceof RustBlock rb && rb.modId().equals(modId));
    }

    /** {@code set_blocks}: todo o nada. */
    private boolean setBlocks(ServerLevel level, String modId, JsonArray list) {
        List<Object[]> todo = new ArrayList<>();
        for (JsonElement e : list) {
            JsonObject nb = e.getAsJsonObject();
            BlockPos q = xyz(nb.getAsJsonObject("pos"));
            String id = nb.get("block").getAsString();
            Block b = id.equals("minecraft:air") ? net.minecraft.world.level.block.Blocks.AIR
                : BuiltInRegistries.BLOCK.getOptional(Identifier.parse(id)).orElse(null);
            if (b == null || !settable(level, q, modId)) {
                return false;
            }
            todo.add(new Object[] {q, b, nb.get("data").getAsString()});
        }
        for (Object[] t : todo) {
            BlockPos q = (BlockPos) t[0];
            if (level.getBlockEntity(q) instanceof RustBlockEntity old) {
                old.brokenByMod = true;
            }
            Block b = (Block) t[1];
            if (b instanceof RustBlock) {
                placing.put(new Pos(world(level), q.immutable()), (String) t[2]);
            }
            level.setBlock(q, b.defaultBlockState(), Block.UPDATE_ALL);
        }
        return true;
    }

    /** Saca hasta {@code max} del primer stack que deja sacar la cara {@code face}. */
    /** {@code filter}: id del único ítem que se puede sacar, o null para cualquiera. */
    private static ItemStack pull(Container cont, Direction face, int max, String filter) {
        int[] slots = cont instanceof WorldlyContainer w ? w.getSlotsForFace(face)
            : java.util.stream.IntStream.range(0, cont.getContainerSize()).toArray();
        for (int i : slots) {
            ItemStack s = cont.getItem(i);
            boolean wanted = filter == null || BuiltInRegistries.ITEM.getKey(s.getItem()).toString().equals(filter);
            if (!s.isEmpty() && wanted && (!(cont instanceof WorldlyContainer w) || w.canTakeItemThroughFace(i, s, face))) {
                ItemStack got = cont.removeItem(i, Math.min(max, s.getCount()));
                cont.setChanged();
                return got;
            }
        }
        return ItemStack.EMPTY;
    }

    private void reply(String modId, String type, ServerLevel level, BlockPos pos, JsonObject c, JsonObject extra) {
        JsonObject ev = event(type, level, pos);
        ev.addProperty("id", c.get("id").getAsInt());
        for (Map.Entry<String, JsonElement> e : extra.entrySet()) {
            ev.add(e.getKey(), e.getValue());
        }
        queue(modId, ev);
    }

    /** Tope de bloques que mira la polea por pedido (como {@code FluidManipulationBehaviour}). */
    private static final int BODY_SEARCH_LIMIT = 10_000;

    private static boolean withinRange(BlockPos a, BlockPos b, int range) {
        return Math.abs(a.getX() - b.getX()) <= range && Math.abs(a.getY() - b.getY()) <= range && Math.abs(a.getZ() - b.getZ()) <= range;
    }

    /**
     * Polea de manguera ({@code FluidDrainingBehaviour}): busca el cuerpo de fluido unido a {@code at} y saca la fuente
     * más alta y más lejana. Con {@code threshold} fuentes o más de agua o lava ({@code bottomless/allow}) es infinito y
     * no se quita nada. Null si no hay fluido.
     */
    private static JsonObject drainBody(Level level, BlockPos at, int range, int threshold) {
        if (!level.isLoaded(at) || level.getFluidState(at).isEmpty()) {
            return null;
        }
        var type = level.getFluidState(at).getType();
        var seen = new HashSet<BlockPos>();
        var queue = new java.util.ArrayDeque<BlockPos>();
        seen.add(at);
        queue.add(at);
        BlockPos best = null;
        int sources = 0;
        while (!queue.isEmpty() && seen.size() < BODY_SEARCH_LIMIT) {
            BlockPos p = queue.poll();
            var fs = level.getFluidState(p);
            if (fs.isSource()) {
                sources++;
                if (best == null || p.getY() > best.getY()
                        || (p.getY() == best.getY() && p.distManhattan(at) > best.distManhattan(at))) {
                    best = p;
                }
            }
            for (Direction d : Direction.values()) {
                BlockPos n = p.relative(d);
                if (withinRange(n, at, range) && level.isLoaded(n) && !seen.contains(n) && level.getFluidState(n).getType().isSame(type)) {
                    seen.add(n);
                    queue.add(n);
                }
            }
        }
        if (best == null) {
            return null;
        }
        String id = BuiltInRegistries.FLUID.getKey(level.getFluidState(best).getType()).toString();
        boolean bottomless = id.equals("minecraft:water") || id.equals("minecraft:lava");
        if (!(bottomless && threshold > 0 && sources >= threshold)) {
            BlockState st = level.getBlockState(best);
            if (st.hasProperty(BlockStateProperties.WATERLOGGED)) {
                level.setBlock(best, st.setValue(BlockStateProperties.WATERLOGGED, false), Block.UPDATE_ALL);
            } else {
                level.setBlock(best, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("fluid", id);
        out.addProperty("amount", 1000);
        return out;
    }

    /**
     * Polea de manguera ({@code FluidFillingBehaviour}): pone una fuente de {@code fluidId} en el lugar libre más bajo (y
     * más cercano) unido a {@code at} por aire o por el mismo fluido.
     */
    private static boolean fillBody(Level level, BlockPos at, String fluidId, int range) {
        var f = BuiltInRegistries.FLUID.getValue(Identifier.parse(fluidId));
        if (!(f instanceof net.minecraft.world.level.material.FlowingFluid flowing) || !level.isLoaded(at)) {
            return false;
        }
        var seen = new HashSet<BlockPos>();
        var queue = new java.util.ArrayDeque<BlockPos>();
        seen.add(at);
        queue.add(at);
        BlockPos best = null;
        while (!queue.isEmpty() && seen.size() < BODY_SEARCH_LIMIT) {
            BlockPos p = queue.poll();
            BlockState st = level.getBlockState(p);
            var fs = st.getFluidState();
            if (!st.canBeReplaced() || !(fs.isEmpty() || fs.getType().isSame(f))) {
                continue;
            }
            if (!fs.isSource() && (best == null || p.getY() < best.getY()
                    || (p.getY() == best.getY() && p.distManhattan(at) < best.distManhattan(at)))) {
                best = p;
            }
            for (Direction d : Direction.values()) {
                BlockPos n = p.relative(d);
                // Hacia arriba no pasa del punto de partida: llena desde abajo, como Create.
                if (n.getY() <= at.getY() && withinRange(n, at, range) && level.isLoaded(n) && seen.add(n)) {
                    queue.add(n);
                }
            }
        }
        if (best == null) {
            return false;
        }
        level.setBlock(best, flowing.getSource(false).createLegacyBlock(), Block.UPDATE_ALL);
        return true;
    }

    /**
     * Saca fluido del mundo ({@code OpenEndedPipe.removeFluidFromSpace} y {@code VanillaFluidTargets.drainBlock} de
     * Create): colmena llena (250 mB de miel), caldero lleno, bloque con agua adentro o fuente (queda en nivel 14; si
     * vanilla la vuelve a llenar, el agua sale infinita). Null si no hay nada.
     */
    private static JsonObject drainWorld(Level level, BlockPos at) {
        if (!level.isLoaded(at)) {
            return null;
        }
        BlockState st = level.getBlockState(at);
        String fluid;
        int amount = 1000;
        var honey = BlockStateProperties.LEVEL_HONEY;
        if (st.hasProperty(honey) && st.getValue(honey) >= 5) {
            level.setBlock(at, st.setValue(honey, 0), Block.UPDATE_ALL);
            fluid = "create:honey";
            amount = 250;
        } else if (st.is(net.minecraft.world.level.block.Blocks.LAVA_CAULDRON)) {
            level.setBlock(at, net.minecraft.world.level.block.Blocks.CAULDRON.defaultBlockState(), Block.UPDATE_ALL);
            fluid = "minecraft:lava";
        } else if (st.is(net.minecraft.world.level.block.Blocks.WATER_CAULDRON)
                && st.getValue(net.minecraft.world.level.block.LayeredCauldronBlock.LEVEL)
                    == net.minecraft.world.level.block.LayeredCauldronBlock.MAX_FILL_LEVEL) {
            level.setBlock(at, net.minecraft.world.level.block.Blocks.CAULDRON.defaultBlockState(), Block.UPDATE_ALL);
            fluid = "minecraft:water";
        } else {
            var fs = st.getFluidState();
            boolean waterlog = st.hasProperty(BlockStateProperties.WATERLOGGED);
            if ((!waterlog && !st.canBeReplaced()) || fs.isEmpty() || !fs.isSource()) {
                return null;
            }
            fluid = BuiltInRegistries.FLUID.getKey(fs.getType()).toString();
            if (waterlog) {
                level.setBlock(at, st.setValue(BlockStateProperties.WATERLOGGED, false), Block.UPDATE_ALL);
                level.scheduleTick(at, net.minecraft.world.level.material.Fluids.WATER, 1);
            } else {
                level.setBlock(at, fs.createLegacyBlock().setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL, 14), Block.UPDATE_ALL);
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("fluid", fluid);
        out.addProperty("amount", amount);
        return out;
    }

    /**
     * Vuelca 1000 mB en el mundo ({@code OpenEndedPipe.provideFluidToSpace}): fuente o agua adentro del bloque. Con
     * otro fluido, la reacción de {@code FluidReactions.handlePipeSpillCollisionFallback} y {@code false}.
     */
    private static boolean fillWorld(Level level, BlockPos at, String fluidId) {
        if (!level.isLoaded(at)) {
            return false;
        }
        var f = BuiltInRegistries.FLUID.getValue(Identifier.parse(fluidId));
        if (!(f instanceof net.minecraft.world.level.material.FlowingFluid flowing)) {
            return false;
        }
        BlockState st = level.getBlockState(at);
        var fs = st.getFluidState();
        boolean waterlog = st.hasProperty(BlockStateProperties.WATERLOGGED);
        if (!waterlog && !st.canBeReplaced()) {
            return false;
        }
        var water = net.minecraft.world.level.material.Fluids.WATER;
        var lava = net.minecraft.world.level.material.Fluids.LAVA;
        if (!fs.isEmpty() && !fs.getType().isSame(f)) {
            var wf = fs.getType();
            BlockState r = null;
            if (f.isSame(water) && wf == lava) {
                r = net.minecraft.world.level.block.Blocks.OBSIDIAN.defaultBlockState();
            } else if (f.isSame(water) && wf == net.minecraft.world.level.material.Fluids.FLOWING_LAVA) {
                r = net.minecraft.world.level.block.Blocks.COBBLESTONE.defaultBlockState();
            } else if (f.isSame(lava) && wf == water) {
                r = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
            } else if (f.isSame(lava) && wf == net.minecraft.world.level.material.Fluids.FLOWING_WATER) {
                r = net.minecraft.world.level.block.Blocks.COBBLESTONE.defaultBlockState();
            }
            if (r != null) {
                level.setBlockAndUpdate(at, r);
            }
            return false;
        }
        if (fs.isSource() || (waterlog && !f.isSame(water))) {
            return false;
        }
        if (f.isSame(water) && Boolean.TRUE.equals(level.environmentAttributes()
                .getValue(net.minecraft.world.attribute.EnvironmentAttributes.WATER_EVAPORATES, at))) {
            // Como el cubo de vanilla: el agua se evapora (Create hace lo mismo con ultraWarm).
            level.playSound(null, at, net.minecraft.sounds.SoundEvents.FIRE_EXTINGUISH, net.minecraft.sounds.SoundSource.BLOCKS, 0.5f, 2.6f);
            return true;
        }
        if (waterlog) {
            level.setBlock(at, st.setValue(BlockStateProperties.WATERLOGGED, true), Block.UPDATE_ALL);
            level.scheduleTick(at, water, 1);
            return true;
        }
        level.setBlock(at, flowing.getSource(false).createLegacyBlock(), Block.UPDATE_ALL);
        return true;
    }

    /** Reglas de contrapción que mandó el mod en {@code on_load}. */
    private ModRegistry.ContraptionRules rules(String modId) {
        for (RustMod m : mods) {
            if (m.id().equals(modId)) {
                return m.registry().contraption();
            }
        }
        return null;
    }

    private void apply(MinecraftServer server, String modId, JsonArray cmds) {
        for (JsonElement el : cmds) {
            JsonObject c = el.getAsJsonObject();
            String type = c.get("type").getAsString();
            if (c.has("player") && !c.has("pos")) {
                ServerPlayer player = server.getPlayerList().getPlayerByName(c.get("player").getAsString());
                if (player == null) {
                    continue;
                }
                switch (type) {
                    case "take_held" -> {
                        if (!player.isCreative()) {
                            player.getMainHandItem().shrink(c.get("count").getAsInt());
                        }
                    }
                    case "action_bar" -> player.sendOverlayMessage(Component.literal(c.get("text").getAsString()));
                    case "highlight" -> {
                        // Bordes de los puntos marcados (brazo): los dibuja el cliente mientras tenga el ítem en la mano.
                        JsonObject h = new JsonObject();
                        h.add("item", c.get("item"));
                        h.add("boxes", c.get("boxes"));
                        player.connection.send(new net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket(
                            new net.minecraft.network.protocol.common.custom.DiscardedPayload(Identifier.parse("drakes:highlight"),
                                h.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))));
                    }
                    case "give_item" -> {
                        ItemStack s = withComponents(stack(c.get("id").getAsString(), c.get("count").getAsInt()), c,
                            server.registryAccess());
                        // En creativo, como vanilla (ItemUtils.createFilledResult): solo si no lo tiene ya.
                        if (!s.isEmpty() && !(player.isCreative() && player.getInventory().contains(s))) {
                            // A la mano si está vacía; si no, al inventario o al suelo.
                            if (player.getMainHandItem().isEmpty()) {
                                player.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, s);
                            } else {
                                player.getInventory().placeItemBackInInventory(s);
                            }
                        }
                    }
                    default -> DrakesMods.LOG.fine("[Mods] comando desconocido: " + c);
                }
                continue;
            }
            JsonObject p = c.getAsJsonObject("pos");
            ServerLevel level = level(server, p.get("world").getAsString());
            if (level == null) {
                continue;
            }
            BlockPos pos = new BlockPos(p.get("x").getAsInt(), p.get("y").getAsInt(), p.get("z").getAsInt());
            BlockState state = level.getBlockState(pos);
            RustBlockEntity be = level.getBlockEntity(pos) instanceof RustBlockEntity r ? r : null;
            switch (type) {
                case "orient" -> {
                    Direction d = Direction.byName(c.get("facing").getAsString());
                    if (be != null && d != null && state.getValue(RustBlock.FACING) != d) {
                        level.setBlock(pos, state.setValue(RustBlock.FACING, d), Block.UPDATE_ALL);
                    }
                }
                case "set_rotation" -> {
                    if (be != null) {
                        be.rpm = c.get("rpm").getAsFloat();
                        be.axis = c.get("axis").getAsString();
                        be.setChanged();
                        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
                    }
                }
                case "break_block" -> {
                    if (be != null) {
                        be.brokenByMod = true;
                        level.destroyBlock(pos, c.get("drop").getAsBoolean());
                    }
                }
                case "drop_item" -> {
                    ItemStack s = withComponents(stack(c.get("item").getAsString(), 1), c, level.registryAccess());
                    if (!s.isEmpty()) {
                        for (int left = c.get("count").getAsInt(); left > 0; left -= s.getMaxStackSize()) {
                            Block.popResource(level, pos.above(), s.copyWithCount(Math.min(left, s.getMaxStackSize())));
                        }
                    }
                }
                case "watch_items" -> zones.computeIfAbsent(new Pos(world(level), pos.immutable()), k -> new HashMap<>())
                    .put(c.get("id").getAsInt(), aabb(c.getAsJsonObject("area")));
                case "unwatch" -> {
                    Map<Integer, AABB> z = zones.get(new Pos(world(level), pos.immutable()));
                    if (z != null) {
                        z.remove(c.get("id").getAsInt());
                        if (z.isEmpty()) {
                            zones.remove(new Pos(world(level), pos.immutable()));
                        }
                    }
                }
                case "scan_line" -> {
                    Direction d = Direction.byName(c.get("from").getAsString());
                    if (d != null) {
                        scans.add(new Scan(new Pos(world(level), pos.immutable()), d, Math.min(c.get("len").getAsInt(), 32)));
                    }
                }
                case "set_item" -> {
                    if (entity(level, c) instanceof ItemEntity ie) {
                        int n = c.get("count").getAsInt();
                        ItemStack s = withComponents(stack(c.get("id").getAsString(), n), c, level.registryAccess());
                        if (n <= 0 || s.isEmpty()) {
                            ie.discard();
                        } else {
                            ie.setItem(s);
                        }
                    }
                }
                case "spawn_item" -> {
                    ItemStack s = withComponents(stack(c.get("id").getAsString(), c.get("count").getAsInt()), c, level.registryAccess());
                    if (!s.isEmpty()) {
                        level.addFreshEntity(new ItemEntity(level, c.get("x").getAsDouble(), c.get("y").getAsDouble(), c.get("z").getAsDouble(),
                            s, c.get("vx").getAsDouble(), c.get("vy").getAsDouble(), c.get("vz").getAsDouble()));
                    }
                }
                case "push" -> {
                    Vec3 target = new Vec3(c.get("vx").getAsDouble(), c.get("vy").getAsDouble(), c.get("vz").getAsDouble());
                    for (Entity e : level.getEntities((Entity) null, aabb(c.getAsJsonObject("area")),
                            e -> e.isAlive() && !e.isSpectator() && (e instanceof ItemEntity || e instanceof LivingEntity))) {
                        Vec3 m = e.getDeltaMovement();
                        Vec3 d = target.subtract(m);
                        // Como AirCurrent de Create: se acerca 1/8 por tick a la velocidad de la corriente.
                        e.setDeltaMovement(m.add(new Vec3(cap(d.x), cap(d.y), cap(d.z)).scale(1 / 8.0)));
                        e.hurtMarked = true;
                    }
                }
                case "cook" -> {
                    if (entity(level, c) instanceof ItemEntity ie) {
                        ItemStack r = cook(level, ie.getItem(), c.get("kind").getAsString());
                        if (!r.isEmpty()) {
                            ie.setItem(r);
                        }
                    }
                }
                case "cut" -> {
                    if (entity(level, c) instanceof ItemEntity ie) {
                        ItemStack r = perStack(first(level, RecipeType.STONECUTTING, ie.getItem()), ie.getItem());
                        if (!r.isEmpty()) {
                            ie.setItem(r);
                        }
                    }
                }
                case "set_info" -> {
                    if (be != null) {
                        JsonArray lines = c.getAsJsonArray("lines");
                        be.info = lines == null || lines.isEmpty() ? null : lines.toString();
                        be.setChanged();
                        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
                    }
                }
                case "set_display" -> {
                    if (be != null) {
                        be.display = c.get("items").toString();
                        be.setChanged();
                        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
                    }
                }
                case "assemble" -> ContraptionHost.assemble(level, c, modId, rules(modId), contraptionOut);
                case "set_contraption" -> ContraptionHost.setContraption(level, c);
                case "disassemble" -> ContraptionHost.disassemble(level, c, modId, rules(modId), contraptionOut);
                case "set_part" -> {
                    int i = c.get("part").getAsInt();
                    if (be != null && i >= 0 && i < 16) {
                        if (be.parts.length <= i) {
                            be.parts = Arrays.copyOf(be.parts, i + 1);
                        }
                        be.parts[i] = c.get("offset").getAsFloat();
                        if (be.partAngles.length <= i) {
                            be.partAngles = Arrays.copyOf(be.partAngles, i + 1);
                        }
                        be.partAngles[i] = c.has("angle") ? c.get("angle").getAsFloat() : 0;
                        // Pista: el cliente la reproduce desde el tick del mundo en que llega; sin pista, se borra.
                        JsonObject tracks = be.partTracks == null ? new JsonObject()
                            : com.google.gson.JsonParser.parseString(be.partTracks).getAsJsonObject();
                        if (c.has("track") || c.has("angle_track")) {
                            JsonObject t = new JsonObject();
                            t.addProperty("start", level.getGameTime());
                            if (c.has("track")) {
                                t.add("values", c.get("track"));
                            }
                            // Pista del ángulo de la bisagra (brazo mecánico), con el mismo reloj.
                            if (c.has("angle_track")) {
                                t.add("angles", c.get("angle_track"));
                            }
                            tracks.add(Integer.toString(i), t);
                        } else {
                            tracks.remove(Integer.toString(i));
                        }
                        be.partTracks = tracks.isEmpty() ? null : tracks.toString();
                        // Modelo propio de la pieza (la mano del desplegador según su pose, el ítem que sostiene).
                        JsonObject models = be.partModels == null ? new JsonObject()
                            : com.google.gson.JsonParser.parseString(be.partModels).getAsJsonObject();
                        if (c.has("model") && !c.get("model").isJsonNull()) {
                            models.addProperty(Integer.toString(i), c.get("model").getAsString());
                        } else {
                            models.remove(Integer.toString(i));
                        }
                        be.partModels = models.isEmpty() ? null : models.toString();
                        be.setChanged();
                        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
                    }
                }
                case "set_shafts", "set_value" -> {
                    if (be != null) {
                        if (type.equals("set_shafts")) {
                            be.shafts = c.toString();
                        } else {
                            be.value = c.toString();
                        }
                        be.setChanged();
                        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
                    }
                }
                case "set_data" -> {
                    if (be != null) {
                        be.data = c.get("data").getAsString();
                        if (c.has("host_info") && c.get("host_info").isJsonObject()) {
                            be.hostInfo = c.get("host_info").toString();
                        }
                        // El mod ya giró los datos del bloque que volvió: deja de hacer esperar al recorrido.
                        be.moved = null;
                        be.setChanged();
                    }
                }
                case "set_models", "set_transported" -> {
                    if (be != null) {
                        if (type.equals("set_models")) {
                            be.models = c.toString();
                        } else {
                            be.transported = c.toString();
                        }
                        be.setChanged();
                        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
                    }
                }
                case "set_fluid_level" -> {
                    if (be != null) {
                        be.fluid = c.toString();
                        be.setChanged();
                        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
                    }
                }
                case "set_dials" -> {
                    if (be != null) {
                        be.dials = c.toString();
                        be.setChanged();
                        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
                    }
                }
                case "set_flaps" -> {
                    if (be != null) {
                        be.flaps = c.toString();
                        be.setChanged();
                        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
                    }
                }
                case "flap" -> {
                    if (be != null) {
                        JsonObject hits = be.flapHits == null ? new JsonObject() : JsonParser.parseString(be.flapHits).getAsJsonObject();
                        JsonObject hit = new JsonObject();
                        hit.addProperty("t", level.getGameTime());
                        hit.addProperty("in", c.get("inward").getAsBoolean());
                        hits.add(c.get("face").getAsString(), hit);
                        be.flapHits = hits.toString();
                        level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
                    }
                }
                case "set_blocks" -> {
                    JsonObject extra = new JsonObject();
                    extra.addProperty("ok", setBlocks(level, modId, c.getAsJsonArray("blocks")));
                    reply(modId, "blocks_set", level, pos, c, extra);
                }
                case "pull_from" -> {
                    Container cont = HopperBlockEntity.getContainerAt(level, xyz(c.getAsJsonObject("from")));
                    Direction face = Direction.byName(c.get("face").getAsString());
                    String filter = c.has("filter") && !c.get("filter").isJsonNull() ? c.get("filter").getAsString() : null;
                    ItemStack got = cont == null || face == null ? ItemStack.EMPTY : pull(cont, face, c.get("max").getAsInt(), filter);
                    JsonObject extra = new JsonObject();
                    if (!got.isEmpty()) {
                        extra.add("item", stackJson(got, level.registryAccess()));
                    }
                    reply(modId, "pulled", level, pos, c, extra);
                }
                case "push_into" -> {
                    Container cont = HopperBlockEntity.getContainerAt(level, xyz(c.getAsJsonObject("into")));
                    JsonObject it = c.getAsJsonObject("item");
                    ItemStack s = withComponents(stack(it.get("id").getAsString(), it.get("count").getAsInt()), it, level.registryAccess());
                    ItemStack rest = cont == null ? s
                        : HopperBlockEntity.addItem(null, cont, s, Direction.byName(c.get("face").getAsString()));
                    JsonObject extra = new JsonObject();
                    extra.addProperty("left", cont == null ? it.get("count").getAsInt() : rest.getCount());
                    extra.addProperty("container", cont != null);
                    reply(modId, "pushed", level, pos, c, extra);
                }
                case "deploy_check", "deploy" -> {
                    ItemStack held = readStack(c.has("item") && !c.get("item").isJsonNull() ? c.getAsJsonObject("item") : null,
                        level.registryAccess());
                    BlockPos at = xyz(c.getAsJsonObject("at"));
                    Direction face = Direction.byName(c.get("face").getAsString());
                    ServerPlayer fake = Deployers.player(level, c.get("owner").getAsString());
                    Vec3 from = vec(c.getAsJsonArray("from"));
                    Vec3 to = vec(c.getAsJsonArray("to"));
                    if (type.equals("deploy_check")) {
                        reply(modId, "deploy_checked", level, pos, c, Deployers.check(level, at, from, to, held, fake));
                    } else {
                        reply(modId, "deployed", level, pos, c, Deployers.deploy(level, at, face, held,
                            c.get("punch").getAsBoolean(), from, to, c.get("yaw").getAsFloat(), c.get("pitch").getAsFloat(),
                            fake, world(level) + pos));
                    }
                }
                case "drain_body" -> {
                    JsonObject extra = drainBody(level, xyz(c.getAsJsonObject("at")), c.get("range").getAsInt(), c.get("threshold").getAsInt());
                    reply(modId, "world_drained", level, pos, c, extra == null ? new JsonObject() : extra);
                }
                case "fill_body" -> {
                    JsonObject extra = new JsonObject();
                    extra.addProperty("ok", fillBody(level, xyz(c.getAsJsonObject("at")), c.get("fluid").getAsString(), c.get("range").getAsInt()));
                    reply(modId, "world_filled", level, pos, c, extra);
                }
                case "drain_world" -> {
                    JsonObject extra = drainWorld(level, xyz(c.getAsJsonObject("at")));
                    reply(modId, "world_drained", level, pos, c, extra == null ? new JsonObject() : extra);
                }
                case "fill_world" -> {
                    JsonObject extra = new JsonObject();
                    extra.addProperty("ok", fillWorld(level, xyz(c.getAsJsonObject("at")), c.get("fluid").getAsString()));
                    reply(modId, "world_filled", level, pos, c, extra);
                }
                case "cook_item" -> {
                    JsonObject it = c.getAsJsonObject("item");
                    ItemStack r = cook(level, withComponents(stack(it.get("id").getAsString(), it.get("count").getAsInt()), it,
                        level.registryAccess()), c.get("kind").getAsString());
                    JsonObject extra = new JsonObject();
                    if (!r.isEmpty()) {
                        extra.add("item", stackJson(r, level.registryAccess()));
                    }
                    reply(modId, "cooked", level, pos, c, extra);
                }
                default -> DrakesMods.LOG.fine("[Mods] comando desconocido: " + c);
            }
        }
    }
}
