package com.mimicenzymes.litematicafiller.materials;

import fi.dy.masa.litematica.materials.MaterialListEntry;
import it.unimi.dsi.fastutil.Hash;

import java.util.List;
import java.util.Objects;

/** The block counts belong to one Litematica list and survive reopening its GUI. */
public interface MaterialListView {
    // Counts change on a recount. Only the item and its components identify a material.
    Hash.Strategy<MaterialListEntry> ITEM_AND_COMPONENTS = new Hash.Strategy<>() {
        @Override
        public int hashCode(MaterialListEntry entry) {
            if (entry == null) return 0;
            var stack = entry.getStack();
            return 31 * stack.getItem().hashCode() + stack.getComponents().hashCode();
        }

        @Override
        public boolean equals(MaterialListEntry a, MaterialListEntry b) {
            return a == b || (a != null && b != null
                    && a.getStack().getItem() == b.getStack().getItem()
                    && Objects.equals(a.getStack().getComponents(), b.getStack().getComponents()));
        }
    };

    List<MaterialListEntry> lcf$getBlockRows();

    boolean lcf$hasCustomRows();

    /** Pass null to restore the block list. A computed container view may legitimately be empty. */
    void lcf$showRows(List<MaterialListEntry> rows);

    static boolean sameRows(List<MaterialListEntry> left, List<MaterialListEntry> right) {
        if (left.size() != right.size()) return false;
        for (int i = 0; i < left.size(); i++) {
            MaterialListEntry a = left.get(i);
            MaterialListEntry b = right.get(i);
            if (a == b) continue;
            if (!ITEM_AND_COMPONENTS.equals(a, b)
                    || a.getCountTotal() != b.getCountTotal()
                    || a.getCountMissing() != b.getCountMissing()
                    || a.getCountMismatched() != b.getCountMismatched()
                    || a.getCountAvailable() != b.getCountAvailable()) return false;
        }
        return true;
    }
}
