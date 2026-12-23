package com.mimicenzymes.litematicafiller.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mimicenzymes.litematicafiller.materials.FillMaterialCalculator;
import com.mimicenzymes.litematicafiller.materials.MaterialListView;
import fi.dy.masa.litematica.materials.MaterialListBase;
import fi.dy.masa.litematica.materials.MaterialListEntry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "com.yiyihehe.quickcraft.litematica.QuickLitematicaMaterialRow", remap = false)
public abstract class QuickCraftMaterialRowMixin {
    @Unique private boolean lcf$containerRow;

    // A container item can itself be a block. QuickCraft's projection replacement
    // would change the building material instead of the contents of the container.
    @ModifyExpressionValue(method = "<init>", at = @At(value = "INVOKE",
            target = "Lcom/yiyihehe/quickcraft/litematica/QuickLitematicaContainerReplacements;enabled()Z"), require = 0)
    private boolean lcf$chooseReplacement(boolean enabled, @Local(argsOnly = true) MaterialListBase list,
                                          @Local(argsOnly = true) MaterialListEntry entry) {
        lcf$containerRow = entry != null && list instanceof MaterialListView view && view.lcf$hasCustomRows()
                && FillMaterialCalculator.isContainerMaterial(entry.getStack());
        return enabled && !lcf$containerRow;
    }

    @ModifyExpressionValue(method = {"select", "draw"}, at = @At(value = "INVOKE",
            target = "Lcom/yiyihehe/quickcraft/litematica/QuickLitematicaContainerReplacements;enabled()Z"), require = 0)
    private boolean lcf$skipProjectionSelection(boolean enabled) {
        return enabled && !lcf$containerRow;
    }
}
