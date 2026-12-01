package com.ytdd9527.networksexpansion.api.cell;

import com.ytdd9527.networksexpansion.api.drive.CellUniqueness;
import com.ytdd9527.networksexpansion.api.storage.dao.CellSaleStore;
import com.ytdd9527.networksexpansion.implementation.items.drive.EnderChannelController;

import io.github.sefiraat.networks.Networks;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;

import me.ddggdd135.guguslimefunlib.GuguSlimefunLib;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 持仓物品是凭证；物品数量只从元件数据库快照及待回放 journal 读取。 */
public final class BulkCellSale {
    private static final Map<UUID, String> LOCKS = new ConcurrentHashMap<>();
    private static volatile boolean ready;

    private BulkCellSale() {}

    public static void loadLocks(Map<UUID, String> locks) {
        LOCKS.clear();
        LOCKS.putAll(locks);
        ready = true;
    }

    public static boolean locked(UUID uuid) {
        return uuid != null && (!ready || LOCKS.containsKey(uuid));
    }

    public static UUID identity(ItemStack item) {
        if (item == null
                || item.getAmount() != 1
                || !(SlimefunItem.getByItem(item) instanceof StorageCell registered))
            throw fail("请放入一枚已使用的普通或无限存储元件。");
        UUID uuid = StorageCell.getCellUUID(item);
        if (uuid == null) throw fail("这枚元件尚未启用，没有可核实的库存。");
        UUID server = CellPersistence.getServerUUID(item);
        if (server != null
                && (!Networks.getSupportedPluginManager().isGuguSlimefunLib()
                        || !server.equals(GuguSlimefunLib.getServerUUID())))
            throw fail("这枚元件不属于本服。");
        long cap = registered.registeredTypeLimit(),
                units = StorageCell.getCurrentPerTypeLimit(item);
        if (StorageCell.getPerTypeLimit(item) != cap
                || units < 1
                || units > CellPersistence.getMaxUnitsFor(cap)) throw fail("元件容量与注册等级不符。");
        return uuid;
    }

    public static Map<ItemStack, Long> probe(Player owner, ItemStack item) {
        UUID uuid = identity(item);
        requireFree(uuid, owner);
        Map<ItemStack, Long> goods = read(item, null).goods();
        if (goods.isEmpty()) throw fail("元件没有可核实的可售库存。");
        return goods;
    }

    public static Map<ItemStack, Long> current(ItemStack item, String order) {
        return read(item, order).goods();
    }

    private static CellSaleStore.View read(ItemStack item, String order) {
        UUID uuid = identity(item);
        var ledger = ledger(item);
        synchronized (ledger) {
            var view = store(uuid).read(uuid);
            if (view.claim() != null && !view.claim().order().equals(order))
                throw fail("元件正在被其他订单使用。");
            if (view.claim() == null && !positive(ledger).equals(view.goods()))
                throw fail("元件缓存和持久库存尚未一致，请稍后再试。");
            validate(item, view.goods());
            return view;
        }
    }

    public static void lock(ItemStack item, String order, Map<ItemStack, Long> expected) {
        UUID uuid = identity(item);
        validate(item, expected);
        var ledger = ledger(item);
        synchronized (ledger) {
            var db = store(uuid);
            var view = db.read(uuid);
            if (view.claim() == null) {
                requireFree(uuid, null);
                if (!positive(ledger).equals(expected)) throw fail("元件实存已经变化，请重新报价。");
            }
            String existing = LOCKS.putIfAbsent(uuid, order);
            if (existing != null && !existing.equals(order)) throw fail("元件已被其他订单托管。");
            try {
                db.lock(uuid, order, expected);
            } catch (RuntimeException error) {
                // 写线程超时后仍可能提交。排在该写入之后读取回执，再决定是否释放。
                var settled = db.read(uuid).claim();
                if (settled == null || !settled.order().equals(order)) LOCKS.remove(uuid, order);
                throw error;
            }
        }
    }

    public static boolean lockSaved(ItemStack item, String order) {
        var claim = read(item, order).claim();
        return claim != null && order.equals(claim.order());
    }

    public static void change(
            ItemStack item, String order, Map<ItemStack, Long> original, boolean restore) {
        UUID uuid = identity(item);
        validate(item, original);
        var ledger = ledger(item);
        synchronized (ledger) {
            var db = store(uuid);
            db.change(uuid, order, original, restore);
            var committed = db.read(uuid);
            if (committed.claim() == null
                    || !order.equals(committed.claim().order())
                    || !committed.goods().equals(restore ? original : Map.of()))
                throw fail("元件修改需要复核。");
            ledger.readBackSaleStock(committed.goods());
        }
    }

    public static boolean persisted(
            ItemStack item, String order, Map<ItemStack, Long> original, boolean restored) {
        UUID uuid = identity(item);
        var ledger = ledger(item);
        synchronized (ledger) {
            var view = store(uuid).read(uuid);
            if (view.claim() == null
                    || !order.equals(view.claim().order())
                    || view.claim().empty() == restored
                    || !view.goods().equals(restored ? original : Map.of())) return false;
            ledger.readBackSaleStock(view.goods());
            return true;
        }
    }

    public static void unlock(ItemStack item, String order) {
        UUID uuid = identity(item);
        var ledger = ledger(item);
        synchronized (ledger) {
            var db = store(uuid);
            var before = db.read(uuid);
            // 尚未拿锁的取消、已经完成的重复回调不得释放其他订单。
            if (before.claim() == null) {
                LOCKS.remove(uuid, order);
                return;
            }
            if (!order.equals(before.claim().order())) return;
            ledger.readBackSaleStock(before.goods());
            db.unlock(uuid, order);
            LOCKS.remove(uuid, order);
        }
    }

    private static CellLedger ledger(ItemStack item) {
        if (!ready || Networks.getCellStorageDatabase() == null) throw fail("元件数据库尚未就绪。");
        return StorageCell.loadCellCache(item, StorageCell.getPerTypeLimit(item));
    }

    private static CellSaleStore store(UUID uuid) {
        if (!ready || Networks.getCellStorageDatabase() == null) throw fail("元件数据库尚未就绪。");
        return Networks.getCellStorageDatabase().saleStore(uuid);
    }

    private static Map<ItemStack, Long> positive(CellLedger ledger) {
        var m = ledger.getAllItems();
        m.entrySet().removeIf(e -> e.getValue() == 0);
        return m;
    }

    private static void validate(ItemStack item, Map<ItemStack, Long> goods) {
        long cap = StorageCell.getPerTypeLimit(item);
        if (goods.size() > StorageCell.getCurrentPerTypeLimit(item)) throw fail("元件品种槽数据异常。");
        for (var count : goods.values()) if (count <= 0 || count > cap) throw fail("元件实存超出该档容量。");
    }

    private static void requireFree(UUID uuid, Player selecting) {
        if (locked(uuid)
                || CellMenu.isOpenForSale(uuid)
                || CellUniqueness.isMountedForSale(uuid)
                || EnderChannelController.getInstance().isBoundForSale(uuid))
            throw fail("请先关闭元件界面，将元件从驱动器和末影频道中卸下。");
        int copies = 0;
        for (Player p : Bukkit.getOnlinePlayers()) {
            for (ItemStack st : p.getInventory().getContents()) {
                if (st != null && uuid.equals(StorageCell.getCellUUID(st))) {
                    if (p != selecting || ++copies > 1 || st.getAmount() != 1)
                        throw fail("发现同仓号的其他实物，暂不能整仓出售。");
                }
            }
            if (uuid.equals(StorageCell.getCellUUID(p.getItemOnCursor()))) throw fail("元件仍在使用中。");
        }
    }

    private static IllegalArgumentException fail(String message) {
        return new IllegalArgumentException(message);
    }
}
