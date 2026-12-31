// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.purpurmc.purpur.mods.RustBlock;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.Containers;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.SimpleWaterloggedBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.TagValueInput;

/**
 * Levanta una estructura del mundo a un NBT y la vuelve a poner (port de {@code Contraption.removeBlocksFromWorld} y
 * {@code addBlocksToWorld} de Create). Solo tipos de Minecraft y de Java: se copia tal cual al fork.
 */
public final class Lifter {
    private static final int REMOVE_FLAGS = Block.UPDATE_MOVE_BY_PISTON | Block.UPDATE_SUPPRESS_DROPS | Block.UPDATE_KNOWN_SHAPE
        | Block.UPDATE_CLIENTS;
    private static final int PLACE_FLAGS = Block.UPDATE_MOVE_BY_PISTON | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_CLIENTS;

    private static final Direction[] DIRS = Direction.values(); // values() copia el arreglo en cada llamada

    private Lifter() {}

    /**
     * Bloques del mod al soltar: {@code placing} antes de poner uno (puede escribir en su NBT); {@code dropped} cuando cae
     * como ítem (el mod tira lo que tenía según sus datos).
     */
    public interface ModHooks {
        void placing(BlockPos target, CompoundTag nbt);

        default void dropped(BlockPos at, CompoundTag nbt) {}
    }

    /** Resultado de {@link #place}: bloques puestos y bloques que cayeron como ítem. */
    public record Placed(int placed, int dropped) {}

    /**
     * Copia los bloques a {@code {DataVersion, palette, blocks[{pos (relativa a origin), state, nbt?}]}} sin tocar el
     * mundo. {@code virtual} (bloques que no están en el mundo, con su estado) entra también, sin NBT.
     */
    public static CompoundTag capture(ServerLevel level, BlockPos origin, List<BlockPos> blocks, Map<BlockPos, BlockState> virtual) {
        ListTag palette = new ListTag();
        Map<BlockState, Integer> index = new HashMap<>();
        ListTag out = new ListTag();
        for (BlockPos pos : blocks) add(level, origin, pos, level.getBlockState(pos), true, palette, index, out);
        virtual.forEach((pos, state) -> add(level, origin, pos, state, false, palette, index, out));
        CompoundTag tag = new CompoundTag();
        tag.putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
        tag.put("palette", palette);
        tag.put("blocks", out);
        return tag;
    }

    private static void add(ServerLevel level, BlockPos origin, BlockPos pos, BlockState state, boolean real, ListTag palette,
            Map<BlockState, Integer> index, ListTag out) {
        CompoundTag entry = new CompoundTag();
        BlockPos rel = pos.subtract(origin);
        entry.putIntArray("pos", new int[] {rel.getX(), rel.getY(), rel.getZ()});
        entry.putInt("state", index.computeIfAbsent(state, s -> {
            palette.add(NbtUtils.writeBlockState(s));
            return palette.size() - 1;
        }));
        BlockEntity be = real ? level.getBlockEntity(pos) : null;
        if (be != null) entry.put("nbt", be.saveWithFullMetadata(level.registryAccess()));
        out.add(entry);
    }

    /**
     * Saca los bloques del mundo sin tirar nada ni avisar (como {@code removeBlocksFromWorld}): menús cerrados, entidad
     * de bloque fuera antes del aire (o del agua si estaba anegado), frágiles primero; luego una segunda pasada de avisos.
     * {@code modBlockLifted} se llama por cada bloque del mod levantado.
     */
    public static void remove(ServerLevel level, List<BlockPos> blocks, Predicate<BlockState> fragile, Consumer<BlockPos> modBlockLifted) {
        long t0 = System.nanoTime();
        Map<BlockPos, BlockState> old = new HashMap<>();
        for (boolean f : new boolean[] {true, false}) {
            for (BlockPos pos : blocks) {
                BlockState state = level.getBlockState(pos);
                if (fragile.test(state) != f) continue;
                BlockEntity be = level.getBlockEntity(pos);
                if (be != null) {
                    closeMenus(level, be);
                    level.removeBlockEntity(pos); // antes de poner aire, o un cofre tira lo que tiene adentro
                }
                old.put(pos, state);
                boolean wet = state.getBlock() instanceof SimpleWaterloggedBlock && state.hasProperty(BlockStateProperties.WATERLOGGED)
                    && state.getValue(BlockStateProperties.WATERLOGGED);
                level.setBlock(pos, (wet ? Blocks.WATER : Blocks.AIR).defaultBlockState(), REMOVE_FLAGS);
                if (state.getBlock() instanceof RustBlock) modBlockLifted.accept(pos);
            }
        }
        long t1 = System.nanoTime();
        for (BlockPos pos : blocks) notifyAround(level, pos, old.get(pos), level.getBlockState(pos));
        ContraptionHost.PHASES[ContraptionHost.P_REMOVE] = t1 - t0;
        ContraptionHost.PHASES[ContraptionHost.P_NOTIFY_R] = System.nanoTime() - t1;
    }

    /** {@code "fuera del mundo"}, {@code "chunk sin cargar"} o {@code null} si todo cabe donde la deja el giro. */
    public static String check(ServerLevel level, CompoundTag structure, ContraptionTransform transform) {
        boolean unloaded = false;
        ListTag blocks = structure.getListOrEmpty("blocks");
        for (int i = 0; i < blocks.size(); i++) {
            BlockPos target = transform.apply(relative(blocks.getCompoundOrEmpty(i)));
            if (!level.isInWorldBounds(target)) return "fuera del mundo";
            if (!level.hasChunkAt(target)) unloaded = true;
        }
        return unloaded ? "chunk sin cargar" : null;
    }

    private static BlockPos relative(CompoundTag entry) {
        int[] rel = entry.getIntArray("pos").orElseThrow();
        return new BlockPos(rel[0], rel[1], rel[2]);
    }

    /**
     * Pone la estructura girada y corrida (como {@code addBlocksToWorld}): firmes primero, frágiles después, sin avisar;
     * luego avisa. Nunca pone nada en {@code controller}. Con {@code dropAt}, un bloque fuera del mundo o en un chunk sin
     * cargar cae como ítem ahí; sin él, se salta. Un grupo (cinta, columna de tanques: los miembros con el mismo
     * {@code drakes_host_info}) se pone entero o ninguno: si un miembro caería como ítem, caen todos.
     */
    public static Placed place(ServerLevel level, CompoundTag structure, ContraptionTransform transform, BlockPos controller,
            BlockPos dropAt, Predicate<BlockState> fragile, ModHooks hooks) {
        long t0 = System.nanoTime();
        var blockLookup = level.registryAccess().lookupOrThrow(Registries.BLOCK);
        List<BlockState> palette = new ArrayList<>();
        structure.getListOrEmpty("palette").forEach(t -> palette.add(NbtUtils.readBlockState(blockLookup, (CompoundTag) t)));
        ListTag blocks = structure.getListOrEmpty("blocks");
        List<BlockPos> placed = new ArrayList<>();
        int dropped = 0;
        Set<String> failing = new HashSet<>();
        for (int i = 0; i < blocks.size(); i++) {
            CompoundTag entry = blocks.getCompoundOrEmpty(i);
            String group = group(entry);
            if (group == null || failing.contains(group)) continue;
            BlockPos target = transform.apply(relative(entry));
            BlockState state = transform.apply(palette.get(entry.getIntOr("state", 0)));
            if (!level.isInWorldBounds(target) || !level.hasChunkAt(target) || blocked(level, state, target)) failing.add(group);
        }
        for (boolean f : new boolean[] {false, true}) {
            for (int i = 0; i < blocks.size(); i++) {
                CompoundTag entry = blocks.getCompoundOrEmpty(i);
                BlockState state = transform.apply(palette.get(entry.getIntOr("state", 0)));
                if (fragile.test(state) != f) continue;
                BlockPos target = transform.apply(relative(entry));
                if (target.equals(controller)) continue;
                CompoundTag nbt = entry.getCompound("nbt").orElse(null);
                boolean outside = !level.isInWorldBounds(target) || !level.hasChunkAt(target);
                if (failing.contains(group(entry))) {
                    BlockPos at = outside ? dropAt : target.getY() == level.getMinY() ? target.above() : target;
                    if (at != null) {
                        dropWithContents(level, state, at, nbt, hooks);
                        dropped++;
                    }
                    continue;
                }
                if (outside) {
                    if (dropAt != null) {
                        dropWithContents(level, state, dropAt, nbt, hooks);
                        dropped++;
                    }
                    continue;
                }
                if (!f) // los firmes se ajustan a los vecinos que ya están, como en Create
                    for (Direction face : DIRS)
                        state = state.updateShape(level, level, target, face, target.relative(face), level.getBlockState(target.relative(face)), level.getRandom());
                if (blocked(level, state, target)) {
                    dropWithContents(level, state, target.getY() == level.getMinY() ? target.above() : target, nbt, hooks);
                    dropped++;
                    continue;
                }
                if (state.getBlock() instanceof SimpleWaterloggedBlock && state.hasProperty(BlockStateProperties.WATERLOGGED)) {
                    state = state.setValue(BlockStateProperties.WATERLOGGED, level.getFluidState(target).getType() == Fluids.WATER);
                }
                level.destroyBlock(target, true);
                if (state.getBlock() instanceof RustBlock) hooks.placing(target, nbt);
                level.setBlock(target, state, PLACE_FLAGS);
                placed.add(target);
                BlockEntity be = nbt == null ? null : level.getBlockEntity(target);
                if (be != null) {
                    nbt.putInt("x", target.getX());
                    nbt.putInt("y", target.getY());
                    nbt.putInt("z", target.getZ());
                    be.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), nbt));
                }
            }
        }
        long t1 = System.nanoTime();
        for (BlockPos pos : placed) {
            BlockState now = level.getBlockState(pos);
            notifyAround(level, pos, now, now);
        }
        ContraptionHost.PHASES[ContraptionHost.P_PLACE] = t1 - t0;
        ContraptionHost.PHASES[ContraptionHost.P_NOTIFY_P] = System.nanoTime() - t1;
        Glue.place(level, structure.getListOrEmpty("glue"), transform);
        return new Placed(placed.size(), dropped);
    }

    /**
     * Tira el bloque y lo que guardaba su NBT (la entidad de bloque no está puesta): se arma una temporal y se le piden sus
     * propios efectos al quitarse ({@code preRemoveSideEffects}: contenedores, el libro del atril, la comida de la fogata).
     * Los bloques del mod no (su contenido, cuando lo tengan, viaja con ellos).
     */
    private static void dropWithContents(ServerLevel level, BlockState state, BlockPos at, CompoundTag nbt, ModHooks hooks) {
        Block.dropResources(state, level, at, null);
        if (state.getBlock() instanceof RustBlock) {
            // Lo que tenía lo tira el mod según sus datos (`Event::Broken.data`): el host no los entiende.
            if (nbt != null) hooks.dropped(at, nbt);
            return;
        }
        if (nbt != null && state.getBlock() instanceof EntityBlock eb
            && eb.newBlockEntity(at, state) instanceof BlockEntity be) {
            be.setLevel(level);
            be.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), nbt));
            be.preRemoveSideEffects(at, state);
        }
    }

    /** El lugar de llegada no lo deja poner: no se rompe (bedrock), o el que llega no tiene choque y el del lugar sí. */
    private static boolean blocked(ServerLevel level, BlockState state, BlockPos target) {
        BlockState there = level.getBlockState(target);
        return there.getDestroySpeed(level, target) == -1
            || (state.getCollisionShape(level, target).isEmpty() && !there.getCollisionShape(level, target).isEmpty());
    }

    /**
     * El grupo del bloque guardado (su {@code drakes_host_info}, igual en todos los miembros), o null. Sin posiciones en
     * {@code group} no hay grupo: dos chasis o dos desplegadores iguales no van juntos.
     */
    private static String group(CompoundTag entry) {
        return entry.getCompound("nbt").flatMap(n -> n.getString("drakes_host_info")).filter(i -> {
            var g = JsonParser.parseString(i).getAsJsonObject().getAsJsonArray("group");
            return g != null && !g.isEmpty();
        }).orElse(null);
    }

    /** Cierra el menú de todo jugador que tenga abierto un contenedor de esta entidad de bloque. */
    private static void closeMenus(ServerLevel level, BlockEntity be) {
        for (ServerPlayer p : level.players()) {
            for (var slot : p.containerMenu.slots) {
                if (slot.container == be || (slot.container instanceof CompoundContainer cc && be instanceof Container c && cc.contains(c))) {
                    p.closeContainer();
                    break;
                }
            }
        }
    }

    /** Lo que Level.setBlock hace tras el cambio con los flags de Create (UPDATE_MOVE_BY_PISTON | UPDATE_ALL). */
    private static void notifyAround(ServerLevel level, BlockPos pos, BlockState old, BlockState now) {
        int flags = Block.UPDATE_MOVE_BY_PISTON | Block.UPDATE_ALL;
        level.sendBlockUpdated(pos, old, now, flags);
        level.updateNeighborsAt(pos, old.getBlock());
        if (old.hasAnalogOutputSignal()) level.updateNeighbourForOutputSignal(pos, old.getBlock());
        int shapeFlags = flags & -34;
        old.updateIndirectNeighbourShapes(level, pos, shapeFlags, 511);
        now.updateNeighbourShapes(level, pos, shapeFlags, 511);
        now.updateIndirectNeighbourShapes(level, pos, shapeFlags, 511);
    }
}
