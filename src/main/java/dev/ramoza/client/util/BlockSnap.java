package dev.ramoza.client.util;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/**
 * Visible camera snap to a block (or to one face of it). Used by the anchor modules in "Snap" mode.
 * <p>
 * The rotation is only changed on the client; vanilla sends it with the next movement packet. So the click that
 * relies on it must go out on a LATER client tick (the module schedules it that way), otherwise the server would see
 * the click with the old look direction.
 * <p>
 * Every candidate rotation is checked twice: the pure ray-vs-box math (entry through the wanted face), then a real
 * world ray ({@link AnchorAim}) after applying it, so a block in the way rejects the candidate.
 */
public final class BlockSnap {
    /** Reach used for the aim math. Vanilla block reach is 4.5; stay under it. UNCALIBRATED. */
    public static final double REACH = 4.2;
    /** Aim points on the face, as offsets from the face centre in blocks (tangent axes). */
    private static final double[][] OFFSETS = {{0, 0}, {0.2, 0.2}, {-0.2, 0.2}, {0.2, -0.2}, {-0.2, -0.2}};

    private BlockSnap() {}

    /** True when the live ray already hits {@code pos} (and the face {@code side} when it is not null). */
    public static boolean alreadyOn(MinecraftClient mc, BlockPos pos, Direction side) {
        return side == null ? AnchorAim.looking(mc, pos) != null : AnchorAim.looking(mc, pos, side) != null;
    }

    /**
     * Turns the view so the look ray hits {@code pos} (through face {@code side} when not null).
     * Does nothing and returns true when the ray already hits it. Returns false, with the view unchanged,
     * when no candidate works (out of reach, or something is in the way).
     */
    public static boolean snapTo(MinecraftClient mc, ClientPlayerEntity player, BlockPos pos, Direction side,
                                 boolean mouseGrid) {
        if (alreadyOn(mc, pos, side)) return true;

        final Vec3d eye = player.getEyePos();
        final double ex = eye.x, ey = eye.y, ez = eye.z;
        SnapMath.Aabb box = new SnapMath.Aabb(pos.getX(), pos.getY(), pos.getZ(),
                pos.getX() + 1.0, pos.getY() + 1.0, pos.getZ() + 1.0).contract(0.02);

        int nx = side == null ? 0 : side.getVector().getX();
        int ny = side == null ? 0 : side.getVector().getY();
        int nz = side == null ? 0 : side.getVector().getZ();
        final int axis = nx != 0 ? 0 : ny != 0 ? 1 : 2;
        final int sign = (nx + ny + nz) > 0 ? 1 : -1;

        double step = mouseGrid ? SnapMath.mouseStep(mc.options.getMouseSensitivity().getValue()) : 0.0;
        SnapMath.Rotation current = new SnapMath.Rotation(player.getYaw(), player.getPitch());

        for (double[] o : OFFSETS) {
            double[] p = {pos.getX() + 0.5 + nx * 0.5, pos.getY() + 0.5 + ny * 0.5, pos.getZ() + 0.5 + nz * 0.5};
            int k = 0;
            for (int a = 0; a < 3; a++) {
                if (side != null && a == axis) continue;
                p[a] += o[k++ % 2] * (side == null ? 0.5 : 1.0);
            }
            SnapMath.Rotation desired = SnapMath.anglesTo(p[0] - ex, p[1] - ey, p[2] - ez);
            SnapMath.Rotation out = SnapMath.gridTurn(current, desired, step, r -> {
                double[] e = SnapMath.rayBoxEntry(ex, ey, ez, r.yaw(), r.pitch(), box, REACH);
                return e != null && (side == null || ((int) e[1] == axis && (int) e[2] == sign));
            });
            if (out == null) continue;
            player.setYaw((float) out.yaw());
            player.setPitch((float) out.pitch());
            if (alreadyOn(mc, pos, side)) return true;
            player.setYaw((float) current.yaw());   // something is in the way: undo and try the next point
            player.setPitch((float) current.pitch());
        }
        return false;
    }
}
