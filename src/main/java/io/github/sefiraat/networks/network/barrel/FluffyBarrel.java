package io.github.sefiraat.networks.network.barrel;

import com.balugaq.netex.utils.BlockMenuUtil;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import com.ytdd9527.networksexpansion.api.assembly.AssemblyTransfer;
import io.github.sefiraat.networks.network.stackcaches.BarrelIdentity;
import io.github.sefiraat.networks.network.stackcaches.ItemRequest;
import io.github.sefiraat.networks.utils.StackUtils;
import io.ncbpfluffybear.fluffymachines.items.Barrel;
import lombok.Getter;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import me.mrCookieSlime.Slimefun.api.item_transport.ItemTransportFlow;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@Getter
public class FluffyBarrel extends BarrelIdentity {
    private final boolean voidExcess;

    public FluffyBarrel(@NotNull Location location, ItemStack itemStack, int amount, int limit, boolean voidExcess) {
        super(location, itemStack, amount, limit, BarrelType.FLUFFY);
        this.voidExcess = voidExcess;
        BlockMenu menu = StorageCacheUtils.getMenu(getLocation());
        Barrel barrel = (Barrel) StorageCacheUtils.getSfItem(getLocation());
        if (barrel != null) {
            barrel.updateMenu(getLocation().getBlock(), menu, true, (int) getLimit());
        }
    }

    @Nullable
    @Override
    public ItemStack requestItem(@NotNull ItemRequest itemRequest) {
        BlockMenu menu = StorageCacheUtils.getMenu(getLocation());
        if (menu == null) {
            return null;
        }

        int received = 0;
        ItemStack targetItem = itemRequest.getItemStack();
        for (int slot : getOutputSlot()) {
            ItemStack item = menu.getItemInSlot(slot);
            if (item == null || item.getType() == Material.AIR) {
                continue;
            }

            if (StackUtils.itemsMatch(item, targetItem)) {
                int max = Math.min(item.getAmount(), itemRequest.getAmount() - received);
                BlockMenuUtil.consumeItem(menu, slot, max);
                received += max;
            }
        }

        if (received <= 0) {
            return null;
        }

        return StackUtils.getAsQuantity(targetItem, received);
    }

    @Override
    public void depositItemStack(ItemStack @NotNull [] itemsToDeposit) {
        BlockMenu menu = StorageCacheUtils.getMenu(getLocation());
        if (menu == null) {
            return;
        }

        if (AssemblyTransfer.active()) {
            // The Fluffy ticker may discard the rest on its NEXT pass. An empty input
            // slot is not an acknowledgement from deep storage. Recheck on both the
            // cached-access and normal paths, including a second order in the same tick.
            for (ItemStack item : itemsToDeposit) {
                if (item == null || item.getType().isAir() || item.getAmount() <= 0) continue;
                int attempt = (int) Math.min(item.getAmount(), assemblyHeadroom(menu, item));
                if (attempt == 0) continue;
                ItemStack offered = item.clone();
                offered.setAmount(attempt);
                BlockMenuUtil.pushItem(menu, offered, getInputSlot());
                int accepted = attempt - offered.getAmount();
                if (accepted < 0 || accepted > attempt) throw new IllegalStateException("barrel receipt");
                if (accepted > 0) {
                    menu.markDirty();
                    item.setAmount(item.getAmount() - accepted);
                }
            }
            return;
        }
        BlockMenuUtil.pushItem(menu, itemsToDeposit, getInputSlot());
    }

    /** Current safe upper bound before the ordinary per-slot insertion check. */
    public long assemblyHeadroom(BlockMenu menu, ItemStack incoming) {
        if (!(StorageCacheUtils.getSfItem(getLocation()) instanceof Barrel barrel)) return 0;
        var block = menu.getBlock();
        int stored = barrel.getStored(block);
        if (stored <= 0 || !incoming.isSimilar(barrel.getStoredItem(block))) return 0;
        if (!Boolean.parseBoolean(StorageCacheUtils.getData(getLocation(), "trash"))) return Long.MAX_VALUE;
        long room = (long) barrel.getCapacity(block) - stored;
        for (int slot : getInputSlot()) {
            ItemStack staged = menu.getItemInSlot(slot);
            if (staged != null && !staged.getType().isAir()) room -= staged.getAmount();
        }
        return Math.max(0L, room);
    }

    /** Deep count excludes both real staging slots and the already withdrawn output stacks. */
    public long assemblyStock(BlockMenu menu) {
        if (!(StorageCacheUtils.getSfItem(getLocation()) instanceof Barrel barrel)) return getAmount();
        ItemStack template = getItemStack();
        if (template == null) return 0;
        var block = menu.getBlock();
        long units = Math.max(0, barrel.getStored(block));
        if (units > 0 && !template.isSimilar(barrel.getStoredItem(block))) return getAmount();
        return units + matching(menu, template, getInputSlot()) + matching(menu, template, getOutputSlot());
    }

    private static long matching(BlockMenu menu, ItemStack template, int[] slots) {
        long stock = 0;
        for (int slot : slots) {
            ItemStack item = menu.getItemInSlot(slot);
            if (item != null && template.isSimilar(item)) stock += item.getAmount();
        }
        return stock;
    }

    @Override
    public int[] getInputSlot() {
        BlockMenu menu = StorageCacheUtils.getMenu(getLocation());
        if (menu == null) {
            return new int[0];
        }
        return menu.getPreset().getSlotsAccessedByItemTransport(menu, ItemTransportFlow.INSERT, null);
    }

    @Override
    public int[] getOutputSlot() {
        BlockMenu menu = StorageCacheUtils.getMenu(getLocation());
        if (menu == null) {
            return new int[0];
        }
        return menu.getPreset().getSlotsAccessedByItemTransport(menu, ItemTransportFlow.WITHDRAW, null);
    }
}
