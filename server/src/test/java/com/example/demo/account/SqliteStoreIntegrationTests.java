package com.example.demo.account;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class SqliteStoreIntegrationTests {
    @TempDir Path directory;
    private SqliteStore store;
    private PortfolioService portfolios;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void startStore() {
        store = new SqliteStore(directory.toString(), true);
        store.checkReady();
        portfolios = new PortfolioService(store, mapper);
    }

    private Connection openFixture() throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("accounts.sqlite"));
    }

    private long scalar(String query, long... values) throws SQLException {
        try (var conn = openFixture(); var statement = conn.prepareStatement(query)) {
            for (int i = 0; i < values.length; i++) statement.setLong(i + 1, values[i]);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                return rows.getLong(1);
            }
        }
    }

    @Test
    void expiredAttemptsResetInPhpCompatibleWindow() throws Exception {
        var attempts = new AccountAttempts(store);
        attempts.limit("register", "test-client", 2);
        long expiry = scalar("SELECT expires FROM attempts");
        attempts.limit("register", "test-client", 2);
        assertEquals(429, assertThrows(ApiFailure.class,
                () -> attempts.limit("register", "test-client", 2)).status());
        assertEquals(expiry, scalar("SELECT expires FROM attempts"));
        try (var conn = openFixture(); var statement = conn.createStatement()) {
            statement.executeUpdate("UPDATE attempts SET expires=0");
        }
        attempts.limit("register", "test-client", 2);
        assertEquals(1, scalar("SELECT attempts FROM attempts"));
    }

    @Test
    void failedPortfolioWriteRollsBackAllChanges() throws Exception {
        var account = store.createAccount("Transaction", "test-hash");
        assertThrows(ApiFailure.class, () -> store.writePortfolio(account, conn -> {
            try (var stmt = conn.prepareStatement("INSERT INTO portfolios(account_id,snapshot) VALUES(?,'{}')")) {
                stmt.setLong(1, account.id());
                stmt.executeUpdate();
            }
            throw new ApiFailure(422, "portfolio_invalid");
        }));
        assertEquals(0, scalar("SELECT count(*) FROM portfolios WHERE account_id=?", account.id()));
        assertEquals(account, store.findAccount(account.id()));
    }

    @Test
    void deletingAccountWhileSavingCannotLeaveOrphanedPortfolios() throws Exception {
        var alice = store.createAccount("Alice", "test-hash");
        var bob = store.createAccount("Bob", "other-hash");
        var body = mapper.readTree("{\"portfolio\":{\"rows\":[],\"cashFlow\":\"0\",\"baseCurrency\":\"USD\"}}");
        portfolios.post(alice, "portfolio-save", body);
        portfolios.post(alice, "portfolio", body);
        portfolios.post(bob, "portfolio-save", body);
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var write = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                try {
                    portfolios.post(alice, "portfolio-save", body);
                } catch (ApiFailure expired) {
                    assertEquals(401, expired.status());
                }
                return null;
            });
            var deletion = executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                store.deleteAccount(alice);
                return null;
            });
            write.get(30, TimeUnit.SECONDS);
            deletion.get(30, TimeUnit.SECONDS);
        }
        assertNull(store.findAccount(alice.id()));
        assertNull(store.findUsername("ALICE"));
        assertEquals(0, scalar("SELECT count(*) FROM portfolios WHERE account_id=?", alice.id()));
        assertEquals(1, scalar("SELECT count(*) FROM portfolios WHERE account_id=?", bob.id()));
        assertEquals(bob, store.findAccount(bob.id()));
        assertNotEquals(alice.id(), store.createAccount("alice", "new-hash").id());
    }

    @Test
    void parallelLegacySavesShareOneSlotAndPasswordRotationBlocksStaleWrites() throws Exception {
        var account = store.createAccount("Racer", "old-hash");
        var draft = mapper.readTree("{\"rows\":[],\"cashFlow\":\"0\",\"baseCurrency\":\"USD\"}");
        var body = mapper.createObjectNode().set("portfolio", draft);
        var start = new CyclicBarrier(2);
        Callable<Object> save = () -> {
            start.await(10, TimeUnit.SECONDS);
            return portfolios.post(account, "portfolio", body);
        };
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(save);
            var second = executor.submit(save);
            assertEquals(Map.of("ok", true), first.get(30, TimeUnit.SECONDS));
            assertEquals(Map.of("ok", true), second.get(30, TimeUnit.SECONDS));
        }
        assertEquals(1, mapper.valueToTree(portfolios.get(account.id(), "portfolios", null)).get("portfolios").size());
        assertEquals(draft, mapper.valueToTree(portfolios.get(account.id(), "portfolio", null)).get("portfolio"));

        var changed = store.changePassword(account, "new-hash");
        assertEquals(account.version() + 1, changed.version());
        assertEquals(401, assertThrows(ApiFailure.class, () -> store.changePassword(account, "stale-hash")).status());
        assertEquals(401, assertThrows(ApiFailure.class, () -> portfolios.post(account, "portfolio-save", body)).status());
        assertEquals(401, assertThrows(ApiFailure.class, () -> store.deleteAccount(account)).status());
        assertEquals(changed, store.findAccount(account.id()));
    }
}
