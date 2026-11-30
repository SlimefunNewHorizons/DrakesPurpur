package org.purpurmc.purpur.mods;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import org.purpurmc.purpur.mods.contraption.ContraptionHost;
import org.purpurmc.purpur.mods.contraption.ContraptionState;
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
    /** Ítems que el cliente dibuja adentro (JSON del mod, {@code set_display}). */
    String display;
    /** Desplazamiento de cada pieza en píxeles ({@code set_part}). */
    float[] parts = new float[0];
    /** Grados de la bisagra de cada pieza ({@code set_part.angle}). */
    float[] partAngles = new float[0];
    /** Medios ejes ({@code set_shafts}) y valor del tablero ({@code set_value}), tal como los manda el mod. */
    String shafts;
    String value;
    /** Modelos elegidos por el mod ({@code set_models}) e ítems en movimiento ({@code set_transported}), tal como llegan. */
    String models;
    String transported;
    /** Aletas ({@code set_flaps}) y la última pasada por cada cara ({@code flap}: cara -> {t, in}). */
    String flaps;
    String flapHits;
    /** Medidor ({@code set_dials}), tal como llega. */
    String dials;
    /** Nivel de fluido ({@code set_fluid_level}), tal como llega. */
    String fluid;
    /** Pistas de las piezas ({@code set_part.track}): pieza -> {start: tick del mundo, values: [px por tick]}. */
    String partTracks;
    /** Modelo propio por pieza ({@code set_part.model}): pieza -> modelo. */
    String partModels;
    /** Líneas para las gafas ({@code set_info}), como arreglo JSON. */
    String info;
    /** {@code host_info} de create-rs ({@code Cmd::SetData}): el grupo de una cinta o de una columna de tanques, como JSON. */
    String hostInfo;
    /** Cómo volvió de una estructura ({@code Event::Loaded.moved}), como JSON, hasta que llega su {@code SetData}. */
    String moved;

    /** Posiciones del grupo del bloque ({@code host_info.group}); vacío sin grupo. */
    public java.util.List<BlockPos> hostGroup() {
        if (hostInfo == null) return java.util.List.of();
        com.google.gson.JsonArray group = com.google.gson.JsonParser.parseString(hostInfo).getAsJsonObject().getAsJsonArray("group");
        if (group == null) return java.util.List.of();
        java.util.List<BlockPos> out = new java.util.ArrayList<>();
        for (com.google.gson.JsonElement e : group) {
            com.google.gson.JsonObject p = e.getAsJsonObject();
            out.add(new BlockPos(p.get("x").getAsInt(), p.get("y").getAsInt(), p.get("z").getAsInt()));
        }
        return out;
    }

    /** Alcance de un chasis ({@code host_info.chassis}), o null si no es un chasis. */
    public org.purpurmc.purpur.mods.contraption.ContraptionWalk.ChassisReach chassisReach() {
        if (hostInfo == null) return null;
        com.google.gson.JsonObject c = com.google.gson.JsonParser.parseString(hostInfo).getAsJsonObject().getAsJsonObject("chassis");
        if (c == null) return null;
        java.util.Set<net.minecraft.core.Direction> sticky = java.util.EnumSet.noneOf(net.minecraft.core.Direction.class);
        for (com.google.gson.JsonElement e : c.getAsJsonArray("sticky")) sticky.add(net.minecraft.core.Direction.byName(e.getAsString()));
        return new org.purpurmc.purpur.mods.contraption.ContraptionWalk.ChassisReach(c.get("kind").getAsString(),
            net.minecraft.core.Direction.Axis.byName(c.get("axis").getAsString()), c.get("range").getAsInt(), sticky);
    }

    /** Volvió de una estructura y create-rs todavía no confirmó sus datos girados: hace esperar al recorrido. */
    public boolean movedPending() {
        return moved != null;
    }
    /** Estructura levantada del controlador (hito 7, etapa 1). create-rs no la lee ni la escribe; no viaja al cliente. */
    private final ContraptionState contraption = new ContraptionState();
    /** Guardando para el cliente: sin la estructura. */
    private boolean forClient;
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

    public String data() {
        return data;
    }

    public String display() {
        return display;
    }

    public float[] parts() {
        return parts;
    }

    public String shafts() {
        return shafts;
    }

    public String value() {
        return value;
    }

    public ContraptionState contraption() {
        return contraption;
    }

    public CompoundTag structure() {
        return contraption.structure;
    }

    public void structure(CompoundTag structure) {
        contraption.structure = structure;
        setChanged();
    }

    @Override
    protected void loadAdditional(ValueInput in) {
        super.loadAdditional(in);
        data = in.getString("drakes_data").orElse(null);
        rpm = in.getFloatOr("drakes_rpm", 0);
        axis = in.getString("drakes_axis").orElse("y");
        display = in.getString("drakes_display").orElse(null);
        shafts = in.getString("drakes_shafts").orElse(null);
        value = in.getString("drakes_value").orElse(null);
        models = in.getString("drakes_models").orElse(null);
        transported = in.getString("drakes_transported").orElse(null);
        flaps = in.getString("drakes_flaps").orElse(null);
        flapHits = in.getString("drakes_flap_hits").orElse(null);
        dials = in.getString("drakes_dials").orElse(null);
        fluid = in.getString("drakes_fluid").orElse(null);
        partTracks = in.getString("drakes_part_tracks").orElse(null);
        partModels = in.getString("drakes_part_models").orElse(null);
        info = in.getString("drakes_info").orElse(null);
        hostInfo = in.getString("drakes_host_info").orElse(null);
        moved = in.getString("drakes_moved").orElse(null);
        contraption.load(in);
        String p = in.getString("drakes_parts").orElse("");
        parts = p.isEmpty() ? new float[0] : parseParts(p);
        String pa = in.getString("drakes_part_angles").orElse("");
        partAngles = pa.isEmpty() ? new float[0] : parseParts(pa);
    }

    @Override
    protected void saveAdditional(ValueOutput out) {
        super.saveAdditional(out);
        if (data != null) {
            out.putString("drakes_data", data);
        }
        out.putFloat("drakes_rpm", rpm);
        out.putString("drakes_axis", axis);
        if (display != null) {
            out.putString("drakes_display", display);
        }
        if (shafts != null) {
            out.putString("drakes_shafts", shafts);
        }
        if (value != null) {
            out.putString("drakes_value", value);
        }
        if (models != null) {
            out.putString("drakes_models", models);
        }
        if (transported != null) {
            out.putString("drakes_transported", transported);
        }
        if (flaps != null) {
            out.putString("drakes_flaps", flaps);
        }
        if (flapHits != null) {
            out.putString("drakes_flap_hits", flapHits);
        }
        if (dials != null) {
            out.putString("drakes_dials", dials);
        }
        if (fluid != null) {
            out.putString("drakes_fluid", fluid);
        }
        if (partTracks != null) {
            out.putString("drakes_part_tracks", partTracks);
        }
        if (partModels != null) {
            out.putString("drakes_part_models", partModels);
        }
        if (info != null) {
            out.putString("drakes_info", info);
        }
        if (hostInfo != null) {
            out.putString("drakes_host_info", hostInfo);
        }
        if (moved != null) {
            out.putString("drakes_moved", moved);
        }
        contraption.save(out, !forClient);
        if (parts.length > 0) {
            StringBuilder b = new StringBuilder();
            for (float f : parts) {
                b.append(b.isEmpty() ? "" : ",").append(f);
            }
            out.putString("drakes_parts", b.toString());
        }
        if (partAngles.length > 0) {
            StringBuilder b = new StringBuilder();
            for (float f : partAngles) {
                b.append(b.isEmpty() ? "" : ",").append(f);
            }
            out.putString("drakes_part_angles", b.toString());
        }
    }

    private static float[] parseParts(String s) {
        String[] bits = s.split(",");
        float[] out = new float[bits.length];
        for (int i = 0; i < bits.length; i++) {
            try {
                out[i] = Float.parseFloat(bits[i]);
            } catch (NumberFormatException e) {
                out[i] = 0;
            }
        }
        return out;
    }

    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        // La estructura (hasta MiB) no viaja al cliente.
        forClient = true;
        try {
            return saveWithoutMetadata(registries);
        } finally {
            forClient = false;
        }
    }

    @Override
    public void setLevel(Level level) {
        super.setLevel(level);
        if (!level.isClientSide()) {
            ModWorld.get().entered(this);
            if (contraption.structure != null && level instanceof ServerLevel sl) {
                ContraptionHost.tracked(sl, worldPosition, true);
            }
        }
    }

    @Override
    public void preRemoveSideEffects(BlockPos pos, BlockState state) {
        removing = true;
        // Un controlador armado suelta su estructura al final del tick, también si lo rompió el mod.
        if (level instanceof ServerLevel sl) {
            ContraptionHost.controllerRemoved(sl, pos, this);
        }
        if (level != null && !level.isClientSide() && !brokenByMod) {
            ModWorld.get().broken(this);
        }
        super.preRemoveSideEffects(pos, state);
    }

    @Override
    public void setRemoved() {
        super.setRemoved();
        if (level instanceof ServerLevel sl) {
            ContraptionHost.tracked(sl, worldPosition, false);
        }
        if (level != null && !level.isClientSide() && !removing) {
            ModWorld.get().unloaded(this);
        }
    }
}
