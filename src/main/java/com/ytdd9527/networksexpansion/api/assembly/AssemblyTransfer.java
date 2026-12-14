package com.ytdd9527.networksexpansion.api.assembly;

import com.balugaq.netex.utils.RootWriteLock;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import com.ytdd9527.networksexpansion.api.cell.VoidCellSupport;
import com.ytdd9527.networksexpansion.utils.ItemKey;
import io.github.sefiraat.networks.Networks;
import io.github.sefiraat.networks.network.NetworkRoot;
import io.github.sefiraat.networks.network.barrel.FluffyBarrel;
import io.github.sefiraat.networks.network.barrel.NetworkStorage;
import org.bukkit.Bukkit;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/** Narrow scope around assembly's native network ops only. Never set an unscoped void or access override. */
public final class AssemblyTransfer {
    private static volatile Thread owner;

    private AssemblyTransfer() {}

    public static boolean active() {
        return owner == Thread.currentThread();
    }

    // markDirty invalidates the item map, but the root can still hold a barrel identity
    // captured before a same-tick deposit. Apply a private delta to KEEP only. Never
    // publish our view (including Fluffy staging slots) to other network consumers.
    static Map<ItemKey, Long> barrelAdjustments(NetworkRoot root) {
        Map<ItemKey, Long> changes = new HashMap<>();
        for (var cached : root.getOutputAbleBarrels()) {
            var sample = cached.getItemStack();
            if (sample == null || sample.getType().isAir()) continue;
            if (cached instanceof NetworkStorage) {
                var menu = StorageCacheUtils.getMenu(cached.getLocation());
                if (menu == null) continue;
                var live = NetworkRoot.getNetworkStorage(menu);
                if (live == null || live.getItemStack() == null) continue;
                if (cached.getAmount() == live.getAmount() && sample.isSimilar(live.getItemStack())) continue;
                changes.merge(ItemKey.exact(sample), -cached.getAmount(), Math::addExact);
                changes.merge(ItemKey.exact(live.getItemStack()), live.getAmount(), Math::addExact);
            } else if (Networks.getSupportedPluginManager().isFluffyMachines() && cached instanceof FluffyBarrel fluffy) {
                var menu = StorageCacheUtils.getMenu(cached.getLocation());
                if (menu == null) continue;
                long difference = fluffy.assemblyStock(menu) - cached.getAmount();
                if (difference != 0) changes.merge(ItemKey.exact(sample), difference, Math::addExact);
            }
        }
        return changes;
    }

    static <T> T run(Supplier<T> operation) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("assembly off server thread");
        synchronized (RootWriteLock.get()) {
            if (owner != null) throw new IllegalStateException("assembly re-entry");
            owner = Thread.currentThread();
            VoidCellSupport.suspend();
            try {
                return operation.get();
            } finally {
                owner = null;
                VoidCellSupport.resume();
            }
        }
    }
}
