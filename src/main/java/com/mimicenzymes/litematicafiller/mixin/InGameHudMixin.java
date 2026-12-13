package com.mimicenzymes.litematicafiller.mixin;

import com.mimicenzymes.litematicafiller.tool.BatchController;
import com.mimicenzymes.litematicafiller.config.Configs;
import com.mimicenzymes.litematicafiller.render.ToolHudRenderer;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Hud.class)
public class InGameHudMixin {
    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void litematicaContainerFiller$renderToolHud(GuiGraphicsExtractor context, DeltaTracker tickCounter, CallbackInfo ci) {
        Minecraft client = Minecraft.getInstance();
        if (Configs.ENABLE_MOD.getBooleanValue() && !client.gui.hud.isHidden() && Configs.BATCH_HUD.getBooleanValue() && BatchController.get().active()) {
            renderBatch(context, client, BatchController.get());
            return;
        }
        if (!Configs.ENABLE_MOD.getBooleanValue() ||
                client.gui.hud.isHidden() ||
                (!Configs.ENABLE_TOOL_HUD.getBooleanValue() && !ToolHudRenderer.hasActiveTextSwitchHud())) {
            return;
        }
        ToolHudRenderer.render(context);
    }

    @org.spongepowered.asm.mixin.Unique
    private static void renderBatch(GuiGraphicsExtractor context, Minecraft client, BatchController batch) {
        int width = Math.min(270, context.guiWidth() - 20);
        int x = (context.guiWidth() - width) / 2;
        int accent = batch.paused() ? 0xFFFFCE79 : 0xFF68DFC3;
        context.fill(x, 9, x + width, 51, 0xE3121D2A);
        context.fill(x + 8, 29, x + width - 8, 32, 0xFF455466);
        context.fill(x + 8, 29, x + 8 + (width - 16) * batch.processed() / batch.total(), 32, accent);
        context.text(client.font, batch.title(), x + 8, 16, accent);
        context.text(client.font, batch.status(), x + 8, 36, 0xFFE4EDF6);
    }
}
