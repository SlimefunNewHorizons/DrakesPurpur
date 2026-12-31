// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

/**
 * Lo que la entidad de bloque de un controlador guarda de su estructura: el NBT (solo en el server), la versión, la
 * pose y sus pistas. Las dos entidades de bloque (Fabric y fork) lo guardan y lo mandan al cliente igual.
 */
public final class ContraptionState {
    /** Bloques levantados ({@link Lifter#capture}); {@code null} sin estructura. No viaja al cliente. */
    public CompoundTag structure;
    /** Sube en cada armado: el cliente sabe qué lista tiene que tener. */
    public int version;
    public boolean armed;
    /** {@code bearing}, {@code piston} o {@code sticky_piston} ({@code Cmd::Assemble.kind}): el pistón choca. */
    public String kind = "bearing";
    /** Bloques corridos en {@link #dir} desde donde se levantó, y grados sobre {@link #axis}. */
    public float offset;
    public float angle;
    public String axis = "y";
    public String dir = "up";
    /** Centro del giro y origen de las posiciones relativas ({@code BlockPos.asLong}). */
    public long origin;
    /** Pistas por tick desde {@link #trackStart} (tiempo del juego), como {@code SetPart}. */
    public float[] track = new float[0];
    public float[] angleTrack = new float[0];
    public long trackStart;
    /** Tiempo del juego del último armado (un armado cada 10 ticks como mucho). No viaja al cliente. */
    public long lastAssemble = Long.MIN_VALUE / 2;
    /** Última posición del pistón que el host ya revisó contra el mundo (NaN = ninguna). No se guarda ni viaja. */
    public float checked = Float.NaN;
    /** Un actor la frenó ({@code Contraption.stalled}): va al cliente con la pose (el taladro gira más rápido), no al disco. */
    public boolean stalled;

    private CompoundTag measured;
    private double radius;

    /**
     * Distancia del centro del origen al bloque más lejano de {@link #structure}, más 1 (cubre la esquina del bloque). Se
     * mide de nuevo cuando cambia la estructura; no se guarda ni viaja.
     */
    public double radius() {
        if (measured != structure) {
            measured = structure;
            double max = 0;
            ListTag blocks = structure == null ? new ListTag() : structure.getListOrEmpty("blocks");
            for (int i = 0; i < blocks.size(); i++) {
                int[] p = blocks.getCompoundOrEmpty(i).getIntArray("pos").orElse(new int[3]);
                max = Math.max(max, Math.sqrt((double) p[0] * p[0] + (double) p[1] * p[1] + (double) p[2] * p[2]));
            }
            radius = max + 1;
        }
        return radius;
    }

    /** Pose {@code {offset, angle}} en el tiempo del juego {@code time}: el valor de la pista de ese tick. */
    public float[] pose(long time) {
        long k = time - trackStart - 1;
        return new float[] {at(track, k, offset), at(angleTrack, k, angle)};
    }

    private static float at(float[] t, long k, float base) {
        if (t.length == 0 || k < 0) return base;
        return t[(int) Math.min(k, t.length - 1)];
    }

    public void clear() {
        structure = null;
        armed = false;
        track = new float[0];
        angleTrack = new float[0];
        checked = Float.NaN;
        stalled = false;
    }

    public void load(ValueInput in) {
        structure = in.read("drakes_structure", CompoundTag.CODEC).orElse(null);
        CompoundTag t = in.read("drakes_contraption", CompoundTag.CODEC).orElse(null);
        if (t == null) return;
        version = t.getIntOr("version", 0);
        armed = t.getBooleanOr("armed", false);
        kind = t.getStringOr("kind", "bearing");
        offset = t.getFloatOr("offset", 0);
        angle = t.getFloatOr("angle", 0);
        axis = t.getStringOr("axis", "y");
        dir = t.getStringOr("dir", "up");
        origin = t.getLongOr("origin", 0);
        track = floats(t.getStringOr("track", ""));
        angleTrack = floats(t.getStringOr("angle_track", ""));
        trackStart = t.getLongOr("track_start", 0);
        lastAssemble = t.getLongOr("last_assemble", Long.MIN_VALUE / 2);
        stalled = t.getBooleanOr("stalled", false);
    }

    /** {@code full == false} para el cliente: sin la estructura ni la espera de armado. */
    public void save(ValueOutput out, boolean full) {
        if (full && structure != null) out.store("drakes_structure", CompoundTag.CODEC, structure);
        if (version == 0) return;
        CompoundTag t = new CompoundTag();
        t.putInt("version", version);
        t.putBoolean("armed", armed);
        t.putString("kind", kind);
        t.putFloat("offset", offset);
        t.putFloat("angle", angle);
        t.putString("axis", axis);
        t.putString("dir", dir);
        t.putLong("origin", origin);
        t.putString("track", text(track));
        t.putString("angle_track", text(angleTrack));
        t.putLong("track_start", trackStart);
        if (full) t.putLong("last_assemble", lastAssemble);
        else if (stalled) t.putBoolean("stalled", true);
        out.store("drakes_contraption", CompoundTag.CODEC, t);
    }

    private static String text(float[] v) {
        StringBuilder b = new StringBuilder();
        for (float f : v) {
            if (!b.isEmpty()) b.append(',');
            b.append(f);
        }
        return b.toString();
    }

    private static float[] floats(String s) {
        if (s.isEmpty()) return new float[0];
        String[] p = s.split(",");
        float[] v = new float[p.length];
        for (int i = 0; i < p.length; i++) v[i] = Float.parseFloat(p[i]);
        return v;
    }
}
