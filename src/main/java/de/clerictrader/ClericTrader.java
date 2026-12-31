package de.clerictrader;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.EntityHitResult;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.MerchantScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;

import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.phys.BlockHitResult;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

public class ClericTrader implements ClientModInitializer {
    private enum State { OFF, SEARCH, OPENING, TRADING, CHEST_OPENING, LOOTING }

    private State state = State.OFF;
    private final Set<Integer> done = new HashSet<>();
    private Villager target;
    private BlockPos chest;
    private boolean took;
    private final Set<BlockPos> checked = new HashSet<>();
    private int wait, ticks, clicks, selected;
    private List<BlockPos> path = new ArrayList<>();
    private int step, retries;

    @Override
    public void onInitializeClient() {
        KeyMapping key = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.clerictrader.toggle", InputConstants.KEY_J,
                KeyMapping.Category.register(Identifier.fromNamespaceAndPath("clerictrader", "main"))));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (key.consumeClick()) {
                if (state == State.OFF) {
                    done.clear();
                    checked.clear();
                    chest = null;
                    target = null;
                    state = State.SEARCH;
                    say(mc, "Cleric Trader gestartet");
                } else {
                    stop(mc, "Gestoppt");
                }
            }
            if (state != State.OFF) tick(mc);
        });
    }

    private void tick(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || !player.isAlive()) {
            state = State.OFF;
            return;
        }
        if (wait > 0) { wait--; return; }
        switch (state) {
            case SEARCH -> search(mc, player);
            case OPENING -> {
                if (mc.gui.screen() instanceof MerchantScreen screen && !screen.getMenu().getOffers().isEmpty()) {
                    state = State.TRADING;
                    clicks = 0;
                    selected = -1;
                    wait = 5;
                } else if (++ticks > 60) {
                    player.closeContainer();
                    next();
                }
            }
            case TRADING -> trade(mc, player);
            case CHEST_OPENING -> {
                if (mc.gui.screen() instanceof ContainerScreen) {
                    state = State.LOOTING;
                    wait = 8;
                } else if (++ticks > 60) {
                    finishChest(player);
                }
            }
            case LOOTING -> loot(mc, player);
            default -> { }
        }
    }

    private void search(Minecraft mc, LocalPlayer player) {
        if (mc.gui.screen() != null) { releaseKeys(mc); return; }
        if (target != null && !target.isAlive()) target = null;
        if (target == null && chest == null) {
            releaseKeys(mc);
            choose(mc, player);
            return;
        }

        if (chest != null) {
            BlockHitResult hit = visibleChest(mc, player, player.getEyePosition(), chest);
            if (hit != null && player.onGround()) {
                releaseKeys(mc);
                player.lookAt(EntityAnchorArgument.Anchor.EYES, hit.getLocation());
                mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
                state = State.CHEST_OPENING;
                ticks = 0;
                return;
            }
            walk(mc, player);
            return;
        }

        // Direkt handeln, sobald er in Reichweite UND sichtbar ist
        Vec3 visible = visiblePoint(mc, player, player.getEyePosition(), target);
        if (visible != null && player.onGround()) {
            releaseKeys(mc);
            player.lookAt(EntityAnchorArgument.Anchor.EYES, visible);
            mc.gameMode.interact(player, target,
                    new EntityHitResult(target, visible), InteractionHand.MAIN_HAND);
            state = State.OPENING;
            ticks = 0;
            return;
        }

        walk(mc, player);
    }

    private void choose(Minecraft mc, LocalPlayer player) {
        if (flesh(player) < 64 && player.getInventory().getFreeSlot() != -1) {
            List<BlockPos> chests = new ArrayList<>();
            BlockPos here = player.blockPosition();
            for (BlockPos p : nearbyChests(mc, player)) {
                if (!checked.contains(p)) chests.add(p);
            }
            chests.sort(Comparator.comparingDouble(p -> p.distSqr(here)));
            for (BlockPos c : chests) {
                List<BlockPos> found = findPath(mc, player, eye -> visibleChest(mc, player, eye, c) != null);
                if (found == null) { checked.add(c); continue; }
                chest = c;
                took = false;
                start(found);
                return;
            }
        }
        if (emeralds(player) == 0 && flesh(player) == 0) { stop(mc, "Keine Emeralds und kein Fleisch mehr"); return; }

        List<Villager> clerics = mc.level.getEntitiesOfClass(Villager.class, player.getBoundingBox().inflate(32),
                v -> v.isAlive() && !v.isBaby() && !done.contains(v.getId())
                        && v.getVillagerData().profession().is(VillagerProfession.CLERIC));
        clerics.sort(Comparator.comparingDouble(v -> v.distanceToSqr(player)));
        for (Villager v : clerics) {
            List<BlockPos> found = findPath(mc, player, eye -> visiblePoint(mc, player, eye, v) != null);
            if (found == null) continue;
            target = v;
            start(found);
            return;
        }
        stop(mc, "Fertig: kein erreichbarer Cleric mehr");
    }

    private void start(List<BlockPos> found) {
        path = found;
        step = 0;
        ticks = 0;
        retries = 0;
    }

    private void loot(Minecraft mc, LocalPlayer player) {
        if (!(mc.gui.screen() instanceof ContainerScreen screen)) { stop(mc, "Kiste geschlossen"); return; }
        ChestMenu menu = screen.getMenu();
        int free = 0;
        for (int i = 0; i < 36; i++) {
            if (player.getInventory().getItem(i).isEmpty()) free++;
        }
        // 6 Plaetze bleiben frei fuer Emeralds und Einkaeufe
        if (free > 6 && flesh(player) < 640 && ++ticks < 100) {
            for (int i = 0; i < menu.getRowCount() * 9; i++) {
                if (menu.getSlot(i).getItem().is(Items.ROTTEN_FLESH)) {
                    mc.gameMode.handleContainerInput(menu.containerId, i, 0, ContainerInput.QUICK_MOVE, player);
                    took = true;
                    wait = 3;
                    return;
                }
            }
        }
        finishChest(player);
    }

    private void finishChest(LocalPlayer player) {
        boolean leftover = false;
        if (player.containerMenu instanceof ChestMenu menu) {
            for (int i = 0; i < menu.getRowCount() * 9; i++) {
                if (menu.getSlot(i).getItem().is(Items.ROTTEN_FLESH)) leftover = true;
            }
        }
        player.closeContainer();
        // Kisten mit Rest werden spaeter noch einmal besucht
        if (took && leftover) {
            chest = null;
            state = State.SEARCH;
            wait = 10;
            return;
        }
        checked.add(chest);
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            // zweite Haelfte einer Doppelkiste
            BlockPos other = chest.relative(dir);
            if (player.level().getBlockState(chest).getBlock() instanceof ChestBlock
                    && player.level().getBlockState(other).getBlock() instanceof ChestBlock) checked.add(other);
        }
        chest = null;
        state = State.SEARCH;
        wait = 10;
    }

    private static boolean isChest(Minecraft mc, BlockPos pos) {
        var block = mc.level.getBlockState(pos).getBlock();
        return block instanceof ChestBlock || block instanceof BarrelBlock;
    }

    private static BlockHitResult visibleChest(Minecraft mc, LocalPlayer player, Vec3 eye, BlockPos pos) {
        Vec3 center = Vec3.atCenterOf(pos);
        double reach = player.blockInteractionRange() - 0.3;
        if (eye.distanceToSqr(center) > reach * reach) return null;
        BlockHitResult hit = mc.level.clip(new ClipContext(eye, center, ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE, player));
        return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos) ? hit : null;
    }

    private static int flesh(LocalPlayer player) {
        return player.getInventory().countItem(Items.ROTTEN_FLESH);
    }

    private void walk(Minecraft mc, LocalPlayer player) {
        if (step >= path.size()) { repath(mc, player); return; }

        BlockPos node = path.get(step);
        double dx = node.getX() + 0.5 - player.getX();
        double dz = node.getZ() + 0.5 - player.getZ();
        if (dx * dx + dz * dz < 0.09 && Math.abs(node.getY() - player.getY()) < 0.8) {
            step++;
            ticks = 0;
            return;
        }
        player.setYRot((float) Math.toDegrees(Math.atan2(-dx, dz)));
        mc.options.keyUp.setDown(true);
        mc.options.keyJump.setDown(node.getY() > player.getY() + 0.6 && player.onGround());
        if (++ticks > 40) repath(mc, player);
    }

    private void repath(Minecraft mc, LocalPlayer player) {
        releaseKeys(mc);
        List<BlockPos> found = null;
        if (++retries <= 3) {
            found = findPath(mc, player, eye -> chest != null
                    ? visibleChest(mc, player, eye, chest) != null
                    : visiblePoint(mc, player, eye, target) != null);
        }
        if (found == null) {
            if (chest != null) finishChest(player); else next();
            return;
        }
        path = found;
        step = 0;
        ticks = 0;
    }

    // Breitensuche: kuerzester Weg zu einem Platz mit freier Sicht auf den Villager
    private List<BlockPos> findPath(Minecraft mc, LocalPlayer player, Function<Vec3, Boolean> goal) {
        BlockPos start = BlockPos.containing(player.getX(), player.getY() + 0.01, player.getZ());
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        Map<BlockPos, BlockPos> from = new HashMap<>();
        queue.add(start);
        from.put(start, start);
        while (!queue.isEmpty() && from.size() < 6000) {
            BlockPos pos = queue.poll();
            Vec3 eye = new Vec3(pos.getX() + 0.5, pos.getY() + player.getEyeHeight(), pos.getZ() + 0.5);
            if (goal.apply(eye)) {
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
                    if (dy == 1 && !free(mc, pos.above(2))) continue;
                    if (dy < 0 && !(free(mc, side) && free(mc, side.above()))) continue;
                    if (!standable(mc, next)) continue;
                    from.put(next, pos);
                    queue.add(next);
                }
            }
        }
        return null;
    }

    private static double height(Minecraft mc, BlockPos pos) {
        var shape = mc.level.getBlockState(pos).getCollisionShape(mc.level, pos);
        return shape.isEmpty() ? 0 : shape.max(Direction.Axis.Y);
    }

    private static boolean free(Minecraft mc, BlockPos pos) {
        BlockState state = mc.level.getBlockState(pos);
        return !(state.getBlock() instanceof TrapDoorBlock) && state.getFluidState().isEmpty()
                && height(mc, pos) == 0;
    }

    private static boolean standable(Minecraft mc, BlockPos pos) {
        if (mc.level.getBlockState(pos).getBlock() instanceof TrapDoorBlock
                || mc.level.getBlockState(pos.below()).getBlock() instanceof TrapDoorBlock
                || !mc.level.getBlockState(pos).getFluidState().isEmpty()) return false;
        double feet = height(mc, pos);
        if (feet > 0.5 || !free(mc, pos.above())) return false;
        if (feet > 0.2 && !free(mc, pos.above(2))) return false;
        double floor = height(mc, pos.below());
        return feet > 0 || (floor > 0.5 && floor <= 1.0);
    }

    private static Vec3 visiblePoint(Minecraft mc, LocalPlayer player, Vec3 eye, Villager villager) {
        double reach = player.entityInteractionRange() - 0.3;
        for (Vec3 point : new Vec3[] { villager.getEyePosition(), villager.getBoundingBox().getCenter() }) {
            if (eye.distanceToSqr(point) <= reach * reach
                    && mc.level.clip(new ClipContext(eye, point, ClipContext.Block.OUTLINE,
                            ClipContext.Fluid.NONE, player)).getType() == HitResult.Type.MISS) {
                return point;
            }
        }
        return null;
    }

    private void trade(Minecraft mc, LocalPlayer player) {
        if (!(mc.gui.screen() instanceof MerchantScreen screen)) { stop(mc, "Handelsfenster geschlossen"); return; }
        MerchantMenu menu = screen.getMenu();

        if (selected >= 0) {
            // Shift-Klick auf das Ergebnis handelt so oft wie möglich
            if (!menu.getSlot(2).getItem().isEmpty()) {
                mc.gameMode.handleContainerInput(menu.containerId, 2, 0, ContainerInput.QUICK_MOVE, player);
            }
            selected = -1;
            wait = 8;
            return;
        }

        if (player.getInventory().getFreeSlot() == -1) {
            player.closeContainer();
            stop(mc, "Inventar voll");
            return;
        }

        int available = emeralds(player) + paymentEmeralds(menu);
        MerchantOffers offers = menu.getOffers();
        for (int i = 0; i < offers.size() && clicks < 30; i++) {
            MerchantOffer offer = offers.get(i);
            boolean sell = offer.getResult().is(Items.EMERALD) && offer.getCostA().is(Items.ROTTEN_FLESH);
            boolean buy = (offer.getResult().is(Items.GLOWSTONE) || offer.getResult().is(Items.EXPERIENCE_BOTTLE))
                    && offer.getCostA().is(Items.EMERALD);
            int have = sell ? flesh(player) + paymentFlesh(menu) : available;
            if (sell && !offer.isOutOfStock() && have < offer.getCostA().getCount() && !checked.containsAll(nearbyChests(mc, player))) {
                // Nachschub holen und spaeter zu diesem Villager zurueck
                player.closeContainer();
                target = null;
                state = State.SEARCH;
                wait = 10;
                return;
            }
            if ((sell || buy) && !offer.isOutOfStock()
                    && offer.getCostB().isEmpty() && have >= offer.getCostA().getCount()) {
                menu.setSelectionHint(i);
                menu.tryMoveItems(i);
                mc.getConnection().send(new ServerboundSelectTradePacket(i));
                selected = i;
                clicks++;
                wait = 8;
                return;
            }
        }
        player.closeContainer();
        next();
    }

    private static List<BlockPos> nearbyChests(Minecraft mc, LocalPlayer player) {
        List<BlockPos> chests = new ArrayList<>();
        BlockPos here = player.blockPosition();
        for (BlockPos p : BlockPos.betweenClosed(here.offset(-16, -4, -16), here.offset(16, 4, 16))) {
            if (isChest(mc, p)) chests.add(p.immutable());
        }
        return chests;
    }

    private static int paymentFlesh(MerchantMenu menu) {
        int sum = 0;
        for (int i = 0; i < 2; i++) {
            if (menu.getSlot(i).getItem().is(Items.ROTTEN_FLESH)) sum += menu.getSlot(i).getItem().getCount();
        }
        return sum;
    }

    private void next() {
        if (target != null) done.add(target.getId());
        target = null;
        state = State.SEARCH;
        wait = 10;
    }

    private static int emeralds(LocalPlayer player) {
        return player.getInventory().countItem(Items.EMERALD);
    }

    private static int paymentEmeralds(MerchantMenu menu) {
        int sum = 0;
        for (int i = 0; i < 2; i++) {
            if (menu.getSlot(i).getItem().is(Items.EMERALD)) sum += menu.getSlot(i).getItem().getCount();
        }
        return sum;
    }

    private void stop(Minecraft mc, String message) {
        state = State.OFF;
        wait = 0;
        releaseKeys(mc);
        say(mc, message);
    }

    private static void releaseKeys(Minecraft mc) {
        mc.options.keyUp.setDown(false);
        mc.options.keyJump.setDown(false);
    }

    private static void say(Minecraft mc, String message) {
        if (mc.player != null) mc.player.sendOverlayMessage(Component.literal(message));
    }
}
