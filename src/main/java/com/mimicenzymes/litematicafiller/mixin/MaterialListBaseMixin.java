package com.mimicenzymes.litematicafiller.mixin;

import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mimicenzymes.litematicafiller.config.Configs;
import com.mimicenzymes.litematicafiller.materials.MaterialListView;
import fi.dy.masa.litematica.materials.MaterialListBase;
import fi.dy.masa.litematica.materials.MaterialListEntry;
import it.unimi.dsi.fastutil.objects.ObjectOpenCustomHashSet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Mixin(value = MaterialListBase.class, remap = false)
public abstract class MaterialListBaseMixin implements MaterialListView {

    @Shadow @Final @Mutable protected Set<MaterialListEntry> ignored;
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
    public boolean lcf$hasCustomRows() {
        return lcf$blockRows != null && Configs.ENABLE_MOD.getBooleanValue();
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

    // Keep Litematica's ignoreEntry and clearIgnored intact: HUD extensions such as
    // QuickCraft read this set directly and observe the end of both methods.
    @Inject(method = "ignoreEntry", at = @At("HEAD"))
    private void lcf$usePreciseIgnores(MaterialListEntry entry, CallbackInfo ci) {
        if (Configs.ENABLE_MOD.getBooleanValue() && ignored.getClass() == HashSet.class) {
            ignored = new ObjectOpenCustomHashSet<>(ignored, MaterialListView.ITEM_AND_COMPONENTS);
        }
    }

    // List.remove uses MaterialListEntry.equals, which can match a different variant.
    // Use the same membership test as refreshPreFilteredList's removeAll.
    @WrapOperation(method = "ignoreEntry", at = @At(value = "INVOKE",
            target = "Ljava/util/List;remove(Ljava/lang/Object;)Z"))
    private boolean lcf$removeIgnoredRows(List<MaterialListEntry> rows, Object entry, Operation<Boolean> original) {
        if (ignored instanceof ObjectOpenCustomHashSet<?> set && set.strategy() == MaterialListView.ITEM_AND_COMPONENTS) {
            return rows.removeIf(ignored::contains);
        }
        return original.call(rows, entry);
    }
}
