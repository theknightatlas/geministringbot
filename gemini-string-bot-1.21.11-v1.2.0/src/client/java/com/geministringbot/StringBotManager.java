package com.geministringbot;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ChatScreen;
import net.minecraft.client.gui.screen.ingame.MerchantScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.Entity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.BlockItem;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class StringBotManager {

    private static final int HUNGER_EAT_THRESHOLD = 16;
    private static final int EMERALDS_PER_BLOCK_STACK = 9 * 64; // 576 emeralds = 64 emerald blocks
    private static final int MIN_STRING_FOR_TRADE = 20;
    private static final int SEARCH_RADIUS = 42;

    // Server-safe click intervals (ticks; 20 ticks = 1 second)
    private static final int CHEST_CLICK_INTERVAL = 3;
    private static final int CRAFT_CLICK_INTERVAL = 5;
    private static final int TRADE_STEP_INTERVAL = 3;

    // Default 3-minute villager restock fallback if plugin message format isn't matched
    private static final long DEFAULT_RESTOCK_MS = 180_000L;
    private static final long TIMER_SAFETY_BUFFER_MS = 1_500L;
    private static final long EARLY_RETRY_MS = 10_000L;

    private static final Pattern FORMATTING_CODE_PATTERN = Pattern.compile("\u00A7[0-9a-fk-orA-FK-OR]");
    private static final Pattern CLOCK_TIME_PATTERN = Pattern.compile("\\b(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\b");
    private static final Pattern UNIT_TIME_PATTERN = Pattern.compile(
        "(\\d+(?:\\.\\d+)?)\\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\\b",
        Pattern.CASE_INSENSITIVE
    );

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
    private final Map<UUID, Long> villagerReadyAtMs = new HashMap<>();
    private final Set<UUID> chatTimerCapturedThisTrade = new HashSet<>();
    private BlockPos craftingTablePos;

    private boolean refillingString = false;
    private boolean emergencyCraft = false;

    private BlockPos activeChestPos;
    private UUID activeVillagerUuid;
    private UUID lastLockedVillagerUuid;
    private long lastLockedAtMs = 0L;
    private UUID waitingVillagerUuid;
    private int waitingVillagerNumber = 1;

    private List<BlockPos> currentPath = new ArrayList<>();
    private int pathIndex = 0;
    private Vec3d lastWalkPos = Vec3d.ZERO;
    private int stuckTicks = 0;

    private int stateTicks = 0;
    private int cooldownTicks = 0;
    private int openRetries = 0;
    private int tradesThisOpen = 0;
    private int tradeStep = 0; // 0 = select trade, 1 = wait & shift-click output
    private int tradeWaitTicks = 0;
    private int totalTradesDone = 0;
    private int totalBlocksCrafted = 0;
    private boolean warnedNoFood = false;
    private int chestEmptyWaitLoops = 0;

    // Crafting stall detection
    private int lastCraftSignature = 0;
    private int craftStallTicks = 0;

    public void start(MinecraftClient client) {
        if (client.player == null || client.world == null) return;

        releaseKeys(client);
        scanHallway(client);

        if (villagerUuids.isEmpty()) {
            sendChat(client, "No Fisherman villagers with clear front booths found in this hallway.", Formatting.RED);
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

        clearTransientState();
        emptyChests.clear();
        villagerReadyAtMs.clear();
        chatTimerCapturedThisTrade.clear();
        totalTradesDone = 0;
        totalBlocksCrafted = 0;
        warnedNoFood = false;

        sendChat(
            client,
            "Started! Found " + villagerUuids.size() + " fishermen, "
                + chestPositions.size() + " chests, crafting table at " + craftingTablePos.toShortString()
                + ". Press any movement key to stop, or /stringbot reset to clear timers.",
            Formatting.GREEN
        );
        transitionTo(State.DECIDE_NEXT);
    }

    public void stop(MinecraftClient client, String reason) {
        releaseKeys(client);
        if (state == State.IDLE) return;
        state = State.IDLE;
        currentPath.clear();
        activeVillagerUuid = null;
        waitingVillagerUuid = null;
        sendChat(client, reason, Formatting.YELLOW);
    }

    /**
     * Full reset command (/stringbot reset): stops the bot, releases all keys, closes any
     * open screen, clears all restock timers, empty-chest flags, and stuck counters, and rescans.
     */
    public void reset(MinecraftClient client) {
        releaseKeys(client);
        if (client.player != null && client.currentScreen != null && !(client.currentScreen instanceof ChatScreen)) {
            client.player.closeHandledScreen();
        }

        state = State.IDLE;
        clearTransientState();
        emptyChests.clear();
        villagerReadyAtMs.clear();
        chatTimerCapturedThisTrade.clear();
        chestPositions.clear();
        villagerUuids.clear();
        craftingTablePos = null;
        totalTradesDone = 0;
        totalBlocksCrafted = 0;
        warnedNoFood = false;

        if (client.player != null && client.world != null) {
            scanHallway(client);
            sendChat(
                client,
                "Full reset complete! All villager timers & chest states cleared. Ready to start ("
                    + villagerUuids.size() + " fishermen, " + chestPositions.size() + " chests).",
                Formatting.GREEN
            );
        }
    }

    private void clearTransientState() {
        currentPath.clear();
        pathIndex = 0;
        stuckTicks = 0;
        refillingString = false;
        emergencyCraft = false;
        activeChestPos = null;
        activeVillagerUuid = null;
        lastLockedVillagerUuid = null;
        lastLockedAtMs = 0L;
        waitingVillagerUuid = null;
        waitingVillagerNumber = 1;
        stateTicks = 0;
        cooldownTicks = 0;
        openRetries = 0;
        tradesThisOpen = 0;
        tradeStep = 0;
        tradeWaitTicks = 0;
        chestEmptyWaitLoops = 0;
        lastCraftSignature = 0;
        craftStallTicks = 0;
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

        long now = System.currentTimeMillis();
        int readyCount = 0;
        long soonestMs = Long.MAX_VALUE;
        for (UUID uuid : villagerUuids) {
            long readyAt = villagerReadyAtMs.getOrDefault(uuid, 0L);
            if (readyAt <= now) {
                readyCount++;
            } else {
                soonestMs = Math.min(soonestMs, readyAt - now);
            }
        }

        String nextStr = readyCount > 0
            ? readyCount + "/" + villagerUuids.size() + " ready"
            : "next in " + formatDuration(soonestMs == Long.MAX_VALUE ? 0 : soonestMs);

        sendChat(
            client,
            "State: " + state
                + " | Villagers: " + nextStr
                + " | String: " + stringCount
                + " | Emeralds: " + emeraldCount
                + " | Blocks: " + blockCount
                + " | Trades: " + totalTradesDone
                + " | Crafted: " + totalBlocksCrafted,
            Formatting.AQUA
        );
    }

    /**
     * Parses restock countdown messages printed by villager optimization plugins
     * right after a villager runs out of stock (e.g. "2m 59s", "3 minutes", "02:58", "180s").
     */
    public void onServerMessage(String rawText) {
        if (state == State.IDLE || rawText == null || rawText.isEmpty()) return;

        String cleaned = FORMATTING_CODE_PATTERN.matcher(rawText).replaceAll("").trim();
        if (cleaned.isEmpty() || cleaned.startsWith("[StringBot]")) return;

        long now = System.currentTimeMillis();

        UUID targetUuid = null;
        if ((state == State.TRADE_VILLAGER || state == State.OPEN_VILLAGER) && activeVillagerUuid != null) {
            targetUuid = activeVillagerUuid;
        } else if (lastLockedVillagerUuid != null && (now - lastLockedAtMs) <= 6_000L) {
            targetUuid = lastLockedVillagerUuid;
        }

        if (targetUuid == null) return;

        long durationMs = parseRestockDurationMs(cleaned);
        if (durationMs <= 0L) return;

        villagerReadyAtMs.put(targetUuid, now + durationMs + TIMER_SAFETY_BUFFER_MS);
        chatTimerCapturedThisTrade.add(targetUuid);

        int idx = villagerUuids.indexOf(targetUuid);
        String label = idx >= 0 ? "Villager #" + (idx + 1) : "Villager";
        MinecraftClient client = MinecraftClient.getInstance();
        sendActionBar(client, label + " restock timer captured: " + formatDuration(durationMs), Formatting.AQUA);
    }

    public void onClientTick(MinecraftClient client) {
        if (state == State.IDLE) return;

        if (client.player == null || client.world == null || client.interactionManager == null) {
            releaseKeys(client);
            state = State.IDLE;
            return;
        }

        // Auto-stop immediately if the player physically presses any movement key
        if (isUserPressingMovementKey(client)) {
            stop(client, "Auto-stopped: movement key pressed.");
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
            case WAIT_RESTOCK -> handleWaitRestock(client, player);
            default -> {}
        }
    }

    // ==================== CORE DECISION ENGINE ====================

    private void handleDecideNext(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        releaseKeys(client);

        if (client.currentScreen != null) {
            player.closeHandledScreen();
            cooldownTicks = 3;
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
        //    OR when inventory has no room left for more emeralds and we have >= 9 emeralds
        boolean nineStacksReady = emeraldCount >= EMERALDS_PER_BLOCK_STACK;
        boolean needSpaceCraft = emeraldCount >= 9 && (!canFitEmerald || (emptySlots == 0 && stringCount < MIN_STRING_FOR_TRADE));

        if (nineStacksReady || needSpaceCraft) {
            emergencyCraft = !nineStacksReady;
            if (walkToBlock(client, player, world, craftingTablePos, 2.6, State.OPEN_CRAFTING)) {
                sendActionBar(client, "Walking to crafting table (" + emeraldCount + " emeralds)...", Formatting.GREEN);
                return;
            } else {
                stop(client, "Cannot reach crafting table at " + craftingTablePos.toShortString() + ".");
                return;
            }
        }

        // 3. Check if inventory is completely filled with emerald blocks (or has no emerald slot left)
        if (!canFitEmerald && emeraldCount < 9) {
            int totalBlocks = countItem(player, Items.EMERALD_BLOCK);
            player.playSound(SoundEvents.ENTITY_PLAYER_LEVELUP, 1.0f, 1.0f);
            stop(
                client,
                "Inventory full! Total emerald blocks: " + totalBlocks
                    + " (" + (totalBlocks / 64) + " stacks + " + (totalBlocks % 64) + ")."
            );
            return;
        }
        if (emptySlots == 1 && !hasPartialEmerald && !hasPartialBlock && stringCount < MIN_STRING_FOR_TRADE && emeraldCount < 9) {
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
        boolean canHoldMoreString = canTakeMoreString(player);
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
                    refillingString = false;
                } else {
                    chestEmptyWaitLoops++;
                    emptyChests.clear();
                    sendActionBar(client, "Chests empty — waiting for string farm (check #" + chestEmptyWaitLoops + ")...", Formatting.YELLOW);
                    cooldownTicks = 60;
                    return;
                }
            } else {
                activeChestPos = nextChest;
                if (walkToBlock(client, player, world, activeChestPos, 2.6, State.OPEN_CHEST)) {
                    sendActionBar(client, "Refilling string from chest...", Formatting.AQUA);
                    return;
                } else {
                    emptyChests.add(activeChestPos);
                    return;
                }
            }
        }

        // 5. Pick the next ready villager in sequential order (1 -> 2 -> ... -> N).
        //    When all villagers are on cooldown, stop and wait for the earliest villager
        //    (Villager #1, then #2, etc.) to finish restocking.
        if (villagerUuids.isEmpty()) {
            stop(client, "No Fisherman villagers tracked.");
            return;
        }

        long now = System.currentTimeMillis();
        UUID readyUuid = null;
        int readyIdx = -1;
        UUID soonestUuid = null;
        int soonestIdx = -1;
        long soonestReadyAt = Long.MAX_VALUE;

        for (int i = 0; i < villagerUuids.size(); i++) {
            UUID uuid = villagerUuids.get(i);
            VillagerEntity v = findEntityByUuid(world, uuid);
            if (v == null || !v.isAlive()) continue;

            long readyAt = villagerReadyAtMs.getOrDefault(uuid, 0L);
            if (readyAt <= now) {
                readyUuid = uuid;
                readyIdx = i;
                break;
            }
            if (readyAt < soonestReadyAt) {
                soonestReadyAt = readyAt;
                soonestUuid = uuid;
                soonestIdx = i;
            }
        }

        if (readyUuid == null) {
            if (soonestUuid == null) {
                stop(client, "All tracked villagers are missing.");
                return;
            }
            waitingVillagerUuid = soonestUuid;
            waitingVillagerNumber = soonestIdx + 1;
            transitionTo(State.WAIT_RESTOCK);
            return;
        }

        VillagerEntity targetVillager = findEntityByUuid(world, readyUuid);
        if (targetVillager == null) {
            villagerReadyAtMs.put(readyUuid, now + EARLY_RETRY_MS);
            return;
        }

        activeVillagerUuid = readyUuid;
        if (walkToVillager(client, player, world, targetVillager, State.AIM_VILLAGER)) {
            sendActionBar(
                client,
                "Villager " + (readyIdx + 1) + "/" + villagerUuids.size()
                    + " | String: " + stringCount + " | Emeralds: " + emeraldCount + "/576",
                Formatting.WHITE
            );
        } else {
            // No valid front booth tile reachable -> defer and never click through blocks
            villagerReadyAtMs.put(readyUuid, now + 30_000L);
        }
    }

    // ==================== WAITING FOR NEXT VILLAGER RESTOCK ====================

    private void handleWaitRestock(MinecraftClient client, ClientPlayerEntity player) {
        releaseKeys(client);

        if (player.getHungerManager().getFoodLevel() <= HUNGER_EAT_THRESHOLD && findHotbarFoodSlot(player) != -1) {
            transitionTo(State.EAT_FOOD);
            return;
        }

        if (waitingVillagerUuid == null) {
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        long now = System.currentTimeMillis();
        long readyAt = villagerReadyAtMs.getOrDefault(waitingVillagerUuid, 0L);
        long remaining = readyAt - now;

        if (remaining <= 0L) {
            waitingVillagerUuid = null;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        if (stateTicks == 1 || stateTicks % 10 == 0) {
            sendActionBar(
                client,
                "Waiting for Villager #" + waitingVillagerNumber + "/" + villagerUuids.size()
                    + " to restock: " + formatDuration(remaining),
                Formatting.YELLOW
            );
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
        List<BlockPos> path = HallwayPathfinder.findPathToBlock(
            world, player, player.getBlockPos(), targetBlock, reach, SEARCH_RADIUS
        );
        if (path == null) return false;

        if (path.isEmpty()) {
            openRetries = 0;
            transitionTo(nextState);
            return true;
        }

        this.currentPath = new ArrayList<>(path);
        this.pathIndex = 0;
        this.afterWalkState = nextState;
        this.lastWalkPos = player.getEntityPos();
        this.stuckTicks = 0;
        transitionTo(State.WALK_TO_TARGET);
        return true;
    }

    private boolean walkToVillager(
        MinecraftClient client,
        ClientPlayerEntity player,
        ClientWorld world,
        VillagerEntity villager,
        State nextState
    ) {
        List<BlockPos> path = HallwayPathfinder.findPathToVillager(
            world, player, player.getBlockPos(), villager, SEARCH_RADIUS
        );
        if (path == null) return false;

        if (path.isEmpty()) {
            openRetries = 0;
            transitionTo(nextState);
            return true;
        }

        this.currentPath = new ArrayList<>(path);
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
        boolean isFinal = (pathIndex == currentPath.size() - 1);
        Vec3d wpCenter = new Vec3d(wp.getX() + 0.5, player.getEntityPos().y, wp.getZ() + 0.5);
        Vec3d pos = player.getEntityPos();

        double dx = wpCenter.x - pos.x;
        double dz = wpCenter.z - pos.z;
        double horizDist = Math.sqrt(dx * dx + dz * dz);

        // Tighter alignment on the final booth tile so we stand dead-center in front of the villager
        double tolerance = isFinal ? 0.24 : 0.38;
        if (horizDist <= tolerance) {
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

        if (pos.squaredDistanceTo(lastWalkPos) < 0.0015) {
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

        selectSafeHandSlot(player);
        Vec3d hitPos = Vec3d.ofCenter(activeChestPos).add(0.0, 0.4375, 0.0);
        lookAt(player, hitPos);

        if (stateTicks == 3 || (stateTicks > 3 && stateTicks % 15 == 0)) {
            BlockHitResult bhr = new BlockHitResult(hitPos, Direction.UP, activeChestPos, false);
            ActionResult res = client.interactionManager.interactBlock(player, Hand.MAIN_HAND, bhr);
            if (res.isAccepted()) {
                player.swingHand(Hand.MAIN_HAND);
            }
        }

        if (stateTicks > 50) {
            emptyChests.add(activeChestPos);
            transitionTo(State.DECIDE_NEXT);
        }
    }

    private void handleLootChest(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof GenericContainerScreenHandler handler)) {
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        if (stateTicks % CHEST_CLICK_INTERVAL != 0) return;

        if (!canTakeMoreString(player)) {
            refillingString = false;
            player.closeHandledScreen();
            cooldownTicks = 4;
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
            if (activeChestPos != null) {
                emptyChests.add(activeChestPos);
            }
            player.closeHandledScreen();
            cooldownTicks = 4;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        client.interactionManager.clickSlot(handler.syncId, stringSlot, 0, SlotActionType.QUICK_MOVE, player);
    }

    // ==================== VILLAGER TRADING (STRICT CROSSHAIR + BOOTH-FRONT) ====================

    private void handleAimVillager(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        releaseMovementKeys(client);

        VillagerEntity villager = findEntityByUuid(world, activeVillagerUuid);
        if (villager == null || !villager.isAlive()) {
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        // Strict unobstructed LOS + reach <= 2.75 check
        Vec3d visiblePoint = HallwayPathfinder.findVisibleVillagerPoint(world, player, player.getEyePos(), villager);
        if (visiblePoint == null) {
            openRetries++;
            if (openRetries >= 2) {
                villagerReadyAtMs.put(activeVillagerUuid, System.currentTimeMillis() + 30_000L);
                transitionTo(State.DECIDE_NEXT);
            } else if (!walkToVillager(client, player, world, villager, State.AIM_VILLAGER)) {
                villagerReadyAtMs.put(activeVillagerUuid, System.currentTimeMillis() + 30_000L);
                transitionTo(State.DECIDE_NEXT);
            }
            return;
        }

        // Hold a safe item (never string, torches, blocks, or food)
        selectSafeHandSlot(player);
        lookAt(player, visiblePoint);

        // Wait at least 3 ticks so server receives our updated rotation & client crosshair updates
        if (stateTicks >= 3 && isCrosshairOnVillager(client, villager)) {
            transitionTo(State.OPEN_VILLAGER);
            return;
        }

        if (stateTicks >= 12) {
            // Crosshair still did not lock onto the villager (blocked by pillar/barrel) -> re-walk to exact front tile
            openRetries++;
            if (openRetries >= 3) {
                villagerReadyAtMs.put(activeVillagerUuid, System.currentTimeMillis() + EARLY_RETRY_MS);
                transitionTo(State.DECIDE_NEXT);
            } else if (!walkToVillager(client, player, world, villager, State.AIM_VILLAGER)) {
                villagerReadyAtMs.put(activeVillagerUuid, System.currentTimeMillis() + 30_000L);
                transitionTo(State.DECIDE_NEXT);
            }
        }
    }

    private void handleOpenVillager(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        VillagerEntity villager = findEntityByUuid(world, activeVillagerUuid);
        if (villager == null || !villager.isAlive()) {
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        // ONLY click when vanilla crosshair is directly on this villager -> impossible to trade through blocks!
        if (!isCrosshairOnVillager(client, villager)) {
            openRetries++;
            if (openRetries >= 3) {
                villagerReadyAtMs.put(activeVillagerUuid, System.currentTimeMillis() + EARLY_RETRY_MS);
                transitionTo(State.DECIDE_NEXT);
            } else {
                transitionTo(State.AIM_VILLAGER);
            }
            return;
        }

        chatTimerCapturedThisTrade.remove(activeVillagerUuid);
        selectSafeHandSlot(player);

        EntityHitResult ehr = (EntityHitResult) client.crosshairTarget;
        ActionResult res = client.interactionManager.interactEntityAtLocation(player, villager, ehr, Hand.MAIN_HAND);
        if (!res.isAccepted()) {
            res = client.interactionManager.interactEntity(player, villager, Hand.MAIN_HAND);
        }
        if (res.isAccepted()) {
            player.swingHand(Hand.MAIN_HAND);
        }

        tradesThisOpen = 0;
        tradeStep = 0;
        tradeWaitTicks = 0;
        transitionTo(State.TRADE_VILLAGER);
    }

    private void handleTradeVillager(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        MerchantScreenHandler handler = getActiveMerchantHandler(client, player);
        if (handler == null) {
            if (stateTicks > 20) {
                openRetries++;
                if (openRetries >= 3) {
                    villagerReadyAtMs.put(activeVillagerUuid, System.currentTimeMillis() + EARLY_RETRY_MS);
                    transitionTo(State.DECIDE_NEXT);
                } else {
                    transitionTo(State.AIM_VILLAGER);
                }
            }
            return;
        }

        TradeOfferList offers = handler.getRecipes();
        if (offers == null || offers.isEmpty()) {
            if (stateTicks > 35) {
                player.closeHandledScreen();
                villagerReadyAtMs.put(activeVillagerUuid, System.currentTimeMillis() + EARLY_RETRY_MS);
                transitionTo(State.DECIDE_NEXT);
            }
            return;
        }

        int stringCount = countItem(player, Items.STRING);
        int emeraldCount = countItem(player, Items.EMERALD);
        boolean canFitEmerald = countEmptySlots(player) > 0 || hasPartialStack(player, Items.EMERALD);

        if (emeraldCount >= EMERALDS_PER_BLOCK_STACK || !canFitEmerald) {
            player.closeHandledScreen();
            cooldownTicks = 4;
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

        if (tradeIdx == -1 || stringOffer == null) {
            player.closeHandledScreen();
            villagerReadyAtMs.put(activeVillagerUuid, System.currentTimeMillis() + DEFAULT_RESTOCK_MS);
            cooldownTicks = 3;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        if (stringOffer.isDisabled()) {
            long now = System.currentTimeMillis();
            lastLockedVillagerUuid = activeVillagerUuid;
            lastLockedAtMs = now;

            if (!chatTimerCapturedThisTrade.contains(activeVillagerUuid)) {
                long fallback = (tradesThisOpen > 0 || !villagerReadyAtMs.containsKey(activeVillagerUuid))
                    ? DEFAULT_RESTOCK_MS + TIMER_SAFETY_BUFFER_MS
                    : EARLY_RETRY_MS;
                villagerReadyAtMs.put(activeVillagerUuid, now + fallback);
            }

            player.closeHandledScreen();
            cooldownTicks = 5;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        int cost = stringOffer.getDisplayedFirstBuyItem().getCount();
        int slot0String = handler.getSlot(0).getStack().isOf(Items.STRING) ? handler.getSlot(0).getStack().getCount() : 0;
        if (stringCount + slot0String < cost) {
            // Out of string -> close, refill from chests, then return to this villager
            player.closeHandledScreen();
            refillingString = true;
            cooldownTicks = 4;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        if (tradesThisOpen > 25) {
            player.closeHandledScreen();
            cooldownTicks = 4;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        if (tradeStep == 0) {
            if (stateTicks % TRADE_STEP_INTERVAL != 0) return;

            handler.setRecipeIndex(tradeIdx);
            handler.switchTo(tradeIdx);
            if (client.getNetworkHandler() != null) {
                client.getNetworkHandler().sendPacket(new SelectMerchantTradeC2SPacket(tradeIdx));
            }
            tradeStep = 1;
            tradeWaitTicks = 0;
        } else {
            tradeWaitTicks++;
            ItemStack out = handler.getSlot(2).getStack();
            if (!out.isEmpty() && out.isOf(Items.EMERALD) && tradeWaitTicks >= 2) {
                client.interactionManager.clickSlot(handler.syncId, 2, 0, SlotActionType.QUICK_MOVE, player);
                totalTradesDone++;
                tradesThisOpen++;
                tradeStep = 0;
                cooldownTicks = 2;
            } else if (tradeWaitTicks >= 12) {
                // Server didn't populate slot 2 -> retry selecting trade
                tradeStep = 0;
            }
        }
    }

    // ==================== CRAFTING EMERALD BLOCKS (SERVER-SAFE & STALL-PROOF) ====================

    private void handleOpenCrafting(MinecraftClient client, ClientPlayerEntity player) {
        releaseMovementKeys(client);

        if (player.currentScreenHandler instanceof CraftingScreenHandler) {
            lastCraftSignature = 0;
            craftStallTicks = 0;
            cooldownTicks = 4; // Let server finish syncing screen slots
            transitionTo(State.CRAFT_BLOCKS);
            return;
        }

        if (craftingTablePos == null) {
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        selectSafeHandSlot(player);
        Vec3d hitPos = Vec3d.ofCenter(craftingTablePos).add(0.0, 0.5, 0.0);
        lookAt(player, hitPos);

        if (stateTicks == 3 || (stateTicks > 3 && stateTicks % 15 == 0)) {
            BlockHitResult bhr = new BlockHitResult(hitPos, Direction.UP, craftingTablePos, false);
            ActionResult res = client.interactionManager.interactBlock(player, Hand.MAIN_HAND, bhr);
            if (res.isAccepted()) {
                player.swingHand(Hand.MAIN_HAND);
            }
        }

        if (stateTicks > 55) {
            stop(client, "Could not open crafting table at " + craftingTablePos.toShortString() + ".");
        }
    }

    private void handleCraftBlocks(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof CraftingScreenHandler handler)) {
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        // Stall / server-desync detection: track grid + cursor state
        int sig = computeCraftSignature(handler);
        if (sig == lastCraftSignature) {
            craftStallTicks++;
            if (craftStallTicks > 50) {
                // Close crafting table so server cleanly returns grid items & resyncs, then retry
                sendActionBar(client, "Crafting table desynced — reopening to resync...", Formatting.YELLOW);
                player.closeHandledScreen();
                craftStallTicks = 0;
                cooldownTicks = 10;
                transitionTo(State.DECIDE_NEXT);
                return;
            }
        } else {
            lastCraftSignature = sig;
            craftStallTicks = 0;
        }

        // Pace clicks to every 5 ticks (250ms) so multiplayer anti-cheat / rate-limits never drop clicks
        if (stateTicks % CRAFT_CLICK_INTERVAL != 0) return;

        int syncId = handler.syncId;
        int totalSlots = handler.slots.size();
        ItemStack cursor = handler.getCursorStack();

        // 1. If cursor is empty and output slot 0 has Emerald Blocks -> shift-click output!
        if (cursor.isEmpty() && handler.getSlot(0).getStack().isOf(Items.EMERALD_BLOCK)) {
            int minInGrid = Integer.MAX_VALUE;
            for (int g = 1; g <= 9; g++) {
                minInGrid = Math.min(minInGrid, handler.getSlot(g).getStack().getCount());
            }
            if (minInGrid > 0 && minInGrid < Integer.MAX_VALUE) {
                totalBlocksCrafted += minInGrid;
            }
            client.interactionManager.clickSlot(syncId, 0, 0, SlotActionType.QUICK_MOVE, player);
            cooldownTicks = 4;
            return;
        }

        int totalEmeralds = countEmeraldsInCraftingHandler(handler, totalSlots);
        int minTarget = emergencyCraft ? 9 : EMERALDS_PER_BLOCK_STACK;

        // 2. If holding something on the cursor
        if (!cursor.isEmpty()) {
            if (!cursor.isOf(Items.EMERALD)) {
                // Non-emerald accidentally picked up: drop into first empty player slot
                int emptySlot = findEmptyPlayerSlotInCrafting(handler, totalSlots);
                if (emptySlot != -1) {
                    client.interactionManager.clickSlot(syncId, emptySlot, 0, SlotActionType.PICKUP, player);
                } else {
                    player.closeHandledScreen();
                    cooldownTicks = 6;
                    transitionTo(State.DECIDE_NEXT);
                }
                return;
            }

            int emptyGrid = findFirstEmptyGridSlot(handler);
            if (emptyGrid != -1 && totalEmeralds >= minTarget) {
                int stacksInInv = countEmeraldStacksInCraftingPlayer(handler, totalSlots);
                int emptyGridCount = countEmptyGridSlots(handler);

                if (stacksInInv >= emptyGridCount - 1) {
                    // Normal 9-stack mode: place entire emerald stack into empty grid slot
                    client.interactionManager.clickSlot(syncId, emptyGrid, 0, SlotActionType.PICKUP, player);
                } else {
                    // Cleanup mode (<9 stacks): right-click 1 emerald into each empty grid slot
                    client.interactionManager.clickSlot(syncId, emptyGrid, 1, SlotActionType.PICKUP, player);
                }
                return;
            }

            // Grid is full or done: return remaining cursor emeralds to player inventory
            int returnSlot = findEmeraldOrEmptyPlayerSlotInCrafting(handler, totalSlots);
            if (returnSlot != -1) {
                client.interactionManager.clickSlot(syncId, returnSlot, 0, SlotActionType.PICKUP, player);
            } else {
                player.closeHandledScreen();
                cooldownTicks = 6;
                transitionTo(State.DECIDE_NEXT);
            }
            return;
        }

        // 3. Cursor is empty: if we no longer meet minTarget, clear any leftover grid items and close
        if (totalEmeralds < minTarget) {
            int nonEmptyGrid = findFirstNonEmptyGridSlot(handler);
            if (nonEmptyGrid != -1) {
                client.interactionManager.clickSlot(syncId, nonEmptyGrid, 0, SlotActionType.QUICK_MOVE, player);
                return;
            }
            player.closeHandledScreen();
            emergencyCraft = false;
            cooldownTicks = 4;
            transitionTo(State.DECIDE_NEXT);
            return;
        }

        // 4. Fill next empty grid slot from player inventory (10..totalSlots-1)
        int emptyGrid = findFirstEmptyGridSlot(handler);
        if (emptyGrid != -1) {
            int bestSrc = findLargestEmeraldSlotInCraftingPlayer(handler, totalSlots);
            if (bestSrc != -1) {
                client.interactionManager.clickSlot(syncId, bestSrc, 0, SlotActionType.PICKUP, player);
                return;
            }
            // No emeralds left in player inventory, yet grid has empty slots -> pull leftover grid stacks back to rebalance
            int nonEmptyGrid = findFirstNonEmptyGridSlot(handler);
            if (nonEmptyGrid != -1) {
                client.interactionManager.clickSlot(syncId, nonEmptyGrid, 0, SlotActionType.QUICK_MOVE, player);
                return;
            }
        }
        // If all 9 grid slots are filled and output hasn't appeared yet, just wait for server packet (stall detector covers timeout)
    }

    private int computeCraftSignature(CraftingScreenHandler handler) {
        int hash = handler.getCursorStack().getCount() * 31 + (handler.getCursorStack().isOf(Items.EMERALD) ? 7 : 0);
        for (int i = 0; i <= 9; i++) {
            ItemStack s = handler.getSlot(i).getStack();
            hash = hash * 31 + s.getCount() + (s.isOf(Items.EMERALD_BLOCK) ? 1000 : (s.isOf(Items.EMERALD) ? 100 : 0));
        }
        return hash;
    }

    // ==================== HALLWAY SCANNING (STRICT FRONT-BOOTH FILTER) ====================

    private void scanHallway(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        BlockPos origin = player.getBlockPos();

        craftingTablePos = null;
        double bestCraftDist = Double.MAX_VALUE;
        List<BlockPos> rawChests = new ArrayList<>();

        for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
            for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz++) {
                if (dx * dx + dz * dz > SEARCH_RADIUS * SEARCH_RADIUS) continue;
                for (int dy = -2; dy <= 2; dy++) {
                    BlockPos pos = origin.add(dx, dy, dz);
                    BlockState bs = world.getBlockState(pos);

                    if (bs.isOf(Blocks.CRAFTING_TABLE)) {
                        double dSq = player.getEntityPos().squaredDistanceTo(Vec3d.ofCenter(pos));
                        if (dSq < bestCraftDist
                            && HallwayPathfinder.findPathToBlock(world, player, origin, pos, 2.6, SEARCH_RADIUS) != null) {
                            bestCraftDist = dSq;
                            craftingTablePos = pos.toImmutable();
                        }
                    } else if (bs.isOf(Blocks.CHEST) || bs.isOf(Blocks.TRAPPED_CHEST)) {
                        rawChests.add(pos.toImmutable());
                    }
                }
            }
        }

        // Deduplicate double chests, keeping the half adjacent to the walkway with clear LOS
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
                    if (hasAdjacentWalkable(world, adj, origin.getY()) && !hasAdjacentWalkable(world, pos, origin.getY())) {
                        chosen = adj;
                    }
                    break;
                }
            }

            if (HallwayPathfinder.findPathToBlock(world, player, origin, chosen, 2.6, SEARCH_RADIUS) != null) {
                chestPositions.add(chosen);
            }
        }

        // Scan ONLY Fisherman villagers with a reachable front-center booth standing tile
        Box box = new Box(origin).expand(SEARCH_RADIUS, 3.0, SEARCH_RADIUS);
        List<VillagerEntity> foundVillagers = world.getEntitiesByClass(
            VillagerEntity.class,
            box,
            v -> v.isAlive()
                && !v.isBaby()
                && v.getVillagerData().profession().matchesKey(VillagerProfession.FISHERMAN)
                && HallwayPathfinder.findPathToVillager(world, player, origin, v, SEARCH_RADIUS) != null
        );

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

    // ==================== MOVEMENT AUTO-STOP & CHAT TIMER PARSER ====================

    private boolean isUserPressingMovementKey(MinecraftClient client) {
        if (client.currentScreen instanceof ChatScreen) {
            return false;
        }
        return isPhysicallyPressed(client, client.options.forwardKey)
            || isPhysicallyPressed(client, client.options.backKey)
            || isPhysicallyPressed(client, client.options.leftKey)
            || isPhysicallyPressed(client, client.options.rightKey)
            || isPhysicallyPressed(client, client.options.jumpKey)
            || isPhysicallyPressed(client, client.options.sneakKey);
    }

    private boolean isPhysicallyPressed(MinecraftClient client, KeyBinding keyBinding) {
        InputUtil.Key key = InputUtil.fromTranslationKey(keyBinding.getBoundKeyTranslationKey());
        if (key.getCategory() == InputUtil.Type.KEYSYM && key.getCode() != InputUtil.UNKNOWN_KEY.getCode()) {
            return InputUtil.isKeyPressed(client.getWindow(), key.getCode());
        }
        return false;
    }

    private long parseRestockDurationMs(String message) {
        String lower = message.toLowerCase(Locale.ROOT);
        boolean hasKeyword = lower.contains("restock")
            || lower.contains("stock")
            || lower.contains("cooldown")
            || lower.contains("refresh")
            || lower.contains("villager")
            || lower.contains("trade")
            || lower.contains("wait")
            || lower.contains("available")
            || lower.contains("ready")
            || lower.contains("remaining")
            || lower.contains("left");

        if (!hasKeyword) {
            return -1L;
        }

        Matcher clockMatcher = CLOCK_TIME_PATTERN.matcher(lower);
        if (clockMatcher.find()) {
            long totalSec;
            if (clockMatcher.group(3) != null) {
                long h = Long.parseLong(clockMatcher.group(1));
                long m = Long.parseLong(clockMatcher.group(2));
                long s = Long.parseLong(clockMatcher.group(3));
                totalSec = h * 3600L + m * 60L + s;
            } else {
                long m = Long.parseLong(clockMatcher.group(1));
                long s = Long.parseLong(clockMatcher.group(2));
                totalSec = m * 60L + s;
            }
            long ms = totalSec * 1000L;
            if (ms >= 1_000L && ms <= 3_600_000L) {
                return ms;
            }
        }

        Matcher unitMatcher = UNIT_TIME_PATTERN.matcher(lower);
        double totalSeconds = 0.0;
        boolean matchedAny = false;
        while (unitMatcher.find()) {
            double value = Double.parseDouble(unitMatcher.group(1));
            String unit = unitMatcher.group(2).toLowerCase(Locale.ROOT);
            if (unit.startsWith("h")) {
                totalSeconds += value * 3600.0;
                matchedAny = true;
            } else if (unit.startsWith("m")) {
                totalSeconds += value * 60.0;
                matchedAny = true;
            } else if (unit.startsWith("s")) {
                totalSeconds += value;
                matchedAny = true;
            }
        }

        if (matchedAny) {
            long ms = Math.round(totalSeconds * 1000.0);
            if (ms >= 1_000L && ms <= 3_600_000L) {
                return ms;
            }
        }

        return -1L;
    }

    private String formatDuration(long ms) {
        long totalSec = Math.max(0L, (ms + 999L) / 1000L);
        long mins = totalSec / 60L;
        long secs = totalSec % 60L;
        if (mins > 0) {
            return mins + "m " + secs + "s";
        }
        return secs + "s";
    }

    // ==================== INVENTORY & SCREEN HELPERS ====================

    private boolean canTakeMoreString(ClientPlayerEntity player) {
        int empty = countEmptySlots(player);
        int stringCount = countItem(player, Items.STRING);
        // Always leave at least 1 empty slot for incoming emeralds once we have at least 1 stack of string
        if (stringCount >= 64) {
            return empty >= 2 || hasPartialStack(player, Items.STRING);
        }
        return empty >= 2 || (empty == 1 && hasPartialStack(player, Items.EMERALD)) || hasPartialStack(player, Items.STRING);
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

    /**
     * Selects a hotbar slot that cannot place blocks, tripwire (string), torches, water, or trigger eating.
     */
    private void selectSafeHandSlot(ClientPlayerEntity player) {
        // 1. Prefer empty slot or emerald
        for (int i = 0; i < 9; i++) {
            ItemStack s = player.getInventory().getStack(i);
            if (s.isEmpty() || s.isOf(Items.EMERALD)) {
                player.getInventory().setSelectedSlot(i);
                return;
            }
        }
        // 2. Fallback: any non-placeable, non-food, non-bucket, non-rocket item (e.g., sword, pickaxe, totem)
        for (int i = 0; i < 9; i++) {
            ItemStack s = player.getInventory().getStack(i);
            if (!(s.getItem() instanceof BlockItem)
                && s.get(DataComponentTypes.FOOD) == null
                && !s.isOf(Items.STRING)
                && !s.isOf(Items.FIREWORK_ROCKET)
                && !s.isOf(Items.BUCKET)
                && !s.isOf(Items.WATER_BUCKET)
                && !s.isOf(Items.LAVA_BUCKET)) {
                player.getInventory().setSelectedSlot(i);
                return;
            }
        }
    }

    private int countEmeraldsInCraftingHandler(CraftingScreenHandler handler, int totalSlots) {
        int total = handler.getCursorStack().isOf(Items.EMERALD) ? handler.getCursorStack().getCount() : 0;
        for (int i = 1; i < totalSlots; i++) {
            ItemStack s = handler.getSlot(i).getStack();
            if (s.isOf(Items.EMERALD)) total += s.getCount();
        }
        return total;
    }

    private int countEmeraldStacksInCraftingPlayer(CraftingScreenHandler handler, int totalSlots) {
        int count = 0;
        for (int i = 10; i < totalSlots; i++) {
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

    private int findFirstNonEmptyGridSlot(CraftingScreenHandler handler) {
        for (int i = 1; i <= 9; i++) {
            if (!handler.getSlot(i).getStack().isEmpty()) return i;
        }
        return -1;
    }

    private int findLargestEmeraldSlotInCraftingPlayer(CraftingScreenHandler handler, int totalSlots) {
        int bestSlot = -1;
        int bestCount = 0;
        for (int i = 10; i < totalSlots; i++) {
            ItemStack s = handler.getSlot(i).getStack();
            if (s.isOf(Items.EMERALD) && s.getCount() > bestCount) {
                bestCount = s.getCount();
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    private int findEmptyPlayerSlotInCrafting(CraftingScreenHandler handler, int totalSlots) {
        for (int i = 10; i < totalSlots; i++) {
            if (handler.getSlot(i).getStack().isEmpty()) return i;
        }
        return -1;
    }

    private int findEmeraldOrEmptyPlayerSlotInCrafting(CraftingScreenHandler handler, int totalSlots) {
        for (int i = 10; i < totalSlots; i++) {
            ItemStack s = handler.getSlot(i).getStack();
            if (s.isOf(Items.EMERALD) && s.getCount() < s.getMaxCount()) return i;
        }
        return findEmptyPlayerSlotInCrafting(handler, totalSlots);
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
