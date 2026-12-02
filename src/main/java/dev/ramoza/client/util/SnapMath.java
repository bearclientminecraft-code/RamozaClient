package dev.ramoza.client.util;

import java.util.function.DoubleSupplier;
import java.util.function.Predicate;

/**
 * Pure rotation math for {@link SnapRotation} (no Minecraft types, so it can be checked without the game).
 * <p>
 * Conventions are vanilla's: degrees; yaw 0 looks along +Z, yaw 90 along -X; pitch -90 is straight up, +90 straight down.
 */
public final class SnapMath {
    private SnapMath() {}

    public record Rotation(double yaw, double pitch) {}

    /** Axis-aligned box, min/max per axis. */
    public record Aabb(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        public Aabb contract(double d) {
            // never invert a thin box: clamp the inset to just under half of the smallest side
            double m = Math.min(d, Math.min(maxX - minX, Math.min(maxY - minY, maxZ - minZ)) * 0.45);
            return new Aabb(minX + m, minY + m, minZ + m, maxX - m, maxY - m, maxZ - m);
        }
    }

    /** Wraps an angle difference into [-180, 180). */
    public static double wrapDegrees(double d) {
        double r = d % 360.0;
        if (r >= 180.0) r -= 360.0;
        if (r < -180.0) r += 360.0;
        return r;
    }

    /**
     * Smallest rotation step (degrees) a vanilla mouse can produce at the given "Mouse Sensitivity" option value
     * (0.0..1.0): {@code (s * 0.6 + 0.2)^3 * 8 * 0.15}. Every real mouse turn is a whole multiple of it.
     */
    public static double mouseStep(double sensitivity) {
        double f = sensitivity * 0.6 + 0.2;
        return f * f * f * 8.0 * 0.15;
    }

    /** Yaw/pitch that point from the origin along (dx, dy, dz). */
    public static Rotation anglesTo(double dx, double dy, double dz) {
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        double yaw = Math.toDegrees(Math.atan2(dz, dx)) - 90.0;
        double pitch = -Math.toDegrees(Math.atan2(dy, horizontal));
        return new Rotation(yaw, clampPitch(pitch));
    }

    public static double clampPitch(double p) { return p < -90.0 ? -90.0 : Math.min(p, 90.0); }

    /** Unit look vector for a rotation (same formula as vanilla {@code Entity.getRotationVector}). */
    public static double[] lookVector(double yaw, double pitch) {
        double p = Math.toRadians(pitch);
        double g = -Math.toRadians(yaw);
        double h = Math.cos(g);
        double i = Math.sin(g);
        double j = Math.cos(p);
        double k = Math.sin(p);
        return new double[]{i * j, -k, h * j};
    }

    /**
     * Distance from the eye to where the look ray enters the box, or -1 when the ray misses it or the hit is farther
     * than {@code reach}. An eye inside the box gives 0.
     */
    public static double rayBoxDistance(double ex, double ey, double ez, double yaw, double pitch, Aabb b, double reach) {
        double[] d = lookVector(yaw, pitch);
        double[] o = {ex, ey, ez};
        double[] lo = {b.minX(), b.minY(), b.minZ()};
        double[] hi = {b.maxX(), b.maxY(), b.maxZ()};
        double tMin = 0.0;
        double tMax = reach;
        for (int a = 0; a < 3; a++) {
            if (Math.abs(d[a]) < 1.0e-12) {
                if (o[a] < lo[a] || o[a] > hi[a]) return -1.0;
                continue;
            }
            double t1 = (lo[a] - o[a]) / d[a];
            double t2 = (hi[a] - o[a]) / d[a];
            if (t1 > t2) {
                double t = t1;
                t1 = t2;
                t2 = t;
            }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) return -1.0;
        }
        return tMin;
    }

    /**
     * Where the look ray enters the box: {@code {distance, axis, sign}} with axis 0/1/2 = X/Y/Z and sign -1/+1 the
     * side of the box that was crossed (sign -1 = the min face), or null when the ray misses or the hit is farther than
     * {@code reach}. An eye inside the box gives axis -1.
     */
    public static double[] rayBoxEntry(double ex, double ey, double ez, double yaw, double pitch, Aabb b, double reach) {
        double[] d = lookVector(yaw, pitch);
        double[] o = {ex, ey, ez};
        double[] lo = {b.minX(), b.minY(), b.minZ()};
        double[] hi = {b.maxX(), b.maxY(), b.maxZ()};
        double tMin = 0.0;
        double tMax = reach;
        int axis = -1;
        int sign = 0;
        for (int a = 0; a < 3; a++) {
            if (Math.abs(d[a]) < 1.0e-12) {
                if (o[a] < lo[a] || o[a] > hi[a]) return null;
                continue;
            }
            double t1 = (lo[a] - o[a]) / d[a];
            double t2 = (hi[a] - o[a]) / d[a];
            int s1 = -1; // t1 belongs to the min face while t1 <= t2
            if (t1 > t2) {
                double t = t1;
                t1 = t2;
                t2 = t;
                s1 = 1;
            }
            if (t1 > tMin) {
                tMin = t1;
                axis = a;
                sign = s1;
            }
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) return null;
        }
        return new double[]{tMin, axis, sign};
    }

    /**
     * A point inside the box: its centre, moved on each axis by up to {@code jitter} (0..0.9) of the half-extent.
     * {@code rnd} returns values in [0, 1).
     */
    public static double[] aimPoint(Aabb b, double jitter, DoubleSupplier rnd) {
        double j = Math.max(0.0, Math.min(jitter, 0.9));
        double[] lo = {b.minX(), b.minY(), b.minZ()};
        double[] hi = {b.maxX(), b.maxY(), b.maxZ()};
        double[] out = new double[3];
        for (int a = 0; a < 3; a++) {
            double c = (lo[a] + hi[a]) * 0.5;
            double half = (hi[a] - lo[a]) * 0.5;
            out[a] = c + (rnd.getAsDouble() * 2.0 - 1.0) * j * half;
        }
        return out;
    }

    /**
     * Turns from {@code current} towards {@code desired} the way a mouse would: along the shortest yaw path
     * (never a wrap through 360), with both deltas rounded to whole multiples of {@code step}. The four
     * neighbouring grid rotations are tried and the one closest to {@code desired} that satisfies {@code hits} wins.
     *
     * @return the rotation, or null when no grid rotation satisfies {@code hits}
     */
    public static Rotation gridTurn(Rotation current, Rotation desired, double step, Predicate<Rotation> hits) {
        double dy = wrapDegrees(desired.yaw() - current.yaw());
        double dp = desired.pitch() - current.pitch();
        if (!(step > 1.0e-6) || Double.isNaN(dy) || Double.isNaN(dp)) {
            Rotation exact = new Rotation(current.yaw() + dy, clampPitch(desired.pitch()));
            return hits.test(exact) ? exact : null;
        }
        double yawBase = Math.floor(dy / step);
        double pitchBase = Math.floor(dp / step);
        Rotation best = null;
        double bestErr = Double.MAX_VALUE;
        // 4x4 neighbourhood: at high sensitivity one step is large, and a small target can sit between the four
        // closest grid rotations while one ring further out still hits it.
        for (int i = -1; i <= 2; i++) {
            for (int j = -1; j <= 2; j++) {
                double yaw = current.yaw() + (yawBase + i) * step;
                double pitch = clampPitch(current.pitch() + (pitchBase + j) * step);
                Rotation r = new Rotation(yaw, pitch);
                double ey = yaw - (current.yaw() + dy);
                double ep = pitch - desired.pitch();
                double err = ey * ey + ep * ep;
                if (err < bestErr && hits.test(r)) {
                    bestErr = err;
                    best = r;
                }
            }
        }
        return best;
    }
}
