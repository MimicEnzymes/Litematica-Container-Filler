package com.mimicenzymes.litematicafiller.materials;

import net.minecraft.util.math.BlockPos;

import java.util.List;

public interface MaterialListReplacementRefresh {
    List<BlockPos> lcf$getMaterialLocations(FillMaterialCalculator.ItemStackKey key);

    void lcf$refreshMaterialReplacementList();

    void lcf$tickMaterialList();
}
