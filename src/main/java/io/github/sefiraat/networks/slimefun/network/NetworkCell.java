package io.github.sefiraat.networks.slimefun.network;

import com.balugaq.netex.utils.RootWriteLock;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.sefiraat.networks.network.NodeType;
import io.github.sefiraat.networks.slimefun.NetworkSlimefunItems;
import io.github.thebusybiscuit.slimefun4.api.items.ItemGroup;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.recipes.RecipeType;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.libraries.dough.protection.Interaction;
import lombok.Setter;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenuPreset;
import me.mrCookieSlime.Slimefun.api.item_transport.ItemTransportFlow;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

@Setter
public class NetworkCell extends NetworkObject {

    public static final List<Integer> SLOTS = new ArrayList<>();
    private static final String KEY_UUID = "display-uuid";
    public static final String BULK_ORDER = "coreages_bulk_order";

    static {
        for (int i = 0; i < 54; i++) {
            SLOTS.add(i);
        }
    }

    private boolean useSpecialModel = false;

    public NetworkCell(
        @NotNull ItemGroup itemGroup,
        @NotNull SlimefunItemStack item,
        @NotNull RecipeType recipeType,
        ItemStack[] recipe) {
        super(itemGroup, item, recipeType, recipe, NodeType.CELL);
        for (int slot : SLOTS) {
            this.getSlotsToDrop().add(slot);
        }
    }

    public static boolean isSaleReserved(Location location) {
        var data = StorageCacheUtils.getBlock(location);
        if (data == null || !data.isDataLoaded()) return true;
        return hasBulkOrder(data);
    }

    private static boolean hasBulkOrder(SlimefunBlockData data) {
        String order = data.getData(BULK_ORDER);
        return order != null && !order.isEmpty();
    }

    /** Final validation for one cell read under RootWriteLock. Replacement must invalidate the read. */
    public static boolean isReservedOrDetached(@NotNull BlockMenu menu, @NotNull SlimefunBlockData expected) {
        var active = StorageCacheUtils.getBlock(menu.getLocation());
        return active == null || active != expected || !active.isDataLoaded() || active.isPendingRemove()
            || active.getBlockMenu() != menu || hasBulkOrder(active);
    }

    @Override
    protected void onBreak(BlockBreakEvent event) {
        // Slimefun already marks every block pending removal before calling this handler.
        synchronized (RootWriteLock.get()) {
            if (isSaleReserved(event.getBlock().getLocation())) {
                event.setCancelled(true);
                return;
            }
            super.onBreak(event);
        }
    }

    @Override
    public void postRegister() {
        new BlockMenuPreset(this.getId(), this.getItemName()) {

            @Override
            public void init() {
                setSize(54);
            }

            @Override
            public boolean canOpen(@NotNull Block block, @NotNull Player player) {
                return !isSaleReserved(block.getLocation()) && (player.hasPermission("slimefun.inventory.bypass")
                    || (NetworkSlimefunItems.NETWORK_CELL.canUse(player, false)
                    && Slimefun.getProtectionManager()
                    .hasPermission(player, block.getLocation(), Interaction.INTERACT_BLOCK)));
            }

            @Override
            public int[] getSlotsAccessedByItemTransport(ItemTransportFlow flow) {
                // fix item dupe https://b23.tv/BV1ZMXuBpEAz
                return new int[0];
            }
        };
    }
}
