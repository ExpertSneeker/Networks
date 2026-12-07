package io.github.sefiraat.networks.network;

import org.bukkit.DyeColor;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GridShulkerWithdrawalTest {
    @BeforeAll
    static void setUp() {
        MockBukkit.mock();
    }

    @AfterAll
    static void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void allSeventeenShulkerBoxMaterialsAreBlocked() {
        assertTrue(GridItemRequest.blocksWithdrawal(new ItemStack(Material.SHULKER_BOX)));
        assertEquals(16, DyeColor.values().length);
        for (DyeColor color : DyeColor.values()) {
            Material type = Material.valueOf(color.name() + "_SHULKER_BOX");
            assertTrue(GridItemRequest.blocksWithdrawal(new ItemStack(type)), type.name());
        }
    }

    @Test
    void bundlesAndOrdinaryItemsKeepTheirWithdrawalPolicy() {
        assertFalse(GridItemRequest.blocksWithdrawal(new ItemStack(Material.BUNDLE)));
        assertFalse(GridItemRequest.blocksWithdrawal(new ItemStack(Material.BLUE_BUNDLE)));
        assertFalse(GridItemRequest.blocksWithdrawal(new ItemStack(Material.DIAMOND)));
        assertFalse(GridItemRequest.blocksWithdrawal(null));
    }
}
