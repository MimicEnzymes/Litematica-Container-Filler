package com.mimicenzymes.litematicafiller.mixin;

import com.mimicenzymes.litematicafiller.config.Configs;
import com.mimicenzymes.litematicafiller.core.MaterialReplacementUi;
import com.mimicenzymes.litematicafiller.materials.FillMaterialCalculator;
import com.mimicenzymes.litematicafiller.materials.MaterialListReplacementRefresh;
import com.mimicenzymes.litematicafiller.materials.MaterialListView;
import fi.dy.masa.litematica.gui.GuiMaterialList;
import fi.dy.masa.litematica.gui.widgets.WidgetListMaterialList;
import fi.dy.masa.litematica.gui.widgets.WidgetMaterialListEntry;
import fi.dy.masa.litematica.materials.MaterialListBase;
import fi.dy.masa.litematica.materials.MaterialListEntry;
import fi.dy.masa.malilib.gui.GuiListBase;
import fi.dy.masa.malilib.gui.button.ButtonBase;
import fi.dy.masa.malilib.gui.button.ButtonGeneric;
import fi.dy.masa.malilib.util.StringUtils;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Map;

@Mixin(value = GuiMaterialList.class, remap = false, priority = 900)
public abstract class GuiMaterialListMixin extends GuiListBase<MaterialListEntry, WidgetMaterialListEntry, WidgetListMaterialList>
        implements MaterialListReplacementRefresh {

    @Shadow @Final private MaterialListBase materialList;

    @Unique private static final int LCF_REFRESH_INTERVAL_TICKS = 10;
    @Unique private int lcf$refreshTicks;
    @Unique private int lcf$replacementVersion = -1;
    @Unique private Map<FillMaterialCalculator.ItemStackKey, List<BlockPos>> lcf$locations = Map.of();

    protected GuiMaterialListMixin(int x, int y) {
        super(x, y);
    }

    @Override
    public List<BlockPos> lcf$getMaterialLocations(FillMaterialCalculator.ItemStackKey key) {
        return lcf$locations.getOrDefault(key, List.of());
    }

    @Override
    public void lcf$tickMaterialList() {
        if (FillMaterialCalculator.listMode == 0 || ++lcf$refreshTicks < LCF_REFRESH_INTERVAL_TICKS) return;
        lcf$refreshTicks = 0;
        FillMaterialCalculator.syncMaterialReplacementRules();
        boolean changed = lcf$replacementVersion != FillMaterialCalculator.getMaterialReplacementVersion();
        if (changed || FillMaterialCalculator.hasMissingData) {
            lcf$refreshRows(changed);
        }
    }

    @Override
    public void lcf$refreshMaterialReplacementList() {
        if (Configs.ENABLE_MOD.getBooleanValue() && FillMaterialCalculator.listMode != 0) {
            lcf$refreshRows(true);
        }
    }

    @Unique
    private void lcf$refreshRows(boolean force) {
        if (!lcf$updateView(force)) return;
        WidgetListMaterialList widget = this.getListWidget();
        int scroll = widget.getScrollbar().getValue();
        widget.refreshEntries();
        widget.getScrollbar().setValue(scroll);
    }

    @Unique
    private boolean lcf$updateView(boolean force) {
        if (lcf$isQuickCraftList()) return false;
        MaterialListView view = (MaterialListView) materialList;
        int mode = FillMaterialCalculator.listMode;
        if (mode == 0 || !Configs.ENABLE_MOD.getBooleanValue()) {
            lcf$locations = Map.of();
            view.lcf$showRows(null);
            return true;
        }

        List<MaterialListEntry> blocks = view.lcf$getBlockRows();
        lcf$locations = FillMaterialCalculator.calculate(this, true, blocks);
        lcf$replacementVersion = FillMaterialCalculator.getMaterialReplacementVersion();
        List<MaterialListEntry> containers = FillMaterialCalculator.getCustomMaterialList(materialList);
        List<MaterialListEntry> rows = mode == 1 ? containers : FillMaterialCalculator.mergeLists(blocks, containers);
        if (!force && MaterialListView.sameRows(materialList.getMaterialsAll(), rows)) return false;
        view.lcf$showRows(rows);
        return true;
    }

    // Prepare the rows before malilib initializes its widget, including after a new count completes.
    @Inject(method = "initGui", at = @At("HEAD"))
    private void lcf$prepareView(CallbackInfo ci) {
        lcf$refreshTicks = 0;
        lcf$updateView(true);
    }

    @Inject(method = "initGui", at = @At("RETURN"))
    private void onInitGui(CallbackInfo ci) {
        if (Configs.ENABLE_MOD.getBooleanValue() && !lcf$isQuickCraftList()) mimic_addToggleButton();
    }

    @Unique
    private boolean lcf$isQuickCraftList() {
        return materialList.getClass().getName().startsWith("com.yiyihehe.quickcraft.");
    }

    @Unique
    private void mimic_addToggleButton() {
        String text = StringUtils.translate("litematica_container_filler.gui.button.mode_blocks_only");
        if (FillMaterialCalculator.listMode == 1) text = StringUtils.translate("litematica_container_filler.gui.button.mode_containers_only");
        else if (FillMaterialCalculator.listMode == 2) text = StringUtils.translate("litematica_container_filler.gui.button.mode_both");

        String clearText = StringUtils.translate("litematica_container_filler.gui.button.clear_schematic_replacements");
        int clearWidth = mimic_getButtonWidth(clearText, 44);
        int toggleWidth = mimic_getButtonWidth(text, 44);

        // Litematica places the multiplier on the first row. Other mods can add
        // buttons on any of the existing toolbar rows before this injection runs.
        int multiplierWidth = 56 + getStringWidth(StringUtils.translate("litematica.gui.label.material_list.multiplier"));
        int maxX = 10;
        int targetY = 26;
        int bestSpace = Integer.MIN_VALUE;
        List<ButtonBase> buttons = this.widgets.stream()
                .filter(ButtonBase.class::isInstance)
                .map(ButtonBase.class::cast)
                .toList();
        for (ButtonBase row : buttons) {
            int y = row.getY();
            if (y < 20 || y > 76) continue;
            int right = 10;
            for (ButtonBase btn : buttons) {
                if (btn.getY() < y + 20 && btn.getY() + btn.getHeight() > y) {
                    right = Math.max(right, btn.getX() + btn.getWidth());
                }
            }
            int space = getScreenWidth() - right - (y < 45 ? multiplierWidth : 12);
            if (space > bestSpace) {
                bestSpace = space;
                maxX = right;
                targetY = y;
                if (space >= clearWidth + toggleWidth + 2) break;
            }
        }
        ButtonGeneric clearBtn = new ButtonGeneric(maxX + 1, targetY, clearWidth, 20, clearText);
        clearBtn.setEnabled(MaterialReplacementUi.findSchematicKey((GuiMaterialList) (Object) this) != null);
        clearBtn.setHoverStrings(StringUtils.translate("litematica_container_filler.gui.tooltip.clear_schematic_replacements"));

        this.addButton(clearBtn, (button, mouseButton) -> {
            MaterialReplacementUi.clearCurrentSchematicReplacementRules((GuiMaterialList) (Object) this);
            return true;
        });

        ButtonGeneric toggleBtn = new ButtonGeneric(maxX + clearWidth + 2, targetY, toggleWidth, 20, text);
        toggleBtn.setHoverStrings(StringUtils.translate("litematica_container_filler.gui.tooltip.material_list_mode"));

        this.addButton(toggleBtn, (button, mouseButton) -> {
            FillMaterialCalculator.listMode = (FillMaterialCalculator.listMode + 1) % 3;
            FillMaterialCalculator.isFillMode = (FillMaterialCalculator.listMode != 0);
            int scroll = this.getListWidget().getScrollbar().getValue();
            this.initGui();
            this.getListWidget().getScrollbar().setValue(scroll);
            return true;
        });
    }

    @Unique
    private int mimic_getButtonWidth(String text, int minWidth) {
        return Math.max(minWidth, this.getStringWidth(text) + 12);
    }
}
