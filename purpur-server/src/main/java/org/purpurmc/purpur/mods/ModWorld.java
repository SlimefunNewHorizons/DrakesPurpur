package org.purpurmc.purpur.mods;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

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
    private long tick;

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
        if (be.data == null) {
            ev = event("placed", level, be.getBlockPos());
            ev.addProperty("face", be.getBlockState().getValue(RustBlock.FACING).getSerializedName());
            ev.addProperty("player", "");
        } else {
            ev = event("loaded", level, be.getBlockPos());
            ev.addProperty("data", be.data);
        }
        ev.addProperty("block", b.def().id());
        queue(b.modId(), ev);
        if (b.def().sensesFluid()) {
            fluidChanged(level, be.getBlockPos());
        }
    }

    void broken(RustBlockEntity be) {
        RustBlock b = block(be);
        if (b != null) {
            queue(b.modId(), event("broken", be.getLevel(), be.getBlockPos()));
        }
    }

    void unloaded(RustBlockEntity be) {
        RustBlock b = block(be);
        if (b != null) {
            queue(b.modId(), event("unloaded", be.getLevel(), be.getBlockPos()));
        }
    }

    void interact(Level level, BlockPos pos, RustBlock b, Player player, ItemStack held) {
        JsonObject ev = event("interact", level, pos);
        ev.addProperty("player", player.getName().getString());
        ev.addProperty("sneaking", player.isSecondaryUseActive());
        if (!held.isEmpty()) {
            JsonObject h = new JsonObject();
            h.addProperty("id", BuiltInRegistries.ITEM.getKey(held.getItem()).toString());
            h.addProperty("count", held.getCount());
            ev.add("held", h);
        }
        queue(b.modId(), ev);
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
        for (RustMod m : mods) {
            JsonArray events;
            synchronized (this) {
                events = pending.remove(m.id());
            }
            if (m.active()) {
                apply(server, m.step(tick, events == null ? new JsonArray() : events));
            }
        }
    }

    // ---------------------------------------------------------------- comandos

    private static ItemStack stack(String id, int count) {
        return BuiltInRegistries.ITEM.getOptional(Identifier.parse(id)).map(i -> new ItemStack(i, count)).orElse(ItemStack.EMPTY);
    }

    private void apply(MinecraftServer server, JsonArray cmds) {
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
                    ItemStack s = stack(c.get("item").getAsString(), 1);
                    if (!s.isEmpty()) {
                        Item item = s.getItem();
                        for (int left = c.get("count").getAsInt(); left > 0; left -= s.getMaxStackSize()) {
                            Block.popResource(level, pos.above(), new ItemStack(item, Math.min(left, s.getMaxStackSize())));
                        }
                    }
                }
                case "set_data" -> {
                    if (be != null) {
                        be.data = c.get("data").getAsString();
                        be.setChanged();
                    }
                }
                default -> DrakesMods.LOG.fine("[Mods] comando desconocido: " + c);
            }
        }
    }
}
