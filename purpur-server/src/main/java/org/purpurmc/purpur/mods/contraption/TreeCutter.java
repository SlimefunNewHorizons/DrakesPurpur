// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CactusBlock;
import net.minecraft.world.level.block.ChorusFlowerBlock;
import net.minecraft.world.level.block.ChorusPlantBlock;
import net.minecraft.world.level.block.KelpBlock;
import net.minecraft.world.level.block.KelpPlantBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * Lo que corta la sierra ({@code SawBlockEntity.isSawable}) y el árbol que tala al cortar ({@code TreeCutter} de Create),
 * sin Dynamic Trees ni los troncos de slime.
 */
public final class TreeCutter {
    private static final TagKey<Block> ROOTS = tag("create", "roots");
    private static final TagKey<Block> SOLID_CROPS = tag("create", "solid_crops");
    private static final TagKey<Block> ATTACHMENTS = tag("create", "tree_attachments");
    private static final TagKey<Block> SAPLINGS = tag("minecraft", "saplings");
    private static final Tree NO_TREE = new Tree(List.of(), List.of(), List.of());

    private TreeCutter() {}

    static TagKey<Block> tag(String ns, String path) {
        return TagKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath(ns, path));
    }

    /** {@code isSawable}: troncos, hojas, raíces, bambú, calabaza y sandía, cactus, caña, kelp y coro; los brotes no. */
    public static boolean sawable(BlockState s) {
        if (s.is(SAPLINGS)) {
            return false;
        }
        return isLog(s) || s.is(BlockTags.LEAVES) || s.is(ROOTS) || s.is(SOLID_CROPS) || isVerticalPlant(s)
            || s.getBlock() instanceof ChorusPlantBlock;
    }

    static boolean isLog(BlockState s) {
        return s.is(BlockTags.LOGS) || s.is(Blocks.MUSHROOM_STEM);
    }

    private static boolean isVerticalPlant(BlockState s) {
        Block b = s.getBlock();
        return b instanceof BambooStalkBlock || b instanceof CactusBlock || b instanceof SugarCaneBlock || b instanceof KelpPlantBlock
            || b instanceof KelpBlock;
    }

    private static boolean isChorus(BlockState s) {
        return s.getBlock() instanceof ChorusPlantBlock || s.getBlock() instanceof ChorusFlowerBlock;
    }

    /** {@code findTree}: lo que hay que talar después de cortar en {@code pos} (ya roto) el bloque {@code broken}. */
    public static Tree find(BlockGetter level, BlockPos pos, BlockState broken) {
        List<BlockPos> logs = new ArrayList<>();
        List<BlockPos> leaves = new ArrayList<>();
        List<BlockPos> attachments = new ArrayList<>();
        Set<BlockPos> visited = new HashSet<>();
        Deque<BlockPos> frontier = new ArrayDeque<>();
        BlockState above = level.getBlockState(pos.above());

        // Bambú, caña, cactus, kelp: la columna de arriba, de arriba abajo.
        if (isVerticalPlant(broken)) {
            if (!isVerticalPlant(above)) {
                return NO_TREE;
            }
            for (BlockPos p = pos.above(); level.isInsideBuildHeight(p.getY()) && isVerticalPlant(level.getBlockState(p)); p = p.above()) {
                logs.add(p);
            }
            Collections.reverse(logs);
            return new Tree(logs, leaves, attachments);
        }

        // Coro: todo lo conectado desde arriba.
        if (isChorus(broken)) {
            if (!isChorus(above)) {
                return NO_TREE;
            }
            frontier.add(pos.above());
            while (!frontier.isEmpty()) {
                BlockPos p = frontier.poll();
                visited.add(p);
                logs.add(p);
                for (Direction d : Direction.values()) {
                    BlockPos q = p.relative(d);
                    if (!visited.contains(q) && isChorus(level.getBlockState(q))) {
                        frontier.add(q);
                    }
                }
            }
            Collections.reverse(logs);
            return new Tree(logs, leaves, attachments);
        }

        // Árbol: solo si el corte lo deja sin apoyo.
        if (!validateCut(level, pos)) {
            return NO_TREE;
        }
        visited.add(pos);
        BlockPos.betweenClosed(pos.offset(-1, 0, -1), pos.offset(1, 1, 1)).forEach(p -> frontier.add(p.immutable()));
        // Troncos y raíces, hacia arriba.
        boolean hasRoots = false;
        while (!frontier.isEmpty()) {
            BlockPos p = frontier.poll();
            if (!visited.add(p)) {
                continue;
            }
            BlockState s = level.getBlockState(p);
            if (s.is(ROOTS)) {
                hasRoots = true;
            } else if (!isLog(s)) {
                continue;
            }
            logs.add(p);
            neighbours(p, visited, 0, 1, frontier::add);
        }
        visited.clear();
        visited.addAll(logs);
        frontier.addAll(logs);
        // Raíces, también hacia abajo.
        if (hasRoots) {
            Set<BlockPos> old = new HashSet<>(logs);
            while (!frontier.isEmpty()) {
                BlockPos p = frontier.poll();
                if (!level.getBlockState(p).is(ROOTS)) {
                    continue;
                }
                if (!old.contains(p)) {
                    logs.add(p);
                }
                neighbours(p, visited, -1, 0, q -> {
                    if (visited.add(q)) {
                        frontier.add(q);
                    }
                });
            }
            visited.clear();
            visited.addAll(logs);
            frontier.addAll(logs);
        }
        // Hojas (y adornos).
        while (!frontier.isEmpty()) {
            BlockPos prev = frontier.poll();
            BlockState prevState = level.getBlockState(prev);
            int prevDistance = isLeaf(prevState) ? leafDistance(prevState) : 0;
            neighbours(prev, visited, -1, 1, p -> {
                BlockState s = level.getBlockState(p);
                if (s.is(ATTACHMENTS)) {
                    attachments.add(p);
                    visited.add(p);
                    return;
                }
                int horizontal = Math.max(Math.abs(p.getX() - pos.getX()), Math.abs(p.getZ() - pos.getZ()));
                if (horizontal <= fixedLeafDistance(s) && visited.add(p)
                    || isLeaf(s) && leafDistance(s) > prevDistance && visited.add(p)) {
                    leaves.add(p);
                    frontier.add(p);
                }
            });
        }
        return new Tree(logs, leaves, attachments);
    }

    /** {@code validateCut}: la capa de arriba del corte ya no se apoya en otros troncos. */
    private static boolean validateCut(BlockGetter level, BlockPos pos) {
        Set<BlockPos> visited = new HashSet<>();
        Deque<BlockPos> frontier = new ArrayDeque<>(List.of(pos, pos.above()));
        while (!frontier.isEmpty()) {
            BlockPos p = frontier.poll();
            BlockPos below = p.below();
            visited.add(p);
            boolean lower = p.getY() == pos.getY();
            BlockState s = level.getBlockState(p);
            if (!isLog(s) && !s.is(ROOTS)) {
                continue;
            }
            BlockState b = level.getBlockState(below);
            if (!lower && !pos.equals(below) && (isLog(b) || b.is(ROOTS))) {
                return false;
            }
            for (Direction d : Direction.values()) {
                if (d == Direction.DOWN || d == Direction.UP && !lower) {
                    continue;
                }
                BlockPos q = p.relative(d);
                if (!visited.contains(q)) {
                    frontier.add(q);
                }
            }
        }
        return true;
    }

    /** Los 3×3 vecinos entre {@code minY} y {@code maxY} sin visitar (cada uno se vuelve a mirar al llegarle el turno). */
    private static void neighbours(BlockPos pos, Set<BlockPos> visited, int minY, int maxY, Consumer<BlockPos> to) {
        for (BlockPos p : BlockPos.betweenClosed(pos.offset(-1, minY, -1), pos.offset(1, maxY, 1))) {
            if (!visited.contains(p)) {
                to.accept(p.immutable());
            }
        }
    }

    /** Hojas: tienen una propiedad entera {@code distance} (no la de los andamios). */
    private static boolean isLeaf(BlockState s) {
        return distanceProperty(s) != null;
    }

    private static int leafDistance(BlockState s) {
        return s.getValue(distanceProperty(s));
    }

    private static IntegerProperty distanceProperty(BlockState s) {
        for (Property<?> p : s.getProperties()) {
            if (p instanceof IntegerProperty ip && p.getName().equals("distance") && p != BlockStateProperties.STABILITY_DISTANCE) {
                return ip;
            }
        }
        return null;
    }

    /** Bloques que se talan a distancia fija del corte: hongos gigantes, verrugas y enredaderas llorosas. */
    private static int fixedLeafDistance(BlockState s) {
        if (s.is(Blocks.RED_MUSHROOM_BLOCK)) {
            return 2;
        }
        if (s.is(Blocks.BROWN_MUSHROOM_BLOCK) || s.is(BlockTags.WART_BLOCKS) || s.is(Blocks.WEEPING_VINES)
            || s.is(Blocks.WEEPING_VINES_PLANT)) {
            return 3;
        }
        return -1;
    }

    /** Lo que se tala; {@link #destroy} rompe adornos, troncos y hojas, con el efecto de rotura a veces (1/32, 1/2, 1/8). */
    public record Tree(List<BlockPos> logs, List<BlockPos> leaves, List<BlockPos> attachments) {
        public void destroy(ServerLevel level, BiConsumer<BlockPos, ItemStack> drop) {
            attachments.forEach(p -> Actors.destroy(level, p, s -> drop.accept(p, s), 1 / 32f));
            logs.forEach(p -> Actors.destroy(level, p, s -> drop.accept(p, s), 1 / 2f));
            leaves.forEach(p -> Actors.destroy(level, p, s -> drop.accept(p, s), 1 / 8f));
        }
    }
}
