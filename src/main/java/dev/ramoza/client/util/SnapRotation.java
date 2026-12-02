package dev.ramoza.client.util;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Visible, client-side rotation helpers for aiming at an entity.
 * <ul>
 *   <li>{@link #lookAt}: the original snap, straight to the bounding-box centre.</li>
 *   <li>{@link #snapGrim} / {@link #aimedAt}: a snap that is built to look like a mouse turn to a server-side
 *       anticheat: shortest yaw path, whole multiples of the mouse step, a point inside the hitbox, and a check that the
 *       resulting look ray really hits the box within reach before anything is applied.</li>
 * </ul>
 * Neither sends packets itself: the new rotation goes out with the next vanilla movement packet.
 */
public final class SnapRotation {
    /** Vanilla entity interaction range. */
    public static final double VANILLA_REACH = 3.0;
    /** Reach used for our own checks: kept under the vanilla range so a hit never sits on the limit. UNCALIBRATED. */
    public static final double SAFE_REACH = 2.9;
    /** The ray must hit the hitbox shrunk by this many blocks, so it never grazes an edge. UNCALIBRATED. */
    public static final double EDGE_INSET = 0.05;

    private SnapRotation() {}

    public static void lookAt(ClientPlayerEntity player, Entity target) {
        Vec3d delta = target.getBoundingBox().getCenter().subtract(player.getEyePos());
        double horizontal = Math.sqrt(delta.x * delta.x + delta.z * delta.z);
        float yaw = (float) (Math.toDegrees(Math.atan2(delta.z, delta.x)) - 90.0);
        float pitch = (float) -Math.toDegrees(Math.atan2(delta.y, horizontal));
        player.setYaw(yaw);
        player.setPitch(Math.max(-90.0f, Math.min(90.0f, pitch)));
    }

    private static SnapMath.Aabb hitbox(Entity target) {
        Box b = target.getBoundingBox();
        return new SnapMath.Aabb(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ).contract(EDGE_INSET);
    }

    /**
     * True when your CURRENT eye and CURRENT rotation already put the target's hitbox on the look ray within
     * {@link #SAFE_REACH}. Uses a ray of our own, not {@code mc.crosshairTarget}, which is refreshed once per frame.
     */
    public static boolean aimedAt(ClientPlayerEntity player, Entity target) {
        Vec3d eye = player.getEyePos();
        return SnapMath.rayBoxDistance(eye.x, eye.y, eye.z, player.getYaw(), player.getPitch(),
                hitbox(target), SAFE_REACH) >= 0.0;
    }

    /**
     * Applies a Grim-friendly rotation towards {@code target}.
     * <p>
     * The attack that follows is sent at the start of the NEXT client tick, i.e. after the player tick that sends this
     * rotation has also moved you. So with {@code predictMotion} the ray is built from the eye position one tick ahead
     * (current eye + current velocity). Collisions and input acceleration are ignored: it is an approximation.
     *
     * @param jitter      0..0.9, how far from the hitbox centre the aim point may land (fraction of the half-extent)
     * @param mouseGrid   round the turn to whole multiples of the vanilla mouse step for your sensitivity option
     * @return true if a rotation was applied; false if no rotation hits the target within reach (nothing is changed)
     */
    public static boolean snapGrim(MinecraftClient mc, ClientPlayerEntity player, Entity target,
                                   double jitter, boolean mouseGrid, boolean predictMotion) {
        Vec3d eye = player.getEyePos();
        if (predictMotion) eye = eye.add(player.getVelocity());
        final double ex = eye.x, ey = eye.y, ez = eye.z;
        SnapMath.Aabb box = hitbox(target);

        double[] p = SnapMath.aimPoint(box, jitter, () -> ThreadLocalRandom.current().nextDouble());
        SnapMath.Rotation desired = SnapMath.anglesTo(p[0] - ex, p[1] - ey, p[2] - ez);
        SnapMath.Rotation current = new SnapMath.Rotation(player.getYaw(), player.getPitch());

        double step = mouseGrid ? SnapMath.mouseStep(mc.options.getMouseSensitivity().getValue()) : 0.0;
        SnapMath.Rotation out = SnapMath.gridTurn(current, desired, step,
                r -> SnapMath.rayBoxDistance(ex, ey, ez, r.yaw(), r.pitch(), box, SAFE_REACH) >= 0.0);
        if (out == null) return false;

        player.setYaw((float) out.yaw());
        player.setPitch((float) out.pitch());
        return true;
    }
}
