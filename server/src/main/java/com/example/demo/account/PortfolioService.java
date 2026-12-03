package com.example.demo.account;

import static com.example.demo.account.DynamoStore.*;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.Delete;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;

@Service
public class PortfolioService {
    private static final Pattern SYMBOL = Pattern.compile("[A-Z0-9^=._-]{1,20}");
    private static final Pattern NAME = Pattern.compile("[^\\p{Cc}\\p{Zl}\\p{Zp}]{0,80}");
    private static final Pattern DECIMAL = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[Ee][+-]?[0-9]+)?");
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private final DynamoStore store;
    private final ObjectMapper mapper;

    public PortfolioService(DynamoStore store, ObjectMapper mapper) {
        this.store = store;
        this.mapper = mapper;
    }

    private record Summary(long id, String name, String savedAt, List<String> symbols, int count) {}
    private record Saved(JsonNode portfolio, Summary summary) {}

    private static ApiFailure invalid() { return new ApiFailure(422, "portfolio_invalid"); }
    private static ApiFailure missing() { return new ApiFailure(404, "portfolio_not_found"); }

    private static String text(JsonNode value) {
        if (value == null || !value.isTextual()) throw invalid();
        return value.textValue();
    }

    private static String draftNumber(JsonNode value, boolean positive, boolean percent) {
        String raw = text(value);
        if (raw.isEmpty()) return raw;
        if (raw.length() > 40 || !DECIMAL.matcher(raw.trim()).matches()) throw invalid();
        double number = Double.parseDouble(raw.trim());
        if (!Double.isFinite(number) || (positive && number < 0) || (percent && number > 100)) throw invalid();
        return raw;
    }

    private ObjectNode snapshot(JsonNode value) {
        if (value == null || !value.isObject()) throw invalid();
        String currency = text(value.get("baseCurrency"));
        JsonNode rows = value.get("rows");
        if (!(currency.equals("USD") || currency.equals("TWD")) || rows == null || !rows.isArray() || rows.size() > 100) {
            throw invalid();
        }
        ObjectNode result = mapper.createObjectNode();
        var holdings = result.putArray("rows");
        Set<String> symbols = new HashSet<>();
        for (JsonNode row : rows) {
            String symbol = text(row.get("symbol"));
            if (!SYMBOL.matcher(symbol).matches() || !symbols.add(symbol)) throw invalid();
            holdings.addObject().put("symbol", symbol).put("quantity", draftNumber(row.get("quantity"), true, false))
                    .put("weight", draftNumber(row.get("weight"), true, true));
        }
        return result.put("cashFlow", draftNumber(value.get("cashFlow"), false, false)).put("baseCurrency", currency);
    }

    private static String name(JsonNode value) {
        if (!value.isTextual() || !NAME.matcher(value.textValue().trim()).matches()) {
            throw new ApiFailure(422, "portfolio_name_invalid");
        }
        return value.textValue().trim();
    }

    private static long id(String value) {
        try {
            long id = Long.parseLong(value);
            if (id > 0) return id;
        } catch (NumberFormatException ignored) {
            // All malformed IDs share the same API error.
        }
        throw invalid();
    }

    private Saved saved(Map<String, AttributeValue> item) {
        if (item.isEmpty()) throw missing();
        try {
            JsonNode draft = mapper.readTree(item.get("snapshot").s());
            JsonNode rows = draft.get("rows");
            List<String> symbols = new ArrayList<>(2);
            for (int i = 0; i < Math.min(2, rows.size()); i++) symbols.add(rows.get(i).get("symbol").asText());
            return new Saved(draft, new Summary(number(item, "id"), item.get("name").s(),
                    item.containsKey("savedAt") ? item.get("savedAt").s() : null, symbols, rows.size()));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid stored portfolio", e);
        }
    }

    private Map<String, AttributeValue> readPortfolio(long ownerId, long id) {
        return store.read(owner(ownerId), "PORT#" + id);
    }

    public Object get(long ownerId, String action, String id) {
        return switch (action) {
            case "portfolios" -> {
                List<Summary> all = new ArrayList<>();
                for (var item : store.db.queryPaginator(store.children(ownerId, "PORT#")).items()) {
                    all.add(saved(item).summary());
                }
                all.sort(Comparator.comparing(Summary::savedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Comparator.comparingLong(Summary::id).reversed()));
                yield Map.of("portfolios", all);
            }
            case "portfolio-get" -> saved(readPortfolio(ownerId, id(id)));
            case "portfolio" -> {
                var pointer = store.read(owner(ownerId), "LEGACY");
                var item = pointer.isEmpty() ? Map.<String, AttributeValue>of() : readPortfolio(ownerId, number(pointer, "id"));
                yield Collections.singletonMap("portfolio", item.isEmpty() ? null : saved(item).portfolio());
            }
            default -> throw new ApiFailure(405, "request_invalid");
        };
    }

    private static boolean legacy(Map<String, AttributeValue> item) {
        return item.containsKey("legacy") && Boolean.TRUE.equals(item.get("legacy").bool());
    }

    private void write(Account account, List<TransactWriteItem> changes) {
        List<TransactWriteItem> actions = new ArrayList<>(changes.size() + 1);
        actions.add(store.owned(account));
        actions.addAll(changes);
        try {
            store.write(actions);
        } catch (TransactionCanceledException e) {
            if (failedCondition(e, 0)) throw new ApiFailure(401, "auth_required");
            throw e;
        }
    }

    private Saved create(Account account, JsonNode snapshot, String name, boolean legacySlot) {
        long id = store.allocate("PORTFOLIO_ID");
        String pk = owner(account.id());
        var item = new HashMap<>(key(pk, "PORT#" + id));
        item.put("id", n(id));
        item.put("name", s(name));
        item.put("snapshot", s(snapshot.toString()));
        item.put("savedAt", s(TIME.format(Instant.now())));
        List<TransactWriteItem> changes = new ArrayList<>();
        if (legacySlot) {
            item.put("legacy", AttributeValue.fromBool(true));
            changes.add(store.insert(Map.of("pk", s(pk), "sk", s("LEGACY"), "id", n(id))));
        }
        changes.add(store.insert(item));
        write(account, changes);
        return saved(item);
    }

    private Saved update(Account account, long id, JsonNode draft, String name) {
        var values = new HashMap<String, AttributeValue>();
        var names = new HashMap<String, String>();
        List<String> updates = new ArrayList<>();
        var update = Update.builder().tableName(store.table)
                .key(key(owner(account.id()), "PORT#" + id)).conditionExpression("attribute_exists(pk)");
        if (draft != null) {
            values.put(":draft", s(draft.toString()));
            values.put(":now", s(TIME.format(Instant.now())));
            names.put("#snapshot", "snapshot");
            updates.add("#snapshot = :draft");
            updates.add("savedAt = :now");
        }
        if (name != null) {
            values.put(":name", s(name));
            names.put("#name", "name");
            updates.add("#name = :name");
        }
        update.updateExpression("SET " + String.join(", ", updates))
                .expressionAttributeNames(names).expressionAttributeValues(values);
        try {
            write(account, List.of(TransactWriteItem.builder().update(update.build()).build()));
        } catch (TransactionCanceledException e) {
            if (failedCondition(e, 1)) throw missing();
            throw e;
        }
        return saved(readPortfolio(account.id(), id));
    }

    private void remove(Account account, long id) {
        String pk = owner(account.id());
        var item = readPortfolio(account.id(), id);
        if (item.isEmpty()) throw missing();
        var row = Delete.builder().tableName(store.table).key(key(pk, "PORT#" + id))
                .conditionExpression("attribute_exists(pk)").build();
        List<TransactWriteItem> changes = new ArrayList<>();
        changes.add(TransactWriteItem.builder().delete(row).build());
        if (legacy(item)) {
            var pointer = Delete.builder().tableName(store.table).key(key(pk, "LEGACY"))
                    .conditionExpression("id = :id").expressionAttributeValues(Map.of(":id", n(id))).build();
            changes.add(TransactWriteItem.builder().delete(pointer).build());
        }
        try {
            write(account, changes);
        } catch (TransactionCanceledException e) {
            if (failedCondition(e, 1)) throw missing();
            throw e;
        }
    }

    private void legacySave(Account account, JsonNode body) {
        boolean delete = body.has("portfolio") && body.get("portfolio").isNull();
        JsonNode draft = delete ? null : snapshot(body.get("portfolio"));
        // Legacy clients address the current slot rather than a stable ID. A simultaneous
        // delete/recreate or first save can legitimately change that pointer between requests.
        for (int attempt = 0; ; attempt++) {
            var pointer = store.read(owner(account.id()), "LEGACY");
            try {
                if (pointer.isEmpty()) {
                    if (!delete) create(account, draft, "", true);
                } else {
                    long id = number(pointer, "id");
                    if (delete) remove(account, id);
                    else update(account, id, draft, null);
                }
                return;
            } catch (TransactionCanceledException e) {
                if (!pointer.isEmpty() || !failedCondition(e, 1) || attempt >= 3) throw e;
            } catch (ApiFailure e) {
                if (e.status() != 404 || attempt >= 3) throw e;
            }
        }
    }

    public Object post(Account account, String action, JsonNode body) {
        if (action.equals("portfolio")) {
            legacySave(account, body);
            return Map.of("ok", true);
        }
        Long id = body.has("id") ? id(body.get("id").asText()) : null;
        if (action.equals("portfolio-delete")) {
            if (id == null) throw invalid();
            remove(account, id);
            return Map.of("ok", true);
        }
        String name = body.has("name") ? name(body.get("name")) : null;
        if (action.equals("portfolio-rename")) {
            if (id == null || name == null) throw invalid();
            return Map.of("summary", update(account, id, null, name).summary());
        }
        if (!action.equals("portfolio-save")) throw new ApiFailure(400, "request_invalid");
        JsonNode draft = snapshot(body.get("portfolio"));
        Saved written = id == null ? create(account, draft, name == null ? "" : name, false) : update(account, id, draft, name);
        return Map.of("summary", written.summary());
    }
}
