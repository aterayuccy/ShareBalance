package com.example.demo.account;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import static com.example.demo.account.DynamoStore.*;
import static org.junit.jupiter.api.Assertions.*;

// Exercise the real service limits and conditional writes against a disposable local table.
@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "DYNAMODB_LOCAL_ENDPOINT", matches = "http://(localhost|127\\.0\\.0\\.1|dynamodb-local):[0-9]+/?")
class DynamoStoreIntegrationTests {
    private static final String TABLE = "sharebalance-test-" + UUID.randomUUID();
    @Autowired DynamoStore store;
    @Autowired ObjectMapper mapper;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        properties.add("sharebalance.dynamodb.table", () -> TABLE);
    }

    @AfterAll
    void dropLocalTable() {
        store.db.deleteTable(r -> r.tableName(TABLE));
    }

    @Test
    void interruptedDeleteKeepsTheNameReservedAndCanResumeAcrossPages() throws Exception {
        var alice = store.createAccount("Alice", "test-hash");
        var bob = store.createAccount("Bob", "other-test-hash");
        String pk = owner(alice.id());
        // With 105 ten-KiB rows this spans both the transaction limit and the 1 MiB query page.
        List<TransactWriteItem> batch = new ArrayList<>();
        for (int i = 1; i <= 105; i++) {
            batch.add(store.insert(Map.of("pk", s(pk), "sk", s("PORT#" + i), "snapshot", s("x".repeat(10_000)))));
            if (batch.size() == 100) { store.write(batch); batch.clear(); }
        }
        store.write(batch);
        var interrupted = new DynamoStore(store.db, TABLE) {
            @Override void write(List<TransactWriteItem> actions) {
                super.write(actions);
                if (actions.size() == 100) throw new IllegalStateException("Simulated lost response");
            }
        };
        assertThrows(IllegalStateException.class, () -> interrupted.deleteAccount(alice));
        assertEquals(alice, store.findUsername("ALICE"));
        assertEquals(409, assertThrows(ApiFailure.class, () -> store.createAccount("alice", "other")).status());
        var portfolios = new PortfolioService(store, mapper);
        var body = mapper.readTree("{\"portfolio\":{\"rows\":[],\"cashFlow\":\"0\",\"baseCurrency\":\"USD\"}}");
        assertEquals(401, assertThrows(ApiFailure.class, () -> portfolios.post(alice, "portfolio-save", body)).status());
        assertEquals(401, assertThrows(ApiFailure.class, () -> store.changePassword(alice, "other")).status());

        store.deleteAccount(alice);
        assertNull(store.findAccount(alice.id()));
        assertNull(store.findUsername("alice"));
        assertFalse(store.db.queryPaginator(store.children(alice.id(), null)).items().iterator().hasNext());
        assertEquals(bob, store.findAccount(bob.id()));
        assertNotEquals(alice.id(), store.createAccount("alice", "new-hash").id());
    }

    @Test
    void parallelLegacySavesShareOneSlotAndPasswordRotationBlocksStaleWrites() throws Exception {
        var account = store.createAccount("Racer", "old-hash");
        var portfolios = new PortfolioService(store, mapper);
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
            assertEquals(Map.of("ok", true), first.get(15, TimeUnit.SECONDS));
            assertEquals(Map.of("ok", true), second.get(15, TimeUnit.SECONDS));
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
