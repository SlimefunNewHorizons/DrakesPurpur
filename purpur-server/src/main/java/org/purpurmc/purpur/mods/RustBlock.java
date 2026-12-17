// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods;

import com.mojang.serialization.MapCodec;
import java.util.List;
import org.purpurmc.purpur.mods.contraption.Actors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.redstone.Orientation;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Bloque real de un mod Rust: orientación, forma de colisión y eventos hacia el mod. */
public final class RustBlock extends BaseEntityBlock {
    public static final EnumProperty<Direction> FACING = BlockStateProperties.FACING;

    private final String modId;
    private final ModRegistry.BlockDef def;
    private final VoxelShape[] shapes = new VoxelShape[Direction.values().length];

    RustBlock(Properties props, String modId, ModRegistry.BlockDef def) {
        super(props);
        this.modId = modId;
        this.def = def;
        for (Direction d : Direction.values()) {
            shapes[d.ordinal()] = shape(def.shape(), d);
        }
        registerDefaultState(stateDefinition.any().setValue(FACING, Direction.UP));
    }

    public String modId() {
        return modId;
    }

    public ModRegistry.BlockDef def() {
        return def;
    }

    /** Punto del modelo (+Y = orientación, centro en 8) llevado a la cara {@code d}; misma convención que el blockstate. */
    static float[] rotate(float x, float y, float z, Direction d) {
        x -= 8;
        y -= 8;
        z -= 8;
        float[] r = switch (d) {
            case UP -> new float[] {x, y, z};
            case DOWN -> new float[] {x, -y, -z};
            case NORTH -> new float[] {x, z, -y};
            case SOUTH -> new float[] {x, -z, y};
            case EAST -> new float[] {y, -x, z};
            case WEST -> new float[] {-y, x, z};
        };
        return new float[] {r[0] + 8, r[1] + 8, r[2] + 8};
    }

    static VoxelShape shape(List<float[]> boxes, Direction d) {
        if (boxes.isEmpty()) {
            return Shapes.block();
        }
        VoxelShape out = Shapes.empty();
        for (float[] b : boxes) {
            float[] lo = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE};
            float[] hi = {-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
            for (int c = 0; c < 8; c++) {
                float[] p = rotate((c & 1) == 0 ? b[0] : b[3], (c & 2) == 0 ? b[1] : b[4], (c & 4) == 0 ? b[2] : b[5], d);
                for (int i = 0; i < 3; i++) {
                    lo[i] = Math.min(lo[i], p[i]);
                    hi[i] = Math.max(hi[i], p[i]);
                }
            }
            out = Shapes.or(out, Block.box(clamp(lo[0]), clamp(lo[1]), clamp(lo[2]), clamp(hi[0]), clamp(hi[1]), clamp(hi[2])));
        }
        return out;
    }

    private static double clamp(float v) {
        return Math.max(0, Math.min(16, v));
    }

    @Override
    protected MapCodec<? extends BaseEntityBlock> codec() {
        return MapCodec.unit(this);
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING);
    }

    @Override
    public BlockState getStateForPlacement(BlockPlaceContext ctx) {
        return defaultBlockState().setValue(FACING, ctx.getClickedFace());
    }

    @Override
    protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext ctx) {
        return shapes[state.getValue(FACING).ordinal()];
    }

    @Override
    public void setPlacedBy(Level level, BlockPos pos, BlockState state, LivingEntity placer, ItemStack stack) {
        super.setPlacedBy(level, pos, state, placer, stack);
        if (!level.isClientSide() && level.getBlockEntity(pos) instanceof RustBlockEntity be) {
            ModWorld.get().placedBy(be, placer != null && placer.isShiftKeyDown(), placer == null ? null : placer.getDirection(),
                placer instanceof Player pl ? pl.getName().getString() : "");
        }
    }

    @Override
    public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return new RustBlockEntity(pos, state);
    }

    /** Solo los actores (el taladro) hacen algo cada tick, y solo en el server. */
    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(Level level, BlockState state, BlockEntityType<T> type) {
        if (level.isClientSide() || !Actors.KINDS.containsKey(this)) {
            return null;
        }
        return (l, pos, st, be) -> {
            if (l instanceof ServerLevel sl && be instanceof RustBlockEntity r) {
                Actors.tickFixed(sl, pos, r);
            }
        };
    }

    @Override
    protected void entityInside(BlockState state, Level level, BlockPos pos, Entity entity, InsideBlockEffectApplier effects,
            boolean precise) {
        if (level instanceof ServerLevel sl && Actors.KINDS.containsKey(this) && level.getBlockEntity(pos) instanceof RustBlockEntity be) {
            Actors.touchFixed(sl, pos, be, entity);
        }
    }

    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        if (!level.isClientSide()) {
            ModWorld.get().interact(level, pos, this, player, ItemStack.EMPTY, hit.getDirection(), hit.getLocation());
        }
        return InteractionResult.SUCCESS;
    }

    @Override
    protected InteractionResult useItemOn(ItemStack stack, BlockState state, Level level, BlockPos pos, Player player,
            InteractionHand hand, BlockHitResult hit) {
        if (stack.isEmpty()) {
            return InteractionResult.TRY_WITH_EMPTY_HAND;
        }
        // Engranaje sobre engranaje: va donde engrana (ayudas de colocación de Create).
        if (hand == InteractionHand.MAIN_HAND && !player.isSecondaryUseActive() && def.cog() != null
                && stack.getItem() instanceof BlockItem cogItem && cogItem.getBlock() instanceof RustBlock held && held.def().cog() != null) {
            CogPlacement.Target t = CogPlacement.find(level, pos, def.cog().equals("large"), state.getValue(FACING).getAxis(),
                held.def().cog().equals("large"), hit.getLocation());
            if (t != null) {
                return cogItem.place(net.minecraft.world.item.context.BlockPlaceContext.at(
                    new BlockPlaceContext(player, hand, stack, hit), t.pos(), t.facing()));
            }
        }
        // Piezas de mods Rust (o agachado con cualquier bloque): se colocan al lado, como en Create.
        if (hand != InteractionHand.MAIN_HAND
                || stack.getItem() instanceof BlockItem bi && (bi.getBlock() instanceof RustBlock || player.isSecondaryUseActive())) {
            return InteractionResult.PASS;
        }
        if (!level.isClientSide()) {
            ModWorld.get().interact(level, pos, this, player, stack, hit.getDirection(), hit.getLocation());
        }
        return InteractionResult.SUCCESS;
    }

    @Override
    protected void neighborChanged(BlockState state, Level level, BlockPos pos, Block neighbor, Orientation orientation, boolean moved) {
        if (def.sensesFluid() && !level.isClientSide()) {
            ModWorld.get().fluidChanged(level, pos);
        }
        if (def.sensesRedstone() && !level.isClientSide()) {
            ModWorld.get().redstoneChanged(level, pos);
        }
        if (Actors.KINDS.containsKey(this) && !level.isClientSide() && level.getBlockEntity(pos) instanceof RustBlockEntity be) {
            Actors.poke(be);
        }
    }
}
