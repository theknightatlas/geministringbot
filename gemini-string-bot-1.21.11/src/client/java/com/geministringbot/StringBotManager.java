package com.geministringbot;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.MerchantScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.Entity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.SelectMerchantTradeC2SPacket;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.MerchantScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.TradeOfferList;
import net.minecraft.village.VillagerProfession;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public class StringBotManager {

    private static final int HUNGER_EAT_THRESHOLD = 16;
    private static final int EMERALDS_PER_BLOCK_STACK = 9 * 64; // 576 emeralds = 64 emerald blocks
    private static final int MIN_STRING_FOR_TRADE = 20;
    private static final int SEARCH_RADIUS = 42;

    private enum State {
        IDLE,
        DECIDE_NEXT,
        EAT_FOOD,
        WALK_TO_TARGET,
        OPEN_CHEST,
        LOOT_CHEST,
        AIM_VILLAGER,
        OPEN_VILLAGER,
        TRADE_VILLAGER,
        OPEN_CRAFTING,
        CRAFT_BLOCKS,
        WAIT_RESTOCK
    }

    private State state = State.IDLE;
    private State afterWalkState = State.DECIDE_NEXT;

    private final List<BlockPos> chestPositions = new ArrayList<>();
    private final Set<BlockPos> emptyChests = new HashSet<>();
    private final List<UUID> villagerUuids = new ArrayList<>();
    private BlockPos craftingTablePos;

    private int villagerIndex = 0;
    private boolean tradedAnyInSweep = false;
    private boolean refillingString = false;
    private boolean emergencyCraft = false;

    private BlockPos activeChestPos;
    private UUID activeVillagerUuid;

    private List<BlockPos> currentPath = new ArrayList<>();
    private int pathIndex = 0;
    private Vec3d lastWalkPos = Vec3d.ZERO;
    private int stuckTicks = 0;

    private int stateTicks = 0;
    private int cooldownTicks = 0;
    private int openRetries = 0;
    private int tradesThisOpen = 0;
    private int tradeStep = 0; // 0 = select trade, 1 = shift-click output
    private int totalTradesDone = 0;
    private int totalBlocksCrafted = 0;
    private boolean warnedNoFood = false;
    private int chestEmptyWaitLoops = 0;

    public void start(MinecraftClient client) {
        if (client.player == null || client.world == null) return;

        releaseKeys(client);
        scanHallway(client);

        if (villagerUuids.isEmpty()) {
            sendChat(client, "No reachable Fisherman villagers found in this hallway.", Formatting.RED);
            return;
        }
        if (chestPositions.isEmpty()) {
            sendChat(client, "No reachable string chests found nearby.", Formatting.RED);
            return;
        }
        if (craftingTablePos == null) {
            sendChat(client, "No reachable crafting table found nearby.", Formatting.RED);
            return;
        }

        villagerIndex = 0;
        tradedAnyInSweep = false;
        refillingString = false;
        emergencyCraft = false;
        totalTradesDone = 0;
        totalBlocksCrafted = 0;
        warnedNoFood = false;
        chestEmptyWaitLoops = 0;
        emptyChests.clear();

        sendChat(
            client,
            "Started! Found " + villagerUuids.size() + " fishermen, "
                + chestPositions.size() + " chests, crafting table at " + craftingTablePos.toShortString() + ".",
            Formatting.GREEN
        );
        transitionTo(State.DECIDE_NEXT);
    }

    public void stop(MinecraftClient client, String reason) {
        releaseKeys(client);
        if (state == State.IDLE) return;
        state = State.IDLE;
        currentPath.clear();
        sendChat(client, reason, Formatting.YELLOW);
    }

    public void rescan(MinecraftClient client) {
        if (client.player == null || client.world == null) return;
        emptyChests.clear();
        scanHallway(client);
        sendChat(
            client,
            "Rescanned: " + villagerUuids.size() + " fishermen, "
                + chestPositions.size() + " chests, crafting table: "
                + (craftingTablePos != null ? craftingTablePos.toShortString() : "none"),
            Formatting.AQUA
        );
    }

    public void printStatus(MinecraftClient client) {
        if (client.player == null) return;
        int stringCount = countItem(client.player, Items.STRING);
        int emeraldCount = countItem(client.player, Items.EMERALD);
        int blockCount = countItem(client.player, Items.EMERALD_BLOCK);
        sendChat(
            client,
            "State: " + state
                + " | String: " + stringCount
                + " | Emeralds: " + emeraldCount
                + " | Emerald Blocks: " + blockCount
                + " | Trades: " + totalTradesDone
                + " | Crafted: " + totalBlocksCrafted,
            Formatting.AQUA
        );
    }

    public void onClientTick(MinecraftClient client) {
        if (state == State.IDLE) return;

        if (client.player == null || client.world == null || client.interactionManager == null) {
            releaseKeys(client);
            state = State.IDLE;
            return;
        }

        if (cooldownTicks > 0) {
            cooldownTicks--;
            return;
        }

        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        stateTicks++;

        switch (state) {
            case DECIDE_NEXT -> handleDecideNext(client, player, world);
            case EAT_FOOD -> handleEatFood(client, player);
            case WALK_TO_TARGET -> handleWalkToTarget(client, player, world);
            case OPEN_CHEST -> handleOpenChest(client, player);
            case LOOT_CHEST -> handleLootChest(client, player);
            case AIM_VILLAGER -> handleAimVillager(client, player, world);
            case OPEN_VILLAGER -> handleOpenVillager(client, player, world);
            case TRADE_VILLAGER -> handleTradeVillager(client, player, world);
            case OPEN_CRAFTING -> handleOpenCrafting(client, player);
            case CRAFT_BLOCKS -> handleCraftBlocks(client, player);
            case WAIT_RESTOCK -> handleWaitRestock(client);
            default -> {}
        }
    }

    // ==================== CORE DECISION ENGINE ====================

    private void handleDecideNext(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        releaseKeys(client);

        if (client.currentScreen != null) {
            player.closeHandledScreen();
            cooldownTicks = 2;
            return;
        }

        // 1. Eat if hungry
        if (player.getHungerManager().getFoodLevel() <= HUNGER_EAT_THRESHOLD) {
            int foodSlot = findHotbarFoodSlot(player);
            if (foodSlot != -1) {
                warnedNoFood = false;
                transitionTo(State.EAT_FOOD);
                return;
            } else if (!warnedNoFood) {
                warnedNoFood = true;
                sendChat(client, "Hunger is low, but no food was found in your hotbar!", Formatting.RED);
            }
        }

        int stringCount = countItem(player, Items.STRING);
        int emeraldCount = countItem(player, Items.EMERALD);
        int emptySlots = countEmptySlots(player);
        boolean hasPartialEmerald = hasPartialStack(player, Items.EMERALD);
        boolean hasPartialBlock = hasPartialStack(player, Items.EMERALD_BLOCK);
        boolean canFitEmerald = emptySlots > 0 || hasPartialEmerald;

        // 2. Craft emerald blocks every time 9 stacks (576) of emeralds are collected,
        //    OR when inventory is full and we need to compress loose emeralds into blocks
        boolean nineStacksReady = emeraldCount >= EMERALDS_PER_BLOCK_STACK;
        boolean needSpaceCraft = emeraldCount >= 9 && (!canFitEmerald || (emptySlots == 0 && stringCount < MIN_STRING_FOR_TRADE));

        if (nineStacksReady || needSpaceCraft) {
            emergencyCraft = !nineStacksReady;
            if (walkToBlock(client, player, world, craftingTablePos, 2.8, State.OPEN_CRAFTING)) {
                sendActionBar(client, "Walking to crafting table (" + emeraldCount + " emeralds)...", Formatting.GREEN);
                return;
            } else {
                stop(client, "Cannot reach crafting table at " + craftingTablePos.toShortString() + ".");
                return;
            }
        }

        // 3. Check if entire available inventory is filled with emerald blocks
        boolean canHoldMoreString = canTakeMoreString(player);
        if (emptySlots == 0 && stringCount < MIN_STRING_FOR_TRADE && emeraldCount < 9) {
            int totalBlocks = countItem(player, Items.EMERALD_BLOCK);
            player.playSound(SoundEvents.ENTITY_PLAYER_LEVELUP, 1.0f, 1.0f);
            stop(
                client,
                "Inventory full of emerald blocks! Total: " + totalBlocks
                    + " blocks (" + (totalBlocks / 64) + " stacks + " + (totalBlocks % 64) + ")."
            );
            return;
        }
        // Final-slot edge case: 1 empty slot left, no partial emerald/block space to trade further
        if (emptySlots == 1 && !hasPartialEmerald && !hasPartialBlock && stringCount < MIN_STRING_FOR_TRADE && emeraldCount < 9) {
            // We can still grab 1 stack of string if we have room, wait—with 1 empty slot and 0 partial emeralds,
            // trading 20 string from a 64-stack leaves 44 string and 0 empty slots for the emerald!
            // So when only 1 empty slot remains and 0 loose emeralds/string exist, stop cleanly.
            int totalBlocks = countItem(player, Items.EMERALD_BLOCK);
            player.playSound(SoundEvents.ENTITY_PLAYER_LEVELUP, 1.0f, 1.0f);
            stop(
                client,
                "Inventory filled with emerald blocks! Total: " + totalBlocks
                    + " blocks (1 slot left for trading overflow)."
            );
            return;
        }

        // 4. Fill inventory up with string from chests whenever out of string or currently refilling
        if (stringCount < MIN_STRING_FOR_TRADE) {
            refillingString = true;
        }
        if (refillingString && !canHoldMoreString) {
            refillingString = false;
        }

        if (refillingString && canHoldMoreString) {
            BlockPos nextChest = findNearestAvailableChest(player);
            if (nextChest == null) {
                if (stringCount >= MIN_STRING_FOR_TRADE) {
                    // Use whatever string we managed to gather
                    refillingString = false;
                } else {
                    // All chests were empty; wait briefly then re-check chests in case the farm produced more
                    chestEmptyWaitLoops++;
                    emptyChests.clear();
                    sendActionBar(client, "Chests empty — waiting for string farm (check #" + chestEmptyWaitLoops + ")...", Formatting.YELLOW);
                    cooldownTicks = 60;
                    return;
                }
            } else {
                activeChestPos = nextChest;
                if (walkToBlock(client, player, world, activeChestPos, 2.8, State.OPEN_CHEST)) {
                    sendActionBar(client, "Refilling string from chest...", Formatting.AQUA);
                    return;
                } else {
                    emptyChests.add(activeChestPos);
                    return;
                }
            }
        }

        // 5. Trade with villagers one by one
        if (villagerUuids.isEmpty()) {
            stop(client, "No Fisherman villagers tracked.");
            return;
        }

        if (villagerIndex >= villagerUuids.size()) {
            villagerIndex = 0;
            if (!tradedAnyInSweep) {
                sendActionBar(client, "No trades available — waiting for villagers to restock...", Formatting.YELLOW);
                transitionTo(State.WAIT_RESTOCK);
                return;
            }
            tradedAnyInSweep = false;
        }

        UUID nextUuid = villagerUuids.get(villagerIndex);
        VillagerEntity villager = findEntityByUuid(world, nextUuid);
        if (villager == null || !villager.isAlive()) {
            villagerIndex++;
            return;
        }

        activeVillagerUuid = nextUuid;
        if (walkToEntity(client, player, world, villager, 2.9, State.AIM_VILLAGER)) {
            sendActionBar(
                client,
                "Villager " + (villagerIndex + 1) + "/" + villagerUuids.size()
                    + " | String: " + stringCount + " | Emeralds: " + emeraldCount + "/576",
                Formatting.WHITE
            );
        } else {
            // Skip unreachable villager
            villagerIndex++;
        }
    }

    // ==================== EATING ====================

    private void handleEatFood(MinecraftClient client, ClientPlayerEntity player) {
        releaseMovementKeys(client);

        if (client.currentScreen != null) {
            player.closeHandledScreen();
            return;
        }

        if (player.getHungerManager().getFoodLevel() >= 20) {
            client.options.useKey.setPressed(false);
            cooldownTicks = 2;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        int foodSlot = findHotbarFoodSlot(player);
        if (foodSlot == -1 || stateTicks > 85) {
            client.options.useKey.setPressed(false);
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        player.getInventory().setSelectedSlot(foodSlot);
        // Pitch straight up so right-click eats food instead of opening chests/barrels/villagers
        player.setPitch(-85.0f);
        client.options.useKey.setPressed(true);
    }

    // ==================== WALKING / PATHING ====================

    private boolean walkToBlock(
        MinecraftClient client,
        ClientPlayerEntity player,
        ClientWorld world,
        BlockPos targetBlock,
        double reach,
        State nextState
    ) {
        Vec3d targetCenter = Vec3d.ofCenter(targetBlock);
        List<BlockPos> path = HallwayPathfinder.findPathNear(world, player.getBlockPos(), targetCenter, reach, SEARCH_RADIUS);
        if (path == null) return false;

        if (path.isEmpty()) {
            openRetries = 0;
            transitionTo(nextState);
            return true;
        }

        this.currentPath = path;
        this.pathIndex = 0;
        this.afterWalkState = nextState;
        this.lastWalkPos = player.getEntityPos();
        this.stuckTicks = 0;
        transitionTo(State.WALK_TO_TARGET);
        return true;
    }

    private boolean walkToEntity(
        MinecraftClient client,
        ClientPlayerEntity player,
        ClientWorld world,
        Entity entity,
        double reach,
        State nextState
    ) {
        Vec3d targetCenter = entity.getEntityPos();
        List<BlockPos> path = HallwayPathfinder.findPathNear(world, player.getBlockPos(), targetCenter, reach, SEARCH_RADIUS);
        if (path == null) return false;

        if (path.isEmpty()) {
            openRetries = 0;
            transitionTo(nextState);
            return true;
        }

        this.currentPath = path;
        this.pathIndex = 0;
        this.afterWalkState = nextState;
        this.lastWalkPos = player.getEntityPos();
        this.stuckTicks = 0;
        transitionTo(State.WALK_TO_TARGET);
        return true;
    }

    private void handleWalkToTarget(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (client.currentScreen != null) {
            player.closeHandledScreen();
            releaseMovementKeys(client);
            return;
        }

        // Mid-walk hunger check
        if (player.getHungerManager().getFoodLevel() <= HUNGER_EAT_THRESHOLD && findHotbarFoodSlot(player) != -1) {
            releaseMovementKeys(client);
            transitionTo(State.EAT_FOOD);
            return;
        }

        if (pathIndex >= currentPath.size()) {
            releaseMovementKeys(client);
            openRetries = 0;
            cooldownTicks = 2;
            transitionTo(afterWalkState);
            return;
        }

        BlockPos wp = currentPath.get(pathIndex);
        Vec3d wpCenter = new Vec3d(wp.getX() + 0.5, player.getEntityPos().y, wp.getZ() + 0.5);
        Vec3d pos = player.getEntityPos();

        double dx = wpCenter.x - pos.x;
        double dz = wpCenter.z - pos.z;
        double horizDist = Math.sqrt(dx * dx + dz * dz);

        if (horizDist <= 0.35) {
            pathIndex++;
            stuckTicks = 0;
            if (pathIndex >= currentPath.size()) {
                releaseMovementKeys(client);
                openRetries = 0;
                cooldownTicks = 2;
                transitionTo(afterWalkState);
            }
            return;
        }

        float yaw = (float) (MathHelper.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        player.setYaw(yaw);
        player.setPitch(0.0f);
        client.options.forwardKey.setPressed(true);

        // Stuck detection
        if (pos.squaredDistanceTo(lastWalkPos) < 0.002) {
            stuckTicks++;
            if (stuckTicks > 30) {
                releaseMovementKeys(client);
                transitionTo(State.DECIDE_NEXT);
            }
        } else {
            stuckTicks = 0;
            lastWalkPos = pos;
        }
    }

    // ==================== CHEST RESTOCKING ====================

    private void handleOpenChest(MinecraftClient client, ClientPlayerEntity player) {
        releaseMovementKeys(client);

        if (player.currentScreenHandler instanceof GenericContainerScreenHandler) {
            transitionTo(State.LOOT_CHEST);
            return;
        }

        if (activeChestPos == null) {
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        // Aim at top face of floor-recessed chest for 2 ticks, then interact
        Vec3d hitPos = Vec3d.ofCenter(activeChestPos).add(0.0, 0.4375, 0.0);
        lookAt(player, hitPos);

        if (stateTicks == 2 || (stateTicks > 2 && stateTicks % 15 == 0)) {
            BlockHitResult bhr = new BlockHitResult(hitPos, Direction.UP, activeChestPos, false);
            ActionResult res = client.interactionManager.interactBlock(player, Hand.MAIN_HAND, bhr);
            if (res.isAccepted()) {
                player.swingHand(Hand.MAIN_HAND);
            }
        }

        if (stateTicks > 45) {
            emptyChests.add(activeChestPos);
            transitionTo(State.DECIDE_NEXT);
        }
    }

    private void handleLootChest(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof GenericContainerScreenHandler handler)) {
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        // Pace clicks to every 2 ticks to be multiplayer-safe
        if (stateTicks % 2 != 0) return;

        if (!canTakeMoreString(player)) {
            refillingString = false;
            player.closeHandledScreen();
            cooldownTicks = 3;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        int containerSlots = handler.getRows() * 9;
        int stringSlot = -1;
        for (int i = 0; i < containerSlots; i++) {
            ItemStack stack = handler.getSlot(i).getStack();
            if (stack.isOf(Items.STRING)) {
                stringSlot = i;
                break;
            }
        }

        if (stringSlot == -1) {
            // Chest has no more string
            if (activeChestPos != null) {
                emptyChests.add(activeChestPos);
            }
            player.closeHandledScreen();
            cooldownTicks = 3;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        client.interactionManager.clickSlot(handler.syncId, stringSlot, 0, SlotActionType.QUICK_MOVE, player);
    }

    // ==================== VILLAGER TRADING ====================

    private void handleAimVillager(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        releaseMovementKeys(client);

        VillagerEntity villager = findEntityByUuid(world, activeVillagerUuid);
        if (villager == null || !villager.isAlive()) {
            villagerIndex++;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        selectSafeHandSlot(player);
        int aimIdx = ((stateTicks - 1) / 3) + openRetries;
        lookAt(player, getVillagerAimPoint(villager, aimIdx));

        if (stateTicks >= 2 && isCrosshairOnVillager(client, villager)) {
            transitionTo(State.OPEN_VILLAGER);
            return;
        }
        if (stateTicks >= 10) {
            transitionTo(State.OPEN_VILLAGER);
        }
    }

    private void handleOpenVillager(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        VillagerEntity villager = findEntityByUuid(world, activeVillagerUuid);
        if (villager == null || !villager.isAlive()) {
            villagerIndex++;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        if (isCrosshairOnVillager(client, villager)) {
            InputUtil.Key useKey = InputUtil.fromTranslationKey(client.options.useKey.getBoundKeyTranslationKey());
            KeyBinding.onKeyPressed(useKey);
        } else {
            Vec3d aimPoint = villager.getEyePos();
            lookAt(player, aimPoint);
            Vec3d hitPos = villager.getBoundingBox().raycast(player.getEyePos(), aimPoint).orElse(aimPoint);
            EntityHitResult ehr = new EntityHitResult(villager, hitPos);
            ActionResult res = client.interactionManager.interactEntityAtLocation(player, villager, ehr, Hand.MAIN_HAND);
            if (!res.isAccepted()) {
                res = client.interactionManager.interactEntity(player, villager, Hand.MAIN_HAND);
            }
            if (res.isAccepted()) {
                player.swingHand(Hand.MAIN_HAND);
            }
        }

        tradesThisOpen = 0;
        tradeStep = 0;
        transitionTo(State.TRADE_VILLAGER);
    }

    private void handleTradeVillager(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        MerchantScreenHandler handler = getActiveMerchantHandler(client, player);
        if (handler == null) {
            if (stateTicks > 20) {
                openRetries++;
                if (openRetries >= 3) {
                    villagerIndex++;
                    transitionTo(State.DECIDE_NEXT);
                } else {
                    transitionTo(State.AIM_VILLAGER);
                }
            }
            return;
        }

        TradeOfferList offers = handler.getRecipes();
        if (offers == null || offers.isEmpty()) {
            if (stateTicks > 30) {
                player.closeHandledScreen();
                villagerIndex++;
                transitionTo(State.DECIDE_NEXT);
            }
            return;
        }

        // Check stop conditions before trading again
        int stringCount = countItem(player, Items.STRING);
        int emeraldCount = countItem(player, Items.EMERALD);
        boolean canFitEmerald = countEmptySlots(player) > 0 || hasPartialStack(player, Items.EMERALD);

        if (emeraldCount >= EMERALDS_PER_BLOCK_STACK || !canFitEmerald) {
            player.closeHandledScreen();
            cooldownTicks = 3;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        // Find String -> Emerald trade
        int tradeIdx = -1;
        TradeOffer stringOffer = null;
        for (int i = 0; i < offers.size(); i++) {
            TradeOffer offer = offers.get(i);
            if (offer.getDisplayedFirstBuyItem().isOf(Items.STRING)
                && offer.getSellItem().isOf(Items.EMERALD)) {
                tradeIdx = i;
                stringOffer = offer;
                break;
            }
        }

        if (tradeIdx == -1 || stringOffer == null || stringOffer.isDisabled()) {
            // Villager either doesn't buy string or is out of stock -> next villager
            player.closeHandledScreen();
            villagerIndex++;
            cooldownTicks = 2;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        int cost = stringOffer.getDisplayedFirstBuyItem().getCount();
        // Count string in both player inventory and merchant input slot 0
        int slot0String = handler.getSlot(0).getStack().isOf(Items.STRING) ? handler.getSlot(0).getStack().getCount() : 0;
        if (stringCount + slot0String < cost) {
            // Out of string -> close and refill from chests
            player.closeHandledScreen();
            refillingString = true;
            cooldownTicks = 3;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        if (tradesThisOpen > 25) {
            // Safety valve against server lag/desync
            player.closeHandledScreen();
            villagerIndex++;
            cooldownTicks = 3;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        // Alternate every 2 ticks: select trade (pulls string stack into slot 0), then shift-click output slot 2
        if (stateTicks % 2 != 0) return;

        if (tradeStep == 0) {
            handler.setRecipeIndex(tradeIdx);
            handler.switchTo(tradeIdx);
            if (client.getNetworkHandler() != null) {
                client.getNetworkHandler().sendPacket(new SelectMerchantTradeC2SPacket(tradeIdx));
            }
            tradeStep = 1;
        } else {
            ItemStack out = handler.getSlot(2).getStack();
            if (!out.isEmpty() && out.isOf(Items.EMERALD)) {
                client.interactionManager.clickSlot(handler.syncId, 2, 0, SlotActionType.QUICK_MOVE, player);
                tradedAnyInSweep = true;
                totalTradesDone++;
            }
            tradesThisOpen++;
            tradeStep = 0;
        }
    }

    // ==================== CRAFTING EMERALD BLOCKS ====================

    private void handleOpenCrafting(MinecraftClient client, ClientPlayerEntity player) {
        releaseMovementKeys(client);

        if (player.currentScreenHandler instanceof CraftingScreenHandler) {
            transitionTo(State.CRAFT_BLOCKS);
            return;
        }

        if (craftingTablePos == null) {
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        Vec3d hitPos = Vec3d.ofCenter(craftingTablePos).add(0.0, 0.5, 0.0);
        lookAt(player, hitPos);

        if (stateTicks == 2 || (stateTicks > 2 && stateTicks % 15 == 0)) {
            BlockHitResult bhr = new BlockHitResult(hitPos, Direction.UP, craftingTablePos, false);
            ActionResult res = client.interactionManager.interactBlock(player, Hand.MAIN_HAND, bhr);
            if (res.isAccepted()) {
                player.swingHand(Hand.MAIN_HAND);
            }
        }

        if (stateTicks > 50) {
            stop(client, "Could not open crafting table at " + craftingTablePos.toShortString() + ".");
        }
    }

    private void handleCraftBlocks(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof CraftingScreenHandler handler)) {
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        // Pace crafting clicks to every 2 ticks
        if (stateTicks % 2 != 0) return;

        int syncId = handler.syncId;
        ItemStack cursor = handler.getCursorStack();

        // 1. If crafting output already shows emerald blocks and cursor is empty, shift-click output!
        if (cursor.isEmpty() && handler.getSlot(0).getStack().isOf(Items.EMERALD_BLOCK)) {
            int minInGrid = Integer.MAX_VALUE;
            for (int g = 1; g <= 9; g++) {
                minInGrid = Math.min(minInGrid, handler.getSlot(g).getStack().getCount());
            }
            if (minInGrid > 0 && minInGrid < Integer.MAX_VALUE) {
                totalBlocksCrafted += minInGrid;
            }
            client.interactionManager.clickSlot(syncId, 0, 0, SlotActionType.QUICK_MOVE, player);
            cooldownTicks = 2;
            return;
        }

        // 2. Count total emeralds available (grid + player inventory + cursor)
        int totalEmeralds = countEmeraldsInCraftingHandler(handler);
        int minTarget = emergencyCraft ? 9 : EMERALDS_PER_BLOCK_STACK;

        // If we are holding emeralds on cursor, place them into an empty grid slot (or return if done)
        if (!cursor.isEmpty()) {
            if (!cursor.isOf(Items.EMERALD)) {
                // Unexpected item on cursor: drop back to first empty player slot
                int emptySlot = findEmptyPlayerSlotInCrafting(handler);
                if (emptySlot != -1) {
                    client.interactionManager.clickSlot(syncId, emptySlot, 0, SlotActionType.PICKUP, player);
                } else {
                    player.closeHandledScreen();
                    transitionTo(State.DECIDE_NEXT);
                }
                return;
            }

            int emptyGrid = findFirstEmptyGridSlot(handler);
            if (emptyGrid != -1 && totalEmeralds >= minTarget) {
                int emeraldStacksInInv = countEmeraldStacksInCraftingPlayer(handler);
                int emptyGridCount = countEmptyGridSlots(handler);

                if (emeraldStacksInInv >= emptyGridCount - 1) {
                    // Normal 9-stack mode: drop whole stack into grid slot
                    client.interactionManager.clickSlot(syncId, emptyGrid, 0, SlotActionType.PICKUP, player);
                } else {
                    // Fewer than 9 stacks (end-of-inventory cleanup): right-click 1 emerald per grid slot
                    client.interactionManager.clickSlot(syncId, emptyGrid, 1, SlotActionType.PICKUP, player);
                }
                return;
            }

            // All grid slots filled or done: put remaining cursor stack back in player inventory
            int returnSlot = findEmeraldOrEmptyPlayerSlotInCrafting(handler);
            if (returnSlot != -1) {
                client.interactionManager.clickSlot(syncId, returnSlot, 0, SlotActionType.PICKUP, player);
            } else {
                player.closeHandledScreen();
                transitionTo(State.DECIDE_NEXT);
            }
            return;
        }

        // 3. Cursor is empty: check if we still have enough emeralds to craft another batch
        if (totalEmeralds < minTarget) {
            player.closeHandledScreen();
            emergencyCraft = false;
            cooldownTicks = 3;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        // 4. Find next empty grid slot and pick up largest emerald stack from player slots (10..45)
        int emptyGrid = findFirstEmptyGridSlot(handler);
        if (emptyGrid != -1) {
            int bestSrc = findLargestEmeraldSlotInCraftingPlayer(handler);
            if (bestSrc != -1) {
                client.interactionManager.clickSlot(syncId, bestSrc, 0, SlotActionType.PICKUP, player);
                return;
            }
        }

        // Fallback close if nothing left to do
        player.closeHandledScreen();
        emergencyCraft = false;
        cooldownTicks = 3;
        transitionTo(State.DECIDE_NEXT);
    }

    // ==================== WAIT FOR RESTOCK ====================

    private void handleWaitRestock(MinecraftClient client) {
        releaseKeys(client);
        // Wait 40 ticks (2 seconds), then sweep through every villager again
        if (stateTicks >= 40) {
            villagerIndex = 0;
            tradedAnyInSweep = false;
            transitionTo(State.DECIDE_NEXT);
        }
    }

    // ==================== HALLWAY SCANNING ====================

    private void scanHallway(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        BlockPos origin = player.getBlockPos();

        // 1. Scan crafting table (nearest reachable)
        craftingTablePos = null;
        double bestCraftDist = Double.MAX_VALUE;

        // 2. Scan all chests (including recessed floor chests at y-1 / y-2)
        List<BlockPos> rawChests = new ArrayList<>();

        for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
            for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz++) {
                if (dx * dx + dz * dz > SEARCH_RADIUS * SEARCH_RADIUS) continue;
                for (int dy = -2; dy <= 2; dy++) {
                    BlockPos pos = origin.add(dx, dy, dz);
                    BlockState bs = world.getBlockState(pos);

                    if (bs.isOf(Blocks.CRAFTING_TABLE)) {
                        double dSq = player.getEntityPos().squaredDistanceTo(Vec3d.ofCenter(pos));
                        if (dSq < bestCraftDist && HallwayPathfinder.isReachable(world, origin, Vec3d.ofCenter(pos), 2.8, SEARCH_RADIUS)) {
                            bestCraftDist = dSq;
                            craftingTablePos = pos.toImmutable();
                        }
                    } else if (bs.isOf(Blocks.CHEST) || bs.isOf(Blocks.TRAPPED_CHEST)) {
                        rawChests.add(pos.toImmutable());
                    }
                }
            }
        }

        // Deduplicate double chests, keeping the chest half closest to a walkable walkway block
        chestPositions.clear();
        Set<BlockPos> used = new HashSet<>();
        for (BlockPos pos : rawChests) {
            if (used.contains(pos)) continue;
            used.add(pos);

            BlockPos chosen = pos;
            for (Direction dir : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
                BlockPos adj = pos.offset(dir);
                if (rawChests.contains(adj) && !used.contains(adj)) {
                    used.add(adj);
                    // Pick whichever half has a walkable hallway block adjacent to it
                    if (hasAdjacentWalkable(world, adj, origin.getY()) && !hasAdjacentWalkable(world, pos, origin.getY())) {
                        chosen = adj;
                    }
                    break;
                }
            }

            if (HallwayPathfinder.isReachable(world, origin, Vec3d.ofCenter(chosen), 2.8, SEARCH_RADIUS)) {
                chestPositions.add(chosen);
            }
        }

        // 3. Scan reachable Fisherman villagers in the hallway
        Box box = new Box(origin).expand(SEARCH_RADIUS, 3.0, SEARCH_RADIUS);
        List<VillagerEntity> foundVillagers = world.getEntitiesByClass(
            VillagerEntity.class,
            box,
            v -> v.isAlive()
                && !v.isBaby()
                && v.getVillagerData().profession().matchesKey(VillagerProfession.FISHERMAN)
                && HallwayPathfinder.isReachable(world, origin, v.getEntityPos(), 2.9, SEARCH_RADIUS)
        );

        // Sort villagers smoothly down the hallway's dominant axis (X or Z)
        villagerUuids.clear();
        if (!foundVillagers.isEmpty()) {
            double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE;
            double minZ = Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
            for (VillagerEntity v : foundVillagers) {
                Vec3d p = v.getEntityPos();
                minX = Math.min(minX, p.x);
                maxX = Math.max(maxX, p.x);
                minZ = Math.min(minZ, p.z);
                maxZ = Math.max(maxZ, p.z);
            }

            boolean sortByX = (maxX - minX) >= (maxZ - minZ);
            Vec3d pPos = player.getEntityPos();
            boolean ascending = sortByX
                ? Math.abs(pPos.x - minX) <= Math.abs(pPos.x - maxX)
                : Math.abs(pPos.z - minZ) <= Math.abs(pPos.z - maxZ);

            Comparator<VillagerEntity> comp = sortByX
                ? Comparator.comparingDouble(v -> v.getEntityPos().x)
                : Comparator.comparingDouble(v -> v.getEntityPos().z);
            if (!ascending) {
                comp = comp.reversed();
            }

            foundVillagers.sort(comp);
            for (VillagerEntity v : foundVillagers) {
                villagerUuids.add(v.getUuid());
            }
        }
    }

    private boolean hasAdjacentWalkable(ClientWorld world, BlockPos chestPos, int floorY) {
        for (Direction dir : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
            BlockPos candidate = new BlockPos(chestPos.getX() + dir.getOffsetX(), floorY, chestPos.getZ() + dir.getOffsetZ());
            if (HallwayPathfinder.isWalkable(world, candidate)) {
                return true;
            }
        }
        return false;
    }

    private BlockPos findNearestAvailableChest(ClientPlayerEntity player) {
        Vec3d pPos = player.getEntityPos();
        return chestPositions.stream()
            .filter(pos -> !emptyChests.contains(pos))
            .min(Comparator.comparingDouble(pos -> pPos.squaredDistanceTo(Vec3d.ofCenter(pos))))
            .orElse(null);
    }

    // ==================== INVENTORY & SCREEN HELPERS ====================

    private boolean canTakeMoreString(ClientPlayerEntity player) {
        int empty = countEmptySlots(player);
        boolean hasPartialEmerald = hasPartialStack(player, Items.EMERALD);
        int stringCount = countItem(player, Items.STRING);

        // Keep 1 slot free for incoming emeralds when we don't already have a partial emerald stack
        if (!hasPartialEmerald && stringCount >= 64) {
            return empty >= 2;
        }
        return empty >= 1 || hasPartialStack(player, Items.STRING);
    }

    private int countItem(ClientPlayerEntity player, Item item) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = player.getInventory().getStack(i);
            if (s.isOf(item)) total += s.getCount();
        }
        return total;
    }

    private int countEmptySlots(ClientPlayerEntity player) {
        int empty = 0;
        for (int i = 0; i < 36; i++) {
            if (player.getInventory().getStack(i).isEmpty()) empty++;
        }
        return empty;
    }

    private boolean hasPartialStack(ClientPlayerEntity player, Item item) {
        for (int i = 0; i < 36; i++) {
            ItemStack s = player.getInventory().getStack(i);
            if (s.isOf(item) && s.getCount() < s.getMaxCount()) return true;
        }
        return false;
    }

    private int findHotbarFoodSlot(ClientPlayerEntity player) {
        for (int i = 0; i < 9; i++) {
            ItemStack s = player.getInventory().getStack(i);
            if (isSafeFood(s)) return i;
        }
        return -1;
    }

    private boolean isSafeFood(ItemStack stack) {
        if (stack.isEmpty() || stack.get(DataComponentTypes.FOOD) == null) return false;
        Item item = stack.getItem();
        return item != Items.ROTTEN_FLESH
            && item != Items.SPIDER_EYE
            && item != Items.PUFFERFISH
            && item != Items.POISONOUS_POTATO
            && item != Items.CHORUS_FRUIT
            && item != Items.SUSPICIOUS_STEW;
    }

    private void selectSafeHandSlot(ClientPlayerEntity player) {
        // Prefer an empty slot or emerald so right-clicking never places string/blocks on a barrel
        for (int i = 0; i < 9; i++) {
            ItemStack s = player.getInventory().getStack(i);
            if (s.isEmpty() || s.isOf(Items.EMERALD)) {
                player.getInventory().setSelectedSlot(i);
                return;
            }
        }
    }

    private int countEmeraldsInCraftingHandler(CraftingScreenHandler handler) {
        int total = handler.getCursorStack().isOf(Items.EMERALD) ? handler.getCursorStack().getCount() : 0;
        for (int i = 1; i <= 45; i++) {
            ItemStack s = handler.getSlot(i).getStack();
            if (s.isOf(Items.EMERALD)) total += s.getCount();
        }
        return total;
    }

    private int countEmeraldStacksInCraftingPlayer(CraftingScreenHandler handler) {
        int count = 0;
        for (int i = 10; i <= 45; i++) {
            if (handler.getSlot(i).getStack().isOf(Items.EMERALD)) count++;
        }
        return count;
    }

    private int countEmptyGridSlots(CraftingScreenHandler handler) {
        int count = 0;
        for (int i = 1; i <= 9; i++) {
            if (handler.getSlot(i).getStack().isEmpty()) count++;
        }
        return count;
    }

    private int findFirstEmptyGridSlot(CraftingScreenHandler handler) {
        for (int i = 1; i <= 9; i++) {
            if (handler.getSlot(i).getStack().isEmpty()) return i;
        }
        return -1;
    }

    private int findLargestEmeraldSlotInCraftingPlayer(CraftingScreenHandler handler) {
        int bestSlot = -1;
        int bestCount = 0;
        for (int i = 10; i <= 45; i++) {
            ItemStack s = handler.getSlot(i).getStack();
            if (s.isOf(Items.EMERALD) && s.getCount() > bestCount) {
                bestCount = s.getCount();
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    private int findEmptyPlayerSlotInCrafting(CraftingScreenHandler handler) {
        for (int i = 10; i <= 45; i++) {
            if (handler.getSlot(i).getStack().isEmpty()) return i;
        }
        return -1;
    }

    private int findEmeraldOrEmptyPlayerSlotInCrafting(CraftingScreenHandler handler) {
        for (int i = 10; i <= 45; i++) {
            ItemStack s = handler.getSlot(i).getStack();
            if (s.isOf(Items.EMERALD) && s.getCount() < s.getMaxCount()) return i;
        }
        return findEmptyPlayerSlotInCrafting(handler);
    }

    private MerchantScreenHandler getActiveMerchantHandler(MinecraftClient client, ClientPlayerEntity player) {
        if (client.currentScreen instanceof MerchantScreen ms) {
            return ms.getScreenHandler();
        }
        if (player.currentScreenHandler instanceof MerchantScreenHandler mh) {
            return mh;
        }
        return null;
    }

    private VillagerEntity findEntityByUuid(ClientWorld world, UUID uuid) {
        if (uuid == null) return null;
        for (Entity entity : world.getEntities()) {
            if (entity instanceof VillagerEntity v && v.getUuid().equals(uuid)) {
                return v;
            }
        }
        return null;
    }

    private Vec3d getVillagerAimPoint(VillagerEntity villager, int attempt) {
        Box box = villager.getBoundingBox();
        Vec3d center = box.getCenter();
        return switch (attempt % 4) {
            case 0 -> villager.getEyePos();
            case 1 -> new Vec3d(center.x, box.maxY - 0.15, center.z);
            case 2 -> new Vec3d(center.x, center.y + 0.25, center.z);
            default -> center;
        };
    }

    private boolean isCrosshairOnVillager(MinecraftClient client, VillagerEntity villager) {
        return client.crosshairTarget instanceof EntityHitResult ehr
            && ehr.getEntity().getUuid().equals(villager.getUuid());
    }

    private void lookAt(ClientPlayerEntity player, Vec3d target) {
        Vec3d eyePos = player.getEyePos();
        double dx = target.x - eyePos.x;
        double dy = target.y - eyePos.y;
        double dz = target.z - eyePos.z;
        double horizDist = Math.sqrt(dx * dx + dz * dz);

        float yaw = (float) (MathHelper.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) (-(MathHelper.atan2(dy, horizDist) * (180.0 / Math.PI)));

        player.setYaw(yaw);
        player.setPitch(MathHelper.clamp(pitch, -90.0f, 90.0f));
    }

    private void releaseMovementKeys(MinecraftClient client) {
        if (client != null && client.options != null) {
            client.options.forwardKey.setPressed(false);
        }
    }

    private void releaseKeys(MinecraftClient client) {
        if (client != null && client.options != null) {
            client.options.forwardKey.setPressed(false);
            client.options.useKey.setPressed(false);
        }
    }

    private void transitionTo(State next) {
        this.state = next;
        this.stateTicks = 0;
    }

    private void sendChat(MinecraftClient client, String message, Formatting color) {
        if (client.player != null) {
            client.player.sendMessage(Text.literal("[StringBot] " + message).formatted(color), false);
        }
    }

    private void sendActionBar(MinecraftClient client, String message, Formatting color) {
        if (client.player != null) {
            client.player.sendMessage(Text.literal("[StringBot] " + message).formatted(color), true);
        }
    }
}
