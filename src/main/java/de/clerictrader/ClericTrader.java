package de.clerictrader;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.MerchantScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

public class ClericTrader implements ClientModInitializer {
    private static final String[][] OPTIONS = {
            {"flesh", "Rotten Flesh verkaufen"}, {"glow", "Glowstone kaufen"}, {"xp", "XP-Flaschen kaufen"},
            {"chests", "Aus Kisten nachfuellen"}, {"shulkers", "Shulker benutzen"},
            {"craft", "Emerald-Bloecke umcraften"}, {"deposit", "Glowstone/XP einlagern"}};

    private final Properties config = new Properties();
    private final Deque<BooleanSupplier> jobs = new ArrayDeque<>();
    private final Set<Integer> done = new HashSet<>();
    private final Set<Integer> waiting = new HashSet<>();
    private final Set<BlockPos> visited = new HashSet<>();
    private final Set<String> usedShulkers = new HashSet<>();
    private boolean running, progress, deposit;
    private int wait, jobTicks;
    private Minecraft mc;
    private LocalPlayer player;

    @Override
    public void onInitializeClient() {
        load();
        KeyMapping key = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.clerictrader.toggle",
                InputConstants.KEY_J,
                KeyMapping.Category.register(Identifier.fromNamespaceAndPath("clerictrader", "main"))));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            mc = client;
            player = client.player;
            while (key.consumeClick()) {
                if (running) stop("Gestoppt");
                else client.gui.setScreen(new Menu());
            }
            if (running) tick();
        });
    }

    // ---------- Menue und Einstellungen ----------

    private class Menu extends Screen {
        Menu() { super(Component.literal("Cleric Trader")); }

        @Override
        protected void init() {
            int x = width / 2 - 110, y = height / 2 - 96;
            for (String[] o : OPTIONS) {
                addRenderableWidget(Button.builder(label(o), b -> {
                    config.setProperty(o[0], String.valueOf(!on(o[0])));
                    b.setMessage(label(o));
                    save();
                }).bounds(x, y, 220, 20).build());
                y += 22;
            }
            addRenderableWidget(Button.builder(Component.literal("START"), b -> {
                onClose();
                start();
            }).bounds(x, y + 8, 220, 20).build());
        }

        private Component label(String[] o) {
            return Component.literal(o[1] + ": " + (on(o[0]) ? "AN" : "AUS"));
        }

        @Override
        public boolean isPauseScreen() { return false; }
    }

    private boolean on(String name) { return Boolean.parseBoolean(config.getProperty(name, "true")); }

    private Path file() { return FabricLoader.getInstance().getConfigDir().resolve("clerictrader.properties"); }

    private void load() {
        try (Reader r = Files.newBufferedReader(file())) { config.load(r); } catch (Exception ignored) { }
    }

    private void save() {
        try (Writer w = Files.newBufferedWriter(file())) { config.store(w, null); } catch (Exception ignored) { }
    }

    // ---------- Ablauf ----------

    private void start() {
        jobs.clear();
        done.clear();
        waiting.clear();
        visited.clear();
        usedShulkers.clear();
        progress = false;
        wait = 5;
        running = true;
        say("Gestartet (J = Stopp)");
    }

    private void stop(String message) {
        running = false;
        jobs.clear();
        releaseKeys();
        say(message);
    }

    private void tick() {
        if (player == null || mc.level == null || !player.isAlive()) { running = false; jobs.clear(); return; }
        if (wait > 0) { wait--; return; }
        if (jobs.isEmpty()) { choose(); return; }
        if (++jobTicks > 400) { stop("Abgebrochen: haengt fest"); return; }
        // erst herausnehmen, damit ein Schritt neue Schritte davor einfuegen kann
        BooleanSupplier job = jobs.poll();
        if (job.getAsBoolean()) jobTicks = 0;
        else if (running) jobs.addFirst(job);
    }

    // Fuegt Schritte VOR den restlichen ein
    private void first(BooleanSupplier... steps) {
        for (int i = steps.length - 1; i >= 0; i--) jobs.addFirst(steps[i]);
    }

    private BooleanSupplier once(Runnable r) { return () -> { r.run(); return true; }; }

    private BooleanSupplier pause(int ticks) { return once(() -> wait = ticks); }

    private void later(BooleanSupplier... steps) {
        jobs.addAll(Arrays.asList(steps));
        jobTicks = 0;
    }

    private void choose() {
        if (mc.gui.screen() != null) return;
        int emeralds = count(Items.EMERALD);
        boolean full = free() <= 1;

        if (emeralds == 0 && on("craft") && count(Items.EMERALD_BLOCK) > 0 && !full) {
            craft();
            return;
        }
        boolean needFlesh = on("flesh") && count(Items.ROTTEN_FLESH) < 64;
        boolean needEmeralds = emeralds == 0;
        boolean unload = on("deposit") && (emeralds == 0 || full) && goods() > 0;

        if (on("chests") && (needFlesh || needEmeralds || unload)) {
            if (containers().stream().allMatch(visited::contains) && progress) {
                visited.clear();
                usedShulkers.clear();
                progress = false;
            }
            for (BlockPos pos : containers()) {
                if (visited.contains(pos)) continue;
                List<BlockPos> path = findPath(eye -> visibleBlock(eye, pos) != null);
                visited.add(pos);
                if (path == null) continue;
                deposit = unload;
                later(walk(path, eye -> visibleBlock(eye, pos) != null, () -> { }), open(pos), once(() -> transfer(pos)));
                return;
            }
        }
        if (full) { stop("Inventar voll"); return; }

        List<Villager> clerics = mc.level.getEntitiesOfClass(Villager.class, player.getBoundingBox().inflate(32),
                v -> v.isAlive() && !v.isBaby() && !done.contains(v.getId()) && !waiting.contains(v.getId())
                        && v.getVillagerData().profession().is(VillagerProfession.CLERIC));
        clerics.sort(Comparator.comparingDouble(v -> v.distanceToSqr(player)));
        for (Villager v : clerics) {
            Function<Vec3, Boolean> goal = eye -> visiblePoint(eye, v) != null;
            List<BlockPos> path = findPath(goal);
            if (path == null) continue;
            trade(v, path, goal);
            return;
        }
        stop("Fertig: nichts mehr zu tun");
    }

    // ---------- Handeln ----------

    private void trade(Villager v, List<BlockPos> path, Function<Vec3, Boolean> goal) {
        int[] clicks = {0};
        int[] selected = {-1};
        later(walk(path, goal, () -> done.add(v.getId())), once(() -> {
            Vec3 point = visiblePoint(player.getEyePosition(), v);
            if (point == null) return;
            player.lookAt(EntityAnchorArgument.Anchor.EYES, point);
            mc.gameMode.interact(player, v, new EntityHitResult(v, point), InteractionHand.MAIN_HAND);
        }), pause(10), () -> {
            if (!(mc.gui.screen() instanceof MerchantScreen screen)) { done.add(v.getId()); return true; }
            MerchantMenu menu = screen.getMenu();
            if (menu.getOffers().isEmpty()) return false;
            if (selected[0] >= 0) {
                if (!menu.getSlot(2).getItem().isEmpty()) click(menu, 2, 0, ContainerInput.QUICK_MOVE);
                selected[0] = -1;
                jobTicks = 0;
                wait = 8;
                return false;
            }
            boolean missing = false;
            for (int i = 0; i < menu.getOffers().size() && clicks[0] < 30 && free() > 0; i++) {
                MerchantOffer offer = menu.getOffers().get(i);
                Item cost = offer.getCostA().getItem();
                Item result = offer.getResult().getItem();
                boolean wanted = (on("flesh") && cost == Items.ROTTEN_FLESH && result == Items.EMERALD)
                        || (cost == Items.EMERALD && on("glow") && result == Items.GLOWSTONE)
                        || (cost == Items.EMERALD && on("xp") && result == Items.EXPERIENCE_BOTTLE);
                if (!wanted || offer.isOutOfStock() || !offer.getCostB().isEmpty()) continue;
                int have = count(cost);
                for (int s = 0; s < 2; s++) {
                    if (menu.getSlot(s).getItem().is(cost)) have += menu.getSlot(s).getItem().getCount();
                }
                if (have < offer.getCostA().getCount()) { missing = true; continue; }
                int index = i;
                clicks[0]++;
                progress = true;
                menu.setSelectionHint(index);
                menu.tryMoveItems(index);
                mc.getConnection().send(new ServerboundSelectTradePacket(index));
                selected[0] = index;
                wait = 8;
                return false;
            }
            player.closeContainer();
            (missing || free() == 0 ? waiting : done).add(v.getId());
            wait = 8;
            return true;
        });
    }

    // ---------- Kisten und Shulker ----------

    private BooleanSupplier open(BlockPos pos) {
        boolean[] sent = {false};
        return () -> {
            if (mc.gui.screen() instanceof AbstractContainerScreen<?>) { wait = 8; return true; }
            if (!sent[0]) {
                BlockHitResult hit = visibleBlock(player.getEyePosition(), pos);
                if (hit == null) { stop("Kiste nicht erreichbar"); return false; }
                player.lookAt(EntityAnchorArgument.Anchor.EYES, hit.getLocation());
                mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
                sent[0] = true;
            }
            if (jobTicks > 60) { stop("Kiste geht nicht auf"); }
            return false;
        };
    }

    // Ein Klick pro Durchgang; true = nichts mehr zu tun
    private boolean moveOne(AbstractContainerMenu menu) {
        Set<Item> inside = new HashSet<>();
        for (Slot s : menu.slots) if (s.container != player.getInventory()) inside.add(s.getItem().getItem());
        for (Slot s : menu.slots) {
            ItemStack stack = s.getItem();
            if (stack.isEmpty()) continue;
            boolean mine = s.container == player.getInventory();
            boolean goods = stack.is(Items.GLOWSTONE) || stack.is(Items.EXPERIENCE_BOTTLE);
            boolean put = mine && deposit && goods && inside.contains(stack.getItem())
                    && menu.slots.stream().anyMatch(t -> t.container != player.getInventory()
                    && (t.getItem().isEmpty() || (ItemStack.isSameItemSameComponents(t.getItem(), stack)
                    && t.getItem().getCount() < stack.getMaxStackSize())));
            boolean take = !mine && free() > 6 && (
                    (on("flesh") && stack.is(Items.ROTTEN_FLESH) && count(Items.ROTTEN_FLESH) < 640)
                    || (stack.is(Items.EMERALD) && count(Items.EMERALD) < 576)
                    || (on("craft") && stack.is(Items.EMERALD_BLOCK) && count(Items.EMERALD) == 0
                    && count(Items.EMERALD_BLOCK) < 64));
            if (put || take) {
                if (take) waiting.clear();
                click(menu, s.index, 0, ContainerInput.QUICK_MOVE);
                wait = 4;
                return false;
            }
        }
        return true;
    }

    private void transfer(BlockPos chest) {
        first(() -> {
            if (!(mc.gui.screen() instanceof AbstractContainerScreen<?> screen)) return true;
            AbstractContainerMenu menu = screen.getMenu();
            if (!moveOne(menu)) return false;
            boolean need = (on("flesh") && count(Items.ROTTEN_FLESH) < 64) || count(Items.EMERALD) == 0;
            if (on("shulkers") && need && free() > 7) {
                for (Slot s : menu.slots) {
                    if (s.container == player.getInventory() || !isShulker(s.getItem())) continue;
                    if (usedShulkers.add(chest + ":" + s.index)) {
                        useShulker(chest, menu, s.index);
                        return true;
                    }
                }
            }
            player.closeContainer();
            wait = 8;
            return true;
        });
    }

    private void useShulker(BlockPos chest, AbstractContainerMenu menu, int chestSlot) {
        BlockPos spot = placeSpot();
        if (spot == null) { player.closeContainer(); return; }
        int hotbar = -1;
        for (int i = 0; i < 9; i++) if (player.getInventory().getItem(i).isEmpty()) { hotbar = i; break; }
        if (hotbar < 0) { player.closeContainer(); say("Kein freier Hotbar-Platz fuer Shulker"); return; }
        int bar = hotbar;
        Set<Integer> before = new HashSet<>();
        int[] back = {-1};

        click(menu, chestSlot, bar, ContainerInput.SWAP);
        first(pause(8),
                once(() -> player.closeContainer()), pause(8),
                once(() -> {
                    player.getInventory().setSelectedSlot(bar);
                    Vec3 top = new Vec3(spot.getX() + 0.5, spot.getY(), spot.getZ() + 0.5);
                    player.lookAt(EntityAnchorArgument.Anchor.EYES, top);
                    mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND,
                            new BlockHitResult(top, Direction.UP, spot.below(), false));
                }), pause(10),
                () -> {
                    if (!(mc.level.getBlockState(spot).getBlock() instanceof ShulkerBoxBlock)) {
                        stop("Shulker liess sich nicht platzieren");
                        return false;
                    }
                    return true;
                },
                open(spot),
                () -> !(mc.gui.screen() instanceof AbstractContainerScreen<?> s) || moveOne(s.getMenu()),
                once(() -> player.closeContainer()), pause(12),
                once(() -> {
                    for (int i = 0; i < 36; i++) if (isShulker(player.getInventory().getItem(i))) before.add(i);
                    mc.gameMode.startDestroyBlock(spot, Direction.UP);
                }),
                () -> {
                    if (mc.level.getBlockState(spot).isAir()) return true;
                    mc.gameMode.continueDestroyBlock(spot, Direction.UP);
                    player.swing(InteractionHand.MAIN_HAND);
                    return false;
                },
                () -> {
                    // warten, bis die Shulker wieder eingesammelt ist
                    for (int i = 0; i < 36; i++) {
                        if (isShulker(player.getInventory().getItem(i)) && !before.contains(i)) {
                            back[0] = i;
                            return true;
                        }
                    }
                    if (jobTicks > 100) stop("Shulker nicht eingesammelt, bitte bei dir aufheben");
                    return false;
                },
                open(chest),
                once(() -> {
                    if (!(mc.gui.screen() instanceof AbstractContainerScreen<?> s)) return;
                    for (Slot slot : s.getMenu().slots) {
                        if (slot.container == player.getInventory() && slot.getContainerSlot() == back[0]) {
                            click(s.getMenu(), slot.index, 0, ContainerInput.PICKUP);
                            click(s.getMenu(), chestSlot, 0, ContainerInput.PICKUP);
                            break;
                        }
                    }
                }), pause(8),
                once(() -> transfer(chest)));
    }

    private BlockPos placeSpot() {
        BlockPos here = player.blockPosition();
        for (Direction d : Direction.Plane.HORIZONTAL) {
            BlockPos p = here.relative(d);
            if (mc.level.getBlockState(p).isAir() && mc.level.getBlockState(p.above()).isAir()
                    && height(p.below()) == 1.0) return p;
        }
        return null;
    }

    private void craft() {
        int slot = -1;
        for (int i = 0; i < 36; i++) {
            if (player.getInventory().getItem(i).is(Items.EMERALD_BLOCK)) { slot = i; break; }
        }
        int menuSlot = slot < 9 ? slot + 36 : slot;
        AbstractContainerMenu inv = player.inventoryMenu;
        later(once(() -> {
            click(inv, menuSlot, 0, ContainerInput.PICKUP);
            click(inv, 1, 0, ContainerInput.PICKUP);
        }), pause(10),
                once(() -> click(inv, 0, 0, ContainerInput.QUICK_MOVE)), pause(10),
                once(() -> click(inv, 1, 0, ContainerInput.QUICK_MOVE)), pause(5));
    }

    // ---------- Laufen ----------

    private BooleanSupplier walk(List<BlockPos> path, Function<Vec3, Boolean> goal, Runnable failed) {
        int[] step = {0};
        return () -> {
            if (goal.apply(player.getEyePosition()) && player.onGround()) { releaseKeys(); return true; }
            if (step[0] >= path.size() || jobTicks > 300) {
                releaseKeys();
                jobs.clear();
                failed.run();
                return true;
            }
            BlockPos node = path.get(step[0]);
            double dx = node.getX() + 0.5 - player.getX();
            double dz = node.getZ() + 0.5 - player.getZ();
            if (dx * dx + dz * dz < 0.09 && Math.abs(node.getY() - player.getY()) < 0.8) {
                step[0]++;
                return false;
            }
            player.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
            mc.options.keyUp.setDown(true);
            mc.options.keyJump.setDown(node.getY() > player.getY() + 0.6 && player.onGround());
            return false;
        };
    }

    private List<BlockPos> findPath(Function<Vec3, Boolean> goal) {
        BlockPos start = BlockPos.containing(player.getX(), player.getY() + 0.01, player.getZ());
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        Map<BlockPos, BlockPos> from = new HashMap<>();
        queue.add(start);
        from.put(start, start);
        while (!queue.isEmpty() && from.size() < 6000) {
            BlockPos pos = queue.poll();
            if (goal.apply(new Vec3(pos.getX() + 0.5, pos.getY() + player.getEyeHeight(), pos.getZ() + 0.5))) {
                List<BlockPos> result = new ArrayList<>();
                for (BlockPos p = pos; !p.equals(start); p = from.get(p)) result.add(p);
                result.add(start);
                Collections.reverse(result);
                return result;
            }
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                for (int dy = 1; dy >= -2; dy--) {
                    BlockPos side = pos.relative(dir);
                    BlockPos next = side.above(dy);
                    if (from.containsKey(next) || next.distSqr(start) > 1600) continue;
                    if (dy == 1 && !passable(pos.above(2))) continue;
                    if (dy < 0 && !(passable(side) && passable(side.above()))) continue;
                    if (!standable(next)) continue;
                    from.put(next, pos);
                    queue.add(next);
                }
            }
        }
        return null;
    }

    private double height(BlockPos pos) {
        var shape = mc.level.getBlockState(pos).getCollisionShape(mc.level, pos);
        return shape.isEmpty() ? 0 : shape.max(Direction.Axis.Y);
    }

    private boolean passable(BlockPos pos) {
        BlockState state = mc.level.getBlockState(pos);
        return !(state.getBlock() instanceof TrapDoorBlock) && state.getFluidState().isEmpty() && height(pos) == 0;
    }

    private boolean standable(BlockPos pos) {
        if (mc.level.getBlockState(pos).getBlock() instanceof TrapDoorBlock
                || mc.level.getBlockState(pos.below()).getBlock() instanceof TrapDoorBlock
                || !mc.level.getBlockState(pos).getFluidState().isEmpty()) return false;
        double feet = height(pos);
        if (feet > 0.5 || !passable(pos.above())) return false;
        if (feet > 0.2 && !passable(pos.above(2))) return false;
        double floor = height(pos.below());
        return feet > 0 || (floor > 0.5 && floor <= 1.0);
    }

    // ---------- Helfer ----------

    private Vec3 visiblePoint(Vec3 eye, Villager v) {
        double reach = player.entityInteractionRange() - 0.3;
        for (Vec3 point : new Vec3[] {v.getEyePosition(), v.getBoundingBox().getCenter()}) {
            if (eye.distanceToSqr(point) <= reach * reach && mc.level.clip(new ClipContext(eye, point,
                    ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player)).getType() == HitResult.Type.MISS) {
                return point;
            }
        }
        return null;
    }

    private BlockHitResult visibleBlock(Vec3 eye, BlockPos pos) {
        Vec3 center = Vec3.atCenterOf(pos);
        double reach = player.blockInteractionRange() - 0.3;
        if (eye.distanceToSqr(center) > reach * reach) return null;
        BlockHitResult hit = mc.level.clip(new ClipContext(eye, center, ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE, player));
        return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos) ? hit : null;
    }

    private List<BlockPos> containers() {
        List<BlockPos> result = new ArrayList<>();
        BlockPos here = player.blockPosition();
        for (BlockPos p : BlockPos.betweenClosed(here.offset(-16, -4, -16), here.offset(16, 4, 16))) {
            Block b = mc.level.getBlockState(p).getBlock();
            if (b instanceof ChestBlock || b instanceof BarrelBlock || b instanceof ShulkerBoxBlock) {
                result.add(p.immutable());
            }
        }
        result.sort(Comparator.comparingDouble(p -> p.distSqr(here)));
        return result;
    }

    private static boolean isShulker(ItemStack stack) {
        return Block.byItem(stack.getItem()) instanceof ShulkerBoxBlock;
    }

    private void click(AbstractContainerMenu menu, int slot, int button, ContainerInput type) {
        mc.gameMode.handleContainerInput(menu.containerId, slot, button, type, player);
    }

    private int count(Item item) { return player.getInventory().countItem(item); }

    private int goods() { return count(Items.GLOWSTONE) + count(Items.EXPERIENCE_BOTTLE); }

    private int free() {
        int n = 0;
        for (int i = 0; i < 36; i++) if (player.getInventory().getItem(i).isEmpty()) n++;
        return n;
    }

    private void releaseKeys() {
        mc.options.keyUp.setDown(false);
        mc.options.keyJump.setDown(false);
    }

    private void say(String message) {
        if (player != null) player.sendOverlayMessage(Component.literal(message));
    }
}
