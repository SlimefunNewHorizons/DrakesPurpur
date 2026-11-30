package org.purpurmc.purpur.mods.contraption;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.Test;
import org.purpurmc.purpur.mods.ModRegistry;
import org.purpurmc.purpur.mods.contraption.ContraptionWalk.Always;
import org.purpurmc.purpur.mods.contraption.ContraptionWalk.Request;
import org.purpurmc.purpur.mods.contraption.ContraptionWalk.Walk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@AllFeatures
public class ContraptionWalkTest {
    /** Mundo falso: lo que no está en el mapa es aire. */
    private static final class World implements BlockGetter {
        final Map<BlockPos, BlockState> m = new HashMap<>();

        void set(BlockPos p, BlockState s) {
            m.put(p.immutable(), s);
        }

        @Override public BlockEntity getBlockEntity(BlockPos p) { return null; }
        @Override public BlockState getBlockState(BlockPos p) { return m.getOrDefault(p, Blocks.AIR.defaultBlockState()); }
        @Override public FluidState getFluidState(BlockPos p) { return Fluids.EMPTY.defaultFluidState(); }
        @Override public FluidState getFluidIfLoaded(BlockPos p) { return Fluids.EMPTY.defaultFluidState(); }
        @Override public BlockState getBlockStateIfLoaded(BlockPos p) { return getBlockState(p); }
        @Override public int getHeight() { return 384; }
        @Override public int getMinY() { return -64; }
    }

    private static final ModRegistry.ContraptionRules RULES = new ModRegistry.ContraptionRules(List.of(),
        List.of("minecraft:torch", "minecraft:wall_torch", "minecraft:lever", "minecraft:rose_bush", "#minecraft:wool_carpets"), 979, 64, 16, List.of());
    private static final BlockPos P = new BlockPos(10, 70, 10);
    private static final BlockPos CTRL = new BlockPos(0, 70, 0);
    private static final ContraptionWalk.ModBlocks NO_MOD = s -> false;

    private static BlockState st(String id) {
        return BuiltInRegistries.BLOCK.getValue(Identifier.parse(id)).defaultBlockState();
    }


    /** Un bloque que se puede romper y tiene PushReaction.BLOCK de vanilla (no obsidiana: esa sí se mueve). */
    private static BlockState pushBlocker() {
        for (net.minecraft.world.level.block.Block b : BuiltInRegistries.BLOCK) {
            BlockState s = b.defaultBlockState();
            if (s.getPistonPushReaction() == net.minecraft.world.level.material.PushReaction.BLOCK
                && s.getDestroySpeed(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO) >= 0
                && !(b instanceof net.minecraft.world.level.block.GrindstoneBlock)) return s;
        }
        throw new IllegalStateException("no hay un bloque con PushReaction.BLOCK");
    }

    private static Walk walk(World w, BlockPos start, Direction dir) {
        return ContraptionWalk.walk(w, p -> true, NO_MOD, new Request(CTRL, CTRL, dir, start, null, 0, false, List.of()), RULES);
    }

    @Test
    public void walkTakesTorchOnBlock() {
        World w = new World();
        w.set(P, st("minecraft:stone"));
        w.set(P.above(), st("minecraft:torch"));
        Walk r = walk(w, P, null);
        assertNull(r.reason());
        assertEquals(2, r.lift().size());
        assertTrue(r.lift().contains(P) && r.lift().contains(P.above()));
    }

    @Test
    public void walkSkipsLoneNeighbour() {
        World w = new World();
        w.set(P, st("minecraft:stone"));
        w.set(P.east(), st("minecraft:stone"));
        Walk r = walk(w, P, null);
        assertNull(r.reason());
        assertEquals(List.of(P), r.lift());
    }

    @Test
    public void walkTakesSlimeGroup() {
        World w = new World();
        w.set(P, st("minecraft:slime_block"));
        w.set(P.east(), st("minecraft:stone"));
        w.set(P.east(2), st("minecraft:stone"));
        w.set(P.south(), st("minecraft:honey_block"));
        Walk r = walk(w, P, null);
        assertNull(r.reason());
        assertEquals(List.of(P, P.east()), r.lift());
        w.m.clear();
        w.set(P, st("minecraft:honey_block"));
        w.set(P.north(), st("minecraft:stone"));
        w.set(P.north(2), st("minecraft:stone"));
        assertEquals(List.of(P, P.north()), walk(w, P, null).lift(), "miel");
    }

    @Test
    public void walkKeepsHalvesTogether() {
        World w = new World();
        BlockState bed = st("minecraft:red_bed").setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST);
        w.set(P, bed.setValue(BlockStateProperties.BED_PART, BedPart.FOOT));
        w.set(P.east(), bed.setValue(BlockStateProperties.BED_PART, BedPart.HEAD));
        assertEquals(2, walk(w, P, null).lift().size(), "cama");
        w.m.clear();
        BlockState door = st("minecraft:oak_door");
        w.set(P, door);
        w.set(P.above(), door.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
        assertEquals(2, walk(w, P, null).lift().size(), "puerta desde abajo");
        assertEquals(2, walk(w, P.above(), null).lift().size(), "puerta desde arriba");
        w.m.clear();
        BlockState rose = st("minecraft:rose_bush");
        w.set(P, st("minecraft:stone"));
        w.set(P.above(), rose);
        w.set(P.above(2), rose.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
        assertEquals(3, walk(w, P, null).lift().size(), "planta alta");
        w.m.clear();
        BlockState left = st("minecraft:chest").setValue(ChestBlock.TYPE, ChestType.LEFT);
        w.set(P, left);
        w.set(P.relative(ChestBlock.getConnectedDirection(left)), st("minecraft:chest").setValue(ChestBlock.TYPE, ChestType.RIGHT));
        assertEquals(2, walk(w, P, null).lift().size(), "cofre doble");
    }

    @Test
    public void walkStopsAtBedrockAndController() {
        World w = new World();
        w.set(P, st("minecraft:slime_block"));
        w.set(P.east(), st("minecraft:bedrock"));
        w.set(P.above(), st("minecraft:obsidian"));
        w.set(P.south(), pushBlocker());
        w.set(P.west(), st("minecraft:stone"));
        w.set(P.north(), st("minecraft:stone"));
        Walk r = ContraptionWalk.walk(w, p -> true, NO_MOD, new Request(P.west(), P.west(), null, P, null, 0, false, List.of()), RULES);
        assertNull(r.reason());
        assertEquals(3, r.lift().size(), r.lift().toString());
        assertTrue(r.lift().contains(P.above()) && r.lift().contains(P.north()), "la obsidiana sí se mueve");
    }

    /** Bloques del mod de prueba (esmeralda y observador); cada prueba dice cuáles están armados, sus grupos y cuáles esperan. */
    private static ContraptionWalk.ModBlocks mods(java.util.Set<BlockPos> armed, Map<BlockPos, List<BlockPos>> groups,
            java.util.Set<BlockPos> waiting) {
        return new ContraptionWalk.ModBlocks() {
            @Override public boolean isMod(BlockState s) { return s.is(Blocks.EMERALD_BLOCK) || s.is(Blocks.OBSERVER); }
            @Override public boolean armed(BlockPos p) { return armed.contains(p); }
            @Override public List<BlockPos> group(BlockPos p) { return groups.getOrDefault(p, List.of()); }
            @Override public boolean waiting(BlockPos p) { return waiting.contains(p); }
        };
    }

    private static Walk walkMods(World w, ContraptionWalk.ModBlocks mods, java.util.Set<BlockPos> busy, ModRegistry.ContraptionRules rules) {
        return ContraptionWalk.walk(w, p -> true, mods, new Request(CTRL, CTRL, null, P, null, 0, false, List.of(), busy), rules);
    }

    @Test
    public void modBlockJoins() {
        World w = new World();
        w.set(P, st("minecraft:slime_block"));
        w.set(P.east(), st("minecraft:emerald_block"));
        Walk r = walkMods(w, mods(java.util.Set.of(), Map.of(), java.util.Set.of()), java.util.Set.of(), RULES);
        assertNull(r.reason());
        assertEquals(List.of(P, P.east()), r.lift());
    }

    @Test
    public void armedControllerStops() {
        World w = new World();
        w.set(P, st("minecraft:slime_block"));
        w.set(P.east(), st("minecraft:emerald_block"));
        Walk r = walkMods(w, mods(java.util.Set.of(P.east()), Map.of(), java.util.Set.of()), java.util.Set.of(), RULES);
        assertNull(r.reason());
        assertEquals(List.of(P), r.lift());
    }

    @Test
    public void hangingFollowsBack() {
        // Un bloque del mod que cuelga de su cara de atrás: mirando al este, va con el bloque del oeste; al revés, no.
        var hang = new ModRegistry.ContraptionRules(RULES.immovable(), RULES.fragile(), 979, 64, 16, List.of("minecraft:observer"));
        var none = mods(java.util.Set.of(), Map.of(), java.util.Set.of());
        World w = new World();
        w.set(P, st("minecraft:stone"));
        w.set(P.east(), st("minecraft:observer").setValue(BlockStateProperties.FACING, Direction.EAST));
        assertEquals(List.of(P, P.east()), walkMods(w, none, java.util.Set.of(), hang).lift());
        w.set(P.east(), st("minecraft:observer").setValue(BlockStateProperties.FACING, Direction.WEST));
        assertEquals(List.of(P), walkMods(w, none, java.util.Set.of(), hang).lift());
    }

    @Test
    public void groupJoinsWhole() {
        // Tocar un tramo de la cinta suma la cinta entera.
        World w = new World();
        w.set(P, st("minecraft:slime_block"));
        List<BlockPos> belt = List.of(P.east(), P.east(2), P.east(3), P.east(4));
        Map<BlockPos, List<BlockPos>> groups = new HashMap<>();
        for (BlockPos b : belt) {
            w.set(b, st("minecraft:emerald_block"));
            groups.put(b, belt);
        }
        Walk r = walkMods(w, mods(java.util.Set.of(), groups, java.util.Set.of()), java.util.Set.of(), RULES);
        assertNull(r.reason());
        assertEquals(5, r.lift().size(), r.lift().toString());
        assertTrue(r.lift().containsAll(belt));
    }

    @Test
    public void busyWaits() {
        World w = new World();
        w.set(P, st("minecraft:slime_block"));
        w.set(P.east(), st("minecraft:emerald_block"));
        Walk r = walkMods(w, mods(java.util.Set.of(), Map.of(), java.util.Set.of()), java.util.Set.of(P.east()), RULES);
        assertEquals("esperando", r.reason());
    }

    @Test
    public void movedWaits() {
        World w = new World();
        w.set(P, st("minecraft:slime_block"));
        w.set(P.east(), st("minecraft:emerald_block"));
        Walk r = walkMods(w, mods(java.util.Set.of(), Map.of(), java.util.Set.of(P.east())), java.util.Set.of(), RULES);
        assertEquals("esperando", r.reason());
    }

    @Test
    public void alwaysLiftsAndVirtual() {
        World w = new World();
        w.set(P, st("minecraft:slime_block"));
        w.set(P.east(), st("minecraft:observer"));
        List<Always> always = List.of(new Always(P.east(), "minecraft:observer", Direction.EAST, true),
            new Always(P.west(), "minecraft:dispenser", Direction.UP, false));
        Walk r = ContraptionWalk.walk(w, p -> true, NO_MOD, new Request(CTRL, CTRL, null, P, null, 0, false, always), RULES);
        assertNull(r.reason());
        assertEquals(List.of(P, P.east()), r.lift());
        assertEquals(Direction.UP, r.virtual().get(P.west()).getValue(BlockStateProperties.FACING));
        assertEquals(1, r.virtual().size());
    }

    @Test
    public void pistonLineStopsAtAir() {
        World w = new World();
        for (int i = 0; i < 3; i++) w.set(P.east(i), st("minecraft:stone"));
        w.set(P.east(4), st("minecraft:stone"));
        Request req = new Request(CTRL, CTRL, Direction.EAST, P, Direction.EAST, 8, false, List.of());
        Walk r = ContraptionWalk.walk(w, p -> true, NO_MOD, req, RULES);
        assertNull(r.reason());
        assertEquals(List.of(P, P.east(), P.east(2)), r.lift());
        w.set(P.east(3), st("minecraft:short_grass"));
        assertEquals(3, ContraptionWalk.walk(w, p -> true, NO_MOD, req, RULES).lift().size(), "reemplazable");
        w.set(P.east(3), st("minecraft:torch"));
        req = new Request(CTRL, CTRL, null, P, Direction.EAST, 8, false, List.of());
        assertEquals(3, ContraptionWalk.walk(w, p -> true, NO_MOD, req, RULES).lift().size(), "frágil");
    }

    @Test
    public void pistonLineImmovableFails() {
        World w = new World();
        w.set(P, st("minecraft:stone"));
        w.set(P.east(), st("minecraft:bedrock"));
        w.set(P.east(2), st("minecraft:stone"));
        Walk r = ContraptionWalk.walk(w, p -> true, NO_MOD, new Request(CTRL, CTRL, Direction.EAST, P, Direction.EAST, 8, true, List.of()), RULES);
        assertEquals("bloque inamovible", r.reason());
        r = ContraptionWalk.walk(w, p -> true, NO_MOD, new Request(CTRL, CTRL, Direction.WEST, P, Direction.EAST, 8, false, List.of()), RULES);
        assertNull(r.reason());
        assertEquals(List.of(P), r.lift());
    }

    @Test
    public void walkOverCapFails() {
        World w = new World();
        for (int x = 0; x < 14; x++) for (int y = 0; y < 5; y++) for (int z = 0; z < 14; z++)
            w.set(P.offset(x, y, z), st("minecraft:slime_block"));
        BlockPos corner = P.offset(13, 4, 13);
        w.m.remove(corner);
        Walk r = walk(w, P, null);
        assertNull(r.reason());
        assertEquals(979, r.lift().size());
        w.set(corner, st("minecraft:slime_block"));
        assertEquals("demasiados bloques", walk(w, P, null).reason());
    }

    @Test
    public void walkUnloadedChunk() {
        World w = new World();
        w.set(P, st("minecraft:slime_block"));
        w.set(P.east(), st("minecraft:stone"));
        Walk r = ContraptionWalk.walk(w, p -> !p.equals(P.east()), NO_MOD, new Request(CTRL, CTRL, null, P, null, 0, false, List.of()), RULES);
        assertEquals("chunk sin cargar", r.reason());
    }

    @Test
    public void startAirIsNothing() {
        assertEquals("nada que mover", walk(new World(), P, null).reason());
    }

    // ------------------------------------------------------------------ etapa 3: velas y chasis

    /** El observador hace de vela (se pega de costado y cuenta); la lana también cuenta. */
    private static final ModRegistry.ContraptionRules SAILS = new ModRegistry.ContraptionRules(RULES.immovable(), RULES.fragile(),
        979, 64, 16, List.of(), List.of("minecraft:observer", "#minecraft:wool"), List.of("minecraft:observer"), 8);

    private static BlockState sail(Direction facing) {
        return st("minecraft:observer").setValue(BlockStateProperties.FACING, facing);
    }

    @Test
    public void sailsAttachSideways() {
        // Velas mirando al norte: van con lo que está en su plano (este, oeste, arriba, abajo), no con lo de adelante.
        World w = new World();
        w.set(P, st("minecraft:stone"));
        w.set(P.east(), sail(Direction.NORTH));
        w.set(P.east().above(), sail(Direction.NORTH));
        w.set(P.north(), sail(Direction.NORTH));
        Walk r = walkMods(w, mods(java.util.Set.of(), Map.of(), java.util.Set.of()), java.util.Set.of(), SAILS);
        assertNull(r.reason());
        assertEquals(java.util.Set.of(P, P.east(), P.east().above()), java.util.Set.copyOf(r.lift()));
    }

    @Test
    public void sailsCounted() {
        World w = new World();
        w.set(P, st("minecraft:slime_block"));
        w.set(P.east(), sail(Direction.UP));
        w.set(P.west(), st("minecraft:white_wool"));
        w.set(P.north(), st("minecraft:stone"));
        Walk r = walkMods(w, mods(java.util.Set.of(), Map.of(), java.util.Set.of()), java.util.Set.of(), SAILS);
        assertNull(r.reason());
        assertEquals(4, r.lift().size());
        assertEquals(2, r.sails());
    }

    private static ContraptionWalk.ModBlocks chassisMods(Map<BlockPos, ContraptionWalk.ChassisReach> chassis, java.util.Set<BlockPos> armed) {
        return new ContraptionWalk.ModBlocks() {
            @Override public boolean isMod(BlockState s) { return s.is(Blocks.EMERALD_BLOCK) || s.is(Blocks.OBSERVER); }
            @Override public boolean armed(BlockPos p) { return armed.contains(p); }
            @Override public ContraptionWalk.ChassisReach chassis(BlockPos p) { return chassis.get(p); }
        };
    }

    private static ContraptionWalk.ChassisReach linear(Direction.Axis axis, int range, Direction... sticky) {
        return new ContraptionWalk.ChassisReach("linear", axis, range, java.util.Set.of(sticky));
    }

    /** Recorrido desde un chasis (esmeralda) en P, sin dirección forzada (como el rodamiento). */
    private static Walk walkChassis(World w, Map<BlockPos, ContraptionWalk.ChassisReach> ch, java.util.Set<BlockPos> armed,
            Predicate<BlockPos> loaded) {
        return ContraptionWalk.walk(w, loaded, chassisMods(ch, armed), new Request(CTRL, CTRL, null, P, null, 0, false, List.of()), RULES);
    }

    @Test
    public void linearChassisSticky() {
        // Lineal vertical con la punta de arriba pegajosa: lleva la línea de arriba (corta en el aire), no lo de abajo.
        World w = new World();
        w.set(P, st("minecraft:emerald_block"));
        for (int i = 1; i <= 3; i++) w.set(P.above(i), st("minecraft:stone"));
        w.set(P.below(), st("minecraft:stone"));
        Walk r = walkChassis(w, Map.of(P, linear(Direction.Axis.Y, 4, Direction.UP)), java.util.Set.of(), p -> true);
        assertNull(r.reason());
        assertEquals(java.util.Set.of(P, P.above(), P.above(2), P.above(3)), java.util.Set.copyOf(r.lift()));
        // Alcance 2: dos bloques.
        r = walkChassis(w, Map.of(P, linear(Direction.Axis.Y, 2, Direction.UP)), java.util.Set.of(), p -> true);
        assertEquals(java.util.Set.of(P, P.above(), P.above(2)), java.util.Set.copyOf(r.lift()));
    }

    @Test
    public void linearColumnJoins() {
        // Lineales del mismo tipo y eje al lado se unen; uno secundario o de otro eje, no.
        World w = new World();
        w.set(P, st("minecraft:emerald_block"));
        w.set(P.east(), st("minecraft:emerald_block"));
        w.set(P.west(), st("minecraft:emerald_block"));
        w.set(P.north(), st("minecraft:emerald_block"));
        var ch = Map.of(P, linear(Direction.Axis.Y, 8), P.east(), linear(Direction.Axis.Y, 8),
            P.west(), new ContraptionWalk.ChassisReach("secondary", Direction.Axis.Y, 8, java.util.Set.of()),
            P.north(), linear(Direction.Axis.X, 8));
        Walk r = walkChassis(w, ch, java.util.Set.of(), p -> true);
        assertNull(r.reason());
        assertEquals(java.util.Set.of(P, P.east()), java.util.Set.copyOf(r.lift()));
    }

    @Test
    public void radialRing() {
        // Radial con el eje en Y y el costado norte pegajoso: su plano, a menos de alcance + 0,5 (`closerThan`).
        World w = new World();
        w.set(P, st("minecraft:emerald_block"));
        for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++) {
            if (dx != 0 || dz != 0) w.set(P.offset(dx, 0, dz), st("minecraft:stone"));
        }
        w.set(P.above(), st("minecraft:stone"));
        var r2 = walkChassis(w, Map.of(P, new ContraptionWalk.ChassisReach("radial", Direction.Axis.Y, 2, java.util.Set.of(Direction.NORTH))),
            java.util.Set.of(), p -> true);
        assertNull(r2.reason());
        // Alcance 2: el cuadrado de 5 × 5 sin las 4 esquinas (d² < 6,25), más el chasis.
        assertEquals(21, r2.lift().size(), r2.lift().toString());
        assertTrue(!r2.lift().contains(P.above()) && !r2.lift().contains(P.offset(2, 0, 2)));
        var r3 = walkChassis(w, Map.of(P, new ContraptionWalk.ChassisReach("radial", Direction.Axis.Y, 3, java.util.Set.of(Direction.NORTH))),
            java.util.Set.of(), p -> true);
        // Alcance 3 (d² < 12,25): 7 × 7 sin las 12 de d² 13 y 18, más el chasis.
        assertEquals(37, r3.lift().size());
    }

    @Test
    public void chassisStopsAtFragile() {
        World w = new World();
        w.set(P, st("minecraft:emerald_block"));
        w.set(P.above(), st("minecraft:stone"));
        w.set(P.above(2), st("minecraft:lever"));
        w.set(P.above(3), st("minecraft:stone"));
        Walk r = walkChassis(w, Map.of(P, linear(Direction.Axis.Y, 8, Direction.UP)), java.util.Set.of(), p -> true);
        assertNull(r.reason());
        assertEquals(java.util.Set.of(P, P.above()), java.util.Set.copyOf(r.lift()));
    }

    @Test
    public void chassisUnloadedFails() {
        World w = new World();
        w.set(P, st("minecraft:emerald_block"));
        w.set(P.above(), st("minecraft:stone"));
        w.set(P.above(2), st("minecraft:stone"));
        Walk r = walkChassis(w, Map.of(P, linear(Direction.Axis.Y, 8, Direction.UP)), java.util.Set.of(), p -> !p.equals(P.above(2)));
        assertEquals("chunk sin cargar", r.reason());
    }

    @Test
    public void chassisWorldEdge() {
        // La línea que llega al techo del mundo (y 319) se corta ahí y arma igual.
        BlockPos top = new BlockPos(P.getX(), 317, P.getZ());
        World w = new World();
        w.set(top, st("minecraft:emerald_block"));
        w.set(top.above(), st("minecraft:stone"));
        w.set(top.above(2), st("minecraft:stone"));
        Walk r = ContraptionWalk.walk(w, p -> true, chassisMods(Map.of(top, linear(Direction.Axis.Y, 8, Direction.UP)), java.util.Set.of()),
            new Request(CTRL, CTRL, null, top, null, 0, false, List.of()), RULES);
        assertNull(r.reason());
        assertEquals(java.util.Set.of(top, top.above(), top.above(2)), java.util.Set.copyOf(r.lift()));
    }

    @Test
    public void chassisArmedFails() {
        // Un controlador armado en el alcance es inamovible: como en Create, el chasis no arma (`unmovableBlock`).
        World w = new World();
        w.set(P, st("minecraft:emerald_block"));
        w.set(P.above(), st("minecraft:emerald_block"));
        Walk r = walkChassis(w, Map.of(P, linear(Direction.Axis.Y, 8, Direction.UP)), java.util.Set.of(P.above()), p -> true);
        assertEquals("bloque inamovible", r.reason());
    }
}
