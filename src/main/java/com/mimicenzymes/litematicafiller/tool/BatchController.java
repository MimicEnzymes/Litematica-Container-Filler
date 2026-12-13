package com.mimicenzymes.litematicafiller.tool;

import com.mimicenzymes.litematicafiller.config.Configs;
import com.mimicenzymes.litematicafiller.core.AutoFillerStateMachine;
import com.mimicenzymes.litematicafiller.core.InteractionTargeting;
import com.mimicenzymes.litematicafiller.core.ItemMatcher;
import com.mimicenzymes.litematicafiller.core.LitematicaContainerReader;
import com.mimicenzymes.litematicafiller.core.ManualContainerOverrideManager;
import com.mimicenzymes.litematicafiller.core.RealContainerCache;
import com.mimicenzymes.litematicafiller.gui.GuiBatchPreview;
import com.mimicenzymes.litematicafiller.network.ClickPacketRateLimiter;
import com.mimicenzymes.litematicafiller.tool.BatchPlan.Target;
import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.util.StringUtils;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One local player, one confirmed queue, at most one outstanding container. */
public final class BatchController {
    private enum Phase { READY, READ, WORK, REOPEN, VERIFY }
    private static final BatchController INSTANCE = new BatchController();
    private static final int OPEN_TIMEOUT = 60;
    private final List<Target> remaining = new ArrayList<>();
    private BatchPlan plan;
    private Target current;
    private Phase phase = Phase.READY;
    private Map<Integer, ItemStack> template, expected, before;
    private Set<Integer> ignored = Set.of();
    private int waitTicks, menuId, completed, skipped, partial, failed, sourceSize;
    private boolean paused, stopping, waitingForRange, missing;

    private BatchController() {}
    public static BatchController get() { return INSTANCE; }
    public boolean active() { return plan != null; }
    public boolean copying() { return active() && plan.action() == BatchAction.COPY; }
    public boolean reading() { return active() && (phase == Phase.READ || phase == Phase.VERIFY); }
    public int total() { return active() ? plan.targets().size() : 0; }
    public int processed() { return completed + skipped + partial + failed; }
    public int completed() { return completed; }
    public boolean paused() { return paused; }
    public int partial() { return partial; }
    public int skipped() { return skipped; }
    public int failed() { return failed; }

    void packingIncomplete() {
        if (active() && plan.action() == BatchAction.PACK) missing = true;
    }

    public static String tr(String key, Object... args) {
        return StringUtils.translate("litematica_container_filler.batch." + key, args);
    }

    private void message(MinecraftClient client, String key, Object... args) {
        if (client.player != null) client.player.sendMessage(Text.literal(tr(key, args)), true);
    }

    private boolean ready(MinecraftClient client) {
        if (client.world == null || client.player == null || client.interactionManager == null) return false;
        if (!Configs.ENABLE_MOD.getBooleanValue() || !Configs.BATCH_ENABLED.getBooleanValue()) {
            message(client, "disabled");
            return false;
        }
        if (Configs.WORKING_STATE.getBooleanValue() || AutoFillerStateMachine.getInstance().isWorking()
                || ContainerToolStateMachine.getInstance().isWorking() || ClickPacketRateLimiter.hasPendingPackets()
                || client.player.currentScreenHandler != client.player.playerScreenHandler
                || !client.player.playerScreenHandler.getCursorStack().isEmpty() || client.player.isSpectator()) {
            message(client, "busy");
            return false;
        }
        return true;
    }

    public void preview(MinecraftClient client) {
        if (active()) { togglePause(client); return; }
        if (!ready(client)) return;
        try {
            GuiBase.openGui(new GuiBatchPreview(BatchPlan.create(client)));
        } catch (IllegalArgumentException e) {
            message(client, e.getMessage());
        }
    }

    public void begin(MinecraftClient client, BatchPlan approved) {
        if (active() || approved.world() != client.world || approved.player() != client.player || !ready(client)) return;
        plan = approved;
        remaining.addAll(approved.targets());
        completed = skipped = partial = failed = 0;
        phase = Phase.READY;
        message(client, "started", total());
    }

    public void togglePause(MinecraftClient client) {
        if (!active() || stopping) return;
        paused = !paused;
        message(client, paused ? "pausing" : "resumed");
    }

    public void cancel(MinecraftClient client) {
        if (!active()) return;
        stopping = true;
        if (phase == Phase.READY) finish(client);
        else message(client, "stopping");
    }

    private void finish(MinecraftClient client) {
        message(client, stopping ? "cancelled" : "finished", completed, skipped, partial, failed);
        reset();
    }

    public void reset() {
        plan = null;
        current = null;
        template = expected = before = null;
        ignored = Set.of();
        remaining.clear();
        paused = stopping = waitingForRange = missing = false;
        waitTicks = 0;
        phase = Phase.READY;
    }

    // Called at the tail of the vanilla full-inventory packet handler, after slots have been populated.
    public void inventoryReceived(int id) {
        if (reading() && id > 0) menuId = id;
    }

    public void tick(MinecraftClient client) {
        if (!active()) return;
        if (client.world != plan.world() || client.player != plan.player() || !client.player.isAlive() || client.player.isSpectator()
                || !Configs.ENABLE_MOD.getBooleanValue() || !Configs.BATCH_ENABLED.getBooleanValue()) {
            abort(client);
            return;
        }
        if (ClickPacketRateLimiter.hasPendingPackets()) return;
        var tool = ContainerToolStateMachine.getInstance();
        var filler = AutoFillerStateMachine.getInstance();
        if (phase == Phase.WORK) {
            if (!current.valid(client) || !current.reachable(client)) {
                if (tool.isWorking()) tool.stopForDisabledMod(client);
                if (filler.isWorking()) filler.emergencyStop(client);
                failTarget(client);
                return;
            }
            if (tool.isWorking() || filler.isWorking()) return;
            phase = Phase.REOPEN;
            waitTicks = 2;
            return;
        }
        if (reading()) {
            var handler = client.player.currentScreenHandler;
            if (handler != client.player.playerScreenHandler && handler.syncId == menuId) {
                if (!current.valid(client) || !current.reachable(client) || !handler.getCursorStack().isEmpty()) {
                    client.player.closeHandledScreen();
                    failTarget(client);
                } else {
                    inspect(client, handler, tool);
                }
            } else if (++waitTicks > OPEN_TIMEOUT) {
                if (handler != client.player.playerScreenHandler) client.player.closeHandledScreen();
                // A late open packet must not be mistaken for the next target's menu.
                RealContainerCache.remove(current.pos());
                message(client, "timeout");
                reset();
            }
            return;
        }
        if (waitTicks > 0) { waitTicks--; return; }
        if (stopping && phase == Phase.READY) { finish(client); return; }
        if (client.currentScreen != null || client.player.currentScreenHandler != client.player.playerScreenHandler) return;
        if (phase == Phase.REOPEN) {
            if (!current.valid(client) || !current.reachable(client)) failTarget(client);
            else open(client, Phase.VERIFY);
            return;
        }
        if (remaining.isEmpty()) { finish(client); return; }
        if (paused) return;
        if (copying() && template == null) {
            current = plan.source();
            if (!current.valid(client) || !current.reachable(client)) { failTarget(client); return; }
        } else {
            int index = 0;
            while (index < remaining.size() && !remaining.get(index).reachable(client)) index++;
            if (index == remaining.size()) {
                waitingForRange = true;
                waitTicks = 9;
                return;
            }
            current = remaining.remove(index);
            if (!current.valid(client) || (plan.action() == BatchAction.PROJECTION &&
                    (!BatchPlan.hasTemplate(client, current) || plan.skipComplete() && ManualContainerOverrideManager.isCompleted(current.pos())))) {
                skipped++;
                next();
                return;
            }
        }
        waitingForRange = false;
        open(client, Phase.READ);
    }

    public void abort(MinecraftClient client) {
        if (!active()) return;
        boolean sameSession = client.player == plan.player() && client.world == plan.world();
        if (sameSession && reading() && client.player.currentScreenHandler != client.player.playerScreenHandler) {
            client.player.closeHandledScreen();
        }
        if (AutoFillerStateMachine.getInstance().isWorking()) AutoFillerStateMachine.getInstance().emergencyStop(sameSession ? client : null);
        if (ContainerToolStateMachine.getInstance().isWorking()) ContainerToolStateMachine.getInstance().stopForDisabledMod(sameSession ? client : null);
        if (!sameSession) ClickPacketRateLimiter.reset();
        reset();
    }

    private void open(MinecraftClient client, Phase phase) {
        this.phase = phase;
        waitTicks = 0;
        menuId = -1;
        RealContainerCache.rememberPendingScreenTarget(client.world, current.pos());
        client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, InteractionTargeting.createBlockHitResult(client, current.pos()));
    }

    private void next() {
        phase = Phase.READY;
        current = null;
        waitingForRange = false;
        expected = before = null;
        ignored = Set.of();
        missing = false;
        waitTicks = 2;
    }

    private void failTarget(MinecraftClient client) {
        if (current == plan.source()) {
            message(client, "sourceFailed");
            reset();
            return;
        }
        RealContainerCache.remove(current.pos());
        failed++;
        next();
    }

    private void inspect(MinecraftClient client, ScreenHandler menu, ContainerToolStateMachine tool) {
        List<Slot> slots = tool.getContainerSlots(menu, client);
        var actual = tool.readContainerSlots(menu, client);
        if (slots.isEmpty() || !RealContainerCache.matchesBatchTarget(client, current.pos(), menu, current.other() != null)
                || (copying() && template != null && slots.size() != sourceSize)) {
            client.player.closeHandledScreen();
            failTarget(client);
            return;
        }
        RealContainerCache.updateFromHandler(client, menu);
        if (phase == Phase.VERIFY) {
            client.player.closeHandledScreen();
            if (!missing && matches(actual, expected) && !needsLocks(client)) completed++;
            else if (!matches(actual, before)) partial++;
            else failed++;
            next();
            return;
        }
        if (stopping || paused) {
            client.player.closeHandledScreen();
            if (current != plan.source()) remaining.add(0, current);
            next();
            return;
        }
        if (current == plan.source()) {
            client.player.closeHandledScreen();
            if (actual.isEmpty()) { failTarget(client); return; }
            template = actual;
            sourceSize = slots.size();
            next();
            return;
        }
        before = actual;
        expected = Map.of();
        if (plan.action() == BatchAction.PROJECTION) {
            if (!BatchPlan.hasTemplate(client, current)) {
                client.player.closeHandledScreen();
                skipped++;
                next();
                return;
            }
            expected = LitematicaContainerReader.getRequiredItems(current.pos(), client.world.getRegistryManager());
            ignored = LitematicaContainerReader.getIgnoredSlots(current.pos(), client.world.getRegistryManager());
        } else if (copying()) {
            expected = template;
        }
        if (plan.action() == BatchAction.FILL) {
            expected = fullTarget(slots);
        }
        if (matches(actual, expected) && !needsLocks(client)) {
            client.player.closeHandledScreen();
            if (plan.skipComplete()) skipped++; else completed++;
            next();
            return;
        }
        phase = Phase.WORK;
        if (plan.action() == BatchAction.CLEAR || plan.action() == BatchAction.FILL) {
            ClickPacketRateLimiter.setOperationActive(true);
            try {
                if (plan.action() == BatchAction.CLEAR) {
                    if (!tool.clearContainer(client, menu, plan.output())) {
                        skipped++;
                        next();
                    }
                } else {
                    fillSlots(client, menu, slots);
                }
            } finally {
                client.player.closeHandledScreen();
                ClickPacketRateLimiter.setOperationActive(false);
            }
        } else if (plan.action() == BatchAction.PACK) {
            tool.packOpened(current.pos());
        } else {
            client.player.closeHandledScreen();
            AutoFillerStateMachine.getInstance().addManualTask(current.pos(), expected);
        }
    }

    private boolean needsLocks(MinecraftClient client) {
        return plan.action() == BatchAction.PROJECTION && current.block() instanceof net.minecraft.block.CrafterBlock
                && LitematicaContainerReader.doesCrafterNeedLocking(current.pos(), client);
    }

    private boolean matches(Map<Integer, ItemStack> actual, Map<Integer, ItemStack> target) {
        for (var entry : target.entrySet()) {
            if (ignored.contains(entry.getKey())) continue;
            ItemStack stack = actual.get(entry.getKey());
            if (stack == null || !ItemMatcher.isSameItem(stack, entry.getValue()) || stack.getCount() != entry.getValue().getCount()) return false;
        }
        for (int slot : actual.keySet()) if (!ignored.contains(slot) && !target.containsKey(slot)) return false;
        return true;
    }

    private Map<Integer, ItemStack> fullTarget(List<Slot> slots) {
        var result = new HashMap<>(before);
        for (Slot slot : slots) {
            var existing = slot.getStack();
            for (ItemStack item : plan.items()) {
                if (!slot.canInsert(item) || !existing.isEmpty() && !ItemStack.areItemsAndComponentsEqual(existing, item)) continue;
                int max = Math.min(item.getMaxCount(), slot.getMaxItemCount(item));
                if (max > existing.getCount()) result.put(slot.getIndex(), item.copyWithCount(max));
                break;
            }
        }
        return result;
    }

    private void fillSlots(MinecraftClient client, ScreenHandler menu, List<Slot> slots) {
        for (Slot slot : slots) {
            int index = slot.getIndex();
            ItemStack target = expected.get(index);
            if (target == null || target.getCount() <= slot.getStack().getCount()) continue;
            if (!slot.hasStack()) {
                for (ItemStack candidate : plan.items()) {
                    if (slot.canInsert(candidate) && findStock(client, menu, candidate) != null) {
                        target = candidate.copyWithCount(Math.min(candidate.getMaxCount(), slot.getMaxItemCount(candidate)));
                        expected.put(index, target);
                        break;
                    }
                }
            }
            while (slot.getStack().getCount() < target.getCount()) {
                Slot from = findStock(client, menu, target);
                if (from == null) { missing = true; break; }
                int count = slot.getStack().getCount();
                client.interactionManager.clickSlot(menu.syncId, from.id, 0, SlotActionType.PICKUP, client.player);
                client.interactionManager.clickSlot(menu.syncId, slot.id, 0, SlotActionType.PICKUP, client.player);
                if (!menu.getCursorStack().isEmpty()) client.interactionManager.clickSlot(menu.syncId, from.id, 0, SlotActionType.PICKUP, client.player);
                if (!menu.getCursorStack().isEmpty()) return;
                if (slot.getStack().getCount() <= count) break;
            }
        }
    }

    private Slot findStock(MinecraftClient client, ScreenHandler menu, ItemStack item) {
        for (Slot slot : menu.slots) {
            if (slot.inventory == client.player.getInventory() && slot.hasStack() && slot.canTakeItems(client.player)
                    && ItemStack.areItemsAndComponentsEqual(slot.getStack(), item)) return slot;
        }
        return null;
    }

    public String status() {
        if (stopping) return tr("stopping");
        if (paused) return tr(phase == Phase.READY ? "paused" : "pausing");
        if (waitingForRange && !remaining.isEmpty()) return tr("approach", remaining.get(0).coordinates());
        if (phase == Phase.REOPEN || phase == Phase.VERIFY) return tr("checking");
        return tr("counts", completed, skipped, partial, failed);
    }

    public String title() { return tr("progress", plan.action().getDisplayName(), processed(), total()); }
}
