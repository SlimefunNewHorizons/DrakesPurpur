package org.purpurmc.purpur.mods.contraption;

import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

@AllFeatures
public class StateRotationTest {
    private static BlockState st(String id) {
        return BuiltInRegistries.BLOCK.getValue(Identifier.parse(id)).defaultBlockState();
    }

    private static Direction dir(char c) {
        return switch (c) {
            case 'N' -> Direction.NORTH;
            case 'S' -> Direction.SOUTH;
            case 'E' -> Direction.EAST;
            case 'W' -> Direction.WEST;
            case 'U' -> Direction.UP;
            default -> Direction.DOWN;
        };
    }

    /** La misma tabla que `turn_face_matches_java_table` de create-rs (`src/moving.rs`): los datos y los bloques giran igual. */
    @Test
    public void javaCyclesMatchRustTable() {
        Object[][] table = {
            {Direction.Axis.X, 1, "NU US SD DN EE WW"},
            {Direction.Axis.X, 2, "NS UD SN DU EE WW"},
            {Direction.Axis.X, 3, "ND UN SU DS EE WW"},
            {Direction.Axis.Y, 1, "NW WS SE EN UU DD"},
            {Direction.Axis.Y, 2, "NS WE SN EW UU DD"},
            {Direction.Axis.Y, 3, "NE WN SW ES UU DD"},
            {Direction.Axis.Z, 1, "UW WD DE EU NN SS"},
            {Direction.Axis.Z, 2, "UD WE DU EW NN SS"},
            {Direction.Axis.Z, 3, "UE WU DW ED NN SS"},
        };
        for (Object[] row : table) {
            for (String pair : ((String) row[2]).split(" ")) {
                Direction from = dir(pair.charAt(0)), to = dir(pair.charAt(1));
                assertEquals(to, StateRotation.rotate(from, (Direction.Axis) row[0], (int) row[1]), from + " sobre " + row[0] + " " + row[1]);
            }
        }
    }

    @Test
    public void rotatesFacingOnX() {
        BlockState s = st("minecraft:observer").setValue(BlockStateProperties.FACING, Direction.NORTH);
        var X = Direction.Axis.X;
        assertEquals(Direction.UP, StateRotation.rotate(s, X, 1).getValue(BlockStateProperties.FACING));
        assertEquals(Direction.SOUTH, StateRotation.rotate(s, X, 2).getValue(BlockStateProperties.FACING));
        assertSame(s, StateRotation.rotate(s, X, 4));
        assertSame(s, StateRotation.rotate(s, X, -4));
    }

    @Test
    public void rotatesAxisOnZ() {
        BlockState s = st("minecraft:oak_log").setValue(BlockStateProperties.AXIS, Direction.Axis.Y);
        assertEquals(Direction.Axis.X, StateRotation.rotate(s, Direction.Axis.Z, 1).getValue(BlockStateProperties.AXIS));
    }

    @Test
    public void rotatesLeverOnX() {
        BlockState s = st("minecraft:lever").setValue(BlockStateProperties.ATTACH_FACE, AttachFace.FLOOR)
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH);
        BlockState r = StateRotation.rotate(s, Direction.Axis.X, 1);
        assertEquals(AttachFace.WALL, r.getValue(BlockStateProperties.ATTACH_FACE));
        assertEquals(Direction.SOUTH, r.getValue(BlockStateProperties.HORIZONTAL_FACING));
        assertSame(s, StateRotation.rotate(s, Direction.Axis.X, 4));
    }

    @Test
    public void flipsSlabOnHalfTurn() {
        BlockState b = st("minecraft:stone_slab").setValue(BlockStateProperties.SLAB_TYPE, SlabType.BOTTOM);
        assertEquals(SlabType.TOP, StateRotation.rotate(b, Direction.Axis.X, 2).getValue(BlockStateProperties.SLAB_TYPE));
        BlockState d = b.setValue(BlockStateProperties.SLAB_TYPE, SlabType.DOUBLE);
        assertSame(d, StateRotation.rotate(d, Direction.Axis.X, 2));
    }

    @Test
    public void rotatesStairsOnZ() {
        BlockState s = st("minecraft:oak_stairs").setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.EAST)
                .setValue(BlockStateProperties.HALF, Half.BOTTOM);
        BlockState r = StateRotation.rotate(s, Direction.Axis.Z, 2);
        assertEquals(Direction.WEST, r.getValue(BlockStateProperties.HORIZONTAL_FACING));
        assertEquals(Half.TOP, r.getValue(BlockStateProperties.HALF));
    }

    private static void checkStair(Direction.Axis axis, int q, Direction from, Half fromHalf, Direction to, Half toHalf) {
        BlockState s = st("minecraft:oak_stairs").setValue(BlockStateProperties.HORIZONTAL_FACING, from)
                .setValue(BlockStateProperties.HALF, fromHalf);
        BlockState r = StateRotation.rotate(s, axis, q);
        assertEquals(to, r.getValue(BlockStateProperties.HORIZONTAL_FACING), "facing " + axis + " q=" + q);
        assertEquals(toHalf, r.getValue(BlockStateProperties.HALF), "half " + axis + " q=" + q);
    }

    @Test
    public void rotatesStairsQuarterTurns() {
        var X = Direction.Axis.X;
        var Z = Direction.Axis.Z;
        checkStair(Z, 1, Direction.EAST, Half.BOTTOM, Direction.WEST, Half.BOTTOM);
        checkStair(Z, 3, Direction.EAST, Half.BOTTOM, Direction.EAST, Half.TOP);
        checkStair(X, 1, Direction.NORTH, Half.BOTTOM, Direction.SOUTH, Half.BOTTOM);
        checkStair(X, 3, Direction.NORTH, Half.BOTTOM, Direction.NORTH, Half.TOP);
    }

    @Test
    public void rotatesOnYLikeVanilla() {
        BlockState s = st("minecraft:chest").setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH);
        BlockState one = StateRotation.rotate(s, Direction.Axis.Y, 1);
        assertSame(s.rotate(Rotation.COUNTERCLOCKWISE_90), one);
        assertEquals(Direction.WEST, one.getValue(BlockStateProperties.HORIZONTAL_FACING));
        assertSame(s.rotate(Rotation.CLOCKWISE_90), StateRotation.rotate(s, Direction.Axis.Y, 3));
    }

    @Test
    public void unknownStateStaysValid() {
        Block[] blocks = {
                BuiltInRegistries.BLOCK.getValue(Identifier.parse("minecraft:rail")),
                BuiltInRegistries.BLOCK.getValue(Identifier.parse("minecraft:redstone_wire")),
                BuiltInRegistries.BLOCK.getValue(Identifier.parse("minecraft:vine"))};
        BlockState rail = st("minecraft:rail").setValue(BlockStateProperties.RAIL_SHAPE, RailShape.NORTH_SOUTH);
        BlockState vine = st("minecraft:vine").setValue(BlockStateProperties.NORTH, true).setValue(BlockStateProperties.UP, true);
        BlockState[] states = {rail, st("minecraft:redstone_wire"), vine};
        for (int i = 0; i < 3; i++)
            assertSame(blocks[i], StateRotation.rotate(states[i], Direction.Axis.X, 1).getBlock());
    }
}
