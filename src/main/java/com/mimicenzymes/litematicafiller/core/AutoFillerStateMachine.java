package com.mimicenzymes.litematicafiller.core;

import com.mimicenzymes.litematicafiller.tool.BatchController;
import com.mimicenzymes.litematicafiller.config.Configs;
import com.mimicenzymes.litematicafiller.config.QuickShulkerOpenMode;
import com.mimicenzymes.litematicafiller.dependency.DependencyChecker;
import com.mimicenzymes.litematicafiller.dependency.DummyExtractor;
import com.mimicenzymes.litematicafiller.dependency.IShulkerExtractor;
import com.mimicenzymes.litematicafiller.dependency.QuickShulkerWrapper;
import com.mimicenzymes.litematicafiller.filter.ContainerBlockFilter;
import com.mimicenzymes.litematicafiller.network.ClickPacketRateLimiter;
import com.mimicenzymes.litematicafiller.network.TakeItOutCompat;
import com.mimicenzymes.litematicafiller.render.HighlightScanner;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CrafterMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.phys.BlockHitResult;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

public class AutoFillerStateMachine {

    public enum Phase {
        IDLE, AWAITING_DATA, INSPECTING, STASHING, GATHERING, FILLING, RETURNING
    }

    public static class FillTask {
        public final BlockPos targetPos;
        public final Map<Integer, ItemStack> requiredItems;
        public Map<Integer, ItemStack> missingItems;
        public boolean needsInspection;
        public boolean forcedManual;
        public int lastPrepareAttemptTick = -1000;

        public final Map<Integer, Integer> fillLedger = new HashMap<>();

        public FillTask(BlockPos targetPos, Map<Integer, ItemStack> requiredItems, Map<Integer, ItemStack> missingItems, boolean needsInspection, boolean forcedManual) {
            this.targetPos = targetPos;
            this.requiredItems = requiredItems;
            this.missingItems = missingItems;
            this.needsInspection = needsInspection;
            this.forcedManual = forcedManual;
            initLedger();
        }

        public void initLedger() {
            fillLedger.clear();
            for (Map.Entry<Integer, ItemStack> e : missingItems.entrySet()) {
                fillLedger.put(e.getKey(), e.getValue().getCount());
            }
        }
    }

    private static class StrictItemStackKey {
        public final ItemStack stack;
        public StrictItemStackKey(ItemStack stack) { this.stack = stack; }
        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof StrictItemStackKey)) return false;
            return ItemMatcher.isSameItem(this.stack, ((StrictItemStackKey) o).stack);
        }
        @Override
        public int hashCode() {
            return ItemMatcher.matchingHash(stack);
        }
    }

    private static final AutoFillerStateMachine INSTANCE = new AutoFillerStateMachine();
    public static AutoFillerStateMachine getInstance() { return INSTANCE; }
    private static final int MAX_TASK_QUEUE_SIZE = 20;
    private static final int MAX_ACTIONS_PER_TICK = 24;
    private static final int MAX_QUEUE_PREPARES_PER_TICK = 4;
    private static final int QUEUE_PREPARE_INTERVAL_TICKS = 2;
    private static final long MISSING_MATERIAL_MARKER_MS = 1200L;
    private static final long TICK_MS = 50L;

    private final Queue<FillTask> taskQueue = new ConcurrentLinkedQueue<>();
    private FillTask currentTask = null;
    private SlotMapper currentMapper = null;
    private AbstractContainerMenu mappedHandler = null;

    private Phase currentPhase = Phase.IDLE;
    private boolean guiOpenedForPhase = false;

    private final Deque<Runnable> actionQueue = new LinkedList<>();
    private final Queue<Integer> pendingShulkers = new LinkedList<>();

    private int actionWaitTicks = 0;
    private int watchdogTimer = 0;
    private int uiWaitTimer = 0;
    private int dataWaitTimer = 0;
    private boolean silentlyExtracting = false;
    private boolean yieldTick = false;

    private int activeShulkerSlot = -1;
    private int stashShulkerSlot = -1;
    private int stashItemSlot = -1;
    private TakeItOutRequest pendingTakeItOutRequest = null;

    private final Set<StrictItemStackKey> borrowedItems = new HashSet<>();
    private final Map<StrictItemStackKey, Integer> stashedItemCounts = new HashMap<>();
    private final Map<StrictItemStackKey, OrderlyStoredItem> orderlyStoredItems = new HashMap<>();

    private final Set<Integer> openedShulkerSlots = new LinkedHashSet<>();
    private final Map<Integer, Set<Item>> shulkerMisses = new HashMap<>();
    private final Map<BlockPos, Set<Item>> failedContainers = new ConcurrentHashMap<>();
    private final Map<BlockPos, Long> missingMaterialMarkers = new ConcurrentHashMap<>();
    private final Map<BlockPos, Long> recentFillingMarkers = new ConcurrentHashMap<>();
    private final Map<ExactMovePlanKey, List<ExactMoveClick>> exactMovePlanCache = new HashMap<>();
    private final Set<Integer> blacklistedSlots = new HashSet<>();

    private boolean lastContinuousState = false;
    private BlockPos lastCompletedTaskPos = null;
    private Set<Item> lastCompletedTaskItems = Collections.emptySet();
    private int tickCounter = 0;
    private int consecutiveFailures = 0;
    private int movesThisTask = 0;
    private int cursorStuckAttempts = 0;

    private final IShulkerExtractor shulkerExtractor;

    private record TakeItOutRequest(int shulkerSlot, int innerSlot, ItemStack requestedStack, int countBefore) {
    }

    private record OrderlyStoredItem(ItemStack stack, int sourceShulkerSlot, long lastUseTime) {
        OrderlyStoredItem touch() {
            return new OrderlyStoredItem(stack.copy(), sourceShulkerSlot, System.currentTimeMillis());
        }
    }

    private record ShulkerFetchCandidate(int slot, Map<StrictItemStackKey, Integer> available, int matchingStacks) {
        int scoreAgainst(Map<StrictItemStackKey, Integer> remaining) {
            int score = 0;
            for (Map.Entry<StrictItemStackKey, Integer> entry : available.entrySet()) {
                int needed = remaining.getOrDefault(entry.getKey(), 0);
                if (needed > 0) {
                    score += Math.min(entry.getValue(), needed);
                }
            }
            return score;
        }

        void consumeFrom(Map<StrictItemStackKey, Integer> remaining) {
            for (Map.Entry<StrictItemStackKey, Integer> entry : available.entrySet()) {
                int needed = remaining.getOrDefault(entry.getKey(), 0);
                if (needed > 0) {
                    remaining.put(entry.getKey(), Math.max(0, needed - entry.getValue()));
                }
            }
        }
    }

    private enum ExactMoveSlot {
        SOURCE, TARGET
    }

    private record ExactMoveClick(ExactMoveSlot slot, int button) {
    }

    private record ExactMoveState(int source, int target, int cursor) {
    }

    private record ExactMoveStep(ExactMoveState previous, ExactMoveClick click) {
    }

    private record ExactMovePlanKey(int sourceCount, int targetCount, int amount, int maxCount) {
    }

    private record ExactMoveTarget(int uiSlot, int playerSlot, int initialCount, int maxCount, int amount, boolean wasEmpty, List<ExactMoveClick> plan) {
    }

    private enum QueuePreparationState {
        WAITING_FOR_DATA, READY, SATISFIED
    }

    private AutoFillerStateMachine() {
        this.shulkerExtractor = DependencyChecker.HAS_QUICK_SHULKER ? new QuickShulkerWrapper() : new DummyExtractor();
    }

    private static Iterable<ItemStack> containerStacks(ItemContainerContents component) {
        return () -> component.allItemsCopyStream().iterator();
    }

    private static ItemStack getContainerStackAt(ItemContainerContents component, int targetIndex) {
        if (component == null || targetIndex < 0) return ItemStack.EMPTY;

        int index = 0;
        for (ItemStack stack : containerStacks(component)) {
            if (index == targetIndex) return stack;
            index++;
        }
        return ItemStack.EMPTY;
    }

    private void changePhase(Phase newPhase) {
        this.currentPhase = newPhase;
        this.guiOpenedForPhase = false;
    }

    private int getDelay(int baseTicks) {
        if (!Configs.ENABLE_SAFETY_DELAY.getBooleanValue()) {
            return 0;
        }
        return baseTicks + Configs.FILL_DELAY.getIntegerValue();
    }

    private Map<Integer, ItemStack> getReliableCache(BlockPos pos) {
        return RealContainerCache.getAuthoritativeCachedItems(pos);
    }

    private Map<Integer, ItemStack> getTrueContainerData(Minecraft client, BlockPos pos) {
        pos = pos.immutable();
        final BlockPos finalPos = pos;
        Map<Integer, ItemStack> verifiedCache = getReliableCache(finalPos);
        if (verifiedCache != null) return verifiedCache;

        if (client.isLocalServer() && client.getSingleplayerServer() != null && client.level != null && client.player != null) {
            ServerPlayer serverPlayer = client.getSingleplayerServer().getPlayerList().getPlayer(client.player.getUUID());
            if (serverPlayer != null) {
                ServerLevel serverWorld = serverPlayer.level();
                if (serverWorld != null) {
                    net.minecraft.world.level.block.state.BlockState clientState = client.level.getBlockState(finalPos);
                    final BlockPos[] halves = LitematicaContainerReader.getDoubleContainerHalves(client.level, finalPos, clientState);
                    client.getSingleplayerServer().execute(() -> {
                        net.minecraft.world.level.block.state.BlockState state = serverWorld.getBlockState(finalPos);
                        Map<Integer, ItemStack> inventoryData = null;
                        if (halves != null && state.is(net.minecraft.world.level.block.Blocks.BARREL)) {
                            Map<Integer, ItemStack> right = getSingleBlockEntityInventory(serverWorld, halves[0]);
                            Map<Integer, ItemStack> left = getSingleBlockEntityInventory(serverWorld, halves[1]);
                            if (right != null && left != null) {
                                inventoryData = RealContainerCache.combineDoubleContainerItems(right, left);
                            }
                        } else {
                            inventoryData = getSingleBlockEntityInventory(serverWorld, finalPos);
                        }
                        if (inventoryData != null) {
                            RealContainerCache.put(halves != null ? halves[0].immutable() : finalPos, inventoryData);
                        }
                        if (state.getBlock() instanceof net.minecraft.world.level.block.CrafterBlock) {
                            net.minecraft.world.level.block.entity.BlockEntity be = serverWorld.getBlockEntity(finalPos);
                            if (be != null) {
                                net.minecraft.nbt.CompoundTag nbt = be.saveWithoutMetadata(serverWorld.registryAccess());
                                Set<Integer> locks = RealContainerCache.parseDisabledSlots(nbt);
                                RealContainerCache.putLock(finalPos, locks);
                            }
                        }
                    });
                }
            }
        }
        Map<Integer, ItemStack> fallback = RealContainerCache.getCachedItems(pos);
        if (fallback != null && fallback.isEmpty()) return null;
        return fallback;
    }

    private Map<Integer, ItemStack> getSingleBlockEntityInventory(net.minecraft.server.level.ServerLevel world, BlockPos pos) {
        net.minecraft.world.level.block.entity.BlockEntity be = world.getBlockEntity(pos);
        if (be == null) return null;
        net.minecraft.world.Container inv = null;
        net.minecraft.world.level.block.state.BlockState state = world.getBlockState(pos);
        if (state.getBlock() instanceof net.minecraft.world.level.block.ChestBlock chest) {
            inv = net.minecraft.world.level.block.ChestBlock.getContainer(chest, state, world, pos, true);
        }
        if (inv == null && be instanceof net.minecraft.world.Container inventory) inv = inventory;
        if (inv != null) {
            Map<Integer, ItemStack> map = new HashMap<>();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack stack = inv.getItem(i);
                if (!stack.isEmpty()) map.put(i, stack.copy());
            }
            return map;
        }
        net.minecraft.nbt.CompoundTag nbt = be.saveWithoutMetadata(world.registryAccess());
        if (nbt != null && nbt.contains("Items")) {
            return RealContainerCache.parseNbtInventory(nbt, world.registryAccess());
        }
        return null;
    }

    public boolean addTask(BlockPos pos, Map<Integer, ItemStack> requiredItems) {
        return addTask(pos, requiredItems, false);
    }

    public boolean addTask(BlockPos pos, Map<Integer, ItemStack> requiredItems, boolean preferNearby) {
        if (requiredItems == null) return false;
        pos = pos.immutable();
        if (failedContainers.containsKey(pos)) return false;
        if (currentTask != null && currentTask.targetPos.equals(pos)) return false;

        for (FillTask t : taskQueue) {
            if (t.targetPos.equals(pos)) return false;
        }

        Minecraft client = Minecraft.getInstance();
        if (client.player == null) return false;
        if (client.level == null) return false;
        if (client.level.hasChunk(pos.getX() >> 4, pos.getZ() >> 4) &&
                !ContainerBlockFilter.isAllowedForSchematicFill(client.level.getBlockState(pos), client.level, pos)) {
            failedContainers.put(pos, Collections.singleton(net.minecraft.world.item.Items.BARRIER));
            return false;
        }

        boolean isCrafter = client.level.getBlockState(pos).getBlock() instanceof net.minecraft.world.level.block.CrafterBlock;
        boolean needsCrafterLocking = isCrafter && LitematicaContainerReader.doesCrafterNeedLocking(pos, client);

        Map<Integer, ItemStack> trueData = getTrueContainerData(client, pos);
        if (trueData == null) {
            Set<Item> missingTypes = getUnavailableMissingTypes(client, pos, requiredItems, null);
            if (!missingTypes.isEmpty() && !needsCrafterLocking) {
                markMissingMaterials(pos, missingTypes);
                failedContainers.put(pos, missingTypes);
                return false;
            }
            if (!ensureQueueSpace(client, pos, preferNearby)) return false;
            taskQueue.add(new FillTask(pos, requiredItems, new HashMap<>(), true, false));
            RealContainerCache.requestContainerData(pos);
            return true;
        }

        Set<Integer> ignoredSlots = LitematicaContainerReader.getIgnoredSlots(pos, client.level.registryAccess());
        boolean needsAction = false;
        Map<Integer, ItemStack> missingItems = new HashMap<>();

        for (int i = 0; i < 54; i++) {
            if (ignoredSlots.contains(i)) continue;

            ItemStack req = requiredItems.getOrDefault(i, ItemStack.EMPTY);
            ItemStack cur = trueData.getOrDefault(i, ItemStack.EMPTY);

            if (req.isEmpty() && cur.isEmpty()) continue;

            if (req.isEmpty() && !cur.isEmpty()) {
                needsAction = true;
            } else if (!req.isEmpty() && cur.isEmpty()) {
                needsAction = true;
                missingItems.put(i, req.copy());
            } else if (!ItemMatcher.isSameItem(req, cur)) {
                needsAction = true;
                missingItems.put(i, req.copy());
            } else if (cur.getCount() < req.getCount()) {
                needsAction = true;
                ItemStack diff = req.copy();
                diff.setCount(req.getCount() - cur.getCount());
                missingItems.put(i, diff);
            } else if (cur.getCount() > req.getCount()) {
                if (!isCrafter) needsAction = true;
            }
        }

        if (needsCrafterLocking) needsAction = true;
        if (!needsAction) return false;

        Set<Item> unavailable = getUnavailableMissingTypes(client, pos, requiredItems, missingItems);
        if (!unavailable.isEmpty() && !needsCrafterLocking && !hasExtractableGarbage(pos, requiredItems, trueData, isCrafter, ignoredSlots)) {
            markMissingMaterials(pos, unavailable);
            failedContainers.put(pos, unavailable);
            return false;
        }

        if (!ensureQueueSpace(client, pos, preferNearby)) return false;
        taskQueue.add(new FillTask(pos, requiredItems, missingItems, false, false));
        return true;
    }

    public void addManualTask(BlockPos pos, Map<Integer, ItemStack> requiredItems) {
        if (requiredItems == null) return;
        failedContainers.remove(pos);
        RealContainerCache.remove(pos);

        taskQueue.removeIf(t -> t.targetPos.equals(pos));
        taskQueue.add(new FillTask(pos, requiredItems, new HashMap<>(), true, true));
        RealContainerCache.requestContainerData(pos);
    }

    private Set<Item> getUnavailableMissingTypes(Minecraft client, BlockPos pos, Map<Integer, ItemStack> requiredItems, Map<Integer, ItemStack> knownMissingItems) {
        if (client == null || client.player == null || requiredItems == null || requiredItems.isEmpty()) return Collections.emptySet();
        if (client.player.isCreative() && Configs.ENABLE_CREATIVE_FILL.getBooleanValue()) return Collections.emptySet();

        Map<Integer, ItemStack> missingItems = knownMissingItems;
        if (missingItems == null) {
            Map<Integer, ItemStack> trueData = getTrueContainerData(client, pos);
            if (trueData == null) trueData = Collections.emptyMap();
            missingItems = computeMissingItemsForMaterialCheck(client, pos, requiredItems, trueData);
        }

        Set<Item> missingTypes = new LinkedHashSet<>();
        for (ItemStack stack : missingItems.values()) {
            if (stack.isEmpty()) continue;
            if (!hasItemAnywhere(client, stack)) {
                missingTypes.add(stack.getItem());
            }
        }
        return missingTypes;
    }

    private Map<Integer, ItemStack> computeMissingItemsForMaterialCheck(Minecraft client, BlockPos pos, Map<Integer, ItemStack> requiredItems, Map<Integer, ItemStack> trueData) {
        Map<Integer, ItemStack> missingItems = new HashMap<>();
        Set<Integer> ignoredSlots = client.level != null ? LitematicaContainerReader.getIgnoredSlots(pos, client.level.registryAccess()) : Collections.emptySet();
        boolean isCrafter = client.level != null && client.level.getBlockState(pos).getBlock() instanceof net.minecraft.world.level.block.CrafterBlock;
        int maxSlot = isCrafter ? 9 : 54;

        for (int i = 0; i < maxSlot; i++) {
            if (ignoredSlots.contains(i)) continue;
            ItemStack req = requiredItems.getOrDefault(i, ItemStack.EMPTY);
            if (req.isEmpty()) continue;

            ItemStack cur = trueData.getOrDefault(i, ItemStack.EMPTY);
            if (cur.isEmpty() || !ItemMatcher.isSameItem(req, cur)) {
                missingItems.put(i, req.copy());
            } else if (cur.getCount() < req.getCount()) {
                ItemStack diff = req.copy();
                diff.setCount(req.getCount() - cur.getCount());
                missingItems.put(i, diff);
            }
        }

        return missingItems;
    }

    private boolean hasExtractableGarbage(BlockPos pos, Map<Integer, ItemStack> requiredItems, Map<Integer, ItemStack> trueData, boolean isCrafter, Set<Integer> ignoredSlots) {
        if (!shouldDropExtractedItems()) return false;
        int maxSlot = isCrafter ? 9 : 54;
        for (int i = 0; i < maxSlot; i++) {
            if (ignoredSlots.contains(i)) continue;
            ItemStack req = requiredItems.getOrDefault(i, ItemStack.EMPTY);
            ItemStack cur = trueData.getOrDefault(i, ItemStack.EMPTY);
            if (cur.isEmpty()) continue;
            if (req.isEmpty() || !ItemMatcher.isSameItem(req, cur) || (!isCrafter && cur.getCount() > req.getCount())) {
                return true;
            }
        }
        return false;
    }

    private void markMissingMaterials(BlockPos pos, Set<Item> missingTypes) {
        if (pos == null || missingTypes == null || missingTypes.isEmpty()) return;
        missingMaterialMarkers.put(pos.immutable(), System.currentTimeMillis() + MISSING_MATERIAL_MARKER_MS);
    }

    private void tickTransientMarkers() {
        pruneExpiredMarkers();
    }

    private void pruneExpiredMarkers() {
        long now = System.currentTimeMillis();
        missingMaterialMarkers.entrySet().removeIf(entry -> entry.getValue() <= now);
        recentFillingMarkers.entrySet().removeIf(entry -> entry.getValue() <= now);
    }

    private boolean checkMaterialsAndPrepare(Minecraft client) {
        if (currentTask.missingItems.isEmpty()) return true;

        Map<Integer, ItemStack> trueData = getTrueContainerData(client, currentTask.targetPos);
        if (trueData == null) trueData = new HashMap<>();

        Map<StrictItemStackKey, Integer> mobileItemsInContainer = new HashMap<>();
        boolean hasGarbageToExtract = false;
        boolean isCrafter = false;
        if (client.level != null) {
            isCrafter = client.level.getBlockState(currentTask.targetPos).getBlock() instanceof net.minecraft.world.level.block.CrafterBlock;
        }
        Set<Integer> ignoredSlots = currentIgnoredSlots(client);

        for (int i = 0; i < 54; i++) {
            if (ignoredSlots.contains(i)) continue;

            ItemStack req = currentTask.requiredItems.getOrDefault(i, ItemStack.EMPTY);
            ItemStack cur = trueData.getOrDefault(i, ItemStack.EMPTY);

            if (!cur.isEmpty()) {
                if (req.isEmpty() || !ItemMatcher.isSameItem(req, cur)) {
                    mobileItemsInContainer.merge(new StrictItemStackKey(cur), cur.getCount(), Integer::sum);
                    hasGarbageToExtract = true;
                } else if (cur.getCount() > req.getCount() && !isCrafter) {
                    mobileItemsInContainer.merge(new StrictItemStackKey(cur), cur.getCount() - req.getCount(), Integer::sum);
                    hasGarbageToExtract = true;
                }
            }
        }

        boolean canFillSomething = false;
        Set<Item> trueMissingTypes = new LinkedHashSet<>();

        boolean isCreativeFill = client.player != null && client.player.isCreative() && Configs.ENABLE_CREATIVE_FILL.getBooleanValue();

        for (int i = 0; i < 54; i++) {
            if (ignoredSlots.contains(i)) continue;

            ItemStack req = currentTask.requiredItems.getOrDefault(i, ItemStack.EMPTY);
            ItemStack cur = trueData.getOrDefault(i, ItemStack.EMPTY);

            int missingAmt = 0;
            if (!req.isEmpty()) {
                if (cur.isEmpty() || !ItemMatcher.isSameItem(req, cur)) {
                    missingAmt = req.getCount();
                } else if (cur.getCount() < req.getCount()) {
                    missingAmt = req.getCount() - cur.getCount();
                }
            }

            if (missingAmt > 0) {
                StrictItemStackKey hash = new StrictItemStackKey(req);
                int mobileAmt = mobileItemsInContainer.getOrDefault(hash, 0);

                if (hasItemAnywhere(client, req) || mobileAmt > 0 || (isCreativeFill && getEmptySlots(client).size() > 0)) {
                    canFillSomething = true;
                    if (mobileAmt > 0) {
                        mobileItemsInContainer.put(hash, mobileAmt - Math.min(missingAmt, mobileAmt));
                    }
                } else {
                    trueMissingTypes.add(req.getItem());
                }
            }
        }

        boolean canExtractSomething = false;
        if (hasGarbageToExtract) {
            if (shouldDropExtractedItems() || getEmptySlots(client).size() > 0) {
                canExtractSomething = true;
            } else {
                for (int i = 0; i < 54; i++) {
                    if (ignoredSlots.contains(i)) continue;

                    ItemStack req = currentTask.requiredItems.getOrDefault(i, ItemStack.EMPTY);
                    ItemStack cur = trueData.getOrDefault(i, ItemStack.EMPTY);
                    if (!cur.isEmpty() && (req.isEmpty() || !ItemMatcher.isSameItem(req, cur) || (cur.getCount() > req.getCount() && !isCrafter))) {
                        if (canAbsorb(client, cur)) {
                            canExtractSomething = true;
                            break;
                        }
                    }
                }
            }
        }

        if (!canFillSomething && !canExtractSomething) {
            if (currentCrafterNeedsLocking(client)) {
                sendFeedback(client, Component.translatable("litematica_container_filler.message.task_dispatched").getString(), true);
                return true;
            }

            if (hasGarbageToExtract && !shouldDropExtractedItems() && getEmptySlots(client).size() == 0) {
                if (Configs.STORE_ORDERLY.getBooleanValue() && findStashAction(client, currentTask.requiredItems.values()) != null) {
                    sendFeedback(client, Component.translatable("litematica_container_filler.message.task_dispatched").getString(), true);
                    return true;
                }
                abortTask(client, "litematica_container_filler.message.container_full_no_stash", true, false);
                return false;
            } else if (!trueMissingTypes.isEmpty()) {
                failedContainers.put(currentTask.targetPos, trueMissingTypes);
                markMissingMaterials(currentTask.targetPos, trueMissingTypes);
                StringBuilder sb = new StringBuilder();
                int count = 0;
                for (Item item : trueMissingTypes) {
                    if (count > 0) sb.append(", ");
                    sb.append(item.getName(item.getDefaultInstance()).getString());
                    count++;
                    if (count >= 3 && trueMissingTypes.size() > 3) {
                        sb.append(Component.translatable("litematica_container_filler.message.etc").getString());
                        break;
                    }
                }
                sendFeedback(client, Component.translatable("litematica_container_filler.message.material_shortage", sb.toString()).getString(), true);
                return false;
            } else {
                abortTask(client, "litematica_container_filler.message.cursor_stuck", false, false);
                return false;
            }
        }

        sendFeedback(client, Component.translatable("litematica_container_filler.message.task_dispatched").getString(), true);
        return true;
    }

    private void abortTask(Minecraft client, String errorMsgKey, boolean isInventoryFull, boolean isLeaking) {
        aborting = true;
        sendFeedback(client, Component.translatable(errorMsgKey).getString(), true);
        if (currentTask != null) {
            if (isLeaking) {
                failedContainers.put(currentTask.targetPos, Collections.singleton(net.minecraft.world.item.Items.BARRIER));
            } else if (isInventoryFull) {
                failedContainers.put(currentTask.targetPos, Collections.emptySet());
            } else {
                Set<Item> missing = new HashSet<>();
                for (ItemStack req : currentTask.missingItems.values()) {
                    missing.add(req.getItem());
                }
                failedContainers.put(currentTask.targetPos, missing);
            }

            RealContainerCache.remove(currentTask.targetPos);
        }
        actionQueue.add(() -> {
            if (client.player != null && client.player.containerMenu != client.player.inventoryMenu) {
                closeHandledScreen(client);
            }
        });
        actionQueue.add(() -> actionWaitTicks = getDelay(1));
        actionQueue.add(this::reset);
    }

    private List<Integer> getEmptySlots(Minecraft client) {
        List<Integer> emptySlots = new ArrayList<>();
        for (int i = 0; i < 36; i++) {
            if (client.player.getInventory().getItem(i).isEmpty() && !blacklistedSlots.contains(i)) {
                emptySlots.add(i);
            }
        }
        return emptySlots;
    }

    private int[] findStashAction(Minecraft client, Collection<ItemStack> requiredValues) {
        if (!canOpenShulkerUi()) return null;

        int[] orderlyAction = findOrderlyStoredStashAction(client);
        if (orderlyAction != null) return orderlyAction;

        return findFastFreeSpaceStashAction(client, requiredValues);
    }

    private int[] findOrderlyStoredStashAction(Minecraft client) {
        int bestSlot = -1;
        int bestShulker = -1;
        long bestUseTime = Long.MAX_VALUE;

        for (int i = 0; i < 36; i++) {
            ItemStack stack = client.player.getInventory().getItem(i);
            if (stack.isEmpty()) continue;
            StrictItemStackKey key = new StrictItemStackKey(stack);
            OrderlyStoredItem item = orderlyStoredItems.get(key);
            if (item != null && item.lastUseTime() < bestUseTime) {
                int targetShulker = findOrderlyStoreShulker(client, stack, i);
                if (targetShulker == -1) continue;

                bestUseTime = item.lastUseTime();
                bestSlot = i;
                bestShulker = targetShulker;
            }
        }
        return bestSlot == -1 ? null : new int[]{bestShulker, bestSlot};
    }

    private int[] findFastFreeSpaceStashAction(Minecraft client, Collection<ItemStack> requiredValues) {
        for (int i = 0; i < 36; i++) {
            ItemStack stack = client.player.getInventory().getItem(i);
            if (stack.isEmpty() || isShulkerBox(stack) || isRequiredForCurrentTask(stack, requiredValues)) continue;

            int targetShulker = findOrderlyStoreShulker(client, stack, i);
            if (targetShulker != -1) return new int[]{targetShulker, i};
        }
        return null;
    }

    private boolean isRequiredForCurrentTask(ItemStack stack, Collection<ItemStack> requiredValues) {
        for (ItemStack req : requiredValues) {
            if (ItemMatcher.isSameItem(stack, req)) return true;
        }
        return false;
    }

    private int findOrderlyStoreShulker(Minecraft client, ItemStack stackToStore, int itemSlot) {
        if (stackToStore.isEmpty()) return -1;

        OrderlyStoredItem orderlyItem = orderlyStoredItems.get(new StrictItemStackKey(stackToStore));
        if (orderlyItem != null && canShulkerAccept(client, orderlyItem.sourceShulkerSlot(), stackToStore, itemSlot)) {
            return orderlyItem.sourceShulkerSlot();
        }

        int firstEmptySpace = -1;
        for (int i = 0; i < 36; i++) {
            if (i == itemSlot) continue;
            ItemStack shulker = client.player.getInventory().getItem(i);
            if (!isShulkerBox(shulker)) continue;

            ItemContainerContents c = shulker.get(DataComponents.CONTAINER);
            if (c == null) return i;

            long occupied = 0;
            for (ItemStack inner : c.allItemsCopyStream().toList()) {
                if (inner.isEmpty()) continue;
                occupied++;
                if (ItemMatcher.isSameItem(inner, stackToStore) && inner.getCount() < inner.getMaxStackSize()) {
                    return i;
                }
            }
            if (occupied < 27 && firstEmptySpace == -1) firstEmptySpace = i;
        }
        return firstEmptySpace;
    }

    private boolean canShulkerAccept(Minecraft client, int shulkerSlot, ItemStack stackToStore, int itemSlot) {
        if (shulkerSlot < 0 || shulkerSlot >= 36 || shulkerSlot == itemSlot) return false;

        ItemStack shulker = client.player.getInventory().getItem(shulkerSlot);
        if (!isShulkerBox(shulker)) return false;

        ItemContainerContents c = shulker.get(DataComponents.CONTAINER);
        if (c == null) return true;

        long occupied = 0;
        for (ItemStack inner : c.allItemsCopyStream().toList()) {
            if (inner.isEmpty()) continue;
            occupied++;
            if (ItemMatcher.isSameItem(inner, stackToStore) && inner.getCount() < inner.getMaxStackSize()) return true;
        }
        return occupied < 27;
    }

    private boolean isShulkerBox(ItemStack stack) {
        return stack.getItem() instanceof BlockItem bi && bi.getBlock() instanceof ShulkerBoxBlock;
    }

    private void recordOrderlyStoredItem(ItemStack stack, int sourceShulkerSlot) {
        if (stack.isEmpty() || sourceShulkerSlot < 0) return;

        StrictItemStackKey key = new StrictItemStackKey(stack);
        orderlyStoredItems.put(key, new OrderlyStoredItem(stack.copy(), sourceShulkerSlot, System.currentTimeMillis()));
    }

    private void touchOrderlyStoredItem(ItemStack stack) {
        if (stack.isEmpty()) return;

        StrictItemStackKey key = new StrictItemStackKey(stack);
        OrderlyStoredItem item = orderlyStoredItems.get(key);
        if (item != null) {
            orderlyStoredItems.put(key, item.touch());
        }
    }

    public boolean isSilentlyExtracting() { return silentlyExtracting; }
    public void clearBlacklist() { failedContainers.clear(); blacklistedSlots.clear(); }

    private boolean shouldDropExtractedItems() {
        return !BatchController.get().active() && Configs.DROP_EXTRACTED_ITEMS.getBooleanValue();
    }

    private boolean isCreativeFillEnabled() {
        Minecraft client = Minecraft.getInstance();
        return isCreativeFillEnabled(client);
    }

    private boolean isCreativeFillEnabled(Minecraft client) {
        return !BatchController.get().active() && client != null && client.player != null && client.player.isCreative() && Configs.ENABLE_CREATIVE_FILL.getBooleanValue();
    }

    private void clearMaterialFailuresForCreativeFill() {
        failedContainers.entrySet().removeIf(entry -> {
            Set<Item> reasons = entry.getValue();
            return reasons != null && !reasons.isEmpty() && !reasons.contains(net.minecraft.world.item.Items.BARRIER);
        });
        missingMaterialMarkers.clear();
    }

    public void emergencyStop(Minecraft client) {
        taskQueue.clear();
        failedContainers.clear();
        blacklistedSlots.clear();
        ClickPacketRateLimiter.reset();
        if (client != null && client.player != null && client.player.containerMenu != client.player.inventoryMenu) {
            closeHandledScreen(client);
        }
        reset();
    }

    public void tick(Minecraft client) {
        if (client.player == null || client.level == null) { reset(); return; }
        ClickPacketRateLimiter.setOperationActive(isWorking());

        boolean currentContinuousState = Configs.WORKING_STATE.getBooleanValue();
        if (currentContinuousState != lastContinuousState) {
            clearBlacklist();
            if (!currentContinuousState) {
                cancelContinuousWork(client);
            }
            lastContinuousState = currentContinuousState;
        }

        tickCounter++;
        tickTransientMarkers();
        if (isCreativeFillEnabled(client)) {
            clearMaterialFailuresForCreativeFill();
        }
        if (!failedContainers.isEmpty() && tickCounter % 10 == 0) {
            failedContainers.entrySet().removeIf(entry -> {
                Set<Item> reasons = entry.getValue();
                if (reasons.contains(net.minecraft.world.item.Items.BARRIER)) return false;

                if (reasons.isEmpty()) return getEmptySlots(client).size() > 0 || !openedShulkerSlots.isEmpty();
                for (Item item : reasons) {
                    if (hasItemAnywhere(client, item.getDefaultInstance())) return true;
                }
                return false;
            });
        }
        if (!taskQueue.isEmpty()) {
            prepareQueuedTasks(client);
        }

        if (currentTask != null) {
            watchdogTimer++;
            if (watchdogTimer > 150) {
                timeoutReset(client);
                return;
            }
        }

        if (actionWaitTicks > 0) { actionWaitTicks--; return; }

        if (ClickPacketRateLimiter.hasPendingPackets()) {
            return;
        }

        if (currentTask == null) {
            if (!taskQueue.isEmpty()) {
                currentTask = pollBestTask(client);
                if (currentTask == null) return;
                borrowedItems.clear();
                openedShulkerSlots.clear();
                shulkerMisses.clear();
                consecutiveFailures = 0;
                movesThisTask = 0;
                cursorStuckAttempts = 0;

                if (currentTask.forcedManual) {
                    changePhase(Phase.INSPECTING);
                } else if (currentTask.needsInspection) {
                    changePhase(Phase.AWAITING_DATA);
                    dataWaitTimer = 0;
                } else {
                    if (!checkMaterialsAndPrepare(client)) {
                        reset(); return;
                    }
                    checkAndStartGatheringOrFilling(client);
                }
            } else {
                return;
            }
        }

        yieldTick = false;
        int actionsThisTick = 0;
        while (!actionQueue.isEmpty() && actionWaitTicks <= 0 && !yieldTick) {
            actionQueue.poll().run();
            if (!yieldTick) watchdogTimer = 0;
            actionsThisTick++;
            if (actionsThisTick >= MAX_ACTIONS_PER_TICK && !actionQueue.isEmpty() && actionWaitTicks <= 0 && !yieldTick) {
                yieldTick = true;
            }
        }

        if (actionWaitTicks <= 0 && actionQueue.isEmpty() && currentTask != null && !yieldTick) {
            AbstractContainerMenu currentHandler = client.player.containerMenu;
            boolean inGui = currentHandler != client.player.inventoryMenu;
            boolean passiveScreenOpen = isPassiveScreenOpen(client);

            switch (currentPhase) {
                case AWAITING_DATA:
                    Map<Integer, ItemStack> lateCache = getTrueContainerData(client, currentTask.targetPos);
                    if (lateCache != null) {
                        QueuePreparationState state = prepareTaskFromData(client, currentTask, lateCache);
                        if (state == QueuePreparationState.SATISFIED) {
                            sendFeedback(client, Component.translatable("litematica_container_filler.message.already_satisfied").getString(), true);
                            reset();
                            break;
                        }

                        if (!checkMaterialsAndPrepare(client)) {
                            reset(); break;
                        }
                        checkAndStartGatheringOrFilling(client);
                    } else {
                        dataWaitTimer++;
                        if (dataWaitTimer > 20) changePhase(Phase.INSPECTING);
                    }
                    break;

                case INSPECTING:
                    if (!inGui) {
                        if (!guiOpenedForPhase) {
                            openTargetContainer(client, currentTask.targetPos);
                            guiOpenedForPhase = true;
                        } else if (passiveScreenOpen) {
                            yieldTick = true;
                        } else {
                            abortTask(client, "litematica_container_filler.message.user_aborted", false, false);
                        }
                    } else {
                        guiOpenedForPhase = true;
                        if (!silentlyExtracting) doInspectionPhase(client);
                    }
                    break;

                case STASHING:
                    if (!inGui) {
                        if (!guiOpenedForPhase) {
                            openShulkerBox(client, stashShulkerSlot);
                            guiOpenedForPhase = true;
                        } else if (passiveScreenOpen) {
                            yieldTick = true;
                        } else {
                            abortTask(client, "litematica_container_filler.message.user_aborted", false, false);
                        }
                    } else {
                        guiOpenedForPhase = true;
                        if (silentlyExtracting) doStashPhase(client);
                    }
                    break;

                case GATHERING:
                    if (!inGui) {
                        if (!guiOpenedForPhase) {
                            if (pendingShulkers.isEmpty()) {
                                changePhase(Phase.FILLING);
                            } else {
                                openShulkerBox(client, pendingShulkers.poll());
                                guiOpenedForPhase = true;
                            }
                        } else if (passiveScreenOpen) {
                            yieldTick = true;
                        } else {
                            abortTask(client, "litematica_container_filler.message.user_aborted", false, false);
                        }
                    } else {
                        guiOpenedForPhase = true;
                        if (silentlyExtracting) doShulkerExtractionPhase(client);
                    }
                    break;

                case FILLING:
                    if (!inGui) {
                        if (!guiOpenedForPhase) {
                            openTargetContainer(client, currentTask.targetPos);
                            guiOpenedForPhase = true;
                        } else if (passiveScreenOpen) {
                            yieldTick = true;
                        } else {
                            abortTask(client, "litematica_container_filler.message.user_aborted", false, false);
                        }
                    } else {
                        guiOpenedForPhase = true;
                        if (!silentlyExtracting) {
                            if (currentMapper == null || mappedHandler != currentHandler) {
                                currentMapper = new SlotMapper(currentHandler, client.player.getInventory());
                                mappedHandler = currentHandler;
                            }
                            executeBurstFill(client, currentHandler);
                        }
                    }
                    break;

                case RETURNING:
                    if (!inGui) {
                        if (!guiOpenedForPhase) {
                            if (pendingShulkers.isEmpty()) reset();
                            else {
                                openShulkerBox(client, pendingShulkers.poll());
                                guiOpenedForPhase = true;
                            }
                        } else if (passiveScreenOpen) {
                            yieldTick = true;
                        } else {
                            abortTask(client, "litematica_container_filler.message.user_aborted", false, false);
                        }
                    } else {
                        guiOpenedForPhase = true;
                        if (silentlyExtracting) returnBorrowedAndStashedItems(client);
                    }
                    break;

                case IDLE:
                    break;
            }
        }
    }

    private void doInspectionPhase(Minecraft client) {
        // The cache skips screens while the filler works, so record the opened container here; otherwise the
        // check below sees no data, treats the container as empty and aborts on "material shortage".
        RealContainerCache.updateFromHandler(client, client.player.containerMenu);
        actionQueue.add(() -> closeHandledScreen(client));
        actionQueue.add(() -> actionWaitTicks = getDelay(1));
        actionQueue.add(() -> {
            currentTask.needsInspection = false;
            Map<Integer, ItemStack> newlyCached = RealContainerCache.getCachedItems(currentTask.targetPos);
            if (newlyCached == null) newlyCached = new HashMap<>();

            boolean isCrafter = client.level.getBlockState(currentTask.targetPos).getBlock() instanceof net.minecraft.world.level.block.CrafterBlock;
            Set<Integer> ignoredSlots = currentIgnoredSlots(client);
            boolean needsAction = false;
            Map<Integer, ItemStack> missingItems = new HashMap<>();

            for (int i = 0; i < 54; i++) {
                if (ignoredSlots.contains(i)) continue;

                ItemStack req = currentTask.requiredItems.getOrDefault(i, ItemStack.EMPTY);
                ItemStack cur = newlyCached.getOrDefault(i, ItemStack.EMPTY);

                if (req.isEmpty() && cur.isEmpty()) continue;
                if (req.isEmpty() && !cur.isEmpty()) needsAction = true;
                else if (!req.isEmpty() && cur.isEmpty()) {
                    needsAction = true;
                    missingItems.put(i, req.copy());
                } else if (!ItemMatcher.isSameItem(req, cur)) {
                    needsAction = true;
                    missingItems.put(i, req.copy());
                } else if (cur.getCount() < req.getCount()) {
                    needsAction = true;
                    ItemStack diff = req.copy();
                    diff.setCount(req.getCount() - cur.getCount());
                    missingItems.put(i, diff);
                } else if (cur.getCount() > req.getCount()) {
                    if (!isCrafter) needsAction = true;
                }
            }

            if (isCrafter && !BatchController.get().copying() && LitematicaContainerReader.doesCrafterNeedLocking(currentTask.targetPos, client)) {
                needsAction = true;
            }

            if (!needsAction) {
                sendFeedback(client, Component.translatable("litematica_container_filler.message.already_satisfied").getString(), true);
                reset();
            } else {
                currentTask.missingItems.clear();
                currentTask.missingItems.putAll(missingItems);
                currentTask.initLedger();
                if (checkMaterialsAndPrepare(client)) checkAndStartGatheringOrFilling(client);
                else reset();
            }
        });
    }

    private void checkAndStartGatheringOrFilling(Minecraft client) {
        boolean isCreativeFill = client.player != null && client.player.isCreative() && Configs.ENABLE_CREATIVE_FILL.getBooleanValue();
        boolean needsCrafterLocking = currentCrafterNeedsLocking(client);

        if (needsCrafterLocking && currentTask.missingItems.isEmpty()) {
            currentTask.initLedger();
            changePhase(Phase.FILLING);
            return;
        }

        int emptySlots = getEmptySlots(client).size();
        if (emptySlots == 0 && Configs.STORE_ORDERLY.getBooleanValue()) {
            int[] stashAction = findStashAction(client, currentTask.requiredItems.values());
            if (stashAction != null) {
                stashShulkerSlot = stashAction[0];
                stashItemSlot = stashAction[1];
                changePhase(Phase.STASHING);
                return;
            }
        }

        if (isCreativeFill) {
            currentTask.initLedger();
            changePhase(Phase.FILLING);
            return;
        }

        pendingShulkers.clear();
        List<ItemStack> needed = computeNeededToFetch(client);
        if (!needed.isEmpty()) {
            if (tryTakeItOutFetch(client, needed)) {
                changePhase(Phase.GATHERING);
                return;
            }

            Set<Integer> shulkers = findShulkersContaining(client, needed);
            if (!shulkers.isEmpty()) {
                pendingShulkers.addAll(shulkers);
                changePhase(Phase.GATHERING);
                return;
            } else {
                if (needsCrafterLocking) {
                    currentTask.initLedger();
                    changePhase(Phase.FILLING);
                    return;
                }
                if (hasAnyMaterialsToFill(client)) {
                    currentTask.initLedger();
                    changePhase(Phase.FILLING);
                    return;
                }
                abortTask(client, "litematica_container_filler.message.materials_depleted", false, false);
                return;
            }
        }

        currentTask.initLedger();
        changePhase(Phase.FILLING);
    }

    private boolean hasAnyMaterialsToFill(Minecraft client) {
        boolean isCreativeFill = client.player != null && client.player.isCreative() && Configs.ENABLE_CREATIVE_FILL.getBooleanValue();

        Map<Integer, ItemStack> trueData = getTrueContainerData(client, currentTask.targetPos);
        if (trueData == null) trueData = new HashMap<>();

        Map<StrictItemStackKey, Integer> mobileItemsInContainer = new HashMap<>();
        boolean hasGarbageToExtract = false;
        boolean isCrafter = false;
        if (client.level != null) {
            isCrafter = client.level.getBlockState(currentTask.targetPos).getBlock() instanceof net.minecraft.world.level.block.CrafterBlock;
        }

        Set<Integer> ignoredSlots = currentIgnoredSlots(client);

        for (int i = 0; i < 54; i++) {
            if (ignoredSlots.contains(i)) continue;

            ItemStack req = currentTask.requiredItems.getOrDefault(i, ItemStack.EMPTY);
            ItemStack cur = trueData.getOrDefault(i, ItemStack.EMPTY);

            if (!cur.isEmpty()) {
                if (req.isEmpty() || !ItemMatcher.isSameItem(req, cur)) {
                    mobileItemsInContainer.merge(new StrictItemStackKey(cur), cur.getCount(), Integer::sum);
                    hasGarbageToExtract = true;
                } else if (cur.getCount() > req.getCount() && !isCrafter) {
                    mobileItemsInContainer.merge(new StrictItemStackKey(cur), cur.getCount() - req.getCount(), Integer::sum);
                    hasGarbageToExtract = true;
                }
            }
        }

        for (int i = 0; i < 54; i++) {
            if (ignoredSlots.contains(i)) continue;

            ItemStack req = currentTask.requiredItems.getOrDefault(i, ItemStack.EMPTY);
            ItemStack cur = trueData.getOrDefault(i, ItemStack.EMPTY);

            int missingAmt = 0;
            if (!req.isEmpty()) {
                if (cur.isEmpty() || !ItemMatcher.isSameItem(req, cur)) missingAmt = req.getCount();
                else if (cur.getCount() < req.getCount()) missingAmt = req.getCount() - cur.getCount();
            }

            if (missingAmt > 0) {
                StrictItemStackKey hash = new StrictItemStackKey(req);
                int mobileAmt = mobileItemsInContainer.getOrDefault(hash, 0);

                if (countItemInPlayerInv(client, req) > 0 || mobileAmt > 0 || (isCreativeFill && getEmptySlots(client).size() > 0)) {
                    return true;
                }
            }
        }

        if (hasGarbageToExtract) {
            if (shouldDropExtractedItems() || getEmptySlots(client).size() > 0) return true;
            for (int i = 0; i < 54; i++) {
                if (ignoredSlots.contains(i)) continue;

                ItemStack req = currentTask.requiredItems.getOrDefault(i, ItemStack.EMPTY);
                ItemStack cur = trueData.getOrDefault(i, ItemStack.EMPTY);
                if (!cur.isEmpty() && (req.isEmpty() || !ItemMatcher.isSameItem(req, cur) || (cur.getCount() > req.getCount() && !isCrafter))) {
                    if (canAbsorb(client, cur)) return true;
                }
            }
        }
        return false;
    }

    private List<ItemStack> computeNeededToFetch(Minecraft client) {
        Map<Integer, ItemStack> trueData = getTrueContainerData(client, currentTask.targetPos);
        if (trueData == null) trueData = new HashMap<>();

        Map<StrictItemStackKey, Integer> containerRequired = new HashMap<>();
        Map<StrictItemStackKey, ItemStack> reqStacks = new HashMap<>();
        for (ItemStack req : currentTask.requiredItems.values()) {
            if (!req.isEmpty()) {
                StrictItemStackKey hash = new StrictItemStackKey(req);
                containerRequired.merge(hash, req.getCount(), Integer::sum);
                reqStacks.putIfAbsent(hash, req.copy());
            }
        }

        Map<StrictItemStackKey, Integer> containerPresent = new HashMap<>();
        Set<Integer> ignoredSlots = currentIgnoredSlots(client);
        for (Map.Entry<Integer, ItemStack> entry : trueData.entrySet()) {
            if (ignoredSlots.contains(entry.getKey())) continue;

            ItemStack cur = entry.getValue();
            if (!cur.isEmpty()) containerPresent.merge(new StrictItemStackKey(cur), cur.getCount(), Integer::sum);
        }

        List<ItemStack> needed = new ArrayList<>();
        for (Map.Entry<StrictItemStackKey, Integer> entry : containerRequired.entrySet()) {
            StrictItemStackKey hash = entry.getKey();
            int reqAmt = entry.getValue();
            int presAmt = containerPresent.getOrDefault(hash, 0);

            if (reqAmt > presAmt) {
                int missingAmt = reqAmt - presAmt;
                ItemStack rep = reqStacks.get(hash);
                int inInv = countItemInPlayerInv(client, rep);
                if (inInv < missingAmt) {
                    ItemStack fetch = rep.copy();
                    fetch.setCount(missingAmt - inInv);
                    needed.add(fetch);
                }
            }
        }
        return needed;
    }

    private void doStashPhase(Minecraft client) {
        AbstractContainerMenu h = client.player.containerMenu;
        int uiSlot = getPlayerinventoryMenuSlot(h, client, stashItemSlot);
        if (uiSlot < 0 || uiSlot >= h.slots.size()) {
            abortTask(client, "litematica_container_filler.message.inventory_full_cannot_extract", true, false);
            return;
        }

        ItemStack stackToStash = h.slots.get(uiSlot).getItem();
        if (!stackToStash.isEmpty()) {
            StrictItemStackKey key = new StrictItemStackKey(stackToStash);
            stashedItemCounts.put(key, stashedItemCounts.getOrDefault(key, 0) + stackToStash.getCount());
        }

        client.gameMode.handleContainerInput(h.containerId, uiSlot, 0, ContainerInput.QUICK_MOVE, client.player);
        sendFeedback(client, Component.translatable("litematica_container_filler.message.stashing_items").getString(), true);

        actionQueue.add(() -> {
            closeHandledScreen(client);
            guiOpenedForPhase = false;
            silentlyExtracting = false;
            activeShulkerSlot = -1;
            stashShulkerSlot = -1;
            stashItemSlot = -1;

            consecutiveFailures++;
            if (consecutiveFailures > 5) {
                abortTask(client, "litematica_container_filler.message.container_full_cannot_extract", true, false);
            }
        });
        actionQueue.add(() -> actionWaitTicks = getDelay(1));
        actionQueue.add(() -> {
            if (currentTask != null) checkAndStartGatheringOrFilling(client);
        });
    }

    private Set<Integer> findShulkersContaining(Minecraft client, List<ItemStack> needed) {
        Set<Integer> slots = new LinkedHashSet<>();
        if (!canOpenShulkerUi() || client.player == null || needed.isEmpty()) return slots;

        Map<StrictItemStackKey, Integer> remaining = new HashMap<>();
        for (ItemStack req : needed) {
            if (!req.isEmpty()) {
                remaining.merge(new StrictItemStackKey(req), req.getCount(), Integer::sum);
            }
        }
        if (remaining.isEmpty()) return slots;

        List<ShulkerFetchCandidate> candidates = new ArrayList<>();
        for (int i = 0; i < 36; i++) {
            ItemStack s = client.player.getInventory().getItem(i);
            if (!(s.getItem() instanceof BlockItem bi) || !(bi.getBlock() instanceof ShulkerBoxBlock)) continue;

            ItemContainerContents c = s.get(DataComponents.CONTAINER);
            if (c == null) continue;

            Map<StrictItemStackKey, Integer> available = new HashMap<>();
            int matchingStacks = 0;
            for (ItemStack inner : containerStacks(c)) {
                if (inner.isEmpty()) continue;
                for (ItemStack req : needed) {
                    if (shulkerMisses.containsKey(i) && shulkerMisses.get(i).contains(req.getItem())) continue;
                    if (ItemMatcher.isSameItem(inner, req)) {
                        available.merge(new StrictItemStackKey(req), inner.getCount(), Integer::sum);
                        matchingStacks++;
                        break;
                    }
                }
            }
            if (!available.isEmpty()) {
                candidates.add(new ShulkerFetchCandidate(i, available, matchingStacks));
            }
        }

        while (!candidates.isEmpty() && remaining.values().stream().anyMatch(v -> v > 0)) {
            ShulkerFetchCandidate best = null;
            int bestScore = 0;
            for (ShulkerFetchCandidate candidate : candidates) {
                int score = candidate.scoreAgainst(remaining);
                if (score > bestScore
                        || (score == bestScore && best != null && candidate.matchingStacks() > best.matchingStacks())
                        || (score == bestScore && best != null && candidate.matchingStacks() == best.matchingStacks() && candidate.slot() < best.slot())) {
                    best = candidate;
                    bestScore = score;
                }
            }
            if (best == null || bestScore <= 0) break;

            slots.add(best.slot());
            best.consumeFrom(remaining);
            candidates.remove(best);
        }
        return slots;
    }

    private void openTargetContainer(Minecraft client, BlockPos pos) {
        if (currentTask != null && (!currentTask.forcedManual || BatchController.get().active()) && !isTargetReachable(client, pos)) {
            AreaScanner.clearAttemptCooldown(pos);
            reset();
            return;
        }

        silentlyExtracting = false;
        BlockHitResult hitResult = InteractionTargeting.createBlockHitResult(client, pos);
        client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, hitResult);
        currentMapper = null;
        uiWaitTimer = 0;
        actionQueue.add(this::waitForUi);
        actionQueue.add(() -> actionWaitTicks = getDelay(1));
    }

    private boolean isTargetReachable(Minecraft client, BlockPos pos) {
        if (client.player == null) return false;

        double reach = client.player.blockInteractionRange();
        double reachSq = InteractionTargeting.squaredInteractionRange(reach);
        return InteractionTargeting.squaredDistanceToBlock(client.player.getEyePosition(), pos) <= reachSq;
    }

    private void openShulkerBox(Minecraft client, int slot) {
        silentlyExtracting = true;
        activeShulkerSlot = slot;
        openedShulkerSlots.add(slot);

        if (currentPhase == Phase.STASHING) {
            sendFeedback(client, Component.translatable("litematica_container_filler.message.opening_shulker_stash").getString(), true);
        } else if (currentPhase == Phase.RETURNING) {
            sendFeedback(client, Component.translatable("litematica_container_filler.message.opening_shulker_return").getString(), true);
        } else {
            sendFeedback(client, Component.translatable("litematica_container_filler.message.opening_shulker_extract").getString(), true);
        }

        actionQueue.add(() -> openQueuedShulker(client, slot));
        uiWaitTimer = 0;
        actionQueue.add(this::waitForUi);
        actionQueue.add(() -> actionWaitTicks = getDelay(1));
    }

    private void openQueuedShulker(Minecraft client, int slot) {
        if (getQuickShulkerOpenMode() == QuickShulkerOpenMode.SIMULATE_CLICK) {
            simulateOpenShulkerClick(client, slot);
        } else {
            shulkerExtractor.requestOpenShulker(slot);
        }
    }

    private boolean currentCrafterNeedsLocking(Minecraft client) {
        if (currentTask == null || client.level == null) return false;
        if (!(client.level.getBlockState(currentTask.targetPos).getBlock() instanceof net.minecraft.world.level.block.CrafterBlock)) return false;
        return !BatchController.get().copying() && LitematicaContainerReader.doesCrafterNeedLocking(currentTask.targetPos, client);
    }

    private Set<Integer> currentIgnoredSlots(Minecraft client) {
        if (currentTask == null || BatchController.get().copying() || client.level == null) return Collections.emptySet();
        return LitematicaContainerReader.getIgnoredSlots(currentTask.targetPos, client.level.registryAccess());
    }

    private boolean canUseShulkerExtraction() {
        if (!Configs.ENABLE_QS_EXTRACTION.getBooleanValue()) return false;
        return canUseTakeItOut() || canOpenShulkerUi();
    }

    private boolean canOpenShulkerUi() {
        if (!Configs.ENABLE_QS_EXTRACTION.getBooleanValue()) return false;
        return getQuickShulkerOpenMode() == QuickShulkerOpenMode.SIMULATE_CLICK || DependencyChecker.HAS_QUICK_SHULKER;
    }

    private boolean canUseTakeItOut() {
        return Configs.ENABLE_QS_EXTRACTION.getBooleanValue() && TakeItOutCompat.canRequestStack();
    }

    private QuickShulkerOpenMode getQuickShulkerOpenMode() {
        if (Configs.QUICK_SHULKER_OPEN_MODE.getOptionListValue() instanceof QuickShulkerOpenMode mode) {
            return mode;
        }
        return QuickShulkerOpenMode.INVOKE;
    }

    private void simulateOpenShulkerClick(Minecraft client, int playerSlot) {
        if (client.player == null || client.gameMode == null) return;
        directRightClickPlayerSlot(client, playerSlot);
    }

    private void directRightClickPlayerSlot(Minecraft client, int playerSlot) {
        if (client.player.containerMenu != client.player.inventoryMenu) return;

        AbstractContainerMenu handler = client.player.containerMenu;
        int uiSlot = getPlayerinventoryMenuSlot(handler, client, playerSlot);
        if (uiSlot >= 0) {
            client.gameMode.handleContainerInput(handler.containerId, uiSlot, 1, ContainerInput.PICKUP, client.player);
        }
    }

    private void restoreCursorShulkerIfClickWasVanilla(Minecraft client, int syncId, int uiSlot) {
        if (client.player == null) return;

        AbstractContainerMenu handler = client.player.containerMenu;
        if (handler != client.player.inventoryMenu) return;

        ItemStack cursor = handler.getCarried();
        if (cursor.getItem() instanceof BlockItem bi && bi.getBlock() instanceof ShulkerBoxBlock) {
            client.gameMode.handleContainerInput(syncId, uiSlot, 0, ContainerInput.PICKUP, client.player);
        }
    }

    private int getPlayerinventoryMenuSlot(AbstractContainerMenu handler, Minecraft client, int playerSlot) {
        for (Slot slot : handler.slots) {
            if (slot.container == client.player.getInventory() && slot.getContainerSlot() == playerSlot) {
                return handler.slots.indexOf(slot);
            }
        }
        return playerSlot < 9 ? playerSlot + 36 : playerSlot;
    }

    private boolean tryTakeItOutFetch(Minecraft client, List<ItemStack> needed) {
        if (!canUseTakeItOut() || client.player == null) return false;

        if (pendingTakeItOutRequest != null) {
            if (!hasTakeItOutResultArrived(client, pendingTakeItOutRequest)) {
                actionQueue.add(() -> actionWaitTicks = getDelay(2));
                actionQueue.add(() -> {
                    pendingTakeItOutRequest = null;
                    if (currentTask != null) checkAndStartGatheringOrFilling(client);
                });
                return true;
            }
            recordOrderlyStoredItem(pendingTakeItOutRequest.requestedStack(), pendingTakeItOutRequest.shulkerSlot());
            pendingTakeItOutRequest = null;
        }

        if (findEmptyPlayerSlot(client) == -1) {
            return false;
        }

        TakeItOutRequest request = findTakeItOutRequest(client, needed);
        if (request == null) return false;

        if (!TakeItOutCompat.requestStack(request.innerSlot(), request.shulkerSlot())) {
            return false;
        }

        pendingTakeItOutRequest = request;
        sendFeedback(client, Component.translatable("litematica_container_filler.message.takeitout_extract").getString(), true);
        actionQueue.add(() -> actionWaitTicks = getDelay(3));
        actionQueue.add(() -> {
            if (currentTask != null) checkAndStartGatheringOrFilling(client);
        });
        return true;
    }

    private boolean hasTakeItOutResultArrived(Minecraft client, TakeItOutRequest request) {
        if (request == null || request.requestedStack().isEmpty()) return true;
        if (countItemInPlayerInv(client, request.requestedStack()) > request.countBefore()) return true;

        ItemStack shulker = client.player.getInventory().getItem(request.shulkerSlot());
        if (!(shulker.getItem() instanceof BlockItem bi) || !(bi.getBlock() instanceof ShulkerBoxBlock)) {
            return true;
        }

        ItemContainerContents component = shulker.get(DataComponents.CONTAINER);
        if (component == null) return true;

        ItemStack inner = getContainerStackAt(component, request.innerSlot());
        return inner.isEmpty() || !ItemMatcher.isSameItem(inner, request.requestedStack());
    }

    private TakeItOutRequest findTakeItOutRequest(Minecraft client, List<ItemStack> needed) {
        TakeItOutRequest best = null;
        int bestCount = 0;

        for (ItemStack req : needed) {
            for (int shulkerSlot = 0; shulkerSlot < 36; shulkerSlot++) {
                ItemStack shulker = client.player.getInventory().getItem(shulkerSlot);
                if (!(shulker.getItem() instanceof BlockItem bi) || !(bi.getBlock() instanceof ShulkerBoxBlock)) {
                    continue;
                }

                ItemContainerContents component = shulker.get(DataComponents.CONTAINER);
                if (component == null) continue;

                int innerSlot = 0;
                for (ItemStack inner : containerStacks(component)) {
                    if (ItemMatcher.isSameItem(inner, req) && inner.getCount() <= req.getCount() && inner.getCount() > bestCount) {
                        ItemStack requested = inner.copy();
                        requested.setCount(inner.getCount());
                        best = new TakeItOutRequest(shulkerSlot, innerSlot, requested, countItemInPlayerInv(client, req));
                        bestCount = inner.getCount();
                        if (bestCount == req.getCount()) return best;
                    }
                    innerSlot++;
                }
            }
        }
        return best;
    }

    private void doShulkerExtractionPhase(Minecraft client) {
        AbstractContainerMenu h = client.player.containerMenu;
        Set<Integer> usedEmptySlots = new HashSet<>();
        List<ItemStack> needed = computeNeededToFetch(client);

        int remainingEmptySlots = getEmptySlots(client).size();
        Map<StrictItemStackKey, Integer> partialSpaces = collectPartialSpaces(client);

        boolean inventoryFull = false;

        for (ItemStack req : needed) {
            if (inventoryFull) break;

            StrictItemStackKey reqKey = new StrictItemStackKey(req);
            if (remainingEmptySlots <= 0 && partialSpaces.getOrDefault(reqKey, 0) <= 0) {
                continue;
            }

            int amountMissing = req.getCount();
            int amountTaken = 0;

            for (int i = 0; i < h.slots.size() - 36; i++) {
                if (amountTaken >= amountMissing) break;

                ItemStack slotStack = h.slots.get(i).getItem();
                if (slotStack.isEmpty() || !ItemMatcher.isSameItem(slotStack, req)) continue;

                while (amountTaken < amountMissing) {
                    slotStack = h.slots.get(i).getItem();
                    if (slotStack.isEmpty() || !ItemMatcher.isSameItem(slotStack, req)) break;

                    int partialSpace = partialSpaces.getOrDefault(reqKey, 0);
                    if (remainingEmptySlots <= 0 && partialSpace <= 0) {
                        inventoryFull = true;
                        break;
                    }

                    int amountAvailable = slotStack.getCount();
                    int maxWeCanTake = amountAvailable;
                    if (remainingEmptySlots <= 0) {
                        maxWeCanTake = Math.min(amountAvailable, partialSpace);
                    }

                    int amountToTake = Math.min(amountMissing - amountTaken, maxWeCanTake);
                    if (amountToTake <= 0) break;

                    int movedAmount = 0;

                    if (amountToTake == amountAvailable && blacklistedSlots.isEmpty()) {
                        client.gameMode.handleContainerInput(h.containerId, i, 0, ContainerInput.QUICK_MOVE, client.player);
                        movedAmount = amountToTake;
                    } else {
                        ExactMoveTarget target = findExactMoveTarget(client, h, req, amountAvailable, amountToTake, usedEmptySlots);
                        if (target == null) {
                            inventoryFull = true;
                            break;
                        }

                        executeExactMovePlan(client, h, i, target.uiSlot(), target.plan());
                        movedAmount = target.amount();

                        if (target.wasEmpty()) {
                            usedEmptySlots.add(target.uiSlot());
                            if (h.slots.get(target.uiSlot()).getItem().isEmpty()) {
                                blacklistedSlots.add(target.playerSlot());
                                break;
                            }
                        }
                    }

                    if (movedAmount <= 0) break;

                    borrowedItems.add(new StrictItemStackKey(req));
                    recordOrderlyStoredItem(req, activeShulkerSlot);
                    amountTaken += movedAmount;
                    remainingEmptySlots = getEmptySlots(client).size();
                    partialSpaces = collectPartialSpaces(client);
                }

                if (inventoryFull) break;
            }

            if (amountTaken == 0 && (remainingEmptySlots > 0 || partialSpaces.getOrDefault(reqKey, 0) > 0)) {
                shulkerMisses.computeIfAbsent(activeShulkerSlot, k -> new HashSet<>()).add(req.getItem());
            }
        }

        sendFeedback(client, Component.translatable("litematica_container_filler.message.extraction_done").getString(), true);
        final boolean forceDump = (remainingEmptySlots <= 0);

        actionQueue.add(() -> {
            closeHandledScreen(client);
            guiOpenedForPhase = false;
            silentlyExtracting = false;
            activeShulkerSlot = -1;

            if (forceDump) {
                pendingShulkers.clear();
                changePhase(Phase.FILLING);
            }
        });
        actionQueue.add(() -> actionWaitTicks = getDelay(1));
    }

    private Map<StrictItemStackKey, Integer> collectPartialSpaces(Minecraft client) {
        Map<StrictItemStackKey, Integer> spaces = new HashMap<>();
        if (client == null || client.player == null) return spaces;

        for (int i = 0; i < 36; i++) {
            ItemStack invStack = client.player.getInventory().getItem(i);
            if (!invStack.isEmpty()) {
                int space = invStack.getMaxStackSize() - invStack.getCount();
                if (space > 0) {
                    StrictItemStackKey key = new StrictItemStackKey(invStack);
                    spaces.put(key, spaces.getOrDefault(key, 0) + space);
                }
            }
        }

        return spaces;
    }

    private ExactMoveTarget findExactMoveTarget(Minecraft client, AbstractContainerMenu handler, ItemStack req, int sourceCount, int amount, Set<Integer> usedEmptySlots) {
        if (client.player == null || req.isEmpty() || amount <= 0) return null;

        ExactMoveTarget best = null;
        int playerStart = handler.slots.size() - 36;

        for (int j = playerStart; j < handler.slots.size(); j++) {
            Slot slot = handler.slots.get(j);
            if (slot.container != client.player.getInventory()) continue;

            int playerSlot = slot.getContainerSlot();
            if (blacklistedSlots.contains(playerSlot)) continue;

            ItemStack stack = slot.getItem();
            if (!stack.isEmpty() && ItemMatcher.isSameItem(stack, req)) {
                int maxCount = stack.getMaxStackSize();
                if (stack.getCount() + amount > maxCount) continue;

                List<ExactMoveClick> plan = findExactMovePlan(sourceCount, stack.getCount(), amount, maxCount);
                best = chooseBetterExactMoveTarget(best, new ExactMoveTarget(j, playerSlot, stack.getCount(), maxCount, amount, false, plan));
            }
        }

        for (int j = playerStart; j < handler.slots.size(); j++) {
            Slot slot = handler.slots.get(j);
            if (slot.container != client.player.getInventory()) continue;

            int playerSlot = slot.getContainerSlot();
            if (usedEmptySlots.contains(j) || blacklistedSlots.contains(playerSlot) || !slot.getItem().isEmpty()) continue;

            int maxCount = req.getMaxStackSize();
            if (amount > maxCount) continue;

            List<ExactMoveClick> plan = findExactMovePlan(sourceCount, 0, amount, maxCount);
            best = chooseBetterExactMoveTarget(best, new ExactMoveTarget(j, playerSlot, 0, maxCount, amount, true, plan));
        }

        return best;
    }

    private ExactMoveTarget chooseBetterExactMoveTarget(ExactMoveTarget current, ExactMoveTarget candidate) {
        if (candidate == null || candidate.plan() == null || candidate.plan().isEmpty()) return current;
        if (current == null) return candidate;
        if (candidate.plan().size() != current.plan().size()) {
            return candidate.plan().size() < current.plan().size() ? candidate : current;
        }
        if (current.wasEmpty() != candidate.wasEmpty()) {
            return !candidate.wasEmpty() ? candidate : current;
        }
        return candidate.uiSlot() < current.uiSlot() ? candidate : current;
    }

    private void executeExactMovePlan(Minecraft client, AbstractContainerMenu handler, int sourceUiSlot, int targetUiSlot, List<ExactMoveClick> plan) {
        if (plan == null) return;
        for (ExactMoveClick click : plan) {
            int uiSlot = click.slot() == ExactMoveSlot.SOURCE ? sourceUiSlot : targetUiSlot;
            client.gameMode.handleContainerInput(handler.containerId, uiSlot, click.button(), ContainerInput.PICKUP, client.player);
        }
    }

    private List<ExactMoveClick> findExactMovePlan(int sourceCount, int targetCount, int amount, int maxCount) {
        if (amount <= 0 || sourceCount <= 0 || amount > sourceCount || targetCount < 0 || targetCount + amount > maxCount) {
            return null;
        }

        ExactMovePlanKey key = new ExactMovePlanKey(sourceCount, targetCount, amount, maxCount);
        List<ExactMoveClick> cached = exactMovePlanCache.get(key);
        if (cached != null) return cached;

        ExactMoveState start = new ExactMoveState(sourceCount, targetCount, 0);
        ExactMoveState goal = new ExactMoveState(sourceCount - amount, targetCount + amount, 0);

        ArrayDeque<ExactMoveState> queue = new ArrayDeque<>();
        Map<ExactMoveState, ExactMoveStep> visited = new HashMap<>();
        queue.add(start);
        visited.put(start, new ExactMoveStep(null, null));

        ExactMoveClick[] clicks = {
                new ExactMoveClick(ExactMoveSlot.SOURCE, 0),
                new ExactMoveClick(ExactMoveSlot.TARGET, 0),
                new ExactMoveClick(ExactMoveSlot.SOURCE, 1),
                new ExactMoveClick(ExactMoveSlot.TARGET, 1)
        };

        while (!queue.isEmpty()) {
            ExactMoveState state = queue.removeFirst();
            if (state.equals(goal)) {
                List<ExactMoveClick> plan = reconstructExactMovePlan(goal, visited);
                exactMovePlanCache.put(key, plan);
                return plan;
            }

            for (ExactMoveClick click : clicks) {
                ExactMoveState next = applyExactMoveClick(state, click, maxCount);
                if (next == null || next.equals(state) || visited.containsKey(next)) continue;

                visited.put(next, new ExactMoveStep(state, click));
                queue.addLast(next);
            }
        }

        return null;
    }

    private List<ExactMoveClick> reconstructExactMovePlan(ExactMoveState goal, Map<ExactMoveState, ExactMoveStep> visited) {
        LinkedList<ExactMoveClick> plan = new LinkedList<>();
        ExactMoveState state = goal;
        while (true) {
            ExactMoveStep step = visited.get(state);
            if (step == null || step.click() == null) break;
            plan.addFirst(step.click());
            state = step.previous();
        }
        return List.copyOf(plan);
    }

    private ExactMoveState applyExactMoveClick(ExactMoveState state, ExactMoveClick click, int maxCount) {
        int source = state.source();
        int target = state.target();
        int cursor = state.cursor();
        int slotCount = click.slot() == ExactMoveSlot.SOURCE ? source : target;

        if (click.button() == 0) {
            if (cursor == 0) {
                cursor = slotCount;
                slotCount = 0;
            } else if (slotCount < maxCount) {
                int moved = Math.min(cursor, maxCount - slotCount);
                slotCount += moved;
                cursor -= moved;
            }
        } else {
            if (cursor == 0) {
                int picked = (slotCount + 1) / 2;
                slotCount -= picked;
                cursor = picked;
            } else if (slotCount < maxCount) {
                slotCount++;
                cursor--;
            }
        }

        if (click.slot() == ExactMoveSlot.SOURCE) {
            source = slotCount;
        } else {
            target = slotCount;
        }

        if (source < 0 || target < 0 || cursor < 0 || source > maxCount || target > maxCount || cursor > maxCount) {
            return null;
        }
        return new ExactMoveState(source, target, cursor);
    }

    private boolean canAbsorb(Minecraft client, ItemStack stack) {
        if (getEmptySlots(client).size() > 0) return true;
        for (int i = 0; i < 36; i++) {
            ItemStack pStack = client.player.getInventory().getItem(i);
            if (ItemMatcher.isSameItem(pStack, stack) && pStack.getCount() + stack.getCount() <= pStack.getMaxStackSize()) {
                return true;
            }
        }
        return false;
    }

    private void triggerStashOrAbort(Minecraft client) {
        if (Configs.STORE_ORDERLY.getBooleanValue()) {
            int[] stashAction = findStashAction(client, currentTask.requiredItems.values());
            if (stashAction != null) {
                actionQueue.add(() -> closeHandledScreen(client));
                actionQueue.add(() -> actionWaitTicks = getDelay(1));
                actionQueue.add(() -> {
                    stashShulkerSlot = stashAction[0];
                    stashItemSlot = stashAction[1];
                    changePhase(Phase.STASHING);
                });
                return;
            }
        }
        abortTask(client, "litematica_container_filler.message.container_full_cannot_extract", true, false);
    }

    private void executeBurstFill(Minecraft client, AbstractContainerMenu handler) {
        int syncId = handler.containerId;
        int delay = Configs.ENABLE_SAFETY_DELAY.getBooleanValue() ? Configs.FILL_DELAY.getIntegerValue() : 0;
        boolean dropExtracted = shouldDropExtractedItems();
        boolean dropEmptySchematicExtras = !BatchController.get().active() && Configs.DROP_ITEMS_FROM_EMPTY_SCHEMATIC_CONTAINERS.getBooleanValue();
        boolean isCreativeFill = client.player != null && client.player.isCreative() && Configs.ENABLE_CREATIVE_FILL.getBooleanValue();

        if (!handler.getCarried().isEmpty()) {
            boolean placed = tryPlaceCursorItem(client, handler);
            if (!placed) {
                if (dropExtracted) {
                    client.gameMode.handleContainerInput(syncId, -999, 0, ContainerInput.PICKUP, client.player);
                } else {
                    cursorStuckAttempts++;
                    if (cursorStuckAttempts > 5) {
                        abortTask(client, "litematica_container_filler.message.cursor_stuck", true, false);
                        return;
                    }
                }
            } else {
                cursorStuckAttempts++;
                if (cursorStuckAttempts > 5) {
                    abortTask(client, "litematica_container_filler.message.cursor_stuck", true, false);
                    return;
                }
            }
            if (delay > 0) { actionWaitTicks = delay; return; }
        } else {
            cursorStuckAttempts = 0;
        }

        int containerSize = handler.slots.size() - 36;
        if (handler instanceof CrafterMenu) containerSize = 9;
        if (containerSize <= 0) { finishTaskAndReturn(client); return; }
        Set<Integer> ignoredSlots = currentIgnoredSlots(client);

        boolean movedAny = false;
        boolean stillNeedsAction = false;
        boolean swappedAnyInThisPass = false;
        boolean extractedAnyInThisPass = false;

        if (handler instanceof CrafterMenu crafterHandler) {
            AbstractContainerScreen<?> AbstractContainerScreen = client.gui.screen() instanceof AbstractContainerScreen<?> ? (AbstractContainerScreen<?>) client.gui.screen() : null;
            Set<Integer> targetDisabled = LitematicaContainerReader.getDisabledSlots(currentTask.targetPos);
            boolean toggledInThisTick = false;

            for (int i = 0; i < 9; i++) {
                if (ignoredSlots.contains(i)) continue;

                if (BatchController.get().copying()) continue;
                boolean shouldBeDisabled = targetDisabled != null && targetDisabled.contains(i);
                if (shouldBeDisabled != crafterHandler.isSlotDisabled(i)) {
                    if (crafterHandler.getSlot(i).hasItem()) {
                        if (dropExtracted) simulateSlotClick(AbstractContainerScreen, crafterHandler.getSlot(i), i, 1, ContainerInput.THROW);
                        else simulateSlotClick(AbstractContainerScreen, crafterHandler.getSlot(i), i, 0, ContainerInput.QUICK_MOVE);
                    } else {
                        setCrafterSlotEnabled(client, crafterHandler, i, !shouldBeDisabled);
                    }

                    toggledInThisTick = true;
                    movedAny = true;
                    stillNeedsAction = true;
                    if (delay > 0) break;
                }
            }

            if (toggledInThisTick) {
                if (delay > 0 || AbstractContainerScreen == null) {
                    actionWaitTicks = Math.max(2, delay);
                    consecutiveFailures = 0;
                    watchdogTimer = 0;
                    return;
                }
            }
        }

        for (int containerSlot = 0; containerSlot < containerSize; containerSlot++) {
            if (ignoredSlots.contains(containerSlot)) continue;
            if (handler instanceof CrafterMenu ch && ch.isSlotDisabled(containerSlot)) continue;

            int allowed = currentTask.fillLedger.getOrDefault(containerSlot, 0);
            if (allowed <= 0) continue;

            ItemStack reqStack = currentTask.requiredItems.getOrDefault(containerSlot, ItemStack.EMPTY);
            int uiSlot = currentMapper.getUiSlotForContainer(containerSlot);
            if (uiSlot < 0 || uiSlot >= handler.slots.size()) continue;

            ItemStack curStack = handler.slots.get(uiSlot).getItem();

            if (!reqStack.isEmpty() && !curStack.isEmpty() && !ItemMatcher.isSameItem(reqStack, curStack)) {
                stillNeedsAction = true;
                int playerSlot = findItemInPlayerInv(client, reqStack);
                // Only swap when the player's stack doesn't overfill the slot; otherwise the extraction and fill passes
                // place the exact amount instead of leaving excess behind (or, in drop mode, throwing the player's items).
                if (playerSlot != -1 && client.player.getInventory().getItem(playerSlot).getCount() <= allowed) {
                    int uiPlayerSlot = currentMapper.getUiSlotForPlayer(playerSlot);
                    if (uiPlayerSlot < 0 || uiPlayerSlot >= handler.slots.size()) continue;

                    client.gameMode.handleContainerInput(syncId, uiPlayerSlot, 0, ContainerInput.PICKUP, client.player);
                    client.gameMode.handleContainerInput(syncId, uiSlot, 0, ContainerInput.PICKUP, client.player);

                    if (dropExtracted) client.gameMode.handleContainerInput(syncId, -999, 0, ContainerInput.PICKUP, client.player);
                    else client.gameMode.handleContainerInput(syncId, uiPlayerSlot, 0, ContainerInput.PICKUP, client.player);

                    // The swap places the whole player stack, which may be smaller or larger than required.
                    int placed = countMatching(handler.slots.get(uiSlot).getItem(), reqStack);
                    currentTask.fillLedger.put(containerSlot, Math.max(0, allowed - placed));
                    movedAny = true; swappedAnyInThisPass = true;
                    if (delay > 0) break;
                }
            }
        }

        if (!swappedAnyInThisPass || delay == 0) {
            for (int dst = 0; dst < containerSize; dst++) {
                if (ignoredSlots.contains(dst)) continue;
                if (handler instanceof CrafterMenu ch && ch.isSlotDisabled(dst)) continue;

                int allowed = currentTask.fillLedger.getOrDefault(dst, 0);
                if (allowed <= 0) continue;

                ItemStack reqStack = currentTask.requiredItems.getOrDefault(dst, ItemStack.EMPTY);
                if (reqStack.isEmpty()) continue;

                int uiDst = currentMapper.getUiSlotForContainer(dst);
                if (uiDst < 0 || uiDst >= handler.slots.size()) continue;

                boolean dstNeedsMore = true;
                int maxAttempts = 100;
                while (dstNeedsMore && maxAttempts-- > 0) {
                    ItemStack curDst = handler.slots.get(uiDst).getItem();
                    if (ItemMatcher.isSameItem(reqStack, curDst) && curDst.getCount() >= reqStack.getCount()) {
                        dstNeedsMore = false; break;
                    }
                    int dstAllowed = currentTask.fillLedger.getOrDefault(dst, 0);
                    if (dstAllowed <= 0) break;

                    int bestSrc = -1;
                    for (int src = 0; src < containerSize; src++) {
                        if (src == dst) continue;
                        if (ignoredSlots.contains(src)) continue;
                        if (handler instanceof CrafterMenu ch && ch.isSlotDisabled(src)) continue;

                        int uiSrc = currentMapper.getUiSlotForContainer(src);
                        if (uiSrc < 0 || uiSrc >= handler.slots.size()) continue;

                        ItemStack srcCur = handler.slots.get(uiSrc).getItem();

                        if (ItemMatcher.isSameItem(srcCur, reqStack)) {
                            ItemStack srcReq = currentTask.requiredItems.getOrDefault(src, ItemStack.EMPTY);
                            if (!ItemMatcher.isSameItem(srcCur, srcReq) || srcCur.getCount() > srcReq.getCount()) {
                                bestSrc = src; break;
                            }
                        }
                    }

                    if (bestSrc != -1) {
                        stillNeedsAction = true;
                        int uiSrc = currentMapper.getUiSlotForContainer(bestSrc);
                        if (uiSrc < 0 || uiSrc >= handler.slots.size()) { dstNeedsMore = false; continue; }

                        int dstBefore = countMatching(curDst, reqStack);
                        int moved = moveSurplusWithinContainer(client, handler, bestSrc, uiSrc, uiDst, reqStack, dstAllowed);
                        if (moved == 0) { dstNeedsMore = false; continue; }
                        if (moved < 0) {
                            // The destination holds a wrong item, so swap it out; the extraction pass removes it from the source slot.
                            client.gameMode.handleContainerInput(syncId, uiSrc, 0, ContainerInput.PICKUP, client.player);
                            client.gameMode.handleContainerInput(syncId, uiDst, 0, ContainerInput.PICKUP, client.player);
                            client.gameMode.handleContainerInput(syncId, uiSrc, 0, ContainerInput.PICKUP, client.player);
                        }

                        int added = Math.max(0, countMatching(handler.slots.get(uiDst).getItem(), reqStack) - dstBefore);
                        currentTask.fillLedger.put(dst, Math.max(0, dstAllowed - added));
                        regrantLedgerIfBelowRequirement(handler, bestSrc, uiSrc);
                        movedAny = true; swappedAnyInThisPass = true;
                        if (delay > 0) break;
                    } else {
                        dstNeedsMore = false;
                    }
                }
                if (delay > 0 && movedAny) break;
            }
        }

        if (!swappedAnyInThisPass || delay == 0) {
            for (int containerSlot = 0; containerSlot < containerSize; containerSlot++) {
                if (ignoredSlots.contains(containerSlot)) continue;
                if (handler instanceof CrafterMenu ch && ch.isSlotDisabled(containerSlot)) continue;

                ItemStack reqStack = currentTask.requiredItems.getOrDefault(containerSlot, ItemStack.EMPTY);
                int uiSlot = currentMapper.getUiSlotForContainer(containerSlot);
                if (uiSlot < 0 || uiSlot >= handler.slots.size()) continue;

                ItemStack curStack = handler.slots.get(uiSlot).getItem();
                if (curStack.isEmpty()) continue;

                boolean isWrong = !reqStack.isEmpty() && !ItemMatcher.isSameItem(curStack, reqStack);
                boolean isExcess = ItemMatcher.isSameItem(curStack, reqStack) && curStack.getCount() > reqStack.getCount();
                if (handler instanceof CrafterMenu) isExcess = false;

                if (reqStack.isEmpty() || isWrong || isExcess) {
                    stillNeedsAction = true;
                    if (isExcess && removeExcess(client, handler, uiSlot, curStack, reqStack.getCount(), dropExtracted)) {
                        movedAny = true; extractedAnyInThisPass = true;
                        if (delay > 0) break;
                        continue;
                    }
                    if (dropExtracted || (dropEmptySchematicExtras && reqStack.isEmpty())) client.gameMode.handleContainerInput(syncId, uiSlot, 1, ContainerInput.THROW, client.player);
                    else {
                        if (!canAbsorb(client, curStack)) {
                            triggerStashOrAbort(client); return;
                        }
                        client.gameMode.handleContainerInput(syncId, uiSlot, 0, ContainerInput.QUICK_MOVE, client.player);
                    }
                    // A required slot emptied here must be refillable, otherwise it is left empty but reported as filled.
                    regrantLedgerIfBelowRequirement(handler, containerSlot, uiSlot);
                    movedAny = true; extractedAnyInThisPass = true;
                    if (delay > 0) break;
                }
            }
        }

        boolean printedAny = false;
        if (isCreativeFill && (!swappedAnyInThisPass && !extractedAnyInThisPass)) {
            for (int containerSlot = 0; containerSlot < containerSize; containerSlot++) {
                if (ignoredSlots.contains(containerSlot)) continue;
                if (handler instanceof CrafterMenu ch && ch.isSlotDisabled(containerSlot)) continue;

                int allowed = currentTask.fillLedger.getOrDefault(containerSlot, 0);
                if (allowed <= 0) continue;

                ItemStack reqStack = currentTask.requiredItems.getOrDefault(containerSlot, ItemStack.EMPTY);
                if (reqStack.isEmpty()) continue;

                int uiSlot = currentMapper.getUiSlotForContainer(containerSlot);
                if (uiSlot < 0 || uiSlot >= handler.slots.size()) continue;

                ItemStack curStack = handler.slots.get(uiSlot).getItem();
                int curCount = curStack.isEmpty() ? 0 : curStack.getCount();

                int actualMissing = Math.min(reqStack.getCount() - curCount, allowed);

                if (actualMissing > 0 && (curStack.isEmpty() || ItemMatcher.isSameItem(curStack, reqStack))) {

                    int emptySlot = findEmptyPlayerSlot(client);

                    if (emptySlot != -1) {
                        ItemStack createStack = reqStack.copy();
                        createStack.setCount(actualMissing);

                        int syncSlot = emptySlot < 9 ? emptySlot + 36 : emptySlot;
                        int uiPlayerSlot = currentMapper.getUiSlotForPlayer(emptySlot);

                        if (uiPlayerSlot >= 0 && uiPlayerSlot < handler.slots.size()) {
                            client.gameMode.handleCreativeModeItemAdd(createStack, syncSlot);

                            client.gameMode.handleContainerInput(syncId, uiPlayerSlot, 0, ContainerInput.PICKUP, client.player);

                            client.gameMode.handleContainerInput(syncId, uiSlot, 0, ContainerInput.PICKUP, client.player);

                            currentTask.fillLedger.put(containerSlot, allowed - actualMissing);
                            printedAny = true;
                            movedAny = true;

                            if (delay > 0) break;
                        }
                    }
                }
            }
            if (printedAny && delay > 0) {
                actionWaitTicks = delay;
                consecutiveFailures = 0;
                watchdogTimer = 0;
                return;
            }
        }

        if ((!swappedAnyInThisPass && !extractedAnyInThisPass && !printedAny) || delay == 0) {
            for (int containerSlot = 0; containerSlot < containerSize; containerSlot++) {
                if (ignoredSlots.contains(containerSlot)) continue;
                if (handler instanceof CrafterMenu ch && ch.isSlotDisabled(containerSlot)) continue;

                int allowed = currentTask.fillLedger.getOrDefault(containerSlot, 0);
                if (allowed <= 0) continue;

                ItemStack reqStack = currentTask.requiredItems.getOrDefault(containerSlot, ItemStack.EMPTY);
                if (reqStack.isEmpty()) continue;

                int uiSlot = currentMapper.getUiSlotForContainer(containerSlot);
                if (uiSlot < 0 || uiSlot >= handler.slots.size()) continue;

                boolean dstNeedsMore = true;
                int maxAttempts = 100;
                while (dstNeedsMore && maxAttempts-- > 0 && allowed > 0) {
                    ItemStack curStack = handler.slots.get(uiSlot).getItem();
                    int curCount = curStack.isEmpty() ? 0 : curStack.getCount();

                    int actualMissing = Math.min(reqStack.getCount() - curCount, allowed);

                    if (actualMissing > 0 && (curStack.isEmpty() || ItemMatcher.isSameItem(curStack, reqStack))) {
                        stillNeedsAction = true;
                        ItemStack needed = reqStack.copy();
                        needed.setCount(actualMissing);

                        int playerSlot = findItemInPlayerInv(client, needed);

                        if (playerSlot != -1) {
                            int movedAmount = fillFromPlayerInv(client, syncId, playerSlot, uiSlot, actualMissing);

                            allowed -= movedAmount;
                            currentTask.fillLedger.put(containerSlot, allowed);

                            movedAny = true;
                            if (delay > 0) break;
                        } else {
                            dstNeedsMore = false;
                        }
                    } else {
                        dstNeedsMore = false;
                    }
                }
                if (delay > 0 && movedAny) break;
            }
        }

        if (movedAny) {
            actionWaitTicks = delay;
            consecutiveFailures = 0;
            watchdogTimer = 0;

            movesThisTask++;
            if (movesThisTask > 150) {
                abortTask(client, "litematica_container_filler.message.container_leaking", false, true);
                return;
            }
        } else {
            if (stillNeedsAction) {
                boolean allLedgersExhausted = true;
                boolean hasTrackedLedgers = false;
                for (int containerSlot = 0; containerSlot < containerSize; containerSlot++) {
                    ItemStack reqStack = currentTask.requiredItems.getOrDefault(containerSlot, ItemStack.EMPTY);
                    if (!reqStack.isEmpty()) {
                        hasTrackedLedgers = true;
                        if (currentTask.fillLedger.getOrDefault(containerSlot, 0) > 0) {
                            allLedgersExhausted = false;
                            break;
                        }
                    }
                }

                if (hasTrackedLedgers && allLedgersExhausted) {
                    abortTask(client, "litematica_container_filler.message.container_leaking", false, true);
                    return;
                }

                consecutiveFailures++;
                if (consecutiveFailures > 2) {
                    abortTask(client, "litematica_container_filler.message.cursor_stuck", false, false);
                    return;
                }

                RealContainerCache.updateFromHandler(client, handler);

                actionQueue.add(() -> closeHandledScreen(client));
                actionQueue.add(() -> actionWaitTicks = getDelay(1));
                actionQueue.add(() -> checkAndStartGatheringOrFilling(client));
            } else {
                finishTaskAndReturn(client);
            }
        }
    }

    private void finishTaskAndReturn(Minecraft client) {
        BlockPos completedPos = currentTask.targetPos.immutable();
        if (!BatchController.get().active()) RealContainerCache.putPredicted(completedPos, currentTask.requiredItems);
        failedContainers.remove(completedPos);
        missingMaterialMarkers.remove(completedPos);
        AreaScanner.clearAttemptCooldown(completedPos);
        taskQueue.removeIf(task -> task != null && completedPos.equals(task.targetPos));
        HighlightScanner.onContainerDataChanged(completedPos);
        lastCompletedTaskPos = completedPos;
        lastCompletedTaskItems = collectRequiredItemTypes(currentTask.requiredItems);
        int lingerTicks = Math.max(0, Configs.TASK_OVERLAY_LINGER_TICKS.getIntegerValue());
        if (lingerTicks > 0) {
            recentFillingMarkers.put(completedPos, System.currentTimeMillis() + lingerTicks * TICK_MS);
        }

        sendFeedback(client, Component.translatable("litematica_container_filler.message.fill_completed").getString(), true);

        actionQueue.add(() -> closeHandledScreen(client));
        actionQueue.add(() -> actionWaitTicks = getDelay(1));

        actionQueue.add(() -> {
            borrowedItems.removeIf(key -> {
                for (int i = 0; i < 36; i++) {
                    if (ItemMatcher.isSameItem(client.player.getInventory().getItem(i), key.stack)) return false;
                }
                return true;
            });

            stashedItemCounts.entrySet().removeIf(entry -> entry.getValue() <= 0);

            if (!openedShulkerSlots.isEmpty() && (!borrowedItems.isEmpty() || !stashedItemCounts.isEmpty())) {
                pendingShulkers.clear();
                pendingShulkers.addAll(openedShulkerSlots);
                changePhase(Phase.RETURNING);
            } else {
                reset();
            }
        });
    }

    private void returnBorrowedAndStashedItems(Minecraft client) {
        AbstractContainerMenu h = client.player.containerMenu;
        boolean movedAny = false;

        for (int i = h.slots.size() - 36; i < h.slots.size(); i++) {
            ItemStack s = h.slots.get(i).getItem();
            if (!s.isEmpty()) {
                StrictItemStackKey sKey = new StrictItemStackKey(s);
                if (borrowedItems.contains(sKey)) {
                    client.gameMode.handleContainerInput(h.containerId, i, 0, ContainerInput.QUICK_MOVE, client.player);
                    movedAny = true;
                }
            }
        }

        for (int i = 0; i < h.slots.size() - 36; i++) {
            ItemStack s = h.slots.get(i).getItem();
            if (!s.isEmpty()) {
                StrictItemStackKey sKey = new StrictItemStackKey(s);
                if (stashedItemCounts.containsKey(sKey)) {
                    int neededToRetrieve = stashedItemCounts.get(sKey);
                    if (neededToRetrieve <= 0) continue;

                    int amountInSlot = s.getCount();
                    if (amountInSlot <= neededToRetrieve) {
                        client.gameMode.handleContainerInput(h.containerId, i, 0, ContainerInput.QUICK_MOVE, client.player);
                        stashedItemCounts.put(sKey, neededToRetrieve - amountInSlot);
                    } else {
                        int emptySlot = -1;
                        for (int j = h.slots.size() - 36; j < h.slots.size(); j++) {
                            if (h.slots.get(j).getItem().isEmpty()) {
                                emptySlot = j; break;
                            }
                        }
                        if (emptySlot != -1) {
                            client.gameMode.handleContainerInput(h.containerId, i, 0, ContainerInput.PICKUP, client.player);
                            for (int k = 0; k < neededToRetrieve; k++) {
                                client.gameMode.handleContainerInput(h.containerId, emptySlot, 1, ContainerInput.PICKUP, client.player);
                            }
                            client.gameMode.handleContainerInput(h.containerId, i, 0, ContainerInput.PICKUP, client.player);
                            stashedItemCounts.put(sKey, 0);
                        } else {
                            client.gameMode.handleContainerInput(h.containerId, i, 0, ContainerInput.QUICK_MOVE, client.player);
                            stashedItemCounts.put(sKey, neededToRetrieve - amountInSlot);
                        }
                    }
                    movedAny = true;
                }
            }
        }

        if (movedAny) {
            sendFeedback(client, Component.translatable("litematica_container_filler.message.returning_items").getString(), true);
        }

        actionQueue.add(() -> {
            closeHandledScreen(client);
            guiOpenedForPhase = false;
            silentlyExtracting = false;
            activeShulkerSlot = -1;
        });
        actionQueue.add(() -> actionWaitTicks = getDelay(1));
    }

    private void waitForUi() {
        Minecraft client = Minecraft.getInstance();
        if (client.player != null && client.player.containerMenu == client.player.inventoryMenu) {
            uiWaitTimer++;
            if (uiWaitTimer > 20) {
                if (activeShulkerSlot >= 0) {
                    int uiSlot = getPlayerinventoryMenuSlot(client.player.inventoryMenu, client, activeShulkerSlot);
                    restoreCursorShulkerIfClickWasVanilla(client, client.player.inventoryMenu.containerId, uiSlot);
                }
                abortTask(client, "litematica_container_filler.message.container_timeout", false, false);
                return;
            }
            actionQueue.addFirst(this::waitForUi);
            yieldTick = true;
        } else {
            uiWaitTimer = 0;
            if (client.player != null) restoreShulkerPredictedOntoCursor(client);
        }
    }

    // A simulated right-click predicts the shulker was picked up onto the inventory cursor. When a server plugin
    // (e.g. AxShulkers) opens the box instead, that prediction is never corrected, so the box vanishes from the
    // client inventory and cannot be opened again. Put it back locally to match the server.
    private void restoreShulkerPredictedOntoCursor(Minecraft client) {
        if (activeShulkerSlot < 0 || getQuickShulkerOpenMode() != QuickShulkerOpenMode.SIMULATE_CLICK) return;

        AbstractContainerMenu inventoryHandler = client.player.inventoryMenu;
        ItemStack cursor = inventoryHandler.getCarried();
        if (!isShulkerBox(cursor)) return;

        ItemStack slotStack = client.player.getInventory().getItem(activeShulkerSlot);
        if (slotStack.isEmpty()) {
            client.player.getInventory().setItem(activeShulkerSlot, cursor.copy());
        } else if (ItemStack.isSameItemSameComponents(slotStack, cursor)) {
            slotStack.grow(cursor.getCount());
        } else {
            return;
        }
        inventoryHandler.setCarried(ItemStack.EMPTY);
    }

    private void reset() {
        aborting = false;
        currentTask = null;
        currentMapper = null;
        mappedHandler = null;
        silentlyExtracting = false;
        yieldTick = false;
        changePhase(Phase.IDLE);
        actionQueue.clear();
        pendingShulkers.clear();
        pendingTakeItOutRequest = null;
        actionWaitTicks = 0;
        watchdogTimer = 0;
        movesThisTask = 0;
        consecutiveFailures = 0;
        cursorStuckAttempts = 0;
        uiWaitTimer = 0;
        dataWaitTimer = 0;
        activeShulkerSlot = -1;
        stashShulkerSlot = -1;
        stashItemSlot = -1;
        pendingTakeItOutRequest = null;
        borrowedItems.clear();
        stashedItemCounts.clear();
        orderlyStoredItems.clear();
        openedShulkerSlots.clear();
        shulkerMisses.clear();
        blacklistedSlots.clear();
        ClickPacketRateLimiter.setOperationActive(!taskQueue.isEmpty());
    }

    private void cancelContinuousWork(Minecraft client) {
        taskQueue.clear();
        if (currentTask != null && !currentTask.forcedManual) {
            if (client.player != null && client.player.containerMenu != client.player.inventoryMenu) {
                closeHandledScreen(client);
            }
            reset();
        }
    }

    private void timeoutReset(Minecraft client) {
        sendFeedback(client, Component.translatable("litematica_container_filler.message.timeout_reset").getString(), true);
        taskQueue.clear();
        failedContainers.clear();
        blacklistedSlots.clear();
        ClickPacketRateLimiter.reset();
        if (client.player != null && client.player.containerMenu != client.player.inventoryMenu) {
            closeHandledScreen(client);
        }
        reset();
    }

    private void prepareQueuedTasks(Minecraft client) {
        if (client == null || client.player == null || client.level == null) return;

        int preparedThisTick = 0;
        List<FillTask> removeAfterScan = new ArrayList<>();

        for (FillTask task : taskQueue) {
            if (task == null) continue;
            if (task.forcedManual) continue;

            if (shouldDropQueuedTask(client, task)) {
                removeAfterScan.add(task);
                continue;
            }

            if (preparedThisTick >= MAX_QUEUE_PREPARES_PER_TICK) break;
            if (tickCounter - task.lastPrepareAttemptTick < QUEUE_PREPARE_INTERVAL_TICKS) continue;
            task.lastPrepareAttemptTick = tickCounter;
            preparedThisTick++;

            Map<Integer, ItemStack> cachedData = getQueuedTaskData(task);
            if (cachedData == null) continue;

            QueuePreparationState state = prepareTaskFromData(client, task, cachedData);
            if (state == QueuePreparationState.SATISFIED) {
                removeAfterScan.add(task);
            }
        }

        for (FillTask task : removeAfterScan) {
            taskQueue.remove(task);
            if (task != null && task.targetPos != null) {
                AreaScanner.clearAttemptCooldown(task.targetPos);
                HighlightScanner.onContainerDataChanged(task.targetPos);
            }
        }
    }

    private Map<Integer, ItemStack> getQueuedTaskData(FillTask task) {
        if (task == null || task.targetPos == null) return null;

        Map<Integer, ItemStack> reliableCache = getReliableCache(task.targetPos);
        if (reliableCache != null) return reliableCache;

        RealContainerCache.requestContainerData(task.targetPos, 500L, true);
        Map<Integer, ItemStack> fallback = RealContainerCache.getCachedItems(task.targetPos);
        if (fallback != null && fallback.isEmpty()) return null;
        return fallback;
    }

    private QueuePreparationState prepareTaskFromData(Minecraft client, FillTask task, Map<Integer, ItemStack> trueData) {
        if (client == null || client.level == null || task == null || trueData == null) return QueuePreparationState.WAITING_FOR_DATA;

        boolean isCrafter = client.level.getBlockState(task.targetPos).getBlock() instanceof net.minecraft.world.level.block.CrafterBlock;
        Set<Integer> ignoredSlots = LitematicaContainerReader.getIgnoredSlots(task.targetPos, client.level.registryAccess());
        boolean needsCrafterLocking = isCrafter && LitematicaContainerReader.doesCrafterNeedLocking(task.targetPos, client);
        boolean needsAction = needsCrafterLocking;
        Map<Integer, ItemStack> missingItems = new HashMap<>();

        for (int i = 0; i < 54; i++) {
            if (ignoredSlots.contains(i)) continue;

            ItemStack req = task.requiredItems.getOrDefault(i, ItemStack.EMPTY);
            ItemStack cur = trueData.getOrDefault(i, ItemStack.EMPTY);

            if (req.isEmpty() && cur.isEmpty()) continue;
            if (req.isEmpty() && !cur.isEmpty()) {
                needsAction = true;
            } else if (!req.isEmpty() && cur.isEmpty()) {
                needsAction = true;
                missingItems.put(i, req.copy());
            } else if (!ItemMatcher.isSameItem(req, cur)) {
                needsAction = true;
                missingItems.put(i, req.copy());
            } else if (cur.getCount() < req.getCount()) {
                needsAction = true;
                ItemStack diff = req.copy();
                diff.setCount(req.getCount() - cur.getCount());
                missingItems.put(i, diff);
            } else if (cur.getCount() > req.getCount()) {
                if (!isCrafter) needsAction = true;
            }
        }

        if (!needsAction && !ManualContainerOverrideManager.isNeedsFill(task.targetPos)) {
            return QueuePreparationState.SATISFIED;
        }

        task.needsInspection = false;
        task.missingItems.clear();
        task.missingItems.putAll(missingItems);
        task.initLedger();

        return QueuePreparationState.READY;
    }

    private FillTask pollBestTask(Minecraft client) {
        List<FillTask> tasks = new ArrayList<>();
        FillTask task;
        while ((task = taskQueue.poll()) != null) {
            if (shouldDropQueuedTask(client, task)) {
                AreaScanner.clearAttemptCooldown(task.targetPos);
            } else {
                tasks.add(task);
            }
        }

        if (tasks.isEmpty()) return null;

        FillTask best = tasks.get(0);
        double bestScore = scoreTask(client, best);
        for (FillTask candidate : tasks) {
            double score = scoreTask(client, candidate);
            if (score < bestScore) {
                best = candidate;
                bestScore = score;
            }
        }

        for (FillTask candidate : tasks) {
            if (candidate != best) taskQueue.add(candidate);
        }
        return best;
    }

    private boolean shouldDropQueuedTask(Minecraft client, FillTask task) {
        if (task == null || task.forcedManual || client.player == null) return false;

        double reach = client.player.blockInteractionRange();
        double keepDistance = reach + (isPlayerMovingFast(client) ? 2.0D : 5.0D);
        return InteractionTargeting.squaredDistanceToBlock(client.player.getEyePosition(), task.targetPos)
                > keepDistance * keepDistance;
    }

    private boolean ensureQueueSpace(Minecraft client, BlockPos newPos, boolean preferNearby) {
        if (taskQueue.size() < MAX_TASK_QUEUE_SIZE) return true;
        return preferNearby && makeRoomForNearbyTask(client, newPos);
    }

    private boolean makeRoomForNearbyTask(Minecraft client, BlockPos newPos) {
        if (client.player == null || taskQueue.isEmpty()) return false;

        double newScore = queueDistanceScore(client, newPos);
        FillTask farthest = null;
        double farthestScore = newScore;

        for (FillTask task : taskQueue) {
            if (task.forcedManual) continue;
            double score = queueDistanceScore(client, task.targetPos);
            if (score > farthestScore) {
                farthest = task;
                farthestScore = score;
            }
        }

        if (farthest == null) return false;
        taskQueue.remove(farthest);
        AreaScanner.clearAttemptCooldown(farthest.targetPos);
        return true;
    }

    private double queueDistanceScore(Minecraft client, BlockPos pos) {
        return client.player == null ? 0.0D
                : InteractionTargeting.squaredDistanceToBlock(client.player.getEyePosition(), pos);
    }

    private double scoreTask(Minecraft client, FillTask task) {
        double score = queueDistanceScore(client, task.targetPos);
        boolean movingFast = isPlayerMovingFast(client);
        if (client.player != null && isTargetReachable(client, task.targetPos)) score -= movingFast ? 512.0D : 128.0D;

        if (!movingFast && lastCompletedTaskPos != null) {
            score += task.targetPos.distSqr(lastCompletedTaskPos) * 0.25D;
        }

        Set<Item> itemTypes = collectRequiredItemTypes(task.requiredItems);
        if (!movingFast && !lastCompletedTaskItems.isEmpty() && !itemTypes.isEmpty()) {
            int overlap = 0;
            for (Item item : itemTypes) {
                if (lastCompletedTaskItems.contains(item)) overlap++;
            }
            score -= overlap * 64.0D;
        }

        if (task.needsInspection) score += 16.0D;
        return score;
    }

    private boolean isPlayerMovingFast(Minecraft client) {
        if (client.player == null) return false;
        double vx = client.player.getDeltaMovement().x;
        double vz = client.player.getDeltaMovement().z;
        return vx * vx + vz * vz > 0.04D;
    }

    private Set<Item> collectRequiredItemTypes(Map<Integer, ItemStack> requiredItems) {
        if (requiredItems == null || requiredItems.isEmpty()) return Collections.emptySet();

        Set<Item> itemTypes = new HashSet<>();
        for (ItemStack stack : requiredItems.values()) {
            if (!stack.isEmpty()) itemTypes.add(stack.getItem());
        }
        return itemTypes;
    }

    private void sendFeedback(Minecraft client, String text, boolean isActionBar) {
        if (client.player != null) {
            if (isActionBar) client.player.sendOverlayMessage(Component.literal(text));
            else client.player.sendSystemMessage(Component.literal(text));
        }
    }

    private boolean isPassiveScreenOpen(Minecraft client) {
        Screen screen = client.gui.screen();
        return screen != null && !(screen instanceof AbstractContainerScreen<?>);
    }

    private void closeHandledScreen(Minecraft client) {
        if (client == null || client.player == null) return;

        AbstractContainerMenu handler = client.player.containerMenu;
        if (handler == client.player.inventoryMenu) return;

        if (isPassiveScreenOpen(client) && client.getConnection() != null) {
            client.getConnection().send(new ServerboundContainerClosePacket(handler.containerId));
            client.player.containerMenu = client.player.inventoryMenu;
            currentMapper = null;
            mappedHandler = null;
            return;
        }

        client.player.closeContainer();
    }

    private boolean hasItemAnywhere(Minecraft client, ItemStack target) {
        for (int i = 0; i < 36; i++) {
            ItemStack s = client.player.getInventory().getItem(i);
            if (ItemMatcher.isSameItem(s, target)) return true;
            if (s.getItem() instanceof BlockItem bi && bi.getBlock() instanceof ShulkerBoxBlock) {
                ItemContainerContents c = s.get(DataComponents.CONTAINER);
                if (c != null) {
                    for (ItemStack inner : c.allItemsCopyStream().toList()) {
                        if (ItemMatcher.isSameItem(inner, target)) return true;
                    }
                }
            }
        }
        return false;
    }

    private int countItemInPlayerInv(Minecraft client, ItemStack target) {
        int count = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = client.player.getInventory().getItem(i);
            if (ItemMatcher.isSameItem(s, target)) count += s.getCount();
        }
        return count;
    }

    private int findItemInPlayerInv(Minecraft client, ItemStack target) {
        for (int i = 0; i < 36; i++) if (ItemMatcher.isSameItem(client.player.getInventory().getItem(i), target)) return i;
        return -1;
    }

    private boolean tryPlaceCursorItem(Minecraft client, AbstractContainerMenu handler) {
        int empty = findEmptyPlayerSlot(client);
        if (empty != -1) {
            int uiPlayerSlot = currentMapper.getUiSlotForPlayer(empty);
            if (uiPlayerSlot < 0 || uiPlayerSlot >= handler.slots.size()) return false;

            int before = handler.getCarried().getCount();
            client.gameMode.handleContainerInput(handler.containerId, uiPlayerSlot, 0, ContainerInput.PICKUP, client.player);

            if (handler.getCarried().getCount() == before) {
                blacklistedSlots.add(empty);
                return false;
            }
            return true;
        }
        return false;
    }

    private int findEmptyPlayerSlot(Minecraft client) {
        for (int i = 9; i < 36; i++) if (client.player.getInventory().getItem(i).isEmpty() && !blacklistedSlots.contains(i)) return i;
        for (int i = 0; i < 9; i++) if (client.player.getInventory().getItem(i).isEmpty() && !blacklistedSlots.contains(i)) return i;
        return -1;
    }

    private int fillFromPlayerInv(Minecraft client, int syncId, int playerSlot, int uiContainerSlot, int needed) {
        int uiPlayerSlot = currentMapper.getUiSlotForPlayer(playerSlot);
        AbstractContainerMenu handler = client.player.containerMenu;

        if (uiPlayerSlot < 0 || uiPlayerSlot >= handler.slots.size() || uiContainerSlot < 0 || uiContainerSlot >= handler.slots.size()) return 0;

        ItemStack sourceStack = client.player.getInventory().getItem(playerSlot);
        int countInSlot = sourceStack.getCount();
        int amountToMove = Math.min(needed, countInSlot);
        touchOrderlyStoredItem(sourceStack);

        if (amountToMove == countInSlot) {
            client.gameMode.handleContainerInput(syncId, uiPlayerSlot, 0, ContainerInput.PICKUP, client.player);
            client.gameMode.handleContainerInput(syncId, uiContainerSlot, 0, ContainerInput.PICKUP, client.player);
            client.gameMode.handleContainerInput(syncId, uiPlayerSlot, 0, ContainerInput.PICKUP, client.player);
        } else {
            client.gameMode.handleContainerInput(syncId, uiPlayerSlot, 0, ContainerInput.PICKUP, client.player);
            for (int i = 0; i < amountToMove; i++) {
                client.gameMode.handleContainerInput(syncId, uiContainerSlot, 1, ContainerInput.PICKUP, client.player);
            }
            client.gameMode.handleContainerInput(syncId, uiPlayerSlot, 0, ContainerInput.PICKUP, client.player);
        }
        return amountToMove;
    }

    private static int countMatching(ItemStack stack, ItemStack required) {
        return !stack.isEmpty() && ItemMatcher.isSameItem(stack, required) ? stack.getCount() : 0;
    }

    private void regrantLedgerIfBelowRequirement(AbstractContainerMenu handler, int containerSlot, int uiSlot) {
        ItemStack required = currentTask.requiredItems.getOrDefault(containerSlot, ItemStack.EMPTY);
        if (required.isEmpty()) return;

        int missing = required.getCount() - countMatching(handler.slots.get(uiSlot).getItem(), required);
        if (missing > 0) {
            currentTask.fillLedger.merge(containerSlot, missing, Math::max);
        }
    }

    /**
     * Moves only the source slot's surplus into the destination with exact clicks, so the source keeps what it needs.
     * Returns the moved amount, 0 when nothing should move, or -1 when an exact move is not possible.
     */
    private int moveSurplusWithinContainer(Minecraft client, AbstractContainerMenu handler, int srcContainerSlot, int uiSrc, int uiDst, ItemStack reqStack, int allowed) {
        if (!handler.getCarried().isEmpty()) return 0;

        ItemStack srcStack = handler.slots.get(uiSrc).getItem();
        ItemStack dstStack = handler.slots.get(uiDst).getItem();
        if (!dstStack.isEmpty() && !ItemMatcher.isSameItem(dstStack, reqStack)) return -1;

        ItemStack srcRequired = currentTask.requiredItems.getOrDefault(srcContainerSlot, ItemStack.EMPTY);
        int srcCount = srcStack.getCount();
        int surplus = ItemMatcher.isSameItem(srcStack, srcRequired) ? srcCount - srcRequired.getCount() : srcCount;
        int dstCount = dstStack.isEmpty() ? 0 : dstStack.getCount();
        int amount = Math.min(Math.min(surplus, reqStack.getCount() - dstCount), allowed);
        if (amount <= 0) return 0;

        int maxCount = Math.min(srcStack.getMaxStackSize(), handler.slots.get(uiDst).getMaxStackSize(srcStack));
        List<ExactMoveClick> plan = findExactMovePlan(srcCount, dstCount, amount, maxCount);
        if (plan == null || plan.isEmpty()) return -1;

        executeExactMovePlan(client, handler, uiSrc, uiDst, plan);
        return amount;
    }

    /**
     * Trims a slot that holds the required item down to the required count instead of emptying it.
     */
    private boolean removeExcess(Minecraft client, AbstractContainerMenu handler, int uiSlot, ItemStack curStack, int keepCount, boolean drop) {
        int excess = curStack.getCount() - keepCount;
        if (excess <= 0 || keepCount <= 0 || !handler.getCarried().isEmpty()) return false;

        int syncId = handler.containerId;
        if (drop) {
            if (excess <= keepCount + 2) {
                for (int i = 0; i < excess; i++) {
                    client.gameMode.handleContainerInput(syncId, uiSlot, 0, ContainerInput.THROW, client.player);
                }
            } else {
                client.gameMode.handleContainerInput(syncId, uiSlot, 0, ContainerInput.PICKUP, client.player);
                for (int i = 0; i < keepCount; i++) {
                    client.gameMode.handleContainerInput(syncId, uiSlot, 1, ContainerInput.PICKUP, client.player);
                }
                client.gameMode.handleContainerInput(syncId, -999, 0, ContainerInput.PICKUP, client.player);
            }
            return true;
        }

        ExactMoveTarget target = findExactMoveTarget(client, handler, curStack, curStack.getCount(), excess, new HashSet<>());
        if (target == null) return false;

        executeExactMovePlan(client, handler, uiSlot, target.uiSlot(), target.plan());
        return true;
    }

    public BlockPos getCurrentTaskPos() { return currentTask != null ? currentTask.targetPos : null; }

    public Set<BlockPos> getQueuedTaskPositions() {
        Set<BlockPos> positions = new LinkedHashSet<>();
        for (FillTask task : taskQueue) {
            if (task != null && task.targetPos != null) {
                positions.add(task.targetPos.immutable());
            }
        }
        return positions;
    }

    public Set<BlockPos> getMissingMaterialPositions() {
        pruneExpiredMarkers();
        return new LinkedHashSet<>(missingMaterialMarkers.keySet());
    }

    public Set<BlockPos> getRecentFillingPositions() {
        pruneExpiredMarkers();
        return new LinkedHashSet<>(recentFillingMarkers.keySet());
    }

    public boolean hasRenderableTaskMarkers() {
        pruneExpiredMarkers();
        return currentTask != null || !taskQueue.isEmpty() || !missingMaterialMarkers.isEmpty() || !recentFillingMarkers.isEmpty();
    }

    public boolean hasRenderableTaskMarkers(boolean renderFilling, boolean renderQueued, boolean renderMissing) {
        pruneExpiredMarkers();
        return (renderFilling && (currentTask != null || !recentFillingMarkers.isEmpty()))
                || (renderQueued && !taskQueue.isEmpty())
                || (renderMissing && !missingMaterialMarkers.isEmpty());
    }

    public boolean isIdle() { return this.currentTask == null && this.actionQueue.isEmpty() && this.taskQueue.isEmpty(); }

    public boolean isWorking() { return !isIdle(); }

    public boolean canQueueMoreTasks() {
        return taskQueue.size() < MAX_TASK_QUEUE_SIZE;
    }

    public boolean shouldBlockScreens() {
        return isWorking() && currentPhase != Phase.IDLE && !aborting;
    }

    private boolean aborting = false;

    private void setCrafterSlotEnabled(Minecraft client, CrafterMenu handler, int slotId, boolean enabled) {
        handler.setSlotState(slotId, enabled);

        if (client.gameMode != null) {
            client.gameMode.handleSlotStateChanged(slotId, handler.containerId, enabled);
        }

        Set<Integer> disabledSlots = new HashSet<>();
        for (int i = 0; i < 9; i++) {
            if (handler.isSlotDisabled(i)) {
                disabledSlots.add(i);
            }
        }
        RealContainerCache.putLock(currentTask.targetPos, disabledSlots);
    }

    private void simulateSlotClick(AbstractContainerScreen<?> screen, Slot slot, int slotId, int button, ContainerInput actionType) {
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.player == null || client.gameMode == null) return;

        int syncId = screen != null
                ? screen.getMenu().containerId
                : client.player.containerMenu.containerId;
        client.gameMode.handleContainerInput(syncId, slotId, button, actionType, client.player);
    }
}
