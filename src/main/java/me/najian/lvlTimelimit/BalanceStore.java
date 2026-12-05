package me.najian.lvlTimelimit;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

final class BalanceStore {
    private final Connection db;
    private final Logger log;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("lvl-timelimit-sqlite").factory());
    private CompletableFuture<Void> saving = CompletableFuture.completedFuture(null);
    private volatile TimeLedger.Period savedPeriod;

    BalanceStore(Path path, Supplier<Collection<TimeLedger.Account>> legacy, Logger log)
            throws SQLException, ClassNotFoundException {
        this.log = log;
        Class.forName("org.sqlite.JDBC");
        db = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
        try {
            db.setAutoCommit(false);
            int version;
            try (var stmt = db.createStatement(); var result = stmt.executeQuery("PRAGMA user_version")) {
                if (!result.next()) throw new SQLException("Missing time database version");
                version = result.getInt(1);
            }
            if (version == 0) {
                try (var stmt = db.createStatement()) {
                    stmt.executeUpdate("CREATE TABLE accounts (id TEXT PRIMARY KEY, name TEXT NOT NULL, remaining_ms INTEGER NOT NULL CHECK (remaining_ms >= 0))");
                }
                try (var insert = db.prepareStatement("INSERT INTO accounts VALUES (?, ?, ?)")) {
                    for (var account : legacy.get()) {
                        insert.setString(1, account.id());
                        insert.setString(2, account.name());
                        insert.setLong(3, account.balance());
                        insert.addBatch();
                    }
                    insert.executeBatch();
                }
                try (var stmt = db.createStatement()) {
                    stmt.executeUpdate("PRAGMA user_version=1");
                }
            } else if (version != 1) {
                throw new SQLException("Unsupported time database version: " + version);
            }
            try (var stmt = db.createStatement()) {
                stmt.executeUpdate("CREATE TABLE IF NOT EXISTS refill_period (id INTEGER PRIMARY KEY CHECK(id=1), policy TEXT NOT NULL, day INTEGER NOT NULL)");
                try (var rows = stmt.executeQuery("SELECT policy, day FROM refill_period WHERE id=1")) {
                    if (rows.next()) savedPeriod = new TimeLedger.Period(rows.getString(1), rows.getLong(2));
                }
            }
            db.commit();
        } catch (SQLException | RuntimeException e) {
            try { db.rollback(); } finally { db.close(); }
            throw e;
        }
    }

    List<TimeLedger.Account> load() throws SQLException {
        List<TimeLedger.Account> accounts = new ArrayList<>();
        try (var stmt = db.createStatement(); var rows = stmt.executeQuery("SELECT id, name, remaining_ms FROM accounts")) {
            while (rows.next()) accounts.add(new TimeLedger.Account(rows.getString(1), rows.getString(2), rows.getLong(3)));
        }
        db.commit();
        return accounts;
    }

    TimeLedger.Period period() { return savedPeriod; }

    private void save(Map<String, TimeLedger.Account> batch, TimeLedger.Period period) throws SQLException {
        if (batch.isEmpty() && java.util.Objects.equals(period, savedPeriod)) return;
        try (var delete = db.prepareStatement("DELETE FROM accounts WHERE id=?");
             var upsert = db.prepareStatement("INSERT INTO accounts (id, name, remaining_ms) VALUES (?, ?, ?) " +
                     "ON CONFLICT(id) DO UPDATE SET name=excluded.name, remaining_ms=excluded.remaining_ms")) {
            for (var change : batch.entrySet()) {
                var account = change.getValue();
                if (account == null) {
                    delete.setString(1, change.getKey());
                    delete.addBatch();
                } else {
                    upsert.setString(1, account.id());
                    upsert.setString(2, account.name());
                    upsert.setLong(3, account.balance());
                    upsert.addBatch();
                }
            }
            delete.executeBatch();
            upsert.executeBatch();
            if (period != null) {
                try (var marker = db.prepareStatement("INSERT INTO refill_period VALUES (1, ?, ?) ON CONFLICT(id) DO UPDATE SET policy=excluded.policy, day=excluded.day")) {
                    marker.setString(1, period.policy());
                    marker.setLong(2, period.day());
                    marker.executeUpdate();
                }
            }
            db.commit();
            savedPeriod = period;
        } catch (SQLException e) {
            db.rollback();
            throw e;
        }
    }

    // Called on the server thread. Leave new edits in the ledger while an earlier transaction is running.
    void checkpoint(TimeLedger ledger) {
        if (!saving.isDone()) return;
        var batch = ledger.drain();
        var period = ledger.period();
        if (batch.isEmpty() && java.util.Objects.equals(period, savedPeriod)) return;
        saving = CompletableFuture.runAsync(() -> {
            try {
                save(batch, period);
            } catch (SQLException e) {
                ledger.retry(batch);
                log.log(Level.SEVERE, "Could not save playtime. Pending changes will be retried.", e);
            }
        }, writer);
    }

    void close(TimeLedger ledger) throws SQLException {
        try {
            saving.join();
            if (ledger != null) save(ledger.drain(), ledger.period());
        } finally {
            writer.shutdown();
            db.close();
        }
    }
}
