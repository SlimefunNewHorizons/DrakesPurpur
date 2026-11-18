package org.purpurmc.purpur.mods;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

/**
 * Estado de un bloque de mod Rust: los datos que el mod guarda ({@code drakes_data}) y la rotación que el cliente dibuja.
 * Avisa al mod cuando el bloque entra al mundo, se rompe o se descarga.
 */
public final class RustBlockEntity extends BlockEntity {
    String data;
    float rpm;
    String axis = "y";
    /** El bloque se está quitando de verdad (no es una descarga de chunk). */
    private boolean removing;
    /** Lo quitó el propio mod con BreakBlock: no hay que avisarle de vuelta. */
    boolean brokenByMod;

    public RustBlockEntity(BlockPos pos, BlockState state) {
        // Nombre completo: dentro de BlockEntity, "Registration" es un tipo heredado.
        super(org.purpurmc.purpur.mods.Registration.blockEntityType(), pos, state);
    }

    public float rpm() {
        return rpm;
    }

    public String axis() {
        return axis;
    }

    @Override
    protected void loadAdditional(ValueInput in) {
        super.loadAdditional(in);
        data = in.getString("drakes_data").orElse(null);
        rpm = in.getFloatOr("drakes_rpm", 0);
        axis = in.getString("drakes_axis").orElse("y");
    }

    @Override
    protected void saveAdditional(ValueOutput out) {
        super.saveAdditional(out);
        if (data != null) {
            out.putString("drakes_data", data);
        }
        out.putFloat("drakes_rpm", rpm);
        out.putString("drakes_axis", axis);
    }

    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        return saveWithoutMetadata(registries);
    }

    @Override
    public void setLevel(Level level) {
        super.setLevel(level);
        if (!level.isClientSide()) {
            ModWorld.get().entered(this);
        }
    }

    @Override
    public void preRemoveSideEffects(BlockPos pos, BlockState state) {
        removing = true;
        if (level != null && !level.isClientSide() && !brokenByMod) {
            ModWorld.get().broken(this);
        }
        super.preRemoveSideEffects(pos, state);
    }

    @Override
    public void setRemoved() {
        super.setRemoved();
        if (level != null && !level.isClientSide() && !removing) {
            ModWorld.get().unloaded(this);
        }
    }
}
