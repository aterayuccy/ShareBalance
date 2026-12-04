package com.example.demo.account;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.MongoDatabase;
import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static com.mongodb.client.model.Filters.eq;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("localMongoConfigured")
class MongoStoreIntegrationTests {
    private static final String DATABASE = "sharebalance_junit_" + UUID.randomUUID().toString().replace("-", "");
    private static final String ENDPOINT = System.getenv().getOrDefault("MONGODB_TEST_URI", System.getenv("MONGODB_URI"));
    @Autowired MongoStore store;
    @Autowired AccountAttempts attempts;
    @Autowired PortfolioService portfolios;
    @Autowired MongoDatabase database;
    @Autowired ObjectMapper mapper;

    static boolean localMongoConfigured() {
        if (ENDPOINT == null || ENDPOINT.isBlank()) return false;
        URI uri = URI.create(ENDPOINT);
        return "mongodb".equals(uri.getScheme()) && uri.getHost() != null
                && Set.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost());
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        URI uri = URI.create(ENDPOINT);
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        properties.add("sharebalance.mongodb.uri", () -> "mongodb://" + uri.getRawAuthority() + "/" + DATABASE + query);
    }

    @AfterAll
    void dropTestDatabase() {
        assertEquals(DATABASE, database.getName());
        database.drop();
    }

    @Test
    void attemptWindowResetsEvenBeforeTtlCleanup() {
        attempts.limit("register", "test-client", 2);
        var bucket = store.attempts.find().first();
        var key = eq("_id", bucket.getString("_id"));
        attempts.limit("register", "test-client", 2);
        assertEquals(429, assertThrows(ApiFailure.class,
                () -> attempts.limit("register", "test-client", 2)).status());
        assertEquals(bucket.getDate("expiresAt"), store.attempts.find(key).first().getDate("expiresAt"));
        store.attempts.updateOne(key, com.mongodb.client.model.Updates.set("expiresAt", new java.util.Date(0)));
        attempts.limit("register", "test-client", 2);
        assertEquals(1, MongoStore.number(store.attempts.find(key).first(), "attempts"));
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
        assertEquals(0, database.getCollection("portfolios").countDocuments(eq("ownerId", alice.id())));
        assertEquals(1, database.getCollection("portfolios").countDocuments(eq("ownerId", bob.id())));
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
