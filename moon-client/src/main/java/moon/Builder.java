package moon;

import net.minecraft.block.*;
import net.minecraft.block.enums.SlabType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.state.property.Properties;
import net.minecraft.state.property.Property;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.*;

/** Picks a block, walks or flies to a good spot, eases the camera over and clicks. */
public final class Builder {
    private enum Phase { PICK, MOVE, AIM }

    private record Plan(BlockPos target, BlockState wanted, PathFinder.Node stand, BlockPos against,
                        Direction side, Vec3d point) {}

    private static final Set<String> IMPORTANT = Set.of("facing", "axis", "half", "type", "face", "rotation", "hinge");

    private final MinecraftClient mc = MinecraftClient.getInstance();
    public final Humanizer human = new Humanizer();

    public Schematic schematic;
    public BlockPos origin;
    public boolean running;
    public String status = "Choose a schematic";

    private final Map<BlockPos, BlockState> pending = new HashMap<>();
    private final Map<BlockPos, Integer> cooldown = new HashMap<>();
    private final Map<BlockPos, Integer> failures = new HashMap<>();
    private Phase phase = Phase.PICK;
    private Plan plan;
    private List<PathFinder.Node> path = new ArrayList<>();
    private BlockPos last;
    private Item lastItem;
    private int ticks, wait, phaseTicks, stuckTicks, nextHotbar;
    private Vec3d stuckAt = Vec3d.ZERO;
    private int total;

    // ---------- controls ----------

    public void load(Schematic loaded) {
        stop();
        schematic = loaded;
        total = loaded.blocks.size();
        setOriginHere();
        status = "Loaded " + total + " blocks";
    }

    /** Puts the schematic two blocks in front of the player. */
    public void setOriginHere() {
        if (mc.player == null || schematic == null) return;
        stop();
        Direction facing = mc.player.getHorizontalFacing();
        int width = 0, depth = 0;
        for (BlockPos p : schematic.blocks.keySet()) {
            width = Math.max(width, p.getX() + 1);
            depth = Math.max(depth, p.getZ() + 1);
        }
        BlockPos base = mc.player.getBlockPos();
        origin = switch (facing) {
            case NORTH -> base.add(-width / 2, 0, -depth - 2);
            case SOUTH -> base.add(-width / 2, 0, 3);
            case WEST -> base.add(-width - 2, 0, -depth / 2);
            default -> base.add(3, 0, -depth / 2);
        };
        rebuildPending();
        status = "Build site set in front of you";
    }

    public void toggle() {
        if (running) { stop(); status = "Paused"; return; }
        if (schematic == null || origin == null) { status = "Load a schematic first"; return; }
        if (!mc.isIntegratedServerRunning()) { status = "Singleplayer worlds only"; return; }
        rebuildPending();
        cooldown.clear();
        failures.clear();
        human.reset();
        phase = Phase.PICK;
        running = true;
        status = "Building";
    }

    public void stop() {
        running = false;
        plan = null;
        releaseKeys();
    }

    public float progress() {
        return total == 0 ? 0 : 1f - pending.size() / (float) total;
    }

    /** Items needed for everything in the schematic, biggest first. */
    public List<Map.Entry<Item, Integer>> materials() {
        Map<Item, Integer> counts = new HashMap<>();
        if (schematic != null) {
            for (BlockState state : schematic.blocks.values()) {
                if (secondaryHalf(state)) continue;
                Item item = state.getBlock().asItem();
                if (item == Items.AIR) continue;
                int amount = isDoubleSlab(state) ? 2 : 1;
                counts.merge(item, amount, Integer::sum);
            }
        }
        List<Map.Entry<Item, Integer>> list = new ArrayList<>(counts.entrySet());
        list.sort((a, b) -> b.getValue() - a.getValue());
        return list;
    }

    public void giveCreativeBlocks() {
        ClientPlayerEntity player = mc.player;
        if (player == null || schematic == null) return;
        if (!mc.isIntegratedServerRunning() || !player.getAbilities().creativeMode) {
            status = "Needs a singleplayer creative world";
            return;
        }
        int added = 0, missing = 0;
        for (Map.Entry<Item, Integer> entry : materials()) {
            if (findSlot(entry.getKey()) >= 0) continue;
            int empty = -1;
            for (int i = 0; i < 36; i++) {
                if (player.getInventory().getStack(i).isEmpty()) { empty = i; break; }
            }
            if (empty < 0) { missing++; continue; }
            give(entry.getKey(), empty);
            added++;
        }
        status = "Added " + added + " block types" + (missing > 0 ? ", " + missing + " did not fit" : "");
    }

    // ---------- tick ----------

    public void tick() {
        ClientPlayerEntity player = mc.player;
        if (player == null || mc.world == null) { if (running) stop(); return; }
        ticks++;
        if (schematic != null && origin != null && ticks % 5 == 0) preview();
        if (!running) return;
        if (!mc.isIntegratedServerRunning()) { stop(); return; }
        if (mc.currentScreen != null) { releaseKeys(); return; }
        if (wait > 0 && phase == Phase.PICK) { wait--; releaseKeys(); return; }

        switch (phase) {
            case PICK -> pick(player);
            case MOVE -> move(player);
            case AIM -> aim(player);
        }
    }

    private void pick(ClientPlayerEntity player) {
        releaseKeys();
        pending.entrySet().removeIf(e -> matches(mc.world.getBlockState(e.getKey()), e.getValue()));
        if (pending.isEmpty()) { stop(); status = "Finished"; return; }

        List<BlockPos> candidates = new ArrayList<>();
        for (BlockPos pos : pending.keySet()) {
            if (cooldown.getOrDefault(pos, 0) > ticks || failures.getOrDefault(pos, 0) >= 4) continue;
            BlockState there = mc.world.getBlockState(pos);
            boolean halfSlab = isDoubleSlab(pending.get(pos)) && there.isOf(pending.get(pos).getBlock());
            if (!there.isReplaceable() && !halfSlab) continue;
            if (hasSupport(pos)) candidates.add(pos);
        }
        if (candidates.isEmpty()) {
            if (cooldown.values().stream().anyMatch(t -> t > ticks)) { status = "Looking for another angle"; return; }
            stop();
            status = pending.size() + " blocks left that I can't reach";
            return;
        }
        BlockPos from = last != null ? last : player.getBlockPos();
        // Lowest layer first, then stay close to the last block and keep the same material.
        candidates.sort(Comparator.comparingDouble((BlockPos p) ->
                p.getY() * 1000.0 + Math.sqrt(p.getSquaredDistance(from))
                        + (pending.get(p).getBlock().asItem() == lastItem ? 0 : 2.5)));

        int tried = 0;
        for (BlockPos target : candidates) {
            if (tried++ >= 6) break;
            Plan found = plan(player, target, pending.get(target));
            if (found != null) {
                plan = found;
                List<PathFinder.Node> route = route(player, found.stand);
                if (route != null) {
                    path = route;
                    phase = path.isEmpty() ? Phase.AIM : Phase.MOVE;
                    phaseTicks = 0;
                    stuckTicks = 0;
                    if (phase == Phase.AIM) startDelay();
                    status = "Building, " + pending.size() + " to go";
                    return;
                }
            }
            fail(target);
        }
    }

    private void move(ClientPlayerEntity player) {
        if (path.isEmpty()) {
            releaseKeys();
            phase = Phase.AIM;
            phaseTicks = 0;
            startDelay();
            return;
        }
        boolean fly = player.getAbilities().creativeMode;
        if (fly && !player.getAbilities().flying) {
            player.getAbilities().flying = true;
            player.sendAbilitiesUpdate();
        }
        PathFinder.Node next = path.get(0);
        double dx = next.x() + 0.5 - player.getX();
        double dy = next.y() - player.getY();
        double dz = next.z() + 0.5 - player.getZ();
        double flat = Math.sqrt(dx * dx + dz * dz);
        double reach = path.size() == 1 ? 0.3 : 0.6;
        if (flat < reach && Math.abs(dy) < 0.55) { path.remove(0); return; }

        float heading = (float) Math.toDegrees(Math.atan2(-dx, dz));
        // Far away: look where you are going. Close by: keep watching the build and strafe.
        if (path.size() > 4) look(player, heading, 18f);
        else lookAt(player, plan.point);

        float diff = Humanizer.wrap(heading - player.getYaw());
        double speed = player.getVelocity().horizontalLength();
        boolean go = flat > (path.size() == 1 ? 0.15 + speed * 3 : 0.15);
        mc.options.forwardKey.setPressed(go && Math.abs(diff) < 67.5f);
        mc.options.backKey.setPressed(go && Math.abs(diff) > 112.5f);
        mc.options.rightKey.setPressed(go && diff > 22.5f && diff < 157.5f);
        mc.options.leftKey.setPressed(go && diff < -22.5f && diff > -157.5f);
        mc.options.jumpKey.setPressed(fly ? dy > 0.35 : (dy > 0.5 && flat < 1.3 && player.isOnGround()));
        mc.options.sneakKey.setPressed(fly && dy < -0.35);

        if (++phaseTicks % 30 == 0) {
            Vec3d now = new Vec3d(player.getX(), player.getY(), player.getZ());
            if (now.distanceTo(stuckAt) < 0.5 && ++stuckTicks >= 2) abandon();
            stuckAt = now;
        }
        if (phaseTicks > 400) abandon();
    }

    private void aim(ClientPlayerEntity player) {
        releaseKeys();
        Item item = plan.wanted.getBlock().asItem();
        BlockState there = mc.world.getBlockState(plan.target);
        if (matches(there, plan.wanted)) { done(); return; }
        if (!hold(player, item)) {
            stop();
            status = "Out of " + new ItemStack(item).getName().getString();
            return;
        }
        boolean sneak = needsSneak(mc.world.getBlockState(plan.against));
        mc.options.sneakKey.setPressed(sneak);
        lookAt(player, plan.point);
        phaseTicks++;
        if (wait > 0) { wait--; return; }
        if (sneak && phaseTicks < 4) return;

        HitResult hit = player.raycast(player.getBlockInteractionRange(), 1.0f, false);
        if (hit instanceof BlockHitResult block && block.getType() == HitResult.Type.BLOCK
                && block.getBlockPos().equals(plan.against) && block.getSide() == plan.side
                && accepts(player, plan.wanted, block)) {
            mc.interactionManager.interactBlock(player, Hand.MAIN_HAND, block);
            player.swingHand(Hand.MAIN_HAND);
            lastItem = item;
            done();
        } else if (phaseTicks > 60) {
            abandon();
        }
    }

    private void done() {
        last = plan.target;
        // Give the world a moment to update; anything that did not place gets picked again.
        cooldown.put(plan.target, ticks + 6);
        failures.merge(plan.target, 1, Integer::sum); // stops endless retries if the world refuses it
        plan = null;
        phase = Phase.PICK;
        wait = 1;
    }

    private void abandon() {
        releaseKeys();
        if (plan != null) fail(plan.target);
        plan = null;
        phase = Phase.PICK;
    }

    private void fail(BlockPos pos) {
        failures.merge(pos, 1, Integer::sum);
        cooldown.put(pos, ticks + 100);
    }

    private void startDelay() {
        boolean switched = lastItem != null && plan.wanted.getBlock().asItem() != lastItem;
        boolean fiddly = plan.wanted.getEntries().keySet().stream().anyMatch(p -> IMPORTANT.contains(p.getName()));
        boolean newLayer = last != null && plan.target.getY() > last.getY();
        wait = human.delay(switched, fiddly, newLayer);
    }

    // ---------- planning ----------

    private boolean hasSupport(BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockState state = mc.world.getBlockState(pos.offset(d));
            if (!state.isAir() && !state.isReplaceable()) return true;
        }
        return !mc.world.getBlockState(pos).isReplaceable();
    }

    private Plan plan(ClientPlayerEntity player, BlockPos target, BlockState wanted) {
        boolean fly = player.getAbilities().creativeMode;
        PathFinder.Grid grid = grid();
        List<PathFinder.Node> stands = new ArrayList<>();
        BlockPos here = player.getBlockPos();
        stands.add(new PathFinder.Node(here.getX(), here.getY(), here.getZ()));
        for (int x = -4; x <= 4; x++) {
            for (int z = -4; z <= 4; z++) {
                for (int y = -3; y <= 2; y++) {
                    PathFinder.Node n = new PathFinder.Node(target.getX() + x, target.getY() + y, target.getZ() + z);
                    if (PathFinder.standable(grid, n, fly)) stands.add(n);
                }
            }
        }
        // Prefer not moving, then short walks, at a comfortable two to three blocks away.
        stands.subList(1, stands.size()).sort(Comparator.comparingDouble(n -> {
            double moved = Math.sqrt(here.getSquaredDistance(n.x(), n.y(), n.z()));
            double away = Math.sqrt(target.getSquaredDistance(n.x(), n.y(), n.z()));
            return moved + Math.abs(away - 2.6) * 2;
        }));

        int checked = 0;
        for (PathFinder.Node n : stands) {
            if (checked++ > 60) break;
            if (!PathFinder.standable(grid, n, fly)) continue;
            // Never stand inside the block we want to place.
            if (n.x() == target.getX() && n.z() == target.getZ()
                    && (n.y() == target.getY() || n.y() + 1 == target.getY())) continue;
            boolean current = checked == 1;
            if (current && player.getBoundingBox().intersects(new Box(target))) continue;
            // Staying put uses the real eye position, otherwise the middle of the new spot.
            Vec3d eye = current ? player.getEyePos() : new Vec3d(n.x() + 0.5, n.y() + 1.62, n.z() + 0.5);
            Plan p = faceFrom(player, target, wanted, n, eye);
            if (p != null) return p;
        }
        return null;
    }

    private Plan faceFrom(ClientPlayerEntity player, BlockPos target, BlockState wanted,
                          PathFinder.Node stand, Vec3d eye) {
        boolean completingSlab = isDoubleSlab(wanted) && mc.world.getBlockState(target).isOf(wanted.getBlock());
        for (Direction toNeighbour : Direction.values()) {
            BlockPos against = completingSlab ? target : target.offset(toNeighbour);
            BlockState support = mc.world.getBlockState(against);
            if (support.isAir() || support.isReplaceable()) continue;
            Direction side = completingSlab ? toNeighbour : toNeighbour.getOpposite();
            for (int attempt = 0; attempt < 4; attempt++) {
                Vec3d point = facePoint(against, side, attempt);
                if (eye.distanceTo(point) > player.getBlockInteractionRange() - 0.4) continue;
                BlockHitResult ray = mc.world.raycast(new RaycastContext(eye, point.subtract(
                        side.getOffsetX() * 0.02, side.getOffsetY() * 0.02, side.getOffsetZ() * 0.02),
                        RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, player));
                if (ray.getType() != HitResult.Type.BLOCK || !ray.getBlockPos().equals(against)
                        || ray.getSide() != side) continue;

                float yaw = player.getYaw(), pitch = player.getPitch();
                float[] angles = angles(eye, point);
                player.setYaw(angles[0]);
                player.setPitch(angles[1]);
                boolean fits = accepts(player, wanted, ray);
                player.setYaw(yaw);
                player.setPitch(pitch);
                if (fits) return new Plan(target, wanted, stand, against, side, point);
            }
        }
        return null;
    }

    private Vec3d facePoint(BlockPos pos, Direction side, int attempt) {
        double u = human.spot(), v = human.spot();
        // Alternate upper and lower halves so stairs and slabs can get either one.
        if (side.getAxis().isHorizontal()) v = attempt % 2 == 0 ? 0.2 + v * 0.3 : 0.5 + v * 0.3;
        double x = pos.getX(), y = pos.getY(), z = pos.getZ();
        return switch (side) {
            case UP -> new Vec3d(x + u, y + 1, z + v);
            case DOWN -> new Vec3d(x + u, y, z + v);
            case NORTH -> new Vec3d(x + u, y + v, z);
            case SOUTH -> new Vec3d(x + u, y + v, z + 1);
            case WEST -> new Vec3d(x, y + v, z + u);
            case EAST -> new Vec3d(x + 1, y + v, z + u);
        };
    }

    /** Would clicking here, facing this way, produce the block the schematic wants? */
    private boolean accepts(ClientPlayerEntity player, BlockState wanted, BlockHitResult hit) {
        ItemStack stack = new ItemStack(wanted.getBlock().asItem());
        if (stack.isEmpty()) return false;
        ItemPlacementContext context = new ItemPlacementContext(player, Hand.MAIN_HAND, stack, hit);
        BlockState result = wanted.getBlock().getPlacementState(context);
        if (result == null) return false;
        BlockState there = mc.world.getBlockState(context.getBlockPos());
        if (isDoubleSlab(wanted)) {
            return there.isOf(wanted.getBlock()) ? isDoubleSlab(result) : result.isOf(wanted.getBlock());
        }
        return result.canPlaceAt(mc.world, context.getBlockPos()) && matches(result, wanted);
    }

    private static boolean matches(BlockState actual, BlockState wanted) {
        if (actual.getBlock() != wanted.getBlock()) return false;
        for (Property<?> property : wanted.getProperties()) {
            if (!IMPORTANT.contains(property.getName())) continue;
            // Door hinges and chest pairing are decided by the game.
            if (property.getName().equals("hinge") || property == Properties.CHEST_TYPE) continue;
            if (!actual.contains(property) || !actual.get(property).equals(wanted.get(property))) return false;
        }
        return true;
    }

    private static boolean isDoubleSlab(BlockState state) {
        return state.getBlock() instanceof SlabBlock && state.get(Properties.SLAB_TYPE) == SlabType.DOUBLE;
    }

    /** The top of a door or head of a bed appears by itself. */
    private static boolean secondaryHalf(BlockState state) {
        if (state.contains(Properties.DOUBLE_BLOCK_HALF)
                && state.get(Properties.DOUBLE_BLOCK_HALF).asString().equals("upper")) return true;
        return state.contains(Properties.BED_PART) && state.get(Properties.BED_PART).asString().equals("head");
    }

    private void rebuildPending() {
        pending.clear();
        for (Map.Entry<BlockPos, BlockState> e : schematic.blocks.entrySet()) {
            if (secondaryHalf(e.getValue()) || e.getValue().getBlock().asItem() == Items.AIR) continue;
            pending.put(origin.add(e.getKey()), e.getValue());
        }
        total = pending.size();
        last = null;
        lastItem = null;
    }

    private PathFinder.Grid grid() {
        return new PathFinder.Grid() {
            public boolean passable(int x, int y, int z) {
                BlockPos p = new BlockPos(x, y, z);
                BlockState s = mc.world.getBlockState(p);
                return s.getCollisionShape(mc.world, p).isEmpty() && !s.isOf(Blocks.LAVA) && !s.isOf(Blocks.FIRE);
            }

            public boolean solid(int x, int y, int z) {
                BlockPos p = new BlockPos(x, y, z);
                return !mc.world.getBlockState(p).getCollisionShape(mc.world, p).isEmpty();
            }
        };
    }

    private List<PathFinder.Node> route(ClientPlayerEntity player, PathFinder.Node goal) {
        BlockPos p = player.getBlockPos();
        return PathFinder.find(grid(), new PathFinder.Node(p.getX(), p.getY(), p.getZ()), goal,
                player.getAbilities().creativeMode, 6000);
    }

    // ---------- camera, inventory, keys ----------

    private static float[] angles(Vec3d eye, Vec3d point) {
        Vec3d d = point.subtract(eye);
        double flat = Math.sqrt(d.x * d.x + d.z * d.z);
        return new float[] {
                (float) Math.toDegrees(Math.atan2(-d.x, d.z)),
                (float) -Math.toDegrees(Math.atan2(d.y, flat))
        };
    }

    private void lookAt(ClientPlayerEntity player, Vec3d point) {
        float[] a = angles(player.getEyePos(), point);
        look(player, a[0], a[1]);
    }

    private void look(ClientPlayerEntity player, float yaw, float pitch) {
        float[] next = human.turn(player.getYaw(), player.getPitch(), yaw, pitch);
        player.setYaw(next[0]);
        player.setPitch(next[1]);
    }

    private int findSlot(Item item) {
        for (int i = 0; i < 36; i++) {
            if (mc.player.getInventory().getStack(i).isOf(item)) return i;
        }
        return -1;
    }

    private void give(Item item, int index) {
        ItemStack stack = new ItemStack(item, item.getMaxCount());
        mc.player.getInventory().setStack(index, stack);
        mc.interactionManager.clickCreativeStack(stack, index < 9 ? 36 + index : index);
    }

    private boolean hold(ClientPlayerEntity player, Item item) {
        int slot = findSlot(item);
        if (slot < 0) {
            if (!player.getAbilities().creativeMode) return false;
            slot = nextHotbar;
            nextHotbar = (nextHotbar + 1) % 9;
            give(item, slot);
        } else if (slot >= 9) {
            int hotbar = nextHotbar;
            nextHotbar = (nextHotbar + 1) % 9;
            mc.interactionManager.clickSlot(player.playerScreenHandler.syncId, slot, hotbar, SlotActionType.SWAP, player);
            slot = hotbar;
        }
        if (player.getInventory().getSelectedSlot() != slot) player.getInventory().setSelectedSlot(slot);
        return true;
    }

    private static boolean needsSneak(BlockState state) {
        Block b = state.getBlock();
        return state.hasBlockEntity() || b instanceof DoorBlock || b instanceof TrapdoorBlock
                || b instanceof FenceGateBlock || b instanceof ButtonBlock || b instanceof LeverBlock
                || b == Blocks.CRAFTING_TABLE || b instanceof AnvilBlock;
    }

    private void releaseKeys() {
        if (mc.options == null) return;
        mc.options.forwardKey.setPressed(false);
        mc.options.backKey.setPressed(false);
        mc.options.leftKey.setPressed(false);
        mc.options.rightKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
        mc.options.sneakKey.setPressed(false);
    }

    /** Sparkles on the next blocks to be placed. */
    private void preview() {
        pending.keySet().stream()
                .filter(p -> mc.world.getBlockState(p).isReplaceable())
                .sorted(Comparator.comparingDouble(p -> p.getY() * 1000.0 + p.getSquaredDistance(mc.player.getBlockPos())))
                .limit(24)
                .forEach(p -> mc.world.addParticleClient(ParticleTypes.END_ROD,
                        p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5, 0, 0, 0));
    }
}
