package com.mimicenzymes.litematicafiller.gui;

import com.mimicenzymes.litematicafiller.tool.BatchAction;
import com.mimicenzymes.litematicafiller.tool.BatchController;
import com.mimicenzymes.litematicafiller.tool.BatchPlan;
import com.mimicenzymes.litematicafiller.tool.ContainerClearOutputMode;
import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.gui.button.ButtonGeneric;
import net.minecraft.client.Minecraft;
import fi.dy.masa.malilib.render.GuiContext;

import static com.mimicenzymes.litematicafiller.tool.BatchController.tr;

public class GuiBatchPreview extends GuiCompatBase {
    private final BatchPlan plan;
    private final boolean destructive;
    private int page, capacity, pages, x, y, width, height;

    public GuiBatchPreview(BatchPlan plan) {
        this.plan = plan;
        destructive = plan.action() == BatchAction.CLEAR && plan.output() != ContainerClearOutputMode.INVENTORY;
        this.useTitleHierarchy = false;
        this.title = "";
    }

    @Override public void initGui() {
        super.initGui();
        clearElements();
        width = Math.min(400, getScreenWidth() - 20);
        height = Math.min(306, getScreenHeight() - 16);
        x = (getScreenWidth() - width) / 2;
        y = (getScreenHeight() - height) / 2;
        capacity = Math.max(1, (height - 159) / 17);
        pages = Math.ceilDiv(plan.targets().size(), capacity);
        page = Math.min(page, pages - 1);
        if (pages > 1) {
            ButtonGeneric prev = new ButtonGeneric(x + width - 94, y + 9, 20, 18, "<");
            ButtonGeneric next = new ButtonGeneric(x + width - 32, y + 9, 20, 18, ">");
            prev.setEnabled(page > 0);
            next.setEnabled(page + 1 < pages);
            addButtonCompat(prev, (b, m) -> { page--; initGui(); });
            addButtonCompat(next, (b, m) -> { page++; initGui(); });
        }
        int bottom = y + height - 32;
        addButtonCompat(new ButtonGeneric(x + 12, bottom, 85, 20, tr("cancel")), (b, m) -> GuiBase.openGui(null));
        String confirm = tr(destructive ? "confirmDrop" : "confirm", plan.targets().size());
        addButtonCompat(new ButtonGeneric(x + width - 169, bottom, 157, 20, confirm), (b, m) -> {
            if (m != 0) return;
            GuiBase.openGui(null);
            BatchController.get().begin(Minecraft.getInstance(), plan);
        });
    }

    @Override protected void drawScreenBackground(GuiContext context) {
        context.fill(0, 0, getScreenWidth(), getScreenHeight(), 0x88060C13);
        context.fill(x, y, x + width, y + height, 0xFA121D2A);
        context.fill(x, y, x + width, y + 2, destructive ? 0xFFFF856D : 0xFF5EE2C3);
        context.fill(x + 10, y + 85, x + width - 10, y + 86, 0xFF435368);
    }

    @Override protected void drawContents(GuiContext context) {
        int mouseX = context.mouseX();
        int mouseY = context.mouseY();
        float partialTicks = 0.0f;
        super.drawContents(context);
        line(context, tr("preview", plan.action().getDisplayName()), 14, 0xFF7FE7D0);
        if (pages > 1) {
            String label = (page + 1) + "/" + pages;
            drawString(context, label, x + width - 53 - getStringWidth(label) / 2, y + 14, 0xFFFFFFFF);
        }
        line(context, tr(plan.crosshair() ? "single" : "area", plan.targets().size(), plan.pairs()), 35, 0xFFFFFFFF);
        String details = switch (plan.action()) {
            case CLEAR -> tr("output", plan.output().getDisplayName());
            case FILL -> tr("candidates", plan.items().get(0).getHoverName().getString(), plan.items().size());
            case COPY -> tr("source", plan.source().coordinates());
            case PACK -> tr("packInfo");
            case PROJECTION -> tr("projectionInfo");
        };
        line(context, details, 52, destructive ? 0xFFFF9070 : 0xFFDFE7EF);
        line(context, tr("excluded", plan.excluded(), plan.unloadedChunks()), 69, 0xFF9FB4CB);
        int first = page * capacity;
        for (int i = first; i < Math.min(first + capacity, plan.targets().size()); i++) {
            var target = plan.targets().get(i);
            int top = 94 + (i - first) * 17;
            String name = target.block().getName().getString() + (target.other() == null ? "" : " ×2");
            line(context, (i + 1) + ".  " + name + "   " + target.coordinates(), top, 0xFFDFE7EF);
            boolean near = target.reachable(Minecraft.getInstance());
            String label = tr(near ? "near" : "far");
            drawString(context, label, x + width - 15 - getStringWidth(label), y + top, near ? 0xFF7FE7D0 : 0xFFFFCE79);
        }
        line(context, tr(destructive ? "dropWarning" : "rangeInfo"), height - 54, 0xFFFFCE79);
    }

    private void line(GuiContext context, String text, int offset, int color) {
        drawString(context, text, x + 14, y + offset, color);
    }
}
