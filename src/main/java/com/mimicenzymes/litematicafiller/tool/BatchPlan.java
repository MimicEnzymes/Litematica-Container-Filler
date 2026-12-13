package com.mimicenzymes.litematicafiller.tool;

import com.mimicenzymes.litematicafiller.config.Configs;
import com.mimicenzymes.litematicafiller.core.InteractionTargeting;
import com.mimicenzymes.litematicafiller.core.LitematicaContainerReader;
import com.mimicenzymes.litematicafiller.core.ManualContainerOverrideManager;
import com.mimicenzymes.litematicafiller.filter.ContainerBlockFilter;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import net.minecraft.world.level.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Immutable preview. Only the confirmed positions can become work items. */
public record BatchPlan(ClientLevel world, LocalPlayer player, BatchAction action, ContainerClearOutputMode output,
                        boolean crosshair, boolean skipComplete, Target source, List<Target> targets,
                        List<ItemStack> items, int unloadedChunks, int excluded) {
    private static final int LIMIT = 4096;

    public record Target(BlockPos pos, BlockPos other, Block block) {
        double distance(Minecraft client) {
            return InteractionTargeting.squaredDistanceToBlock(client.player.getEyePosition(), pos);
        }

        public boolean reachable(Minecraft client) {
            double reach = client.player.blockInteractionRange();
            return distance(client) <= reach * reach;
        }

        boolean valid(Minecraft client) {
            return client.level.hasChunk(pos.getX() >> 4, pos.getZ() >> 4) && (other == null || client.level.hasChunk(other.getX() >> 4, other.getZ() >> 4))
                    && equals(resolve(client, pos));
        }

        public String coordinates() { return pos.getX() + ", " + pos.getY() + ", " + pos.getZ(); }
    }

    public int pairs() { return (int)targets.stream().filter(t -> t.other != null).count(); }

    static BatchPlan create(Minecraft client) {
        BatchAction action = (BatchAction)Configs.BATCH_ACTION.getOptionListValue();
        boolean single = Configs.BATCH_CROSSHAIR.getBooleanValue();
        boolean onlyPending = Configs.BATCH_SKIP_COMPLETE.getBooleanValue();
        var output = (ContainerClearOutputMode)Configs.BATCH_OUTPUT.getOptionListValue();
        if (action == BatchAction.PACK && !ContainerToolMode.isPackingAvailable()) throw new IllegalArgumentException("packing");
        List<ItemStack> items = new ArrayList<>();
        if (action == BatchAction.FILL) {
            if (Configs.BATCH_HAND.getBooleanValue()) {
                ItemStack hand = client.player.getMainHandItem();
                if (!hand.isEmpty()) items.add(hand.copyWithCount(1));
            } else {
                for (String raw : Configs.BATCH_ITEMS.getStrings()) {
                    var id = Identifier.tryParse(raw.trim());
                    if (id == null) continue;
                    var item = BuiltInRegistries.ITEM.getValue(id);
                    if (item != null && item != Items.AIR) items.add(new ItemStack(item));
                }
            }
            if (items.isEmpty()) throw new IllegalArgumentException("noItems");
        }
        BlockPos aim = ContainerToolStateMachine.getInstance().getLookedContainerForHud(client);
        Target source = action == BatchAction.COPY && aim != null ? resolve(client, aim) : null;
        if (action == BatchAction.COPY && (single || source == null || !source.reachable(client))) {
            throw new IllegalArgumentException("needSource");
        }
        Set<BlockPos> positions = new LinkedHashSet<>();
        int unloaded = 0;
        if (single) {
            if (aim == null) throw new IllegalArgumentException("noTarget");
            positions.add(aim);
        } else {
            var area = DataManager.getSelectionManager().getCurrentSelection();
            if (area == null) throw new IllegalArgumentException("noSelection");
            int chunks = 0;
            for (var box : area.getAllSubRegionBoxes()) {
                BlockPos a = box.getPos1(), b = box.getPos2();
                if (a == null || b == null) continue;
                int minX = Math.min(a.getX(), b.getX()), maxX = Math.max(a.getX(), b.getX());
                int minY = Math.min(a.getY(), b.getY()), maxY = Math.max(a.getY(), b.getY());
                int minZ = Math.min(a.getZ(), b.getZ()), maxZ = Math.max(a.getZ(), b.getZ());
                // Visit only loaded block entities. Never widen an empty selection to all placements.
                for (int x = minX >> 4; x <= maxX >> 4; x++) {
                    for (int z = minZ >> 4; z <= maxZ >> 4; z++) {
                        if (++chunks > LIMIT) throw new IllegalArgumentException("limit");
                        if (!client.level.hasChunk(x, z)) {
                            unloaded++;
                            continue;
                        }
                        for (BlockPos p : client.level.getChunk(x, z).getBlockEntities().keySet()) {
                            if (p.getX() < minX || p.getX() > maxX || p.getY() < minY || p.getY() > maxY
                                    || p.getZ() < minZ || p.getZ() > maxZ) continue;
                            positions.add(p.immutable());
                            if (positions.size() > LIMIT) throw new IllegalArgumentException("limit");
                        }
                    }
                }
            }
        }
        List<Target> targets = new ArrayList<>();
        int excluded = 0;
        for (BlockPos p : positions) {
            Target t = resolve(client, p);
            if (t == null) continue;
            if (!single && t.other != null && (!positions.contains(t.pos) || !positions.contains(t.other))) {
                excluded++;
                continue;
            }
            if (!single && !p.equals(t.pos)) continue;
            if (source != null && (source.pos.equals(t.pos) || source.block != t.block || (source.other == null) != (t.other == null))) {
                excluded++;
                continue;
            }
            if (action == BatchAction.PROJECTION && (!hasTemplate(client, t) || (onlyPending && ManualContainerOverrideManager.isCompleted(t.pos)))) {
                excluded++;
                continue;
            }
            targets.add(t);
        }
        if (targets.isEmpty()) throw new IllegalArgumentException(single ? "noTarget" : "noSelection");
        targets.sort(Comparator.comparingDouble(t -> t.distance(client)));
        return new BatchPlan(client.level, client.player, action, output, single, onlyPending, source,
                List.copyOf(targets), List.copyOf(items), unloaded, excluded);
    }

    private static Target resolve(Minecraft client, BlockPos p) {
        var state = client.level.getBlockState(p);
        if (!state.hasBlockEntity() || !ContainerBlockFilter.isAllowedForTools(state, client.level, p)) return null;
        BlockPos[] halves = LitematicaContainerReader.getDoubleContainerHalves(client.level, p, state);
        return halves == null ? new Target(p.immutable(), null, state.getBlock())
                : new Target(halves[0].immutable(), halves[1].immutable(), state.getBlock());
    }

    static boolean hasTemplate(Minecraft client, Target t) {
        var schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) return false;
        var state = schematic.getBlockState(t.pos);
        if (state.getBlock() != t.block || !ContainerBlockFilter.isAllowedForSchematicFill(state, client.level, t.pos)) return false;
        var halves = LitematicaContainerReader.getDoubleContainerHalves(schematic, t.pos, state);
        if (halves == null ? t.other != null : !halves[0].equals(t.pos) || !halves[1].equals(t.other)) return false;
        // Empty or unavailable templates are never a request to clear a container.
        return !LitematicaContainerReader.getRequiredItems(t.pos, client.level.registryAccess()).isEmpty();
    }
}
