package com.ytdd9527.networksexpansion.api.storage.dao;

import com.ytdd9527.networksexpansion.api.storage.template.ItemKeyTplIdBridge;
import com.ytdd9527.networksexpansion.api.storage.write.WriteStrategy;
import com.ytdd9527.networksexpansion.core.managers.ConnectionManager;
import com.ytdd9527.networksexpansion.utils.CRC32Utils;
import com.ytdd9527.networksexpansion.utils.ItemKey;

import org.bukkit.inventory.ItemStack;

import java.sql.*;
import java.util.*;

/** 整仓出售同步写入原有 journal；仓锁与数量变化共用同一 SQLite 事务。 */
public final class CellSaleStore {
    public record Claim(String order, boolean empty) {}

    public record View(Claim claim, Map<ItemStack, Long> goods) {}

    private final ConnectionManager connections;
    private final ItemKeyTplIdBridge templates;
    private final WriteStrategy writer;

    public CellSaleStore(
            ConnectionManager connections, ItemKeyTplIdBridge templates, WriteStrategy writer) {
        this.connections = connections;
        this.templates = templates;
        this.writer = writer;
    }

    public Map<UUID, String> init() {
        return transact(
                conn -> {
                    try (Statement s = conn.createStatement()) {
                        s.executeUpdate(
                                "CREATE TABLE IF NOT EXISTS bulk_cell_claim (cell_uuid TEXT PRIMARY"
                                    + " KEY, order_id TEXT NOT NULL, empty INTEGER NOT NULL)");
                        s.executeUpdate(
                                "CREATE TABLE IF NOT EXISTS bulk_cell_line (cell_uuid TEXT NOT"
                                    + " NULL, tpl_id INTEGER NOT NULL, amount INTEGER NOT NULL,"
                                    + " PRIMARY KEY(cell_uuid,tpl_id))");
                        Map<UUID, String> active = new HashMap<>();
                        try (ResultSet rs =
                                s.executeQuery("SELECT cell_uuid,order_id FROM bulk_cell_claim")) {
                            while (rs.next())
                                active.put(UUID.fromString(rs.getString(1)), rs.getString(2));
                        }
                        return active;
                    }
                });
    }

    public View read(UUID uuid) {
        return transact(conn -> new View(claim(conn, uuid), goods(quantities(conn, uuid))));
    }

    public void lock(UUID uuid, String order, Map<ItemStack, Long> expected) {
        transact(
                conn -> {
                    Claim have = claim(conn, uuid);
                    if (have != null) {
                        require(order.equals(have.order()), "元件已经被其他订单托管。");
                        return null;
                    }
                    var lines = quantities(conn, uuid);
                    require(
                            !expected.isEmpty() && expected.equals(goods(lines)),
                            "元件实际库存已变动，请重新报价。");
                    try (PreparedStatement s =
                            conn.prepareStatement("INSERT INTO bulk_cell_claim VALUES (?,?,0)")) {
                        s.setString(1, uuid.toString());
                        s.setString(2, order);
                        s.executeUpdate();
                    }
                    try (PreparedStatement s =
                            conn.prepareStatement(
                                    "INSERT INTO bulk_cell_line(cell_uuid,tpl_id,amount)"
                                        + " VALUES(?,?,?)")) {
                        for (var entry : lines.entrySet()) {
                            s.setString(1, uuid.toString());
                            s.setLong(2, entry.getKey());
                            s.setLong(3, entry.getValue());
                            s.addBatch();
                        }
                        s.executeBatch();
                    }
                    return null;
                });
    }

    public void change(UUID uuid, String order, Map<ItemStack, Long> original, boolean restored) {
        transact(
                conn -> {
                    Claim held = claim(conn, uuid);
                    require(held != null && order.equals(held.order()), "元件订单锁不符。");
                    Map<ItemStack, Long> now = goods(quantities(conn, uuid));
                    require(now.equals(held.empty() ? Map.of() : original), "元件持久化库存与订单不符。");
                    var lines = new TreeMap<Long, Long>();
                    try (PreparedStatement s =
                            conn.prepareStatement(
                                    "SELECT tpl_id,amount FROM bulk_cell_line WHERE cell_uuid=?"
                                        + " ORDER BY tpl_id")) {
                        s.setString(1, uuid.toString());
                        try (ResultSet rows = s.executeQuery()) {
                            while (rows.next()) lines.put(rows.getLong(1), rows.getLong(2));
                        }
                    }
                    require(!lines.isEmpty() && goods(lines).equals(original), "元件收据与原始库存不符。");
                    if (held.empty() != restored) return null;
                    long time = System.currentTimeMillis();
                    try (PreparedStatement s =
                            conn.prepareStatement(
                                    "INSERT INTO"
                                        + " journal(cell_uuid,op,tpl_id,new_amount,crc32,timestamp,applied)"
                                        + " VALUES(?,?,?,?,?,?,0)")) {
                        for (var entry : lines.entrySet()) {
                            long id = entry.getKey();
                            require(id > 0, "元件货物模板无法确认。");
                            char op = restored ? 'P' : 'R';
                            Long amount = restored ? entry.getValue() : null;
                            s.setString(1, uuid.toString());
                            s.setString(2, String.valueOf(op));
                            s.setLong(3, id);
                            if (amount == null) s.setNull(4, Types.BIGINT);
                            else s.setLong(4, amount);
                            s.setInt(5, CRC32Utils.computeJournal(uuid.toString(), op, id, amount));
                            s.setLong(6, time);
                            s.addBatch();
                        }
                        s.executeBatch();
                    }
                    try (PreparedStatement s =
                            conn.prepareStatement(
                                    "UPDATE bulk_cell_claim SET empty=? WHERE cell_uuid=? AND"
                                        + " order_id=?")) {
                        s.setInt(1, restored ? 0 : 1);
                        s.setString(2, uuid.toString());
                        s.setString(3, order);
                        require(s.executeUpdate() == 1, "元件锁变更失败。");
                    }
                    return null;
                });
    }

    public void unlock(UUID uuid, String order) {
        transact(
                conn -> {
                    try (PreparedStatement s =
                            conn.prepareStatement(
                                    "DELETE FROM bulk_cell_claim WHERE cell_uuid=? AND"
                                        + " order_id=?")) {
                        s.setString(1, uuid.toString());
                        s.setString(2, order);
                        if (s.executeUpdate() == 1) {
                            try (PreparedStatement lines =
                                    conn.prepareStatement(
                                            "DELETE FROM bulk_cell_line WHERE cell_uuid=?")) {
                                lines.setString(1, uuid.toString());
                                lines.executeUpdate();
                            }
                        }
                    }
                    return null;
                });
    }

    private static Claim claim(Connection conn, UUID uuid) throws SQLException {
        try (PreparedStatement s =
                conn.prepareStatement(
                        "SELECT order_id,empty FROM bulk_cell_claim WHERE cell_uuid=?")) {
            s.setString(1, uuid.toString());
            try (ResultSet rows = s.executeQuery()) {
                return rows.next() ? new Claim(rows.getString(1), rows.getBoolean(2)) : null;
            }
        }
    }

    private Map<Long, Long> quantities(Connection conn, UUID uuid) throws SQLException {
        // 尚未 checkpoint 的 journal 记录覆盖快照，同一事务读取两张表。
        String key = uuid.toString();
        Map<Long, Long> values = new TreeMap<>();
        try (PreparedStatement s =
                conn.prepareStatement(
                        "SELECT tpl_id,amount,crc32 FROM cell_items WHERE cell_uuid=?")) {
            s.setString(1, key);
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    long template = rs.getLong(1), amount = rs.getLong(2);
                    require(
                            template > 0
                                    && amount > 0
                                    && CRC32Utils.computeCellItem(key, template, amount)
                                            == rs.getInt(3),
                            "元件快照校验未通过。");
                    values.put(template, amount);
                }
            }
        }
        try (PreparedStatement s =
                conn.prepareStatement(
                        "SELECT tpl_id,op,new_amount,crc32 FROM journal WHERE cell_uuid=? AND"
                            + " applied=0 ORDER BY journal_id")) {
            s.setString(1, key);
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    long template = rs.getLong(1);
                    String opcode = rs.getString(2);
                    long raw = rs.getLong(3);
                    Long amount = rs.wasNull() ? null : raw;
                    require(
                            template > 0 && ("P".equals(opcode) || "R".equals(opcode)),
                            "元件日志记录无效。");
                    char op = opcode.charAt(0);
                    require(
                            CRC32Utils.computeJournal(key, op, template, amount) == rs.getInt(4),
                            "元件日志校验未通过。");
                    if (op == 'R') values.remove(template);
                    else {
                        require(amount != null && amount > 0, "元件数量无效。");
                        values.put(template, amount);
                    }
                }
            }
        }
        return values;
    }

    private Map<ItemStack, Long> goods(Map<Long, Long> values) {
        Map<ItemStack, Long> result = new LinkedHashMap<>();
        for (var entry : values.entrySet()) {
            ItemKey template = templates.resolveKey(entry.getKey());
            require(template != null, "元件物品模板未能读取。");
            ItemStack sample = template.getItemStack().asOne();
            require(
                    !sample.getType().isAir() && result.put(sample, entry.getValue()) == null,
                    "元件物品模板冲突。");
        }
        return Collections.unmodifiableMap(result);
    }

    @FunctionalInterface
    private interface Action<T> {
        T run(Connection conn) throws SQLException;
    }

    private <T> T transact(Action<T> action) {
        return writer.runExclusive(
                () -> {
                    try (Connection conn = connections.getConnection()) {
                        conn.setAutoCommit(false);
                        try {
                            T result = action.run(conn);
                            conn.commit();
                            return result;
                        } catch (SQLException | RuntimeException ex) {
                            conn.rollback();
                            throw ex;
                        }
                    } catch (SQLException e) {
                        throw new IllegalStateException("元件数据库事务未完成。", e);
                    }
                });
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }
}
