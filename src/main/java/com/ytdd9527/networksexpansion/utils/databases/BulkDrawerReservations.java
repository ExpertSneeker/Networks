package com.ytdd9527.networksexpansion.utils.databases;

import io.github.sefiraat.networks.Networks;

import java.sql.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Detached drawers can also be accessed by the assembler. Keep reservation ownership across
 * restarts.
 */
public final class BulkDrawerReservations {
    private BulkDrawerReservations() {}

    private static final ConcurrentHashMap<Integer, String> owners = new ConcurrentHashMap<>();
    private static volatile boolean loaded;

    private static Connection open() throws SQLException {
        var file = Networks.getInstance().getDataFolder().toPath().resolve("BulkReservations.db");
        return DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
    }

    private static synchronized void load() {
        if (loaded) return;
        try (var c = open();
                var st = c.createStatement()) {
            st.execute(
                    "CREATE TABLE IF NOT EXISTS reservation(drawer INTEGER PRIMARY KEY, sale TEXT"
                            + " NOT NULL)");
            try (var rows = st.executeQuery("SELECT drawer,sale FROM reservation")) {
                while (rows.next()) owners.put(rows.getInt(1), rows.getString(2));
            }
            loaded = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read drawer reservations", e);
        }
    }

    public static boolean reserved(int drawer) {
        if (!loaded) load();
        return owners.containsKey(drawer);
    }

    public static boolean owns(int drawer, String sale) {
        if (!loaded) load();
        return sale.equals(owners.get(drawer));
    }

    public static synchronized void hold(int drawer, String sale) {
        if (owns(drawer, sale)) return;
        try (var c = open();
                var st = c.prepareStatement("INSERT INTO reservation VALUES(?,?)")) {
            st.setInt(1, drawer);
            st.setString(2, sale);
            st.executeUpdate();
            owners.put(drawer, sale);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot reserve drawer", e);
        }
    }

    public static synchronized void release(int drawer, String sale) {
        if (!owns(drawer, sale)) return;
        try (var c = open();
                var st = c.prepareStatement("DELETE FROM reservation WHERE drawer=? AND sale=?")) {
            st.setInt(1, drawer);
            st.setString(2, sale);
            st.executeUpdate();
            owners.remove(drawer, sale);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot release drawer", e);
        }
    }
}
