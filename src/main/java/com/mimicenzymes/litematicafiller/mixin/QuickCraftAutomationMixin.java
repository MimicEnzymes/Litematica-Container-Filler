package com.mimicenzymes.litematicafiller.mixin;

import com.mimicenzymes.litematicafiller.config.Configs;
import com.mimicenzymes.litematicafiller.core.AutoFillerStateMachine;
import com.mimicenzymes.litematicafiller.network.ClickPacketRateLimiter;
import com.mimicenzymes.litematicafiller.tool.BatchController;
import com.mimicenzymes.litematicafiller.tool.ContainerToolStateMachine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = {"com.yiyihehe.quickcraft.QuickMaterialCollector",
        "com.yiyihehe.quickcraft.litematica.QuickLitematicaContainerAutofill"}, remap = false)
public abstract class QuickCraftAutomationMixin {
    // Only guard new operations. QuickCraft must still finish pending item returns.
    @Inject(method = {"tryStartTask", "handleUseAttempt"}, at = @At("HEAD"), cancellable = true, require = 0)
    private void lcf$avoidConcurrentUse(CallbackInfo ci) {
        if (Configs.ENABLE_MOD.getBooleanValue() && (AutoFillerStateMachine.getInstance().isWorking()
                || ContainerToolStateMachine.getInstance().isWorking() || BatchController.get().reading()
                || ClickPacketRateLimiter.hasPendingPackets())) {
            ci.cancel();
        }
    }
}
