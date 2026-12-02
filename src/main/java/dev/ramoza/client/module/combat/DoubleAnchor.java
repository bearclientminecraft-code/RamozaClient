package dev.ramoza.client.module.combat;

import dev.ramoza.client.module.Category;
import dev.ramoza.client.module.MacroModule;
import dev.ramoza.client.setting.BoolSetting;
import dev.ramoza.client.setting.ModeSetting;
import dev.ramoza.client.setting.NumberSetting;
import dev.ramoza.client.util.AnchorAim;
import dev.ramoza.client.util.BlockSnap;
import dev.ramoza.client.util.PlayerActions;
import dev.ramoza.client.util.TotemUtil;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.RespawnAnchorBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Items;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Two anchors on the SAME spot, one after another:
 * <pre>
 *   place #1 -(First Delay)-> charge -(Second Delay)-> explode
 *   -(Switch Delay)->
 *   place #2 -(First Delay)-> charge -(Second Delay)-> explode -> restore slot (and view)
 * </pre>
 * <b>Mode</b>
 * <ul>
 *   <li><b>Snap</b>: the module turns your visible camera to the block it needs (support face for a placement, the
 *       anchor for charge / explode), waits one tick so the server has received the new look, then clicks. You do not
 *       have to keep aiming. The view returns to where it was at the end (Restore View).</li>
 *   <li><b>Legit</b>: every click goes where you really look (live ray); if you look away the macro stops.</li>
 *   <li><b>Silent</b>: clicks the stored blocks whatever you look at. Servers that compare the click with your look
 *       direction (Grim's placement checks) cancel such clicks: the anchor is placed, but the charge / explode click is
 *       dropped. Kept for servers without that.</li>
 * </ul>
 * <b>Second anchor.</b> An anchor explosion (power 5) destroys most blocks, including the stone / dirt the first anchor
 * stood on; only blocks with a very high blast resistance (obsidian, respawn anchors, ...) survive. If the original support is gone the
 * module uses any other solid neighbour of the spot that survived; if none is left it stops after one explosion and says
 * so with Debug on. Put the first anchor on / next to a blast-proof block to get both explosions.
 * <p>
 * Every step checks the world first (anchor present before charging / exploding, spot free before placing) and waits
 * up to 1.5 s for the server's block updates instead of clicking blindly. With Debug on, the reason for not starting or
 * for stopping is shown in the action bar.
 */
public final class DoubleAnchor extends MacroModule {
    private static final String SNAP = "Snap", LEGIT = "Legit", SILENT = "Silent";
    private static final long SERVER_WAIT_MS = 1500L;
    private static final int MAX_AIM_FAILS = 3;

    private final ModeSetting mode = add(new ModeSetting("Mode",
            "Snap: the camera turns to each block and the module clicks. Legit: clicks where you really look, stops if "
                    + "you look away. Silent: clicks stored blocks whatever you look at (cancelled by Grim-style placement checks)",
            SNAP, SNAP, LEGIT, SILENT));
    private final NumberSetting anchorSlot = add(new NumberSetting("Anchor Slot",
            "Hotbar slot (1-9) with respawn anchors (two are used)", 1, 1, 9, 1));
    private final NumberSetting glowstoneSlot = add(new NumberSetting("GlowStone Slot",
            "Hotbar slot (1-9) with glowstone (two are used)", 2, 1, 9, 1));
    private final NumberSetting totemSlot = add(new NumberSetting("Totem Slot",
            "Hotbar slot (1-9) with a totem. It is held while an anchor is exploded", 9, 1, 9, 1));
    private final NumberSetting firstDelay = add(new NumberSetting("First Delay",
            "ms between placing an anchor and charging it", 50, 0, 500, 5));
    private final NumberSetting secondDelay = add(new NumberSetting("Second Delay",
            "ms between charging an anchor and exploding it", 50, 0, 500, 5));
    private final NumberSetting switchDelay = add(new NumberSetting("Switch Delay",
            "ms between the first explosion and placing the second anchor", 100, 0, 500, 5));
    private final BoolSetting mouseGrid = add(new BoolSetting("Mouse Step",
            "Snap: round the turn to whole multiples of your mouse-sensitivity step, like a real mouse", true));
    private final BoolSetting restoreView = add(new BoolSetting("Restore View",
            "Snap: turn the camera back to where it was when the macro ends", true));
    private final BoolSetting debug = add(new BoolSetting("Debug",
            "Shows in the action bar why the macro did not start or why it stopped", false));

    private enum Kind { PLACE, CHARGE, EXPLODE }

    /** One click of the sequence: wait {@code delayMs} after the previous click, then do it. */
    private record Step(Kind kind, long delayMs) {}

    private final List<Step> steps = new ArrayList<>();
    private int index;
    private long lastStepAt;
    private long waitStarted;
    private int aimFails;

    private BlockHitResult support;   // click that places an anchor on the spot
    private BlockPos anchorPos;
    private int previousSlot = -1;
    private float savedYaw, savedPitch;
    private boolean rotated;

    public DoubleAnchor() {
        super("Double Anchor", "Key: two anchors on the same spot, each placed, charged and exploded", Category.COMBAT);
    }

    @Override
    protected void onEnable() {
        super.onEnable();
        reset();
    }

    @Override
    protected void onDisable() {
        finish();
    }

    private boolean snap() { return SNAP.equals(mode.get()); }
    private boolean legit() { return LEGIT.equals(mode.get()); }
    private boolean silent() { return SILENT.equals(mode.get()); }
    private boolean running() { return index < steps.size(); }

    private void dbg(String msg) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (debug.get() && mc.player != null) mc.player.sendMessage(Text.literal("Double Anchor: " + msg), true);
    }

    // ------------------------------------------------------------------------------------------ tick

    @Override
    protected void tick(MinecraftClient mc) {
        if (!running()) {
            if (!steps.isEmpty()) finish();
            start(mc, mc.player);
            return;
        }
        if (mc.currentScreen != null) {
            abort("a screen was opened");
            return;
        }
        long now = System.currentTimeMillis();
        Step step = steps.get(index);
        if (now - lastStepAt < step.delayMs()) return;
        if (!attempt(mc, mc.player, step, now)) return;
        if (!running()) finish(); // last click sent: restore slot and view in the same tick
    }

    private void start(MinecraftClient mc, ClientPlayerEntity player) {
        if (!pressed() || mc.currentScreen != null) return;
        if (mc.world.getRegistryKey() == World.NETHER) { dbg("anchors do not explode in the Nether"); return; }
        BlockHitResult hit = PlayerActions.targetedBlock(mc);
        if (hit == null) { dbg("look at a block first"); return; }
        if (!player.getInventory().getStack(TotemUtil.hotbarIndex(anchorSlot)).isOf(Items.RESPAWN_ANCHOR)) {
            dbg("no respawn anchor in hotbar slot " + (TotemUtil.hotbarIndex(anchorSlot) + 1));
            return;
        }
        if (!player.getInventory().getStack(TotemUtil.hotbarIndex(glowstoneSlot)).isOf(Items.GLOWSTONE)) {
            dbg("no glowstone in hotbar slot " + (TotemUtil.hotbarIndex(glowstoneSlot) + 1));
            return;
        }
        if (!TotemUtil.isTotem(player.getInventory().getStack(TotemUtil.hotbarIndex(totemSlot)))) {
            dbg("no totem in hotbar slot " + (TotemUtil.hotbarIndex(totemSlot) + 1));
            return;
        }

        boolean aimedAnchor = mc.world.getBlockState(hit.getBlockPos()).isOf(Blocks.RESPAWN_ANCHOR);
        if (aimedAnchor) {
            anchorPos = hit.getBlockPos();
            BlockPos below = anchorPos.down();
            BlockState belowState = mc.world.getBlockState(below);
            if (belowState.isReplaceable() || belowState.isOf(Blocks.RESPAWN_ANCHOR)) {
                dbg("the block under that anchor is not solid, a second anchor would have no support");
                anchorPos = null;
                return;
            }
            support = new BlockHitResult(Vec3d.ofCenter(below).add(0, 0.5, 0), Direction.UP, below, false);
        } else {
            anchorPos = hit.getBlockPos().offset(hit.getSide());
            if (!free(mc, player, anchorPos)) {
                dbg("the spot in front of that face is not free");
                anchorPos = null;
                return;
            }
            support = hit;
        }

        long first = (long) firstDelay.get().doubleValue();
        long second = (long) secondDelay.get().doubleValue();
        steps.clear();
        if (!aimedAnchor) steps.add(new Step(Kind.PLACE, 0));
        steps.add(new Step(Kind.CHARGE, aimedAnchor ? 0 : first));
        steps.add(new Step(Kind.EXPLODE, second));
        steps.add(new Step(Kind.PLACE, (long) switchDelay.get().doubleValue()));
        steps.add(new Step(Kind.CHARGE, first));
        steps.add(new Step(Kind.EXPLODE, second));
        index = 0;
        lastStepAt = System.currentTimeMillis();
        waitStarted = 0L;
        aimFails = 0;
        rotated = false;
        savedYaw = player.getYaw();
        savedPitch = player.getPitch();
        previousSlot = PlayerActions.selectedSlot(player);
        tick(mc); // run the first step this tick
    }

    // ------------------------------------------------------------------------------------------ one step

    /** True when a click was sent this tick. False: waiting (delay, server state, aiming) or aborted. */
    private boolean attempt(MinecraftClient mc, ClientPlayerEntity player, Step step, long now) {
        BlockState state = mc.world.getBlockState(anchorPos);
        boolean isAnchor = state.isOf(Blocks.RESPAWN_ANCHOR);
        BlockHitResult click;
        int slot;
        switch (step.kind()) {
            case PLACE -> {
                if (isAnchor) return waiting(now, "the previous anchor is still there (no block update from the server)");
                if (!free(mc, player, anchorPos)) { abort("the spot is not free"); return false; }
                click = placeClick(mc, player);
                slot = TotemUtil.hotbarIndex(anchorSlot);
            }
            case CHARGE -> {
                if (!isAnchor) return waiting(now, "the anchor is not there (placement not confirmed by the server)");
                if (state.get(RespawnAnchorBlock.CHARGES) >= 1) { // already charged: nothing to do
                    index++;
                    lastStepAt = now;
                    waitStarted = 0L;
                    return false;
                }
                click = anchorClick(mc, player);
                slot = TotemUtil.hotbarIndex(glowstoneSlot);
            }
            default -> {
                if (!isAnchor || state.get(RespawnAnchorBlock.CHARGES) < 1) {
                    return waiting(now, "the anchor is not charged (charge not confirmed by the server)");
                }
                click = anchorClick(mc, player);
                slot = TotemUtil.hotbarIndex(totemSlot);
            }
        }
        if (click == null) return false; // aiming (Snap) or already aborted
        PlayerActions.selectSlot(player, slot);
        if (!PlayerActions.useOnBlock(mc, Hand.MAIN_HAND, click)) {
            abort("the game refused the " + step.kind().name().toLowerCase() + " click");
            return false;
        }
        index++;
        lastStepAt = now;
        waitStarted = 0L;
        return true;
    }

    /** Waits for the server's block updates, at most {@link #SERVER_WAIT_MS}. Always returns false. */
    private boolean waiting(long now, String why) {
        if (waitStarted == 0L) waitStarted = now;
        if (now - waitStarted > SERVER_WAIT_MS) abort(why);
        return false;
    }

    // ------------------------------------------------------------------------------------------ click selection

    /** The click that places an anchor on the spot, or null (not ready yet / aborted). */
    private BlockHitResult placeClick(MinecraftClient mc, ClientPlayerEntity player) {
        boolean supportOk = solid(mc, support.getBlockPos());
        if (silent()) {
            if (supportOk) return support;
            List<BlockHitResult> alt = supports(mc, player, anchorPos, false);
            if (alt.isEmpty()) { abort("no solid block is left next to the spot (the explosion destroyed the support)"); return null; }
            support = alt.get(0);
            return support;
        }
        if (legit()) {
            BlockHitResult live = AnchorAim.looking(mc);
            if (live != null && solid(mc, live.getBlockPos()) && live.getBlockPos().offset(live.getSide()).equals(anchorPos)) {
                support = live;
                return live;
            }
            abort("look at a block next to the spot (the first support may be gone)");
            return null;
        }
        // Snap: candidates in order of preference; the first one the ray already hits is clicked, otherwise turn to one.
        List<BlockHitResult> cands = new ArrayList<>();
        if (supportOk) cands.add(support);
        for (BlockHitResult c : supports(mc, player, anchorPos, true)) {
            if (!supportOk || !c.getBlockPos().equals(support.getBlockPos())) cands.add(c);
        }
        if (cands.isEmpty()) { abort("no solid block is left next to the spot (the explosion destroyed the support)"); return null; }
        for (BlockHitResult c : cands) {
            if (BlockSnap.alreadyOn(mc, c.getBlockPos(), c.getSide())) {
                aimFails = 0;
                BlockHitResult live = AnchorAim.looking(mc, c.getBlockPos(), c.getSide());
                if (live != null) {
                    support = live;
                    return live;
                }
            }
        }
        for (BlockHitResult c : cands) {
            if (BlockSnap.snapTo(mc, player, c.getBlockPos(), c.getSide(), mouseGrid.get())) {
                rotated = true;
                return null; // the new look is sent with this tick's movement packet; click on the next tick
            }
        }
        if (++aimFails > MAX_AIM_FAILS) abort("cannot aim at any support block (out of reach or something is in the way)");
        return null;
    }

    /** The click on the anchor (charge / explode), or null (not ready yet / aborted). */
    private BlockHitResult anchorClick(MinecraftClient mc, ClientPlayerEntity player) {
        if (silent()) return PlayerActions.topOf(anchorPos);
        if (legit()) {
            BlockHitResult live = AnchorAim.looking(mc, anchorPos);
            if (live == null) abort("look at the anchor");
            return live;
        }
        if (BlockSnap.alreadyOn(mc, anchorPos, null)) {
            aimFails = 0;
            return AnchorAim.looking(mc, anchorPos);
        }
        if (BlockSnap.snapTo(mc, player, anchorPos, null, mouseGrid.get())) {
            rotated = true;
            return null;
        }
        if (++aimFails > MAX_AIM_FAILS) abort("cannot aim at the anchor (out of reach or something is in the way)");
        return null;
    }

    // ------------------------------------------------------------------------------------------ helpers

    private static boolean free(MinecraftClient mc, ClientPlayerEntity player, BlockPos spot) {
        return mc.world.getBlockState(spot).isReplaceable() && !player.getBoundingBox().intersects(new Box(spot));
    }

    private static boolean solid(MinecraftClient mc, BlockPos pos) {
        BlockState st = mc.world.getBlockState(pos);
        return !st.isReplaceable() && !st.isOf(Blocks.RESPAWN_ANCHOR);
    }

    /**
     * Clicks that place a block at {@code spot} from a solid, non-anchor neighbour, nearest face first.
     * With {@code onlyVisible} faces that point away from your eyes are left out.
     */
    private static List<BlockHitResult> supports(MinecraftClient mc, ClientPlayerEntity player, BlockPos spot,
                                                 boolean onlyVisible) {
        List<BlockHitResult> out = new ArrayList<>();
        if (!free(mc, player, spot)) return out;
        Vec3d eye = player.getEyePos();
        for (Direction d : Direction.values()) {
            BlockPos n = spot.offset(d);
            if (!solid(mc, n)) continue;
            Direction face = d.getOpposite();
            Vec3d normal = Vec3d.of(face.getVector());
            Vec3d at = Vec3d.ofCenter(n).add(normal.multiply(0.5));
            if (onlyVisible && eye.subtract(at).dotProduct(normal) <= 0.0) continue;
            out.add(new BlockHitResult(at, face, n, false));
        }
        out.sort(Comparator.comparingDouble(h -> h.getPos().squaredDistanceTo(eye)));
        return out;
    }

    private void abort(String why) {
        dbg("stopped: " + why);
        finish();
    }

    /** Puts the slot (and, in Snap, the view) back and clears the sequence. Safe to call at any time. */
    private void finish() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player != null) {
            if (previousSlot >= 0) PlayerActions.selectSlot(mc.player, previousSlot);
            if (rotated && snap() && restoreView.get()) {
                mc.player.setYaw(savedYaw);
                mc.player.setPitch(savedPitch);
            }
        }
        reset();
    }

    private void reset() {
        steps.clear();
        index = 0;
        support = null;
        anchorPos = null;
        previousSlot = -1;
        waitStarted = 0L;
        aimFails = 0;
        rotated = false;
    }
}
