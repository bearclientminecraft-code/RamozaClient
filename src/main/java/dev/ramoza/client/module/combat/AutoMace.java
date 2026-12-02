package dev.ramoza.client.module.combat;

import dev.ramoza.client.module.Category;
import dev.ramoza.client.module.MacroModule;
import dev.ramoza.client.setting.BoolSetting;
import dev.ramoza.client.setting.ModeSetting;
import dev.ramoza.client.setting.NumberSetting;
import dev.ramoza.client.util.PlayerActions;
import dev.ramoza.client.util.SnapRotation;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.Items;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * While you are FALLING (never on the ground): equip the mace and hit the target under the crosshair in the
 * same tick the conditions are met, then put the previous slot back.
 * <p>
 * The old version started a delayed swap -> hit sequence; the hit landed a few ticks later, usually after you had
 * touched the ground (fall distance already reset = 0 smash damage). Now the attack is never delayed and is
 * re-checked against {@code isOnGround()} in the very tick it is sent.
 * <p>
 * Mode: Auto = armed whenever the module is enabled; Hold = only while Activate Key is held.
 * Shielded targets: when Stun Slam is enabled and wants the target (it blocks with a shield), the hit is handed over
 * to it (axe, then mace) instead of smashing the shield with the mace.
 * <p>
 * Delay / Random Delay / Humanize only pace the slot restore now. The snap attack is sent exactly one tick after the
 * rotation, always: a humanized wait there could stretch to several ticks and the fall would end before the hit.
 * <p>
 * Hit Chance: rolled ONCE per target per fall (not every tick, which would make any chance below 100 behave like
 * 100 while the target stays under the crosshair). A failed roll skips that target until you land.
 */
public final class AutoMace extends MacroModule {
    private final ModeSetting activationMode = addActivationMode();
    private final NumberSetting hitChance = add(new NumberSetting("Hit Chance",
            "Chance (%) that a target gets hit. Rolled once per target per fall", 100, 0, 100, 1));
    private final NumberSetting minFall = add(new NumberSetting("Min Fall Distance",
            "Blocks you must have fallen before the hit (mace smash needs more than 1.5)", 1.5, 0, 20, 0.1));
    private final BoolSetting preEquip = add(new BoolSetting("Pre-Equip",
            "Take the mace out as soon as a living target is below you, so the attack cooldown can recharge before the hit", true));
    private final BoolSetting snapRotation = add(new BoolSetting("Snap Rotation",
            "Snap your visible view to the target, then attack after the rotation update is sent", true));
    private final ModeSetting snapMode = add(new ModeSetting("Snap Mode",
            "Basic: straight to the hitbox centre. Grim: mouse-like turn (shortest yaw path, mouse-step multiples, point inside "
            + "the hitbox), skipped when you already aim at the target, and only used if the new look really hits within reach",
            GRIM, BASIC, GRIM));
    private final NumberSetting snapJitter = add(new NumberSetting("Snap Jitter",
            "Grim mode: how far from the hitbox centre the aim point may land (fraction of the half-size). 0 = always the centre",
            0.2, 0, 0.8, 0.05));
    private final BoolSetting mouseGrid = add(new BoolSetting("Mouse Step",
            "Grim mode: round the turn to whole multiples of your mouse-sensitivity step, like a real mouse", true));
    private final BoolSetting predictMotion = add(new BoolSetting("Predict Motion",
            "Grim mode: aim from where you will be when the attack is sent (next tick), since you keep falling meanwhile", true));

    private final NumberSetting aimTolerance = add(new NumberSetting("Aim Tolerance",
            "If the crosshair is not exactly on a target, a living entity whose hitbox (grown by this many blocks) is on your "
            + "look line within reach is still hit. 0 = crosshair only", 0.3, 0, 1, 0.05));

    private static final double REACH = 3.0;
    private static final String BASIC = "Basic";
    private static final String GRIM = "Grim";

    private final Runnable[] restoreSequence = {this::restore};
    private Entity pendingSnapTarget;
    private long tickCount;
    private long pendingAttackTick;
    private final Map<Integer, Boolean> rolls = new HashMap<>();
    private int swappedFrom = -1;
    private boolean hitThisFall;

    public AutoMace() {
        super("Auto Mace", "Hits the target under the crosshair with a mace while you fall", Category.COMBAT);
    }

    @Override
    protected void onEnable() {
        super.onEnable();
        hitThisFall = false;
        rolls.clear();
        swappedFrom = -1;
    }

    @Override
    protected void onDisable() {
        super.onDisable();
        restore();
    }

    @Override
    protected void tick(MinecraftClient mc) {
        tickCount++;
        ClientPlayerEntity player = mc.player;
        if (pendingSnapTarget != null && tickCount >= pendingAttackTick) {
            runSnapAttack(mc, player); // the rotation went out with last tick's player tick; the attack follows now
            return;
        }
        if (player.isOnGround()) {
            hitThisFall = false;
            rolls.clear();
            pendingSnapTarget = null;
            if (!runner.running()) restore();
            return;
        }
        if (player.getVelocity().y > 0) {
            // rising again (wind charge, bounce, jump): a new fall starts, so the previous fall's lock must not stay
            hitThisFall = false;
            rolls.clear();
        }
        if (hitThisFall || pendingSnapTarget != null || runner.running() || !gate()) return;
        if (player.getVelocity().y >= 0 || PlayerActions.fallDistance(player) <= minFall.get()) return;

        int mace = PlayerActions.findInHotbar(player, Items.MACE);
        if (mace < 0) return;

        Entity under = findTarget(mc, player);
        boolean hasTarget = under != null;
        // A shielded target goes to Stun Slam (it takes its own axe and mace), so the mace is not pre-equipped for it.
        boolean combo = hasTarget && StunSlam.wants(under);

        if (preEquip.get() && !combo && PlayerActions.selectedSlot(player) != mace && (hasTarget || targetBelow(mc, player))) {
            equip(player, mace);
        }
        if (!hasTarget) return;

        boolean allowed = rolls.computeIfAbsent(under.getId(),
                id -> ThreadLocalRandom.current().nextDouble(100.0) < hitChance.get());
        if (!allowed) return;

        if (!combo && PlayerActions.selectedSlot(player) != mace) equip(player, mace);
        if (player.isOnGround()) return; // last check right before the packet: never swing from the ground
        if (snapRotation.get()) {
            if (GRIM.equals(snapMode.get())) {
                // Already on target: no rotation at all, a plain attack is the least suspicious thing to send.
                if (!SnapRotation.aimedAt(player, under)) {
                    if (!SnapRotation.snapGrim(mc, player, under, snapJitter.get(), mouseGrid.get(), predictMotion.get())) {
                        return; // no valid look this tick (out of reach): nothing changed, the fall stays unlocked, retry next tick
                    }
                    scheduleSnapAttack(under);
                    return;
                }
            } else {
                SnapRotation.lookAt(player, under);
                scheduleSnapAttack(under);
                return;
            }
        }
        hit(mc, under, mace);
        hitThisFall = true;
        if (swappedFrom >= 0) runner.startDelayed(restoreSequence); // slot goes back on a later tick, never in the attack tick
    }

    /** The vanilla player tick sends the new look at the end of THIS tick; the attack goes out at the start of the next. */
    private void scheduleSnapAttack(Entity target) {
        pendingSnapTarget = target;
        pendingAttackTick = tickCount + 1;
        hitThisFall = true;
    }

    private void runSnapAttack(MinecraftClient mc, ClientPlayerEntity player) {
        Entity t = pendingSnapTarget;
        pendingSnapTarget = null;
        if (player.isOnGround() || !t.isAlive()) return; // landed or target gone: the ground branch restores the slot
        if (GRIM.equals(snapMode.get()) && !SnapRotation.aimedAt(player, t)) {
            // The target moved out of the look ray during the tick between turn and attack: do not swing at air.
            // The mace stays equipped and the fall is unlocked, so the next tick can turn again (the roll is kept).
            hitThisFall = false;
            return;
        }
        hit(mc, t, PlayerActions.findInHotbar(player, Items.MACE));
        if (swappedFrom >= 0) runner.startDelayed(restoreSequence);
    }

    /** Stun Slam gets the target first when it wants it; otherwise a plain mace attack. */
    private void hit(MinecraftClient mc, Entity target, int mace) {
        // Give Stun Slam the slot we started from, so it restores to the right one when it is done.
        int back = swappedFrom;
        if (back >= 0) {
            PlayerActions.selectSlot(mc.player, back);
            swappedFrom = -1;
        }
        if (StunSlam.delegate(target)) return;
        if (mace >= 0) equip(mc.player, mace);
        PlayerActions.attack(mc, target);
    }

    /** Crosshair entity first; otherwise the nearest living entity on the look line (hitbox grown by Aim Tolerance). */
    private Entity findTarget(MinecraftClient mc, ClientPlayerEntity player) {
        Entity c = PlayerActions.targetedEntity(mc);
        if (c instanceof LivingEntity l && l.isAlive() && !l.isSpectator()) return c;
        double tol = aimTolerance.get();
        if (tol <= 0.0 || mc.world == null) return null;

        Vec3d eye = player.getEyePos();
        Vec3d end = eye.add(player.getRotationVec(1.0f).multiply(REACH));
        Box search = new Box(eye, end).expand(tol + 0.5);
        Entity best = null;
        double bestDist = Double.MAX_VALUE;
        for (LivingEntity e : mc.world.getEntitiesByClass(LivingEntity.class, search,
                x -> x != player && x.isAlive() && !x.isSpectator())) {
            Box box = e.getBoundingBox().expand(tol);
            Vec3d hit = box.contains(eye) ? eye : box.raycast(eye, end).orElse(null);
            if (hit == null) continue;
            double d = hit.squaredDistanceTo(eye);
            if (d < bestDist) {
                bestDist = d;
                best = e;
            }
        }
        return best;
    }


    private void equip(ClientPlayerEntity player, int mace) {
        if (swappedFrom < 0) swappedFrom = PlayerActions.selectedSlot(player);
        PlayerActions.selectSlot(player, mace);
    }

    private boolean targetBelow(MinecraftClient mc, ClientPlayerEntity player) {
        if (mc.world == null) return false;
        Box zone = player.getBoundingBox().expand(2.0, 0.0, 2.0).stretch(0.0, -6.0, 0.0);
        return !mc.world.getEntitiesByClass(LivingEntity.class, zone,
                e -> e != player && e.isAlive() && !e.isSpectator()).isEmpty();
    }

    private void restore() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player != null && swappedFrom >= 0) PlayerActions.selectSlot(mc.player, swappedFrom);
        swappedFrom = -1;
        pendingSnapTarget = null;
    }
}
