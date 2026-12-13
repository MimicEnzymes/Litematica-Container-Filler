package com.mimicenzymes.litematicafiller.tool;

import fi.dy.masa.malilib.config.IConfigOptionListEntry;
import fi.dy.masa.malilib.util.StringUtils;
import java.util.Locale;

public enum BatchAction implements IConfigOptionListEntry {
    PROJECTION, FILL, COPY, PACK, CLEAR;

    @Override public String getStringValue() { return name().toLowerCase(Locale.ROOT); }
    @Override public String getDisplayName() { return StringUtils.translate("litematica_container_filler.batch." + getStringValue()); }
    @Override public BatchAction cycle(boolean forward) {
        return values()[Math.floorMod(ordinal() + (forward ? 1 : -1), values().length)];
    }
    @Override public BatchAction fromString(String value) {
        for (BatchAction action : values()) if (action.name().equalsIgnoreCase(value)) return action;
        return PROJECTION;
    }
}
