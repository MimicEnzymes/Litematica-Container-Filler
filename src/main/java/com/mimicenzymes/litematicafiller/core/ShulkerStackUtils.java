package com.mimicenzymes.litematicafiller.core;

import net.minecraft.block.ShulkerBoxBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ShulkerStackUtils {
    public static final int REQUEST_TIMEOUT_TICKS = 20;

    private ShulkerStackUtils() {
    }

    private record Key(ItemStack stack) {
        @Override
        public boolean equals(Object obj) {
            return obj instanceof Key other && ItemMatcher.isSameItem(stack, other.stack);
        }

        @Override
        public int hashCode() {
            return ItemMatcher.matchingHash(stack);
        }
    }

    public record Extraction(int shulkerSlot, int innerSlot, ItemStack stack) {
        public boolean usesTakeItOut() {
            return innerSlot >= 0;
        }
    }

    // Select one physical box at a time. Replan from the remaining demand after each extraction.
    public static Extraction findExtraction(MinecraftClient client, List<ItemStack> needed,
                                            boolean takeItOut, boolean openUi,
                                            Set<Integer> failedSlots, Set<Integer> blockedSlots) {
        if ((!takeItOut && !openUi) || needed.isEmpty()) return null;
        Map<Key, Integer> demand = new HashMap<>();
        for (ItemStack req : needed) {
            if (!req.isEmpty()) demand.merge(new Key(req), req.getCount(), Integer::sum);
        }
        if (demand.isEmpty()) return null;

        int empty = 0;
        Map<Key, Integer> partial = new HashMap<>();
        for (int i = 0; i < 36; i++) {
            if (blockedSlots.contains(i)) continue;
            ItemStack stack = client.player.getInventory().getStack(i);
            if (stack.isEmpty()) {
                empty++;
            } else if (openUi && stack.getCount() < stack.getMaxCount()) {
                partial.merge(new Key(stack), stack.getMaxCount() - stack.getCount(), Integer::sum);
            }
        }
        if (empty == 0 && (!openUi || partial.isEmpty())) return null;

        Extraction bestRequest = null;
        int bestUseful = 0;
        int bestExcess = Integer.MAX_VALUE;
        int bestUiSlot = -1;
        int bestScore = 0;
        int bestTotal = 0;
        boolean bestNeedsSplit = false;
        boolean uiNeedsSplit = false;

        for (int i = 0; i < 36; i++) {
            if (failedSlots.contains(i)) continue;
            ItemStack box = client.player.getInventory().getStack(i);
            if (!isShulkerBox(box)) continue;
            boolean split = box.getCount() > 1;
            int freeAfterSplit = empty - (split ? 1 : 0);
            if (freeAfterSplit < 0 || (freeAfterSplit == 0 && (!openUi || partial.isEmpty()))) continue;

            ContainerComponent component = box.get(DataComponentTypes.CONTAINER);
            if (component == null) continue;
            Map<Key, Integer> perBox = openUi ? new HashMap<>() : null;
            int index = -1;
            var items = component.stream().iterator();
            while (items.hasNext()) {
                ItemStack inner = items.next();
                index++; // Empty slots still occupy a TakeItOut protocol index.
                if (inner.isEmpty()) continue;
                Key key = new Key(inner);
                int missing = demand.getOrDefault(key, 0);
                if (missing <= 0) continue;

                if (openUi && (freeAfterSplit > 0 || partial.containsKey(key))) {
                    perBox.merge(key, inner.getCount(), Integer::sum);
                }
                // The server moves the main-hand stack into a free slot and always gives a whole stack.
                if (!takeItOut || freeAfterSplit < 1) continue;
                int useful = Math.min(inner.getCount(), missing);
                int excess = inner.getCount() - useful;
                if (excess < bestExcess || (excess == bestExcess && useful > bestUseful)
                        || (excess == bestExcess && useful == bestUseful && !split && bestNeedsSplit)) {
                    bestRequest = new Extraction(i, index, inner);
                    bestUseful = useful;
                    bestExcess = excess;
                    bestNeedsSplit = split;
                }
            }

            if (!openUi || perBox.isEmpty()) continue;
            int score = 0;
            int total = 0;
            for (var entry : perBox.entrySet()) {
                int missing = demand.get(entry.getKey());
                if (freeAfterSplit == 0) missing = Math.min(missing, partial.get(entry.getKey()));
                score += Math.min(missing, entry.getValue());
                total += Math.min(missing, entry.getValue() * box.getCount());
            }
            // Prefer the most useful single open, then avoid splitting, then prefer more stock.
            if (score > bestScore || (score == bestScore && !split && uiNeedsSplit)
                    || (score == bestScore && split == uiNeedsSplit && total > bestTotal)) {
                bestUiSlot = i;
                bestScore = score;
                bestTotal = total;
                uiNeedsSplit = split;
            }
        }
        if (bestRequest != null && bestExcess == 0) return bestRequest;
        if (bestUiSlot >= 0) return new Extraction(bestUiSlot, -1, ItemStack.EMPTY);
        return bestRequest;
    }

    public record TakeItOutRequest(int shulkerSlot, int innerSlot, ItemStack requestedStack, int countBefore) {
        public boolean canSend(MinecraftClient client) {
            ItemStack box = client.player.getInventory().getStack(shulkerSlot);
            if (!isShulkerBox(box) || box.getCount() != 1) return false;
            ContainerComponent component = box.get(DataComponentTypes.CONTAINER);
            if (component == null || !client.player.currentScreenHandler.getCursorStack().isEmpty()) return false;
            ItemStack inner = component.stream().skip(innerSlot).findFirst().orElse(ItemStack.EMPTY);
            if (!ItemMatcher.isSameItem(inner, requestedStack) || inner.getCount() != requestedStack.getCount()) return false;
            for (int i = 0; i < 36; i++) {
                if (client.player.getInventory().getStack(i).isEmpty()) return true;
            }
            return false;
        }
    }

    /** Returns a player inventory index containing one box, or -1 if it cannot be isolated. */
    public static int isolateSingleShulker(MinecraftClient client, int playerSlot, Set<Integer> blockedSlots) {
        if (client == null || client.player == null || client.interactionManager == null) return -1;
        if (playerSlot < 0 || playerSlot >= 36) return -1;
        ItemStack source = client.player.getInventory().getStack(playerSlot);
        ScreenHandler handler = client.player.currentScreenHandler;
        if (!isShulkerBox(source) || !handler.getCursorStack().isEmpty()) return -1;
        int originalCount = source.getCount();
        if (originalCount == 1) return playerSlot;

        int sourceUiSlot = -1;
        int isolatedUiSlot = -1;
        int isolatedPlayerSlot = -1;
        for (int i = 0; i < handler.slots.size(); i++) {
            Slot slot = handler.slots.get(i);
            if (slot.inventory != client.player.getInventory()) continue;
            int index = slot.getIndex();
            if (index == playerSlot) {
                sourceUiSlot = i;
            } else if (index >= 0 && index < 36 && !blockedSlots.contains(index) && slot.getStack().isEmpty()
                    && (isolatedPlayerSlot < 0 || (isolatedPlayerSlot < 9 && index >= 9))) {
                isolatedPlayerSlot = index;
                isolatedUiSlot = i;
            }
        }
        if (sourceUiSlot < 0 || isolatedUiSlot < 0) return -1;

        int syncId = handler.syncId;
        client.interactionManager.clickSlot(syncId, sourceUiSlot, 0, SlotActionType.PICKUP, client.player);
        client.interactionManager.clickSlot(syncId, isolatedUiSlot, 1, SlotActionType.PICKUP, client.player);
        client.interactionManager.clickSlot(syncId, sourceUiSlot, 0, SlotActionType.PICKUP, client.player);

        if (!handler.getCursorStack().isEmpty()) {
            client.interactionManager.clickSlot(syncId, sourceUiSlot, 0, SlotActionType.PICKUP, client.player);
            return -1;
        }

        ItemStack isolated = client.player.getInventory().getStack(isolatedPlayerSlot);
        ItemStack remaining = client.player.getInventory().getStack(playerSlot);
        if (isolated.getCount() != 1 || remaining.getCount() != originalCount - 1
                || !isShulkerBox(isolated) || !ItemStack.areItemsAndComponentsEqual(isolated, remaining)) return -1;
        return isolatedPlayerSlot;
    }

    private static boolean isShulkerBox(ItemStack stack) {
        return stack.getItem() instanceof BlockItem blockItem && blockItem.getBlock() instanceof ShulkerBoxBlock;
    }
}
