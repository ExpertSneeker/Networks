package com.balugaq.netex.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SlimefunFurnaceBulkTest {
    @Test
    void onlyTheThreeRegisteredGeneratorsHaveNoInput() {
        for (int tier = 1; tier <= 3; tier++) {
            assertTrue(SlimefunFurnaceBulk.isSoulGenerator("COREAGES_SOUL_FURNACE_" + tier));
        }
        for (String id : new String[] {null, "", "COREAGES_ANCIENT_FURNACE", "COREAGES_ANCIENT_FURNACE_10X",
            "CARBONADO_EDGED_FURNACE", "COREAGES_SOUL_FURNACE_10", "COREAGES_SOUL_FURNACE_1_UPGRADED"}) {
            assertFalse(SlimefunFurnaceBulk.isSoulGenerator(id));
        }
    }
}
