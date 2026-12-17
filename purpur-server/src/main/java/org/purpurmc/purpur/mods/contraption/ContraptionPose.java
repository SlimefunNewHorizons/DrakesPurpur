// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Dónde está una estructura en una pose: un punto {@code p} de donde se levantó queda en {@code c + dir·offset + R(p − c)},
 * con {@code c} el centro del bloque origen y {@code R} el giro de {@code angle} grados sobre {@code axis} (mano derecha),
 * lo mismo que dibuja {@code ContraptionRenderer}. Lo usan el choque del cliente y el server.
 */
public record ContraptionPose(Vec3 center, Direction dir, Direction.Axis axis, double offset, double angle) {
    /** La pose {@code {offset, angle}} de {@link ContraptionState#pose} para la estructura de {@code s}. */
    public static ContraptionPose of(ContraptionState s, float[] pose) {
        return new ContraptionPose(Vec3.atCenterOf(BlockPos.of(s.origin)), Direction.byName(s.dir), Direction.Axis.byName(s.axis),
            pose[0], pose[1]);
    }

    public Vec3 toWorld(Vec3 local) {
        return center.add(rotate(local.subtract(center), angle)).add(shift());
    }

    public Vec3 toLocal(Vec3 world) {
        return center.add(rotate(world.subtract(shift()).subtract(center), -angle));
    }

    /** La caja que envuelve a {@code local} llevada al mundo (con giros que no son de 90°, más grande). */
    public AABB toWorld(AABB local) {
        return envelope(local, true);
    }

    public AABB toLocal(AABB world) {
        return envelope(world, false);
    }

    private Vec3 shift() {
        return new Vec3(dir.getStepX() * offset, dir.getStepY() * offset, dir.getStepZ() * offset);
    }

    private Vec3 rotate(Vec3 v, double deg) {
        if (deg == 0) return v;
        double r = Math.toRadians(deg), c = Math.cos(r), s = Math.sin(r);
        if (deg % 90 == 0) { // cuartos de vuelta exactos: cos y sin de 90° no dan 0 justo en double
            c = Math.rint(c);
            s = Math.rint(s);
        }
        return switch (axis) {
            case X -> new Vec3(v.x, v.y * c - v.z * s, v.y * s + v.z * c);
            case Y -> new Vec3(v.x * c + v.z * s, v.y, -v.x * s + v.z * c);
            case Z -> new Vec3(v.x * c - v.y * s, v.x * s + v.y * c, v.z);
        };
    }

    private AABB envelope(AABB b, boolean toWorld) {
        double minX = Double.POSITIVE_INFINITY, minY = minX, minZ = minX, maxX = Double.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
        for (int i = 0; i < 8; i++) {
            Vec3 p = new Vec3((i & 1) == 0 ? b.minX : b.maxX, (i & 2) == 0 ? b.minY : b.maxY, (i & 4) == 0 ? b.minZ : b.maxZ);
            Vec3 q = toWorld ? toWorld(p) : toLocal(p);
            minX = Math.min(minX, q.x);
            minY = Math.min(minY, q.y);
            minZ = Math.min(minZ, q.z);
            maxX = Math.max(maxX, q.x);
            maxY = Math.max(maxY, q.y);
            maxZ = Math.max(maxZ, q.z);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }
}
