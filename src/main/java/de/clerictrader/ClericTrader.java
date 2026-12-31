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

public class ClericTrader implements ClientModInitializer {
    private enum State { OFF, SEARCH, OPENING, TRADING }

    private State state = State.OFF;
    private final Set<Integer> done = new HashSet<>();
    private Villager target;
    private int wait, ticks, clicks, selected;
    private double bestDistance;

    @Override
    public void onInitializeClient() {
        KeyMapping key = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.clerictrader.toggle", InputConstants.KEY_J,
                KeyMapping.Category.register(Identifier.fromNamespaceAndPath("clerictrader", "main"))));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (key.consumeClick()) {
                if (state == State.OFF) {
                    done.clear();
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
            default -> { }
        }
    }

    private void search(Minecraft mc, LocalPlayer player) {
        if (mc.gui.screen() != null) { releaseKeys(mc); return; }
        if (emeralds(player) == 0) { stop(mc, "Keine Emeralds mehr"); return; }

        Villager nearest = mc.level.getEntitiesOfClass(Villager.class, player.getBoundingBox().inflate(32),
                        v -> v.isAlive() && !v.isBaby() && !done.contains(v.getId())
                                && v.getVillagerData().profession().is(VillagerProfession.CLERIC))
                .stream()
                .min(Comparator.comparingDouble(v -> v.distanceToSqr(player)))
                .orElse(null);
        if (nearest == null) { stop(mc, "Fertig: kein Cleric mehr in der Nähe"); return; }

        if (nearest != target) {
            target = nearest;
            ticks = 0;
            bestDistance = Double.MAX_VALUE;
        }
        player.lookAt(EntityAnchorArgument.Anchor.EYES, target.getEyePosition());

        if (player.isWithinEntityInteractionRange(target, 0.0) && player.hasLineOfSight(target)) {
            releaseKeys(mc);
            mc.gameMode.interact(player, target,
                    new EntityHitResult(target, target.getEyePosition()), InteractionHand.MAIN_HAND);
            state = State.OPENING;
            ticks = 0;
            return;
        }

        // Einfaches Geradeaus-Laufen mit Springen, kein Pathfinding
        mc.options.keyUp.setDown(true);
        mc.options.keyJump.setDown(player.horizontalCollision && player.onGround());
        double distance = player.distanceTo(target);
        if (distance < bestDistance - 0.3) {
            bestDistance = distance;
            ticks = 0;
        } else if (++ticks > 60) {
            releaseKeys(mc);
            next();
        }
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
            boolean wanted = offer.getResult().is(Items.GLOWSTONE) || offer.getResult().is(Items.EXPERIENCE_BOTTLE);
            if (wanted && !offer.isOutOfStock() && offer.getCostA().is(Items.EMERALD)
                    && offer.getCostB().isEmpty() && available >= offer.getCostA().getCount()) {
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
