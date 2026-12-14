package com.balugaq.netex.utils;

import com.balugaq.netex.api.data.VanillaInventoryWrapper;
import com.balugaq.netex.api.enums.TransportMode;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import com.xzavier0722.mc.plugin.slimefuncomplib.event.cargo.CargoInsertEvent;
import com.xzavier0722.mc.plugin.slimefuncomplib.event.cargo.CargoOperationEvent;
import com.xzavier0722.mc.plugin.slimefuncomplib.event.cargo.CargoWithdrawEvent;
import io.github.sefiraat.networks.utils.StackUtils;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.inventory.FurnaceInventory;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 原版熔炉外形、但本身是 Slimefun 方块（没有 BlockMenu）的机器，例如远古熔炉。
 *
 * <p>这类机器把超出原生三格的原料和成品存在自己的缓冲里，只在 Slimefun 货运的
 * {@link CargoInsertEvent}/{@link CargoWithdrawEvent} 时把缓冲与三格互相倒换。Networks 的链式/原版传输以前直接改三格、
 * 不发事件，所以每次运行最多一组 64 进、一组 64 出，缓冲形同虚设。
 *
 * <p>这里对这类目标按 Slimefun 货运的方式先发事件，再做一次原来的单次搬运，重复到搬不动或达到配额为止：
 * 每轮的数量仍受原生槽位堆叠上限约束（不往格子里塞超过堆叠的数量），总量不超过机器原有的配额；
 * 事件被取消时只做原来那一次搬运，行为与修复前相同。
 */
public final class SlimefunFurnaceBulk {
    /** 每次运行、每个模板最多倒换的轮数。十倍档缓冲 400 + 原生格 64，约 8 轮。 */
    static final int MAX_ROUNDS = 16;

    private SlimefunFurnaceBulk() {}

    /** 目标是不是“原版熔炉外形的 Slimefun 方块”：是则返回它的熔炉物品栏。 */
    public static @Nullable FurnaceInventory of(@NotNull BlockMenu menu) {
        if (!(menu instanceof VanillaInventoryWrapper wrapper)) {
            return null;
        }
        if (!(wrapper.toInventory() instanceof FurnaceInventory furnace)) {
            return null;
        }
        var data = StorageCacheUtils.getBlock(menu.getLocation());
        return data != null && !isSoulGenerator(data.getSfId()) ? furnace : null;
    }

    /** 魂灵熔炉是无物品栏的发电机。按已登记 ID 判断，不按外观或显示名猜测。 */
    public static boolean isSoulGenerator(@Nullable String id) {
        return "COREAGES_SOUL_FURNACE_1".equals(id)
            || "COREAGES_SOUL_FURNACE_2".equals(id)
            || "COREAGES_SOUL_FURNACE_3".equals(id);
    }

    /** 模式里的数量是“本次最多搬多少”的那几种，才按轮重复；其余模式（定量保留、点对点、虚空、只填空格）保持单次。 */
    static boolean quotaMode(@NotNull TransportMode mode) {
        return switch (mode) {
            case NONE, NONNULL_ONLY, FIRST_ONLY, LAST_ONLY, FIRST_STOP, LAZY -> true;
            default -> false;
        };
    }

    /** 按 Slimefun 货运的顺序先通知目标；返回 false 表示被取消。 */
    static boolean announce(boolean insert, @NotNull FurnaceInventory inv) {
        if (!Bukkit.isPrimaryThread()) {
            return false; // 事件只能在主线程发；异步调用者保持修复前的单次搬运
        }
        Block block = inv.getLocation() == null ? null : inv.getLocation().getBlock();
        if (block == null) {
            return false;
        }
        CargoOperationEvent event = insert
            ? new CargoInsertEvent(block, block, inv)
            : new CargoWithdrawEvent(block, block, inv);
        Bukkit.getPluginManager().callEvent(event);
        return !event.isCancelled();
    }

    static long count(@NotNull FurnaceInventory inv, @NotNull ItemStack template, int... slots) {
        long n = 0;
        for (int slot : slots) {
            ItemStack item = inv.getItem(slot);
            if (item != null && !item.getType().isAir() && StackUtils.itemsMatch(template, item)) {
                n += item.getAmount();
            }
        }
        return n;
    }

    static long result(@NotNull FurnaceInventory inv) {
        ItemStack item = inv.getResult();
        return item == null || item.getType().isAir() ? 0 : item.getAmount();
    }
}
