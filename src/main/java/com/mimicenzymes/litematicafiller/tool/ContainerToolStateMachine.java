package com.mimicenzymes.litematicafiller.tool;

import com.mimicenzymes.litematicafiller.config.Configs;
import com.mimicenzymes.litematicafiller.config.Hotkeys;
import com.mimicenzymes.litematicafiller.config.QuickShulkerOpenMode;
import com.mimicenzymes.litematicafiller.core.AutoFillerStateMachine;
import com.mimicenzymes.litematicafiller.core.InteractionTargeting;
import com.mimicenzymes.litematicafiller.core.ItemMatcher;
import com.mimicenzymes.litematicafiller.core.RealContainerCache;
import com.mimicenzymes.litematicafiller.core.ShulkerStackUtils;
import com.mimicenzymes.litematicafiller.core.ShulkerStackUtils.Extraction;
import com.mimicenzymes.litematicafiller.core.ShulkerStackUtils.TakeItOutRequest;
import com.mimicenzymes.litematicafiller.filter.ContainerBlockFilter;
import com.mimicenzymes.litematicafiller.dependency.DependencyChecker;
import com.mimicenzymes.litematicafiller.dependency.DummyExtractor;
import com.mimicenzymes.litematicafiller.dependency.IShulkerExtractor;
import com.mimicenzymes.litematicafiller.dependency.QuickShulkerWrapper;
import com.mimicenzymes.litematicafiller.materials.FillMaterialCalculator;
import com.mimicenzymes.litematicafiller.network.ClickPacketRateLimiter;
import com.mimicenzymes.litematicafiller.network.TakeItOutCompat;
import com.mimicenzymes.litematicafiller.render.ToolHudRenderer;
import fi.dy.masa.litematica.materials.MaterialListEntry;
import net.minecraft.block.ShulkerBoxBlock;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.CloseHandledScreenC2SPacket;
import net.minecraft.registry.Registries;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class ContainerToolStateMachine {
    private enum Phase {
        IDLE,
        OPENING_TEMPLATE,
        OPENING_TARGET,
        PROCESSING,
        WAITING_SYNC_TAKEITOUT,
        OPENING_SYNC_SHULKER,
        EXTRACTING_SYNC_SHULKER,
        OPENING_PACK_SHULKER,
        PACKING_SHULKER
    }

    private static final ContainerToolStateMachine INSTANCE = new ContainerToolStateMachine();
    private static final int CONTINUOUS_TRIGGER_HOLD_THRESHOLD_TICKS = 6;

    private final Map<Integer, ItemStack> syncTemplate = new LinkedHashMap<>();

    private Phase phase = Phase.IDLE;
    private ContainerToolMode mode = null;
    private BlockPos currentPos = null;
    private BlockPos syncTemplatePos = null;
    private Identifier syncTemplateBlockId = null;
    private int uiWaitTicks = 0;
    private boolean openedByTool = false;
    private int packingShulkerSlot = -1;
    private ItemStack packingStack = ItemStack.EMPTY;
    private int packingCountBefore = 0;
    private int packingMovedCount = 0;
    private int packingCapacity = 0;
    private int packingLastTargetSlot = -1;
    private final List<Integer> packingBufferSlots = new ArrayList<>();
    private final List<ItemStack> syncNeededToFetch = new ArrayList<>();
    private final Set<Integer> syncFailedShulkerSlots = new LinkedHashSet<>();
    private int syncSourceShulkerSlot = -1;
    private int syncActiveShulkerSlot = -1;
    private int syncTakeItOutWaitTicks = 0;
    private TakeItOutRequest syncPendingTakeItOutRequest = null;
    private boolean syncTakeItOutRequestSent = false;
    private boolean syncTakeItOutBlocked = false;
    private boolean triggerKeyHeldLastTick = false;
    private int triggerKeyHeldTicks = 0;
    private boolean continuousTriggerReady = false;
    private boolean continuousTriggerSuppressedUntilRelease = false;
    private int continuousSameTargetCooldownTicks = 0;
    private BlockPos continuousLastTarget = null;
    private ContainerToolMode continuousLastMode = null;
    private boolean currentOperationContinuous = false;

    private final IShulkerExtractor shulkerExtractor;

    private ContainerToolStateMachine() {
        this.shulkerExtractor = DependencyChecker.HAS_QUICK_SHULKER ? new QuickShulkerWrapper() : new DummyExtractor();
    }

    public static ContainerToolStateMachine getInstance() {
        return INSTANCE;
    }

    public boolean isWorking() {
        return phase != Phase.IDLE;
    }

    public boolean shouldBlockScreens() {
        return isWorking() && Configs.HIDE_TOOL_GUI.getBooleanValue();
    }

    public boolean isToolEnabled() {
        return Configs.ENABLE_MOD.getBooleanValue() && Configs.TOOL_ENABLED.getBooleanValue();
    }

    public ContainerToolMode getActiveMode() {
        if (Configs.CONTAINER_TOOL_MODE.getOptionListValue() instanceof ContainerToolMode toolMode) {
            if (!toolMode.isAvailable()) {
                Configs.CONTAINER_TOOL_MODE.setOptionListValue(ContainerToolMode.CLEAR);
                Configs.TOOL_ENABLED.setBooleanValue(false);
                return ContainerToolMode.CLEAR;
            }
            return toolMode;
        }
        return ContainerToolMode.CLEAR;
    }

    public BlockPos getLookedContainerForHud(MinecraftClient client) {
        return client == null || client.world == null ? null : getLookedContainerPos(client);
    }

    public void switchMode(MinecraftClient client) {
        switchMode(client, true);
    }

    public void switchMode(MinecraftClient client, boolean forward) {
        if (!Configs.ENABLE_MOD.getBooleanValue()) {
            return;
        }

        ContainerToolMode previous = getActiveMode();
        ContainerToolMode next = (ContainerToolMode) previous.cycle(forward);
        Configs.CONTAINER_TOOL_MODE.setOptionListValue(next);
        Configs.TOOL_ENABLED.setBooleanValue(true);
        ToolHudRenderer.showToolSwitch(previous, next, forward);
    }

    public void closeAll(MinecraftClient client) {
        reset(client, true, true);
        Configs.TOOL_ENABLED.setBooleanValue(false);
        send(client, "litematica_container_filler.message.tool_all_closed");
    }

    public void stopForDisabledMod(MinecraftClient client) {
        reset(client, true, true);
        resetContinuousTriggerState();
    }

    public void triggerCurrent(MinecraftClient client) {
        if (!Configs.ENABLE_MOD.getBooleanValue()) {
            return;
        }

        if (!isToolEnabled()) {
            send(client, "litematica_container_filler.message.tool_disabled");
            return;
        }

        ContainerToolMode toolMode = getActiveMode();
        if (!toolMode.isAvailable()) {
            Configs.CONTAINER_TOOL_MODE.setOptionListValue(ContainerToolMode.CLEAR);
            Configs.TOOL_ENABLED.setBooleanValue(false);
            send(client, "litematica_container_filler.message.tool_pack_no_shulker_support");
            return;
        }
        if (toolMode == ContainerToolMode.COPY) {
            triggerSync(client, false);
        } else {
            startSingleTarget(client, toolMode, false);
        }
    }

    private void triggerSync(MinecraftClient client, boolean continuous) {
        if (client.player == null || client.world == null) return;

        BlockPos looked = getLookedContainerPos(client);
        if (looked == null) {
            send(client, "litematica_container_filler.message.target_invalid");
            return;
        }

        if (isWorking()) {
            continuousTriggerSuppressedUntilRelease = Configs.ENABLE_TOOL_HOLD_REPEAT.getBooleanValue();
            reset(client, true, false);
            send(client, "litematica_container_filler.message.tool_cancelled");
            return;
        }

        Identifier lookedBlockId = Registries.BLOCK.getId(client.world.getBlockState(looked).getBlock());
        boolean updateTemplate = syncTemplate.isEmpty() || (!continuous && (looked.equals(syncTemplatePos) || !lookedBlockId.equals(syncTemplateBlockId)));
        if (continuous && !syncTemplate.isEmpty()) {
            if (looked.equals(syncTemplatePos) || (syncTemplateBlockId != null && !lookedBlockId.equals(syncTemplateBlockId))) {
                return;
            }
            updateTemplate = false;
        }
        mode = ContainerToolMode.COPY;
        currentPos = looked.toImmutable();
        openedByTool = false;
        uiWaitTicks = 0;
        currentOperationContinuous = continuous;

        if (updateTemplate) {
            phase = Phase.OPENING_TEMPLATE;
            if (!continuous) send(client, "litematica_container_filler.message.tool_sync_template_started");
        } else {
            phase = Phase.OPENING_TARGET;
            if (!continuous) send(client, "litematica_container_filler.message.tool_sync_started");
        }
    }

    public void tick(MinecraftClient client) {
        if (client.player == null || client.world == null) {
            reset(client, false, false);
            resetContinuousTriggerState();
            return;
        }

        if (!Configs.ENABLE_MOD.getBooleanValue()) {
            reset(client, true, true);
            resetContinuousTriggerState();
            return;
        }

        if (BatchController.get().active()) {
            resetContinuousTriggerState();
            if (phase == Phase.IDLE) return;
        } else {
            tickContinuousToolTrigger(client);
        }
        if (continuousSameTargetCooldownTicks > 0) {
            continuousSameTargetCooldownTicks--;
        }

        if (phase == Phase.IDLE) {
            ClickPacketRateLimiter.setOperationActive(AutoFillerStateMachine.getInstance().isWorking());
            if (!ClickPacketRateLimiter.hasPendingPackets()) {
                tryStartContinuousTool(client);
            }
            return;
        }
        ClickPacketRateLimiter.setOperationActive(true);
        if (ClickPacketRateLimiter.hasPendingPackets()) return;

        ScreenHandler handler = client.player.currentScreenHandler;
        boolean inContainer = !(handler instanceof PlayerScreenHandler);

        switch (phase) {
            case OPENING_TEMPLATE -> {
                if (!inContainer) {
                    openOrTimeout(client, currentPos);
                    return;
                }

                syncTemplate.clear();
                syncTemplate.putAll(readContainerSlots(handler, client));
                syncTemplatePos = currentPos;
                syncTemplateBlockId = Registries.BLOCK.getId(client.world.getBlockState(currentPos).getBlock());
                RealContainerCache.updateFromHandler(client, handler);
                closeHandledScreen(client);
                send(client, "litematica_container_filler.message.tool_sync_template_saved");
                reset(client, false, true);
            }
            case OPENING_TARGET -> {
                if (!inContainer) {
                    openOrTimeout(client, currentPos);
                    return;
                }

                phase = Phase.PROCESSING;
            }
            case PROCESSING -> {
                if (!inContainer) {
                    finish(client);
                    return;
                }

                boolean completed = false;
                switch (mode) {
                    case CLEAR -> completed = clearContainer(client, handler);
                    case FILL_FULL -> completed = fillContainerFull(client, handler);
                    case COPY -> completed = syncIntoContainer(client, handler);
                    case COLLECT_MATERIALS -> completed = collectMaterialListItems(client, handler);
                    case PACK -> {
                        if (packContainerBatch(client, handler)) {
                            return;
                        }
                        completed = true;
                    }
                }

                if (!completed) {
                    if (mode == ContainerToolMode.COPY && phase != Phase.PROCESSING) {
                        return;
                    }
                    RealContainerCache.updateFromHandler(client, handler);
                    closeHandledScreen(client);
                    reset(client, false, true);
                    return;
                }

                RealContainerCache.updateFromHandler(client, handler);
                if (mode != ContainerToolMode.COLLECT_MATERIALS || Configs.COLLECT_MATERIAL_LIST_ITEMS_CLOSE_GUI.getBooleanValue()) {
                    closeHandledScreen(client);
                }
                finish(client);
            }
            case WAITING_SYNC_TAKEITOUT -> {
                if (inContainer) {
                    closeHandledScreen(client);
                    return;
                }

                TakeItOutRequest request = syncPendingTakeItOutRequest;
                if (!syncTakeItOutRequestSent) {
                    if (request.canSend(client) && TakeItOutCompat.requestStack(request.innerSlot(), request.shulkerSlot())) {
                        syncTakeItOutRequestSent = true;
                        return;
                    }
                    syncTakeItOutBlocked = true;
                } else if (countItemInPlayerInv(client, request.requestedStack()) <= request.countBefore()) {
                    if (++syncTakeItOutWaitTicks < ShulkerStackUtils.REQUEST_TIMEOUT_TICKS) return;
                    syncTakeItOutBlocked = true;
                }
                syncPendingTakeItOutRequest = null;
                syncTakeItOutRequestSent = false;
                syncTakeItOutWaitTicks = 0;
                openedByTool = false;
                phase = Phase.OPENING_TARGET;
            }
            case OPENING_SYNC_SHULKER -> {
                if (!openedByTool) {
                    if (inContainer) {
                        closeHandledScreen(client);
                        if (++uiWaitTicks > 20) {
                            fail(client, "litematica_container_filler.message.container_timeout");
                        }
                        return;
                    }
                    openSyncShulkerOrTimeout(client);
                    return;
                }

                if (!inContainer) {
                    if (++uiWaitTicks > 20) {
                        fail(client, "litematica_container_filler.message.tool_missing_items_for_sync");
                    }
                    return;
                }

                phase = Phase.EXTRACTING_SYNC_SHULKER;
            }
            case EXTRACTING_SYNC_SHULKER -> {
                if (!inContainer) {
                    fail(client, "litematica_container_filler.message.tool_missing_items_for_sync");
                    return;
                }

                if (!extractSyncItemsFromShulker(client, handler)) {
                    syncFailedShulkerSlots.add(syncSourceShulkerSlot);
                    syncFailedShulkerSlots.add(syncActiveShulkerSlot);
                }
                closeHandledScreen(client);
                openedByTool = false;
                syncActiveShulkerSlot = -1;
                syncSourceShulkerSlot = -1;
                uiWaitTicks = 0;
                phase = syncNeededToFetch.isEmpty() ? Phase.OPENING_TARGET : Phase.OPENING_SYNC_SHULKER;
            }
            case OPENING_PACK_SHULKER -> {
                if (!openedByTool) {
                    if (inContainer) {
                        closeHandledScreen(client);
                        if (++uiWaitTicks > 20) {
                            failPackingSupport(client);
                        }
                        return;
                    }
                    openPackingShulkerOrTimeout(client);
                    return;
                }

                if (!inContainer) {
                    if (++uiWaitTicks > 20) {
                        failPackingSupport(client);
                    }
                    return;
                }

                if (inContainer) {
                    phase = Phase.PACKING_SHULKER;
                }
            }
            case PACKING_SHULKER -> {
                if (!inContainer) {
                    fail(client, "litematica_container_filler.message.tool_pack_no_shulker_support");
                    return;
                }

                stashPackedStackIntoShulker(client, handler);
                RealContainerCache.remove(currentPos);
                closeHandledScreen(client);
                openedByTool = false;
                uiWaitTicks = 0;
                phase = Phase.OPENING_TARGET;
            }
            case IDLE -> {
            }
        }
    }

    private void startSingleTarget(MinecraftClient client, ContainerToolMode toolMode, boolean continuous) {
        if (client.player == null || client.world == null) return;

        if (!toolMode.isAvailable()) {
            Configs.CONTAINER_TOOL_MODE.setOptionListValue(ContainerToolMode.CLEAR);
            Configs.TOOL_ENABLED.setBooleanValue(false);
            send(client, "litematica_container_filler.message.tool_pack_no_shulker_support");
            return;
        }

        if (isWorking()) {
            continuousTriggerSuppressedUntilRelease = Configs.ENABLE_TOOL_HOLD_REPEAT.getBooleanValue();
            reset(client, true, false);
            send(client, "litematica_container_filler.message.tool_cancelled");
            return;
        }

        if (AutoFillerStateMachine.getInstance().isWorking()) {
            AutoFillerStateMachine.getInstance().emergencyStop(client);
            Configs.WORKING_STATE.setBooleanValue(false);
        }

        BlockPos looked = getLookedContainerPos(client);
        if (looked == null) {
            send(client, "litematica_container_filler.message.target_invalid");
            return;
        }

        mode = toolMode;
        currentPos = looked.toImmutable();
        openedByTool = false;
        uiWaitTicks = 0;
        currentOperationContinuous = continuous;
        phase = Phase.OPENING_TARGET;
        if (!continuous) {
            send(client, switch (toolMode) {
                case CLEAR -> "litematica_container_filler.message.tool_clear_started";
                case FILL_FULL -> "litematica_container_filler.message.tool_fill_full_started";
                case PACK -> "litematica_container_filler.message.tool_pack_started";
                case COLLECT_MATERIALS -> "litematica_container_filler.message.tool_collect_materials_started";
                case COPY -> "litematica_container_filler.message.tool_sync_started";
            });
        }
    }

    private void tickContinuousToolTrigger(MinecraftClient client) {
        if (!Configs.ENABLE_TOOL_HOLD_REPEAT.getBooleanValue()) {
            resetContinuousTriggerState();
            return;
        }

        boolean held = Hotkeys.TOOL_TRIGGER.getKeybind().isKeybindHeld();
        if (!held) {
            resetContinuousTriggerState();
            return;
        }

        if (!triggerKeyHeldLastTick) {
            triggerKeyHeldTicks = 1;
            continuousTriggerReady = false;
        } else if (triggerKeyHeldTicks < Integer.MAX_VALUE) {
            triggerKeyHeldTicks++;
        }

        if (triggerKeyHeldTicks >= CONTINUOUS_TRIGGER_HOLD_THRESHOLD_TICKS && !continuousTriggerSuppressedUntilRelease) {
            continuousTriggerReady = true;
        }
        triggerKeyHeldLastTick = true;
    }

    private void resetContinuousTriggerState() {
        triggerKeyHeldLastTick = false;
        triggerKeyHeldTicks = 0;
        continuousTriggerReady = false;
        continuousTriggerSuppressedUntilRelease = false;
    }

    private void tryStartContinuousTool(MinecraftClient client) {
        if (!continuousTriggerReady || continuousTriggerSuppressedUntilRelease || !isToolEnabled()) return;

        ContainerToolMode toolMode = getActiveMode();
        if ((toolMode == ContainerToolMode.PACK || toolMode == ContainerToolMode.COLLECT_MATERIALS) || !toolMode.isAvailable()) return;

        BlockPos looked = getLookedContainerPos(client);
        if (looked == null) return;
        if (continuousSameTargetCooldownTicks > 0 && toolMode == continuousLastMode && looked.equals(continuousLastTarget)) {
            return;
        }

        if (toolMode == ContainerToolMode.COPY) {
            triggerSync(client, true);
        } else {
            startSingleTarget(client, toolMode, true);
        }
    }

    private BlockPos getLookedContainerPos(MinecraftClient client) {
        if (!(client.crosshairTarget instanceof BlockHitResult hit) || client.crosshairTarget.getType() != HitResult.Type.BLOCK) {
            return null;
        }

        BlockPos pos = hit.getBlockPos();
        BlockState state = client.world.getBlockState(pos);
        if (state == null || state.isAir() || !state.hasBlockEntity() || !ContainerBlockFilter.isAllowedForTools(state, client.world, pos)) {
            return null;
        }

        return pos;
    }

    private void openOrTimeout(MinecraftClient client, BlockPos pos) {
        if (!openedByTool) {
            openContainer(client, pos);
            openedByTool = true;
        } else if (++uiWaitTicks > 20) {
            fail(client, "litematica_container_filler.message.container_timeout");
        }
    }

    private void openContainer(MinecraftClient client, BlockPos pos) {
        uiWaitTicks = 0;
        BlockHitResult hit = InteractionTargeting.createBlockHitResult(client, pos);
        client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hit);
    }

    private boolean clearContainer(MinecraftClient client, ScreenHandler handler) {
        return clearContainer(client, handler, getClearOutputMode());
    }

    void packOpened(BlockPos pos) {
        mode = ContainerToolMode.PACK;
        currentPos = pos;
        currentOperationContinuous = false;
        openedByTool = true;
        uiWaitTicks = 0;
        phase = Phase.PROCESSING;
    }

    boolean clearContainer(MinecraftClient client, ScreenHandler handler, ContainerClearOutputMode outputMode) {
        boolean toInventory = outputMode == ContainerClearOutputMode.INVENTORY;
        boolean inventoryThenDrop = outputMode == ContainerClearOutputMode.INVENTORY_THEN_DROP;
        if (toInventory && !canAbsorbContainerIntoPlayerInventory(client, handler)) {
            send(client, "litematica_container_filler.message.tool_clear_inventory_full");
            return false;
        }

        for (Slot slot : getContainerSlots(handler, client)) {
            if (!slot.hasStack() || !slot.canTakeItems(client.player)) continue;
            if (toInventory || inventoryThenDrop) {
                client.interactionManager.clickSlot(handler.syncId, slot.id, 0, SlotActionType.QUICK_MOVE, client.player);
            }
            if (!toInventory && slot.hasStack()) {
                client.interactionManager.clickSlot(handler.syncId, slot.id, 1, SlotActionType.THROW, client.player);
            }
        }
        return true;
    }

    private boolean fillContainerFull(MinecraftClient client, ScreenHandler handler) {
        List<Slot> containerSlots = getContainerSlots(handler, client);
        Slot best = findMostCommonPlayerSlot(handler, client, containerSlots);
        if (best == null) {
            send(client, "litematica_container_filler.message.tool_no_fill_item");
            return false;
        }

        boolean changed = false;
        ItemStack target = best.getStack().copy();
        for (Slot slot : containerSlots) {
            if (!canReceive(slot, target)) continue;
            int src = findPlayerSlotWithItem(handler, client, target);
            if (src < 0) break;
            client.interactionManager.clickSlot(handler.syncId, src, 0, SlotActionType.QUICK_MOVE, client.player);
            changed = true;
        }
        return changed;
    }

    private boolean collectMaterialListItems(MinecraftClient client, ScreenHandler handler) {
        if (!handler.getCursorStack().isEmpty()) {
            send(client, "litematica_container_filler.message.cursor_stuck");
            return false;
        }

        List<MaterialListEntry> missingEntries = FillMaterialCalculator.getCurrentMissingMaterialsForCollection();
        if (missingEntries.isEmpty()) {
            send(client, "litematica_container_filler.message.tool_collect_no_material_list");
            return false;
        }

        List<Slot> containerSlots = getContainerSlots(handler, client);
        boolean changed = false;
        int totalTaken = 0;
        int multiplier = FillMaterialCalculator.getCurrentMaterialListMultiplier();

        for (MaterialListEntry entry : missingEntries) {
            if (entry == null || entry.getStack().isEmpty()) continue;

            ItemStack target = entry.getStack();
            int missing = Math.max(0, entry.getCountMissing() * multiplier - entry.getCountAvailable());
            if (missing <= 0) continue;

            for (Slot slot : containerSlots) {
                if (missing <= 0) break;
                if (!slot.hasStack() || !slot.canTakeItems(client.player)) continue;
                ItemStack stack = slot.getStack();
                if (!ItemMatcher.isSameItem(stack, target)) continue;

                int available = stack.getCount();
                if (Configs.COLLECT_MATERIAL_LIST_ITEMS_RETAIN.getBooleanValue()) {
                    available -= Configs.COLLECT_MATERIAL_LIST_ITEMS_RETAIN_AMOUNT.getIntegerValue();
                }
                int toMove = Math.min(missing, Math.max(0, available));
                if (toMove <= 0) continue;

                int moved = moveFromContainerToPlayer(client, handler, slot, target, toMove);
                if (moved <= 0) {
                    break;
                }

                missing -= moved;
                totalTaken += moved;
                changed = true;
            }
        }

        if (changed) {
            send(client, "litematica_container_filler.message.tool_collect_materials_done", totalTaken);
        } else {
            send(client, "litematica_container_filler.message.tool_collect_materials_none");
        }

        return true;
    }

    private boolean syncIntoContainer(MinecraftClient client, ScreenHandler handler) {
        if (syncTemplate.isEmpty()) {
            send(client, "litematica_container_filler.message.tool_sync_no_template");
            return false;
        }
        if (!handler.getCursorStack().isEmpty()) {
            send(client, "litematica_container_filler.message.cursor_stuck");
            return false;
        }

        List<Slot> containerSlots = getContainerSlots(handler, client);
        List<ItemStack> neededToFetch = computeNeededItemsForSync(client, handler, containerSlots);
        if (!neededToFetch.isEmpty()) {
            if (prepareSyncShulkerExtraction(client, handler, neededToFetch)) {
                return false;
            }
            send(client, "litematica_container_filler.message.tool_missing_items_for_sync");
            return false;
        }

        boolean changed = false;
        for (Slot slot : containerSlots) {
            ItemStack target = syncTemplate.getOrDefault(slot.getIndex(), ItemStack.EMPTY);
            ItemStack current = slot.getStack();
            if (target.isEmpty()) {
                if (!current.isEmpty() && slot.canTakeItems(client.player)) {
                    client.interactionManager.clickSlot(handler.syncId, slot.id, 1, SlotActionType.THROW, client.player);
                    changed = true;
                }
                continue;
            }

            if (!current.isEmpty() && (!ItemMatcher.isSameItem(current, target) || current.getCount() > target.getCount())) {
                client.interactionManager.clickSlot(handler.syncId, slot.id, 1, SlotActionType.THROW, client.player);
                changed = true;
                continue;
            }

            int currentCount = current.isEmpty() ? 0 : current.getCount();
            while (currentCount < target.getCount()) {
                int src = findPlayerSlotWithItem(handler, client, target);
                if (src < 0 || !canReceive(slot, target)) break;
                client.interactionManager.clickSlot(handler.syncId, src, 0, SlotActionType.PICKUP, client.player);
                int amount = Math.min(target.getCount() - currentCount, handler.getCursorStack().getCount());
                for (int i = 0; i < amount; i++) {
                    client.interactionManager.clickSlot(handler.syncId, slot.id, 1, SlotActionType.PICKUP, client.player);
                }
                client.interactionManager.clickSlot(handler.syncId, src, 0, SlotActionType.PICKUP, client.player);

                // Count what actually landed: a slot can refuse items, and no progress would otherwise loop forever.
                ItemStack placed = slot.getStack();
                int newCount = ItemMatcher.isSameItem(placed, target) ? placed.getCount() : 0;
                if (newCount <= currentCount) break;
                currentCount = newCount;
                changed = true;
            }
        }

        if (!changed) {
            send(client, "litematica_container_filler.message.tool_sync_already_matched");
        }
        return true;
    }

    private boolean prepareSyncShulkerExtraction(MinecraftClient client, ScreenHandler handler, List<ItemStack> neededToFetch) {
        if (!Configs.ENABLE_SYNC_TOOL_QS_EXTRACTION.getBooleanValue()) return false;
        if (!handler.getCursorStack().isEmpty()) {
            send(client, "litematica_container_filler.message.cursor_stuck");
            return false;
        }
        Extraction next = ShulkerStackUtils.findExtraction(client, neededToFetch,
                !syncTakeItOutBlocked && TakeItOutCompat.canRequestStack(), canOpenShulkerUi(),
                syncFailedShulkerSlots, Set.of());
        if (next == null) return false;

        syncNeededToFetch.clear();
        if (next.usesTakeItOut()) {
            int slot = ShulkerStackUtils.isolateSingleShulker(client, next.shulkerSlot(), Set.of());
            if (slot < 0) return false;
            syncPendingTakeItOutRequest = new TakeItOutRequest(slot, next.innerSlot(), next.stack(),
                    countItemInPlayerInv(client, next.stack()));
            phase = Phase.WAITING_SYNC_TAKEITOUT;
        } else {
            syncNeededToFetch.addAll(neededToFetch);
            syncSourceShulkerSlot = next.shulkerSlot();
            phase = Phase.OPENING_SYNC_SHULKER;
        }
        RealContainerCache.updateFromHandler(client, handler);
        closeHandledScreen(client);
        openedByTool = false;
        uiWaitTicks = 0;
        send(client, "litematica_container_filler.message.tool_sync_fetching_shulker");
        return true;
    }

    private boolean packContainerBatch(MinecraftClient client, ScreenHandler handler) {
        if (!ContainerToolMode.isPackingAvailable()) {
            Configs.CONTAINER_TOOL_MODE.setOptionListValue(ContainerToolMode.CLEAR);
            Configs.TOOL_ENABLED.setBooleanValue(false);
            fail(client, "litematica_container_filler.message.tool_pack_no_shulker_support");
            return true;
        }

        if (!handler.getCursorStack().isEmpty()) {
            fail(client, "litematica_container_filler.message.cursor_stuck");
            return true;
        }

        List<Slot> containerSlots = getContainerSlots(handler, client);
        Slot source = findNextPackSource(client, containerSlots);

        if (source == null) {
            RealContainerCache.updateFromHandler(client, handler);
            closeHandledScreen(client);
            finish(client);
            return true;
        }

        ItemStack sourceStack = source.getStack().copy();
        packingShulkerSlot = findPackingShulker(client, sourceStack, -1, sourceStack.getCount());
        if (packingShulkerSlot < 0) {
            fail(client, "litematica_container_filler.message.tool_pack_no_shulker");
            return true;
        }

        packingCapacity = getShulkerCapacityForItem(client.player.getInventory().getStack(packingShulkerSlot), sourceStack);
        if (!isolateStackedPackingShulker(client)) {
            fail(client, "litematica_container_filler.message.tool_pack_no_inventory_space");
            return true;
        }

        packingStack = sourceStack;
        packingCountBefore = countItemInPlayerInv(client, sourceStack);
        packingMovedCount = 0;
        packingBufferSlots.clear();

        List<Integer> emptyPlayerSlots = findEmptyPlayerSlots(client, packingShulkerSlot);
        if (emptyPlayerSlots.isEmpty()) {
            fail(client, "litematica_container_filler.message.tool_pack_no_inventory_space");
            return true;
        }

        int emptySlotCursor = 0;
        for (Slot slot : containerSlots) {
            if (emptySlotCursor >= emptyPlayerSlots.size()) break;
            if (packingMovedCount >= packingCapacity) break;
            if (!slot.hasStack() || !slot.canTakeItems(client.player)) continue;
            if (!ItemMatcher.isSameItem(slot.getStack(), sourceStack)) continue;
            if (slot.getStack().getCount() > packingCapacity - packingMovedCount) continue;

            int playerSlot = emptyPlayerSlots.get(emptySlotCursor++);
            int uiPlayerSlot = getPlayerInventoryMenuSlot(handler, client, playerSlot);
            if (uiPlayerSlot < 0) continue;

            ItemStack moving = slot.getStack().copy();
            client.interactionManager.clickSlot(handler.syncId, slot.id, 0, SlotActionType.PICKUP, client.player);
            client.interactionManager.clickSlot(handler.syncId, uiPlayerSlot, 0, SlotActionType.PICKUP, client.player);
            if (!handler.getCursorStack().isEmpty()) {
                client.interactionManager.clickSlot(handler.syncId, slot.id, 0, SlotActionType.PICKUP, client.player);
                fail(client, "litematica_container_filler.message.cursor_stuck");
                return true;
            }
            packingMovedCount += moving.getCount();
            packingBufferSlots.add(playerSlot);
        }

        RealContainerCache.updateFromHandler(client, handler);
        closeHandledScreen(client);

        if (packingMovedCount <= 0) {
            fail(client, "litematica_container_filler.message.tool_pack_no_inventory_space");
            return true;
        }

        openedByTool = false;
        uiWaitTicks = 0;
        phase = Phase.OPENING_PACK_SHULKER;
        return true;
    }

    private void openPackingShulkerOrTimeout(MinecraftClient client) {
        if (!openedByTool) {
            openedByTool = true;
            uiWaitTicks = 0;
            if (getQuickShulkerOpenMode() == QuickShulkerOpenMode.SIMULATE_CLICK) {
                directRightClickPlayerSlot(client, packingShulkerSlot);
            } else if (!shulkerExtractor.requestOpenShulker(packingShulkerSlot)) {
                failPackingSupport(client);
            }
        } else if (++uiWaitTicks > 20) {
            failPackingSupport(client);
        }
    }

    private void openSyncShulkerOrTimeout(MinecraftClient client) {
        if (syncSourceShulkerSlot < 0) {
            Extraction next = ShulkerStackUtils.findExtraction(client, syncNeededToFetch,
                    false, canOpenShulkerUi(), syncFailedShulkerSlots, Set.of());
            if (next == null) {
                fail(client, "litematica_container_filler.message.tool_missing_items_for_sync");
                return;
            }
            syncSourceShulkerSlot = next.shulkerSlot();
        }
        if (syncActiveShulkerSlot < 0) {
            syncActiveShulkerSlot = ShulkerStackUtils.isolateSingleShulker(client, syncSourceShulkerSlot, Set.of());
            if (syncActiveShulkerSlot < 0) {
                fail(client, "litematica_container_filler.message.inventory_full_cannot_extract");
                return;
            }
            if (ClickPacketRateLimiter.hasPendingPackets()) return;
        }
        ItemStack box = client.player.getInventory().getStack(syncActiveShulkerSlot);
        if (!isShulkerBox(box) || box.getCount() != 1) {
            fail(client, "litematica_container_filler.message.tool_missing_items_for_sync");
            return;
        }
        openedByTool = true;
        uiWaitTicks = 0;
        if (getQuickShulkerOpenMode() == QuickShulkerOpenMode.SIMULATE_CLICK) {
            directRightClickPlayerSlot(client, syncActiveShulkerSlot);
        } else if (!shulkerExtractor.requestOpenShulker(syncActiveShulkerSlot)) {
            fail(client, "litematica_container_filler.message.tool_missing_items_for_sync");
        }
    }

    private boolean extractSyncItemsFromShulker(MinecraftClient client, ScreenHandler handler) {
        boolean extracted = false;

        Map<StrictItemStackKey, Integer> missing = new LinkedHashMap<>();
        Map<StrictItemStackKey, ItemStack> prototypes = new LinkedHashMap<>();
        Set<Integer> usedEmptyUiSlots = new LinkedHashSet<>();
        int remainingEmptySlots = countEmptyPlayerSlots(client);
        Map<StrictItemStackKey, Integer> partialSpaces = getPlayerPartialSpaces(client);

        for (ItemStack stack : syncNeededToFetch) {
            addCount(missing, prototypes, stack, stack.getCount());
        }

        for (Slot slot : getContainerSlots(handler, client)) {
            ItemStack slotStack = slot.getStack();
            if (slotStack.isEmpty()) continue;

            StrictItemStackKey key = new StrictItemStackKey(slotStack);
            int remaining = missing.getOrDefault(key, 0);
            if (remaining <= 0) continue;

            int partialSpace = partialSpaces.getOrDefault(key, 0);
            if (remainingEmptySlots <= 0 && partialSpace <= 0) continue;

            int amountAvailable = slotStack.getCount();
            int amountToTake = Math.min(remaining, amountAvailable);
            if (remainingEmptySlots <= 0) {
                amountToTake = Math.min(amountToTake, partialSpace);
            }
            if (amountToTake <= 0) continue;

            if (amountToTake == amountAvailable) {
                client.interactionManager.clickSlot(handler.syncId, slot.id, 0, SlotActionType.QUICK_MOVE, client.player);
            } else {
                int emptyUiSlot = findEmptyPlayerUiSlot(handler, client, usedEmptyUiSlots);
                if (emptyUiSlot >= 0) {
                    usedEmptyUiSlots.add(emptyUiSlot);
                    client.interactionManager.clickSlot(handler.syncId, slot.id, 0, SlotActionType.PICKUP, client.player);
                    for (int i = 0; i < amountToTake; i++) {
                        client.interactionManager.clickSlot(handler.syncId, emptyUiSlot, 1, SlotActionType.PICKUP, client.player);
                    }
                    client.interactionManager.clickSlot(handler.syncId, slot.id, 0, SlotActionType.PICKUP, client.player);
                } else {
                    client.interactionManager.clickSlot(handler.syncId, slot.id, 0, SlotActionType.QUICK_MOVE, client.player);
                }
            }

            int moved = amountAvailable - slot.getStack().getCount();
            if (moved <= 0) continue;
            extracted = true;
            missing.put(key, Math.max(0, remaining - moved));
            remainingEmptySlots = countEmptyPlayerSlots(client);
            partialSpaces = getPlayerPartialSpaces(client);
        }

        syncNeededToFetch.clear();
        for (Map.Entry<StrictItemStackKey, Integer> entry : missing.entrySet()) {
            int count = entry.getValue();
            if (count <= 0) continue;
            ItemStack stack = prototypes.get(entry.getKey()).copy();
            stack.setCount(count);
            syncNeededToFetch.add(stack);
        }
        return extracted;
    }

    private void stashPackedStackIntoShulker(MinecraftClient client, ScreenHandler handler) {
        int moved = 0;
        for (Slot slot : handler.slots) {
            if (slot.inventory != client.player.getInventory()) continue;
            if (!packingBufferSlots.contains(slot.getIndex())) continue;
            if (!ItemMatcher.isSameItem(slot.getStack(), packingStack)) continue;
            int before = slot.getStack().getCount();
            client.interactionManager.clickSlot(handler.syncId, slot.id, 0, SlotActionType.QUICK_MOVE, client.player);
            moved += before - slot.getStack().getCount();
        }

        if (moved < packingMovedCount) BatchController.get().packingIncomplete();
        if (moved == 0 && countItemInPlayerInv(client, packingStack) >= packingCountBefore + packingMovedCount) {
            send(client, "litematica_container_filler.message.tool_pack_no_matching_stack");
        }
    }

    private Slot findNextPackSource(MinecraftClient client, List<Slot> containerSlots) {
        Slot fallback = null;
        for (Slot slot : containerSlots) {
            if (!slot.hasStack()) continue;
            if (!slot.canTakeItems(client.player)) continue;
            if (packingLastTargetSlot >= 0 && slot.getIndex() <= packingLastTargetSlot) continue;
            if (fallback == null || slot.getIndex() < fallback.getIndex()) {
                fallback = slot;
            }
        }

        if (fallback != null) {
            packingLastTargetSlot = fallback.getIndex();
            return fallback;
        }

        packingLastTargetSlot = -1;
        for (Slot slot : containerSlots) {
            if (slot.hasStack() && slot.canTakeItems(client.player)) {
                packingLastTargetSlot = slot.getIndex();
                return slot;
            }
        }
        return null;
    }

    private List<ItemStack> computeNeededItemsForSync(MinecraftClient client, ScreenHandler handler, List<Slot> containerSlots) {
        Map<StrictItemStackKey, Integer> available = getAvailableInventoryItems(client);
        Map<StrictItemStackKey, Integer> needed = new LinkedHashMap<>();
        Map<StrictItemStackKey, ItemStack> prototypes = new LinkedHashMap<>();

        for (Slot slot : containerSlots) {
            ItemStack target = syncTemplate.getOrDefault(slot.getIndex(), ItemStack.EMPTY);
            ItemStack current = slot.getStack();
            if (target.isEmpty()) continue;
            int currentCount = ItemMatcher.isSameItem(current, target) ? Math.min(current.getCount(), target.getCount()) : 0;
            int missing = target.getCount() - currentCount;
            if (missing > 0) {
                addCount(needed, prototypes, target, missing);
            }
        }

        List<ItemStack> result = new ArrayList<>();
        for (Map.Entry<StrictItemStackKey, Integer> entry : needed.entrySet()) {
            int missing = entry.getValue() - available.getOrDefault(entry.getKey(), 0);
            if (missing > 0) {
                ItemStack stack = prototypes.get(entry.getKey()).copy();
                stack.setCount(missing);
                result.add(stack);
            }
        }
        return result;
    }

    private Map<StrictItemStackKey, Integer> getAvailableInventoryItems(MinecraftClient client) {
        Map<StrictItemStackKey, Integer> available = new HashMap<>();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = client.player.getInventory().getStack(i);
            if (!stack.isEmpty()) {
                addCount(available, stack, stack.getCount());
            }
        }
        return available;
    }

    private void addCount(Map<StrictItemStackKey, Integer> map, ItemStack stack, int count) {
        StrictItemStackKey key = new StrictItemStackKey(stack);
        map.put(key, map.getOrDefault(key, 0) + count);
    }

    private void addCount(Map<StrictItemStackKey, Integer> counts, Map<StrictItemStackKey, ItemStack> prototypes, ItemStack stack, int count) {
        StrictItemStackKey key = new StrictItemStackKey(stack);
        counts.put(key, counts.getOrDefault(key, 0) + count);
        prototypes.putIfAbsent(key, stack.copy());
    }

    Map<Integer, ItemStack> readContainerSlots(ScreenHandler handler, MinecraftClient client) {
        Map<Integer, ItemStack> items = new LinkedHashMap<>();
        for (Slot slot : getContainerSlots(handler, client)) {
            if (!slot.getStack().isEmpty()) {
                items.put(slot.getIndex(), slot.getStack().copy());
            }
        }
        return items;
    }

    List<Slot> getContainerSlots(ScreenHandler handler, MinecraftClient client) {
        List<Slot> slots = new ArrayList<>();
        for (Slot slot : handler.slots) {
            if (slot.inventory == null || slot.inventory == client.player.getInventory()) continue;
            if (!slot.isEnabled()) continue;
            slots.add(slot);
        }
        return slots;
    }

    private Slot findMostCommonPlayerSlot(ScreenHandler handler, MinecraftClient client, List<Slot> containerSlots) {
        Map<StrictItemStackKey, Integer> counts = new HashMap<>();
        Map<StrictItemStackKey, Slot> firstSlot = new HashMap<>();

        for (Slot slot : handler.slots) {
            if (slot.inventory != client.player.getInventory() || !slot.hasStack()) continue;
            ItemStack stack = slot.getStack();
            if (!canAnyContainerSlotReceive(containerSlots, stack)) continue;
            StrictItemStackKey key = new StrictItemStackKey(stack);
            counts.put(key, counts.getOrDefault(key, 0) + 1);
            firstSlot.putIfAbsent(key, slot);
        }

        StrictItemStackKey best = null;
        int bestCount = Math.max(0, Configs.TOOL_FILL_FULL_THRESHOLD.getIntegerValue() - 1);
        boolean tied = false;
        for (Map.Entry<StrictItemStackKey, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > bestCount) {
                best = entry.getKey();
                bestCount = entry.getValue();
                tied = false;
            } else if (entry.getValue() == bestCount) {
                tied = true;
            }
        }

        return best == null || tied ? null : firstSlot.get(best);
    }

    private int moveFromContainerToPlayer(MinecraftClient client, ScreenHandler handler, Slot sourceSlot, ItemStack target, int amount) {
        if (amount <= 0 || sourceSlot == null || !sourceSlot.hasStack()) return 0;

        int before = countItemInPlayerInv(client, target);
        if (amount >= sourceSlot.getStack().getCount()) {
            client.interactionManager.clickSlot(handler.syncId, sourceSlot.id, 0, SlotActionType.QUICK_MOVE, client.player);
            return Math.max(0, countItemInPlayerInv(client, target) - before);
        }

        int remaining = amount;
        client.interactionManager.clickSlot(handler.syncId, sourceSlot.id, 0, SlotActionType.PICKUP, client.player);
        if (handler.getCursorStack().isEmpty()) {
            return 0;
        }

        for (Slot playerSlot : getPlayerSlotsReverse(handler, client)) {
            if (remaining <= 0) break;
            ItemStack stack = playerSlot.getStack();
            int clickAmount;
            if (!stack.isEmpty() && ItemMatcher.isSameItem(stack, target)) {
                clickAmount = Math.min(Math.max(0, stack.getMaxCount() - stack.getCount()), remaining);
            } else if (stack.isEmpty()) {
                clickAmount = Math.min(target.getMaxCount(), remaining);
            } else {
                continue;
            }

            for (int i = 0; i < clickAmount && !handler.getCursorStack().isEmpty(); i++) {
                client.interactionManager.clickSlot(handler.syncId, playerSlot.id, 1, SlotActionType.PICKUP, client.player);
                remaining--;
            }
        }

        client.interactionManager.clickSlot(handler.syncId, sourceSlot.id, 0, SlotActionType.PICKUP, client.player);
        return Math.max(0, countItemInPlayerInv(client, target) - before);
    }

    private List<Slot> getPlayerSlotsReverse(ScreenHandler handler, MinecraftClient client) {
        List<Slot> slots = new ArrayList<>();
        for (Slot slot : handler.slots) {
            if (slot.inventory == client.player.getInventory()) {
                slots.add(slot);
            }
        }
        java.util.Collections.reverse(slots);
        return slots;
    }

    private boolean canAnyContainerSlotReceive(List<Slot> slots, ItemStack stack) {
        for (Slot slot : slots) {
            if (canReceive(slot, stack)) return true;
        }
        return false;
    }

    private int findPlayerSlotWithItem(ScreenHandler handler, MinecraftClient client, ItemStack target) {
        for (Slot slot : handler.slots) {
            if (slot.inventory == client.player.getInventory() && ItemMatcher.isSameItem(slot.getStack(), target)) {
                return slot.id;
            }
        }
        return -1;
    }

    private List<Integer> findEmptyPlayerSlots(MinecraftClient client, int excludedPlayerSlot) {
        List<Integer> slots = new ArrayList<>();
        for (int i = 9; i < 36; i++) {
            if (i == excludedPlayerSlot) continue;
            if (client.player.getInventory().getStack(i).isEmpty()) slots.add(i);
        }
        for (int i = 0; i < 9; i++) {
            if (i == excludedPlayerSlot) continue;
            if (client.player.getInventory().getStack(i).isEmpty()) slots.add(i);
        }
        return slots;
    }

    private int getPlayerInventoryMenuSlot(ScreenHandler handler, MinecraftClient client, int playerSlot) {
        for (Slot slot : handler.slots) {
            if (slot.inventory == client.player.getInventory() && slot.getIndex() == playerSlot) {
                return slot.id;
            }
        }
        return playerSlot < 9 ? playerSlot + 36 : playerSlot;
    }

    private int countItemInPlayerInv(MinecraftClient client, ItemStack target) {
        int count = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = client.player.getInventory().getStack(i);
            if (ItemMatcher.isSameItem(stack, target)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    private int countEmptyPlayerSlots(MinecraftClient client) {
        int count = 0;
        for (int i = 0; i < 36; i++) {
            if (client.player.getInventory().getStack(i).isEmpty()) {
                count++;
            }
        }
        return count;
    }

    private Map<StrictItemStackKey, Integer> getPlayerPartialSpaces(MinecraftClient client) {
        Map<StrictItemStackKey, Integer> spaces = new HashMap<>();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = client.player.getInventory().getStack(i);
            if (!stack.isEmpty()) {
                StrictItemStackKey key = new StrictItemStackKey(stack);
                spaces.put(key, spaces.getOrDefault(key, 0) + Math.max(0, stack.getMaxCount() - stack.getCount()));
            }
        }
        return spaces;
    }

    private int findEmptyPlayerUiSlot(ScreenHandler handler, MinecraftClient client, Set<Integer> usedUiSlots) {
        for (Slot slot : handler.slots) {
            if (slot.inventory == client.player.getInventory() && slot.getStack().isEmpty() && !usedUiSlots.contains(slot.id)) {
                return slot.id;
            }
        }
        return -1;
    }

    private boolean canAbsorb(MinecraftClient client, ItemStack stack) {
        if (stack.isEmpty()) return true;
        for (int i = 0; i < 36; i++) {
            ItemStack invStack = client.player.getInventory().getStack(i);
            if (invStack.isEmpty()) return true;
            if (ItemMatcher.isSameItem(invStack, stack) && invStack.getCount() < invStack.getMaxCount()) {
                return true;
            }
        }
        return false;
    }

    private boolean canAbsorbContainerIntoPlayerInventory(MinecraftClient client, ScreenHandler handler) {
        Map<StrictItemStackKey, Integer> incoming = new HashMap<>();
        int incomingStacksNeedingEmptySlots = 0;
        for (Slot slot : getContainerSlots(handler, client)) {
            if (!slot.hasStack() || !slot.canTakeItems(client.player)) continue;
            ItemStack stack = slot.getStack();
            StrictItemStackKey key = new StrictItemStackKey(stack);
            incoming.put(key, incoming.getOrDefault(key, 0) + stack.getCount());
        }

        if (incoming.isEmpty()) return true;

        int emptySlots = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack invStack = client.player.getInventory().getStack(i);
            if (invStack.isEmpty()) {
                emptySlots++;
                continue;
            }

            StrictItemStackKey key = new StrictItemStackKey(invStack);
            int remaining = incoming.getOrDefault(key, 0);
            if (remaining > 0) {
                remaining -= Math.max(0, invStack.getMaxCount() - invStack.getCount());
                if (remaining <= 0) {
                    incoming.remove(key);
                } else {
                    incoming.put(key, remaining);
                }
            }
        }

        for (Map.Entry<StrictItemStackKey, Integer> entry : incoming.entrySet()) {
            ItemStack stack = entry.getKey().stack;
            int maxCount = Math.max(1, stack.getMaxCount());
            incomingStacksNeedingEmptySlots += (entry.getValue() + maxCount - 1) / maxCount;
            if (incomingStacksNeedingEmptySlots > emptySlots) {
                return false;
            }
        }
        return true;
    }

    private boolean isolateStackedPackingShulker(MinecraftClient client) {
        int isolatedPlayerSlot = ShulkerStackUtils.isolateSingleShulker(client, packingShulkerSlot, Set.of());
        if (isolatedPlayerSlot < 0) return false;
        packingShulkerSlot = isolatedPlayerSlot;
        return true;
    }

    private int findPackingShulker(MinecraftClient client, ItemStack stack, int excludedPlayerSlot, int minimumCapacity) {
        int firstAnySpaceShulker = -1;
        for (int i = 0; i < 36; i++) {
            if (i == excludedPlayerSlot) continue;
            ItemStack shulker = client.player.getInventory().getStack(i);
            if (!isShulkerBox(shulker)) continue;
            int capacity = getShulkerCapacityForItem(shulker, stack);
            if (capacity < minimumCapacity) continue;
            if (canShulkerAccept(shulker, stack, true)) return i;
            if (firstAnySpaceShulker < 0 && canShulkerAccept(shulker, stack, false)) {
                firstAnySpaceShulker = i;
            }
        }
        return firstAnySpaceShulker;
    }

    private boolean canShulkerAccept(ItemStack shulker, ItemStack stack, boolean requireMatching) {
        ContainerComponent component = shulker.get(DataComponentTypes.CONTAINER);
        if (component == null) {
            return !requireMatching;
        }

        List<ItemStack> innerStacks = component.stream().toList();
        if (innerStacks.isEmpty()) {
            return !requireMatching;
        }

        boolean hasMatching = false;
        boolean hasSpace = innerStacks.size() < 27;
        for (ItemStack inner : innerStacks) {
            if (inner.isEmpty()) {
                hasSpace = true;
            } else if (ItemMatcher.isSameItem(inner, stack)) {
                hasMatching = true;
                if (inner.getCount() < inner.getMaxCount()) {
                    hasSpace = true;
                }
            }
        }

        return hasSpace && (!requireMatching || hasMatching);
    }

    private int getShulkerCapacityForItem(ItemStack shulker, ItemStack stack) {
        if (!isShulkerBox(shulker) || stack.isEmpty()) return 0;

        ContainerComponent component = shulker.get(DataComponentTypes.CONTAINER);
        if (component == null) {
            return 27 * stack.getMaxCount();
        }

        List<ItemStack> innerStacks = component.stream().toList();
        int capacity = Math.max(0, 27 - innerStacks.size()) * stack.getMaxCount();
        for (ItemStack inner : innerStacks) {
            if (ItemMatcher.isSameItem(inner, stack)) {
                capacity += Math.max(0, inner.getMaxCount() - inner.getCount());
            }
        }
        return capacity;
    }

    private boolean isShulkerBox(ItemStack stack) {
        return stack.getItem() instanceof BlockItem blockItem && blockItem.getBlock() instanceof ShulkerBoxBlock;
    }

    private QuickShulkerOpenMode getQuickShulkerOpenMode() {
        if (Configs.QUICK_SHULKER_OPEN_MODE.getOptionListValue() instanceof QuickShulkerOpenMode mode) {
            return mode;
        }
        return QuickShulkerOpenMode.INVOKE;
    }

    private boolean canOpenShulkerUi() {
        if (!Configs.ENABLE_QS_EXTRACTION.getBooleanValue()) return false;
        return getQuickShulkerOpenMode() == QuickShulkerOpenMode.SIMULATE_CLICK || DependencyChecker.HAS_QUICK_SHULKER;
    }

    private ContainerClearOutputMode getClearOutputMode() {
        if (Configs.CONTAINER_CLEAR_OUTPUT_MODE.getOptionListValue() instanceof ContainerClearOutputMode mode) {
            return mode;
        }
        return ContainerClearOutputMode.DROP;
    }

    private void directRightClickPlayerSlot(MinecraftClient client, int playerSlot) {
        if (client.player == null || client.interactionManager == null) return;
        if (client.player.currentScreenHandler != client.player.playerScreenHandler) return;

        ScreenHandler handler = client.player.currentScreenHandler;
        int uiSlot = getPlayerInventoryMenuSlot(handler, client, playerSlot);
        if (uiSlot >= 0) {
            client.interactionManager.clickSlot(handler.syncId, uiSlot, 1, SlotActionType.PICKUP, client.player);
            restoreCursorShulkerIfClickWasVanilla(client, handler.syncId, uiSlot);
        }
    }

    private void restoreCursorShulkerIfClickWasVanilla(MinecraftClient client, int syncId, int uiSlot) {
        if (client.player == null) return;
        ScreenHandler handler = client.player.currentScreenHandler;
        if (handler != client.player.playerScreenHandler) return;

        if (isShulkerBox(handler.getCursorStack())) {
            client.interactionManager.clickSlot(syncId, uiSlot, 0, SlotActionType.PICKUP, client.player);
        }
    }

    private boolean canReceive(Slot slot, ItemStack stack) {
        if (slot == null || stack == null || stack.isEmpty()) return false;
        ItemStack current = slot.getStack();
        if (!current.isEmpty() && (!ItemMatcher.isSameItem(current, stack) || current.getCount() >= current.getMaxCount())) return false;
        return slot.canInsert(stack);
    }

    private void finish(MinecraftClient client) {
        if (!currentOperationContinuous) {
            send(client, "litematica_container_filler.message.tool_done");
        }
        reset(client, false, true);
    }

    private void fail(MinecraftClient client, String messageKey) {
        BatchController.get().packingIncomplete();
        if (!currentOperationContinuous) {
            send(client, messageKey);
        }
        reset(client, true, true);
    }

    private void failPackingSupport(MinecraftClient client) {
        Configs.CONTAINER_TOOL_MODE.setOptionListValue(ContainerToolMode.CLEAR);
        Configs.TOOL_ENABLED.setBooleanValue(false);
        fail(client, "litematica_container_filler.message.tool_pack_no_shulker_support");
    }

    private void reset(MinecraftClient client, boolean closeScreen, boolean keepTemplate) {
        if (closeScreen && client != null && client.player != null && !(client.player.currentScreenHandler instanceof PlayerScreenHandler)) {
            closeHandledScreen(client);
        }

        scheduleContinuousCooldown();
        phase = Phase.IDLE;
        mode = null;
        currentPos = null;
        uiWaitTicks = 0;
        openedByTool = false;
        packingShulkerSlot = -1;
        packingStack = ItemStack.EMPTY;
        packingCountBefore = 0;
        packingMovedCount = 0;
        packingCapacity = 0;
        packingLastTargetSlot = -1;
        packingBufferSlots.clear();
        syncNeededToFetch.clear();
        syncFailedShulkerSlots.clear();
        syncSourceShulkerSlot = -1;
        syncActiveShulkerSlot = -1;
        syncTakeItOutWaitTicks = 0;
        syncPendingTakeItOutRequest = null;
        syncTakeItOutRequestSent = false;
        syncTakeItOutBlocked = false;
        currentOperationContinuous = false;
        ClickPacketRateLimiter.setOperationActive(AutoFillerStateMachine.getInstance().isWorking());
        if (!keepTemplate) {
            syncTemplate.clear();
            syncTemplatePos = null;
            syncTemplateBlockId = null;
        }
    }

    private void closeHandledScreen(MinecraftClient client) {
        if (client == null || client.player == null) return;

        ScreenHandler handler = client.player.currentScreenHandler;
        if (handler instanceof PlayerScreenHandler) return;

        if (isPassiveScreenOpen(client) && client.getNetworkHandler() != null) {
            client.getNetworkHandler().sendPacket(new CloseHandledScreenC2SPacket(handler.syncId));
            client.player.currentScreenHandler = client.player.playerScreenHandler;
            return;
        }

        client.player.closeHandledScreen();
    }

    private boolean isPassiveScreenOpen(MinecraftClient client) {
        Screen screen = client.currentScreen;
        return screen != null && !(screen instanceof HandledScreen<?>);
    }

    private void scheduleContinuousCooldown() {
        if (currentOperationContinuous && currentPos != null && mode != null) {
            continuousLastTarget = currentPos.toImmutable();
            continuousLastMode = mode;
            continuousSameTargetCooldownTicks = Math.max(0, Configs.TOOL_REPEAT_SAME_CONTAINER_COOLDOWN.getIntegerValue());
        }
    }

    private void send(MinecraftClient client, String key) {
        if (currentOperationContinuous) return;
        if (client != null && client.player != null) {
            client.player.sendMessage(Text.translatable(key), true);
        }
    }

    private void send(MinecraftClient client, String key, Object... args) {
        if (currentOperationContinuous) return;
        if (client != null && client.player != null) {
            client.player.sendMessage(Text.translatable(key, args), true);
        }
    }

    private static final class StrictItemStackKey {
        private final ItemStack stack;

        private StrictItemStackKey(ItemStack stack) {
            this.stack = stack.copy();
            this.stack.setCount(1);
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof StrictItemStackKey other && ItemMatcher.isSameItem(this.stack, other.stack);
        }

        @Override
        public int hashCode() {
            return ItemMatcher.matchingHash(this.stack);
        }
    }
}
