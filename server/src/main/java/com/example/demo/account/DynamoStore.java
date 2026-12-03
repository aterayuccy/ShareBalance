package com.example.demo.account;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionCheck;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.Delete;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.ReturnValue;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;

@Repository
public class DynamoStore {
    public record Account(long id, String username, String passwordHash, long version) {}

    final DynamoDbClient db;
    final String table;

    public DynamoStore(DynamoDbClient db, @Value("${sharebalance.dynamodb.table}") String table) {
        this.db = db;
        this.table = table;
    }

    static AttributeValue s(String value) { return AttributeValue.fromS(value); }
    static AttributeValue n(long value) { return AttributeValue.fromN(Long.toString(value)); }
    static long number(Map<String, AttributeValue> item, String name) { return Long.parseLong(item.get(name).n()); }
    static Map<String, AttributeValue> key(String pk, String sk) { return Map.of("pk", s(pk), "sk", s(sk)); }
    static String owner(long id) { return "ACC#" + id; }

    // SQLite NOCASE folds only ASCII A-Z. Keep reservations compatible with existing usernames.
    static String usernameKey(String username) {
        StringBuilder key = new StringBuilder("USER#");
        for (char c : username.toCharArray()) key.append(c >= 'A' && c <= 'Z' ? (char)(c + 32) : c);
        return key.toString();
    }

    Map<String, AttributeValue> read(String pk, String sk) {
        return db.getItem(r -> r.tableName(table).key(key(pk, sk)).consistentRead(true)).item();
    }

    long allocate(String counter) {
        var values = db.updateItem(r -> r.tableName(table).key(key("SYS", counter))
                .updateExpression("ADD #seq :one").expressionAttributeNames(Map.of("#seq", "seq"))
                .expressionAttributeValues(Map.of(":one", n(1))).returnValues(ReturnValue.UPDATED_NEW)).attributes();
        return number(values, "seq");
    }

    TransactWriteItem insert(Map<String, AttributeValue> item) {
        return TransactWriteItem.builder().put(Put.builder().tableName(table).item(item)
                .conditionExpression("attribute_not_exists(pk)").build()).build();
    }

    TransactWriteItem delete(String pk, String sk) {
        return TransactWriteItem.builder().delete(Delete.builder().tableName(table).key(key(pk, sk)).build()).build();
    }

    TransactWriteItem owned(Account account) {
        var check = ConditionCheck.builder().tableName(table).key(key(owner(account.id()), "PROFILE"))
                .conditionExpression("#v = :v AND attribute_not_exists(deleting)")
                .expressionAttributeNames(Map.of("#v", "version"))
                .expressionAttributeValues(Map.of(":v", n(account.version()))).build();
        return TransactWriteItem.builder().conditionCheck(check).build();
    }

    void write(List<TransactWriteItem> actions) {
        var request = TransactWriteItemsRequest.builder().transactItems(actions)
                .clientRequestToken(UUID.randomUUID().toString()).build();
        for (int attempt = 0; ; attempt++) {
            try {
                db.transactWriteItems(request);
                return;
            } catch (TransactionCanceledException e) {
                // DynamoDB can abort competing transactions before evaluating their conditions.
                boolean conflict = e.cancellationReasons().stream().anyMatch(r -> "TransactionConflict".equals(r.code()));
                if (!conflict || attempt >= 4) throw e;
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(10, 30L << attempt));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    static boolean failedCondition(TransactionCanceledException e, int index) {
        return index < e.cancellationReasons().size()
                && "ConditionalCheckFailed".equals(e.cancellationReasons().get(index).code());
    }

    private static ApiFailure staleAccount() { return new ApiFailure(401, "auth_required"); }
    private static ApiFailure usernameTaken() { return new ApiFailure(409, "username_taken"); }

    private static Account account(Map<String, AttributeValue> item) {
        return item.isEmpty() ? null : new Account(number(item, "id"), item.get("username").s(),
                item.get("passwordHash").s(), number(item, "version"));
    }

    public Account findAccount(long id) { return account(read(owner(id), "PROFILE")); }

    public Account findUsername(String name) {
        String reservationKey = usernameKey(name);
        var reservation = read(reservationKey, "OWNER");
        if (reservation.isEmpty()) return null;
        var found = findAccount(number(reservation, "id"));
        return found != null && usernameKey(found.username()).equals(reservationKey) ? found : null;
    }

    private TransactWriteItem reserve(String username, long id) {
        return insert(Map.of("pk", s(usernameKey(username)), "sk", s("OWNER"), "id", n(id)));
    }

    private TransactWriteItem release(String username, long id) {
        var operation = Delete.builder().tableName(table).key(key(usernameKey(username), "OWNER"))
                .conditionExpression("id = :id").expressionAttributeValues(Map.of(":id", n(id))).build();
        return TransactWriteItem.builder().delete(operation).build();
    }

    public Account createAccount(String username, String hash) {
        long id = allocate("ACCOUNT_ID");
        var profile = Map.of("pk", s(owner(id)), "sk", s("PROFILE"), "id", n(id), "username", s(username),
                "passwordHash", s(hash), "version", n(1));
        try {
            write(List.of(reserve(username, id), insert(profile)));
        } catch (TransactionCanceledException e) {
            if (failedCondition(e, 0)) throw usernameTaken();
            throw e;
        }
        return new Account(id, username, hash, 1);
    }

    public Account renameAccount(Account account, String name) {
        var update = Update.builder().tableName(table).key(key(owner(account.id()), "PROFILE"))
                .updateExpression("SET #u = :new")
                .conditionExpression("#u = :old AND #v = :v AND attribute_not_exists(deleting)")
                .expressionAttributeNames(Map.of("#u", "username", "#v", "version"))
                .expressionAttributeValues(Map.of(":new", s(name), ":old", s(account.username()), ":v", n(account.version())))
                .build();
        List<TransactWriteItem> actions = new ArrayList<>();
        actions.add(TransactWriteItem.builder().update(update).build());
        if (!usernameKey(name).equals(usernameKey(account.username()))) {
            actions.add(reserve(name, account.id()));
            actions.add(release(account.username(), account.id()));
        }
        try {
            write(actions);
        } catch (TransactionCanceledException e) {
            if (failedCondition(e, 0)) throw staleAccount();
            if (failedCondition(e, 1)) throw usernameTaken();
            throw e;
        }
        return new Account(account.id(), name, account.passwordHash(), account.version());
    }

    public Account changePassword(Account account, String hash) {
        try {
            var result = db.updateItem(r -> r.tableName(table).key(key(owner(account.id()), "PROFILE"))
                    .updateExpression("SET passwordHash = :hash, #v = #v + :one")
                    .conditionExpression("#v = :old AND attribute_not_exists(deleting)")
                    .expressionAttributeNames(Map.of("#v", "version")).expressionAttributeValues(Map.of(
                            ":hash", s(hash), ":old", n(account.version()), ":one", n(1)))
                    .returnValues(ReturnValue.ALL_NEW));
            return account(result.attributes());
        } catch (ConditionalCheckFailedException e) {
            throw staleAccount();
        }
    }

    QueryRequest children(long id, String prefix) {
        var request = QueryRequest.builder().tableName(table).consistentRead(true);
        var values = new HashMap<>(Map.of(":pk", s(owner(id))));
        String expression = "pk = :pk";
        if (prefix != null) {
            expression += " AND begins_with(sk, :prefix)";
            values.put(":prefix", s(prefix));
        }
        return request.keyConditionExpression(expression).expressionAttributeValues(values).build();
    }

    public void deleteAccount(Account account) {
        String pk = owner(account.id());
        // Block new writes before deleting children. Keep the profile and name reservation until
        // the final commit so an interrupted delete can be retried with the original credentials.
        try {
            db.updateItem(r -> r.tableName(table).key(key(pk, "PROFILE")).updateExpression("SET deleting = :yes")
                    .conditionExpression("#v = :v AND #u = :u").expressionAttributeNames(Map.of("#v", "version", "#u", "username"))
                    .expressionAttributeValues(Map.of(":yes", AttributeValue.fromBool(true), ":v", n(account.version()),
                            ":u", s(account.username()))));
        } catch (ConditionalCheckFailedException e) {
            throw staleAccount();
        }
        var request = children(account.id(), null).toBuilder().projectionExpression("sk").build();
        List<TransactWriteItem> batch = new ArrayList<>();
        for (var item : db.queryPaginator(request).items()) {
            String sk = item.get("sk").s();
            if (!sk.equals("PROFILE")) batch.add(delete(pk, sk));
            if (batch.size() == 100) { write(batch); batch.clear(); }
        }
        if (!batch.isEmpty()) write(batch);
        try {
            write(List.of(delete(pk, "PROFILE"), release(account.username(), account.id())));
        } catch (TransactionCanceledException e) {
            // A concurrent confirmed delete can finish first, even if the name has since been reclaimed.
            if (!failedCondition(e, 1) || findAccount(account.id()) != null) throw e;
        }
    }
}
