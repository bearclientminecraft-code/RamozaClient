package dev.ramoza.client.module.combat;

import dev.ramoza.client.RamozaClientMod;
import dev.ramoza.client.core.RamozaCore;
import dev.ramoza.client.module.Category;
import dev.ramoza.client.module.MacroModule;
import dev.ramoza.client.setting.BoolSetting;
import dev.ramoza.client.setting.ModeSetting;
import dev.ramoza.client.setting.NumberSetting;
import dev.ramoza.client.util.PlayerActions;
import dev.ramoza.client.util.SnapMath;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.text.Text;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.Locale;

/**
 * Stun slam: while you fall onto a player who holds a shield up, hit them with an AXE (that hit disables the shield),
 * then hit them with the MACE (the smash needs the fall, so it must land before you touch the ground).
 * <p>
 * Timing: community guides describe the two hits as landing within one tick (50 ms) of each other, so the default is
 * {@code Next Tick}: axe hit now, mace hit at the start of the next client tick. That is also something a human can
 * really produce (hotbar key + click on consecutive ticks). {@code Instant} sends both in the same tick.
 * {@code Delayed} keeps the old behaviour (Delay / Random Delay / Humanize), which is usually too slow for a fall.
 * <p>
 * Start: {@code Click} takes over your own left click on a blocking target; {@code Auto} starts by itself when you fall
 * and the crosshair is on a blocking target. Auto Mace hands blocking targets over to this module when it is enabled.
 * <p>
 * Mode (Auto / Hold) decides whether the module is armed all the time or only while Activate Key is held.
 */
public final class StunSlam extends MacroModule {
    private static final String CLICK = "Click", AUTO_START = "Auto";
    private static final String NEXT_TICK = "Next Tick", INSTANT = "Instant", DELAYED = "Delayed";
    /** The follow-up hit is abandoned when the target is farther than this from the eyes. Vanilla reach is 3.0. UNCALIBRATED. */
    private static final double FOLLOW_UP_REACH = 3.3;
    private static final int IDLE = 0, WAIT_MACE = 1, WAIT_RESTORE = 2;
    private static final int AUTO_COOLDOWN_TICKS = 20;

    private final ModeSetting activationMode = addActivationMode();
    private final ModeSetting start = add(new ModeSetting("Start",
            "Click: your own left click on a blocking target starts the combo. Auto: starts by itself when you fall and the "
                    + "crosshair is on a blocking target", CLICK, CLICK, AUTO_START));
    private final ModeSetting timing = add(new ModeSetting("Timing",
            "Next Tick: axe now, mace on the next tick (recommended). Instant: both in one tick. "
                    + "Delayed: uses Delay / Random Delay / Humanize (slow)", NEXT_TICK, NEXT_TICK, INSTANT, DELAYED));
    private final BoolSetting requireFall = add(new BoolSetting("Require Fall",
            "ON: only start while falling (the mace smash needs it). OFF: axe + mace also on the ground", true));
    private final NumberSetting minFall = add(new NumberSetting("Min Fall Distance",
            "Fall distance needed when Require Fall is on (smash needs more than 1.5)", 1.6, 0, 20, 0.1));
    private final BoolSetting requireShield = add(new BoolSetting("Require Shield",
            "ON: only on a target that is blocking with a shield. OFF: axe + mace on any living target", true));
    private final BoolSetting facingOnly = add(new BoolSetting("Shield Must Face You",
            "A shield only blocks hits from the front. ON: if the target blocks but looks away from you, the combo does not "
                    + "start (the axe hit would be wasted)", true));
    private final BoolSetting debug = add(new BoolSetting("Debug",
            "Shows in the action bar why the combo did NOT start", false));

    private final Runnable[] delayedSequence = {this::selectAxe, this::hitTarget, this::selectMace, this::hitTarget, this::restore};

    private int stage = IDLE;
    private long tickCount;
    private long autoBlockedUntil;
    private int previousSlot = -1;
    private int axeSlot;
    private int maceSlot;
    private Entity target;

    public StunSlam() {
        super("Stun Slam", "Axe breaks the shield, then the mace hits (Auto / Hold)", Category.COMBAT);
    }

    /** Enabled instance or null. */
    public static StunSlam active() {
        RamozaCore core = RamozaClientMod.core();
        if (core == null) return null;
        StunSlam m = core.modules.get(StunSlam.class);
        return m != null && m.isEnabled() ? m : null;
    }

    /** Attack hook (your own left click). Returns true if the click was taken over (vanilla attack is skipped). */
    public static boolean handleAttack() {
        StunSlam m = active();
        return m != null && CLICK.equals(m.start.get()) && m.fromCrosshair();
    }

    /**
     * Auto Mace calls this when its target blocks with a shield. Returns true if the combo took over the attack
     * (the caller must not attack itself).
     */
    public static boolean delegate(Entity target) {
        StunSlam m = active();
        if (m == null || !m.gate()) return false;
        MinecraftClient mc = MinecraftClient.getInstance();
        return m.begin(mc, mc.player, target, false);
    }

    /** True when the combo would be the right answer to this target (used by Auto Mace to decide). */
    public static boolean wants(Entity target) {
        StunSlam m = active();
        if (m == null || !m.gate()) return false;
        MinecraftClient mc = MinecraftClient.getInstance();
        return mc.player != null && m.check(mc.player, target) == null;
    }

    @Override
    protected void onEnable() {
        super.onEnable();
        stage = IDLE;
        target = null;
        previousSlot = -1;
    }

    @Override
    protected void onDisable() {
        runner.abort();
        restore();
        stage = IDLE;
    }

    @Override
    protected void tick(MinecraftClient mc) {
        tickCount++;
        ClientPlayerEntity player = mc.player;
        if (stage == WAIT_MACE) {
            followUp(mc, player);
            return;
        }
        if (stage == WAIT_RESTORE) {
            restore();
            stage = IDLE;
            return;
        }
        if (stage != IDLE || runner.running() || !AUTO_START.equals(start.get())) return;
        if (!gate() || tickCount < autoBlockedUntil || mc.currentScreen != null) return;
        Entity under = PlayerActions.targetedEntity(mc);
        if (under == null) return;
        begin(mc, player, under, false);
    }

    // ------------------------------------------------------------------------------------------ start

    private boolean fromCrosshair() {
        MinecraftClient mc = MinecraftClient.getInstance();
        ClientPlayerEntity player = mc.player;
        if (player == null || mc.interactionManager == null || !gate()) return false;
        Entity under = PlayerActions.targetedEntity(mc);
        if (under == null) return refuse(player, "no entity under the crosshair");
        return begin(mc, player, under, true);
    }

    /** null = everything needed is there; otherwise the reason it cannot start. */
    private String check(ClientPlayerEntity player, Entity target) {
        if (stage != IDLE || runner.running()) return "previous combo still running";
        if (requireFall.get()) {
            if (player.isOnGround()) return "you are on the ground";
            double fall = PlayerActions.fallDistance(player);
            if (fall <= minFall.get()) {
                return String.format(Locale.ROOT, "fall distance %.1f <= %.1f", fall, minFall.get());
            }
        }
        if (!(target instanceof LivingEntity living) || !living.isAlive()) return "target is not a living entity";
        if (requireShield.get()) {
            if (!isBlocking(living)) return "target is not blocking";
            if (facingOnly.get() && !shieldFacesYou(player, living)) return "target's shield looks away from you";
        }
        if (findAxe(player) < 0) return "no axe in the hotbar";
        if (PlayerActions.findInHotbar(player, Items.MACE) < 0) return "no mace in the hotbar";
        return null;
    }

    private boolean begin(MinecraftClient mc, ClientPlayerEntity player, Entity under, boolean fromClick) {
        if (player == null || mc.interactionManager == null) return false;
        String why = check(player, under);
        if (why != null) return fromClick ? refuse(player, why) : false;

        target = under;
        axeSlot = findAxe(player);
        maceSlot = PlayerActions.findInHotbar(player, Items.MACE);
        previousSlot = PlayerActions.selectedSlot(player);
        autoBlockedUntil = tickCount + AUTO_COOLDOWN_TICKS;

        String t = timing.get();
        if (DELAYED.equals(t)) {
            runner.start(delayedSequence);
            return true;
        }
        PlayerActions.selectSlot(player, axeSlot);
        PlayerActions.attack(mc, target);            // the manager sends the slot packet, then the attack packet
        if (INSTANT.equals(t)) {
            PlayerActions.selectSlot(player, maceSlot);
            PlayerActions.attack(mc, target);
            stage = WAIT_RESTORE;
        } else {
            stage = WAIT_MACE;
        }
        return true;
    }

    private boolean refuse(ClientPlayerEntity player, String why) {
        if (debug.get() && player != null) player.sendMessage(Text.literal("Stun Slam: " + why), true);
        return false;
    }

    // ------------------------------------------------------------------------------------------ steps

    /** Next Tick mode: the mace hit, at the start of the tick after the axe hit. */
    private void followUp(MinecraftClient mc, ClientPlayerEntity player) {
        if (!stillHittable(player)) {
            restore();
            stage = IDLE;
            return;
        }
        PlayerActions.selectSlot(player, maceSlot);
        PlayerActions.attack(mc, target);
        stage = WAIT_RESTORE;
    }

    private boolean stillHittable(ClientPlayerEntity player) {
        if (target == null || !target.isAlive()) return false;
        Box b = target.getBoundingBox();
        Vec3d eye = player.getEyePos();
        double cx = Math.max(b.minX, Math.min(eye.x, b.maxX));
        double cy = Math.max(b.minY, Math.min(eye.y, b.maxY));
        double cz = Math.max(b.minZ, Math.min(eye.z, b.maxZ));
        double dx = cx - eye.x, dy = cy - eye.y, dz = cz - eye.z;
        return dx * dx + dy * dy + dz * dz <= FOLLOW_UP_REACH * FOLLOW_UP_REACH;
    }

    // Delayed mode steps (run by the MacroRunner, one per tick at most).
    private void selectAxe() { select(axeSlot); }
    private void selectMace() { select(maceSlot); }

    private void select(int slot) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player != null && target != null && target.isAlive()) PlayerActions.selectSlot(mc.player, slot);
    }

    private void hitTarget() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.interactionManager == null || target == null || !target.isAlive()) {
            runner.abort();
            restore();
            return;
        }
        PlayerActions.attack(mc, target);
    }

    private void restore() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player != null && previousSlot >= 0) PlayerActions.selectSlot(mc.player, previousSlot);
        previousSlot = -1;
        target = null;
    }

    // ------------------------------------------------------------------------------------------ helpers

    private static int findAxe(ClientPlayerEntity player) {
        for (int i = 0; i < 9; i++) if (player.getInventory().getStack(i).isIn(ItemTags.AXES)) return i;
        return -1;
    }

    /** Vanilla blocking check, plus "is holding up a shield" for when the blocking delay is not met on the client yet. */
    private static boolean isBlocking(LivingEntity e) {
        return e.isBlocking() || (e.isUsingItem() && e.getActiveItem().isOf(Items.SHIELD));
    }

    /**
     * Vanilla shield arc: a hit is blocked when the victim looks towards the attacker, i.e. the horizontal vector
     * victim -> attacker has a positive dot product with the victim's head direction.
     */
    private static boolean shieldFacesYou(ClientPlayerEntity player, LivingEntity victim) {
        double dx = player.getX() - victim.getX();
        double dz = player.getZ() - victim.getZ();
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len < 1.0e-6) return true;
        double[] look = SnapMath.lookVector(victim.getHeadYaw(), 0.0);
        return (dx * look[0] + dz * look[2]) / len > 0.0;
    }
}
