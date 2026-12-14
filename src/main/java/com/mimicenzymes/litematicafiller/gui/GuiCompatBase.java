package com.mimicenzymes.litematicafiller.gui;

import java.util.function.BiConsumer;
import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.gui.button.ButtonBase;

/** Adapts legacy void button callbacks for MaLiLib 26.4's handled-action contract. */
public abstract class GuiCompatBase extends GuiBase {
    public <T extends ButtonBase> T addButtonCompat(T button, BiConsumer<? super T, Integer> listener) {
        return super.addButton(button, (clicked, mouseButton) -> {
            @SuppressWarnings("unchecked") T typed = (T) clicked;
            listener.accept(typed, mouseButton);
            return true;
        });
    }
}
