package com.mimicenzymes.litematicafiller.mixin;

import com.google.common.collect.ImmutableList;
import com.mimicenzymes.litematicafiller.config.Configs;
import com.mimicenzymes.litematicafiller.materials.MaterialListView;
import fi.dy.masa.litematica.materials.MaterialListBase;
import fi.dy.masa.litematica.materials.MaterialListEntry;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Mixin(value = MaterialListBase.class, remap = false)
public abstract class MaterialListBaseMixin implements MaterialListView {

    @Shadow @Final protected List<MaterialListEntry> materialListPreFiltered;
    @Shadow protected ImmutableList<MaterialListEntry> materialListAll;

    @Unique private ImmutableList<MaterialListEntry> lcf$blockRows;

    // A fresh Litematica count replaces the source before the completion listener rebuilds the GUI.
    @Inject(method = "setMaterialListEntries", at = @At("HEAD"))
    private void lcf$invalidateBlockRows(List<MaterialListEntry> entries, CallbackInfo ci) {
        lcf$blockRows = null;
    }

    @Override
    public List<MaterialListEntry> lcf$getBlockRows() {
        return lcf$blockRows == null ? materialListAll : lcf$blockRows;
    }

    @Override
    public void lcf$showRows(List<MaterialListEntry> rows) {
        if (rows == null) {
            if (lcf$blockRows == null) return;
            materialListAll = lcf$blockRows;
            lcf$blockRows = null;
        } else {
            if (lcf$blockRows == null) lcf$blockRows = materialListAll;
            materialListAll = ImmutableList.copyOf(rows);
        }
        // Do not notify the task completion listener for a presentation-only change.
        MaterialListBase list = (MaterialListBase) (Object) this;
        list.refreshPreFilteredList();
        list.updateCounts();
    }

    @Unique
    private final Set<MimicPreciseIgnoredKey> mimic_preciselyIgnored = new HashSet<>();

    @Inject(method = "ignoreEntry", at = @At("HEAD"), cancellable = true)
    private void mimic_ignoreEntryPrecisely(MaterialListEntry entry, CallbackInfo ci) {
        if (!Configs.ENABLE_MOD.getBooleanValue()) return;
        if (entry != null) {
            this.mimic_preciselyIgnored.add(new MimicPreciseIgnoredKey(entry.getStack()));
            this.mimic_applyPreciseIgnoreFilter();
            ((MaterialListBase) (Object) this).recreateFilteredList();
            ci.cancel();
        }
    }

    @Inject(method = "clearIgnored", at = @At("HEAD"))
    private void mimic_clearPreciseIgnored(CallbackInfo ci) {
        if (!Configs.ENABLE_MOD.getBooleanValue()) return;
        this.mimic_preciselyIgnored.clear();
    }

    @Inject(method = "refreshPreFilteredList", at = @At("TAIL"))
    private void mimic_refreshPreciseIgnored(CallbackInfo ci) {
        if (!Configs.ENABLE_MOD.getBooleanValue()) return;
        this.mimic_applyPreciseIgnoreFilter();
    }

    @Unique
    private void mimic_applyPreciseIgnoreFilter() {
        if (!Configs.ENABLE_MOD.getBooleanValue()) return;
        if (this.mimic_preciselyIgnored.isEmpty()) {
            return;
        }

        this.materialListPreFiltered.removeIf(entry ->
                entry != null &&
                !entry.getStack().isEmpty() &&
                this.mimic_preciselyIgnored.contains(new MimicPreciseIgnoredKey(entry.getStack())));
    }

    @Unique
    private static final class MimicPreciseIgnoredKey {
        private final ItemStack stack;

        private MimicPreciseIgnoredKey(ItemStack stack) {
            this.stack = stack.copy();
            this.stack.setCount(1);
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof MimicPreciseIgnoredKey other)) {
                return false;
            }

            return this.stack.getItem() == other.stack.getItem() &&
                   Objects.equals(this.stack.getComponents(), other.stack.getComponents());
        }

        @Override
        public int hashCode() {
            return 31 * this.stack.getItem().hashCode() + this.stack.getComponents().hashCode();
        }
    }
}
