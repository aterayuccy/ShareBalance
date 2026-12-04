package com.example.demo.account;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;

@Repository
public class SqliteStore {
    public record Account(long id, String username, String passwordHash, long version) {}

    public static final class Unavailable extends RuntimeException {
        private Unavailable(Exception cause) { super("Share Balance SQLite database unavailable", cause); }
    }

    @FunctionalInterface
    interface SqlWork<T> {
        T run(Connection connection) throws SQLException;
    }

    private final Path file;
    private final boolean allowCreate;
    private volatile boolean initialized;

    public SqliteStore(@Value("${sharebalance.data-dir}") String directory,
                       @Value("${sharebalance.allow-create:false}") boolean allowCreate) {
        if (directory.isBlank()) throw new IllegalArgumentException("SQLite data directory must be set");
        this.file = Path.of(directory).toAbsolutePath().normalize().resolve("accounts.sqlite");
        this.allowCreate = allowCreate;
    }

    private Connection open(boolean create) throws SQLException {
        String uri = file.toUri().toASCIIString();
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + uri + (create ? "?mode=rwc" : "?mode=rw"));
        try (var sql = connection.createStatement()) {
            sql.execute("PRAGMA busy_timeout = 5000");
            sql.execute("PRAGMA foreign_keys = ON");
        } catch (SQLException failure) {
            connection.close();
            throw failure;
        }
        return connection;
    }

    private static <T> T transaction(Connection connection, SqlWork<T> work) throws SQLException {
        try (var sql = connection.createStatement()) {
            sql.execute("BEGIN IMMEDIATE");
            try {
                T result = work.run(connection);
                sql.execute("COMMIT");
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    sql.execute("ROLLBACK");
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        }
    }

    private void initialize() {
        if (initialized) return;
        synchronized (this) {
            if (initialized) return;
            try {
                if (allowCreate) Files.createDirectories(file.getParent());
                try (var connection = open(allowCreate)) {
                    transaction(connection, db -> {
                        prepareSchema(db);
                        return null;
                    });
                }
                initialized = true;
            } catch (IOException | SQLException failure) {
                throw new Unavailable(failure);
            }
        }
    }

    private void prepareSchema(Connection db) throws SQLException {
        try (var sql = db.createStatement()) {
            int version;
            try (var result = sql.executeQuery("PRAGMA user_version")) {
                result.next();
                version = result.getInt(1);
            }
            if (version != 0 && version != 1) throw new SQLException("Unknown Share Balance schema version");
            if (allowCreate && version == 0) {
                sql.execute("""
                        CREATE TABLE IF NOT EXISTS accounts (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            username TEXT NOT NULL COLLATE NOCASE UNIQUE,
                            password_hash TEXT NOT NULL,
                            session_version INTEGER NOT NULL DEFAULT 1
                        )
                        """);
            }
            // The server must recognize its account database before altering any tables.
            sql.executeQuery("SELECT id, username, password_hash, session_version FROM accounts LIMIT 0").close();
            if (version == 0) migratePortfolios(sql);
            sql.executeQuery("SELECT id, account_id, name, snapshot, saved_at, legacy_slot FROM portfolios LIMIT 0").close();
            sql.execute("""
                    CREATE TABLE IF NOT EXISTS attempts (
                        bucket TEXT PRIMARY KEY,
                        attempts INTEGER NOT NULL,
                        expires INTEGER NOT NULL
                    )
                    """);
            sql.executeQuery("SELECT bucket, attempts, expires FROM attempts LIMIT 0").close();
        }
    }

    private static void migratePortfolios(Statement sql) throws SQLException {
        Set<String> oldColumns = new HashSet<>();
        try (var columns = sql.executeQuery("PRAGMA table_info(portfolios)")) {
            while (columns.next()) oldColumns.add(columns.getString("name"));
        }
        if (!oldColumns.isEmpty()) {
            if (!oldColumns.equals(Set.of("account_id", "snapshot"))) {
                throw new SQLException("Unrecognized existing portfolios table");
            }
            sql.execute("ALTER TABLE portfolios RENAME TO portfolios_before_multi");
        }
        sql.execute("""
                CREATE TABLE portfolios (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    account_id INTEGER NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
                    name TEXT NOT NULL DEFAULT '',
                    snapshot TEXT NOT NULL,
                    saved_at TEXT,
                    legacy_slot INTEGER CHECK (legacy_slot = 1),
                    UNIQUE(account_id, legacy_slot)
                )
                """);
        sql.execute("CREATE INDEX portfolios_recent ON portfolios(account_id, saved_at DESC, id DESC)");
        if (!oldColumns.isEmpty()) {
            sql.execute("""
                    INSERT INTO portfolios(account_id, snapshot, legacy_slot)
                    SELECT account_id, snapshot, 1 FROM portfolios_before_multi
                    """);
            sql.execute("DROP TABLE portfolios_before_multi");
        }
        sql.execute("PRAGMA user_version = 1");
    }

    <T> T read(SqlWork<T> work) {
        initialize();
        try (var db = open(false)) {
            return work.run(db);
        } catch (SQLException failure) {
            throw new Unavailable(failure);
        }
    }

    <T> T write(SqlWork<T> work) {
        return read(db -> transaction(db, work));
    }

    public void checkReady() {
        read(db -> {
            try (var sql = db.createStatement()) {
                sql.executeQuery("SELECT id FROM accounts LIMIT 1").close();
            }
            return null;
        });
    }

    private static void bind(PreparedStatement statement, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
    }

    private static Account account(Connection db, String query, Object... values) throws SQLException {
        try (var statement = db.prepareStatement(query)) {
            bind(statement, values);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? new Account(result.getLong("id"), result.getString("username"),
                        result.getString("password_hash"), result.getLong("session_version")) : null;
            }
        }
    }

    private static ApiFailure stale() { return new ApiFailure(401, "auth_required"); }
    private static ApiFailure taken() { return new ApiFailure(409, "username_taken"); }

    public Account findAccount(long id) {
        return read(db -> account(db, "SELECT * FROM accounts WHERE id = ?", id));
    }

    public Account findUsername(String username) {
        return read(db -> account(db, "SELECT * FROM accounts WHERE username = ?", username));
    }

    public Account createAccount(String username, String hash) {
        return write(db -> {
            Account created = account(db, """
                    INSERT INTO accounts(username, password_hash) VALUES (?, ?)
                    ON CONFLICT(username) DO NOTHING RETURNING *
                    """, username, hash);
            if (created == null) throw taken();
            return created;
        });
    }

    public Account renameAccount(Account user, String name) {
        return write(db -> {
            Account other = account(db, "SELECT * FROM accounts WHERE username = ?", name);
            if (other != null && other.id() != user.id()) throw taken();
            Account changed = account(db, """
                    UPDATE accounts SET username = ?
                    WHERE id = ? AND session_version = ? AND username = ? COLLATE BINARY RETURNING *
                    """, name, user.id(), user.version(), user.username());
            if (changed == null) throw stale();
            return changed;
        });
    }

    public Account changePassword(Account user, String hash) {
        return write(db -> {
            Account changed = account(db, """
                    UPDATE accounts SET password_hash = ?, session_version = session_version + 1
                    WHERE id = ? AND session_version = ? RETURNING *
                    """, hash, user.id(), user.version());
            if (changed == null) throw stale();
            return changed;
        });
    }

    <T> T writePortfolio(Account user, SqlWork<T> work) {
        return write(db -> {
            try (var check = db.prepareStatement("SELECT 1 FROM accounts WHERE id = ? AND session_version = ?")) {
                bind(check, user.id(), user.version());
                try (var result = check.executeQuery()) {
                    if (!result.next()) throw stale();
                }
            }
            return work.run(db);
        });
    }

    public void deleteAccount(Account user) {
        write(db -> {
            try (var sql = db.prepareStatement(
                    "DELETE FROM accounts WHERE id = ? AND session_version = ? AND username = ? COLLATE BINARY")) {
                bind(sql, user.id(), user.version(), user.username());
                if (sql.executeUpdate() == 0) throw stale();
            }
            return null;
        });
    }
}
