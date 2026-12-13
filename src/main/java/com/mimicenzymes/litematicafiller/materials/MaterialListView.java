package com.mimicenzymes.litematicafiller.materials;

import fi.dy.masa.litematica.materials.MaterialListEntry;

import java.util.List;
import java.util.Objects;

/** The block counts belong to one Litematica list and survive reopening its GUI. */
public interface MaterialListView {
    List<MaterialListEntry> lcf$getBlockRows();

    /** Pass null to restore the block list. A computed container view may legitimately be empty. */
    void lcf$showRows(List<MaterialListEntry> rows);

    static boolean sameRows(List<MaterialListEntry> left, List<MaterialListEntry> right) {
        if (left.size() != right.size()) return false;
        for (int i = 0; i < left.size(); i++) {
            MaterialListEntry a = left.get(i);
            MaterialListEntry b = right.get(i);
            if (a == b) continue;
            if (a.getStack().getItem() != b.getStack().getItem()
                    || !Objects.equals(a.getStack().getComponents(), b.getStack().getComponents())
                    || a.getCountTotal() != b.getCountTotal()
                    || a.getCountMissing() != b.getCountMissing()
                    || a.getCountMismatched() != b.getCountMismatched()
                    || a.getCountAvailable() != b.getCountAvailable()) return false;
        }
        return true;
    }
}
