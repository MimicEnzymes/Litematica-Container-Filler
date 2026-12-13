package com.mimicenzymes.litematicafiller.mixin;

import com.mimicenzymes.litematicafiller.tool.BatchController;
import com.mimicenzymes.litematicafiller.config.Configs;
import com.mimicenzymes.litematicafiller.render.ToolHudRenderer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.hud.InGameHud;
import net.minecraft.client.render.RenderTickCounter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(InGameHud.class)
public class InGameHudMixin {
    @Inject(method = "render", at = @At("TAIL"))
    private void litematicaContainerFiller$renderToolHud(DrawContext context, RenderTickCounter tickCounter, CallbackInfo ci) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (Configs.ENABLE_MOD.getBooleanValue() && !client.options.hudHidden && Configs.BATCH_HUD.getBooleanValue() && BatchController.get().active()) {
            renderBatch(context, client, BatchController.get());
            return;
        }
        if (!Configs.ENABLE_MOD.getBooleanValue() ||
                client.options.hudHidden ||
                (!Configs.ENABLE_TOOL_HUD.getBooleanValue() && !ToolHudRenderer.hasActiveTextSwitchHud())) {
            return;
        }
        ToolHudRenderer.render(context);
    }

    @org.spongepowered.asm.mixin.Unique
    private static void renderBatch(DrawContext context, MinecraftClient client, BatchController batch) {
        int width = Math.min(270, context.getScaledWindowWidth() - 20);
        int x = (context.getScaledWindowWidth() - width) / 2;
        int accent = batch.paused() ? 0xFFFFCE79 : 0xFF68DFC3;
        context.fill(x, 9, x + width, 51, 0xE3121D2A);
        context.fill(x + 8, 29, x + width - 8, 32, 0xFF455466);
        context.fill(x + 8, 29, x + 8 + (width - 16) * batch.processed() / batch.total(), 32, accent);
        context.drawTextWithShadow(client.textRenderer, batch.title(), x + 8, 16, accent);
        context.drawTextWithShadow(client.textRenderer, batch.status(), x + 8, 36, 0xFFE4EDF6);
    }
}
