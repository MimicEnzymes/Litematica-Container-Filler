package com.mimicenzymes.litematicafiller.mixin;

import com.mimicenzymes.litematicafiller.materials.MaterialListView;
import fi.dy.masa.litematica.materials.MaterialListBase;
import fi.dy.masa.litematica.materials.MaterialListEntry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.function.Supplier;

@Pseudo
@Mixin(targets = "com.yiyihehe.quickcraft.litematica.QuickLitematicaProjectionMaterials", remap = false)
public abstract class QuickCraftHudMixin {
    // QuickCraft caches projection counts separately. Its fallback reads the current
    // Litematica rows and honors the renderer's missing-only and refresh flags.
    @Inject(method = "hud(Lfi/dy/masa/litematica/materials/MaterialListBase;ZZLjava/util/function/Supplier;)Ljava/util/List;",
            at = @At("HEAD"), cancellable = true, require = 0)
    private static void lcf$useDisplayedRows(MaterialListBase list, boolean missingOnly, boolean refresh,
                                            Supplier<? extends List<MaterialListEntry>> fallback,
                                            CallbackInfoReturnable<List<MaterialListEntry>> cir) {
        if (list instanceof MaterialListView view && view.lcf$hasCustomRows()) {
            cir.setReturnValue(fallback.get());
        }
    }
}
