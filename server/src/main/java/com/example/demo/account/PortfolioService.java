package com.example.demo.account;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Projections.include;
import static com.mongodb.client.model.Sorts.descending;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.set;

import com.example.demo.account.MongoStore.Account;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.ClientSession;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.stereotype.Service;

@Service
public class PortfolioService {
    private static final Pattern SYMBOL = Pattern.compile("[A-Z0-9^=._-]{1,20}");
    private static final Pattern NAME = Pattern.compile("[^\\p{Cc}\\p{Zl}\\p{Zp}]{0,80}");
    private static final Pattern DECIMAL = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[Ee][+-]?[0-9]+)?");
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private final MongoStore store;
    private final ObjectMapper mapper;

    public PortfolioService(MongoStore store, ObjectMapper mapper) {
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

    private Saved saved(Document item) {
        if (item == null) throw missing();
        JsonNode draft = mapper.valueToTree(item.get("snapshot"));
        JsonNode rows = draft.get("rows");
        List<String> symbols = new ArrayList<>(2);
        for (int i = 0; i < Math.min(2, rows.size()); i++) symbols.add(rows.get(i).get("symbol").asText());
        return new Saved(draft, new Summary(MongoStore.number(item, "_id"), item.getString("name"),
                item.getString("savedAt"), symbols, rows.size()));
    }

    private static Bson byId(long ownerId, long id) {
        return and(eq("ownerId", ownerId), eq("_id", id));
    }

    private static Bson legacySlot(long ownerId) {
        return and(eq("ownerId", ownerId), eq("legacy", true));
    }

    public Object get(long ownerId, String action, String id) {
        store.ensureReady();
        return switch (action) {
            case "portfolios" -> {
                var summaries = store.portfolios.find(eq("ownerId", ownerId))
                        .sort(descending("savedAt", "_id"))
                        .map(doc -> saved(doc).summary()).into(new ArrayList<>());
                yield Map.of("portfolios", summaries);
            }
            case "portfolio-get" -> saved(store.portfolios.find(byId(ownerId, id(id))).first());
            case "portfolio" -> {
                var item = store.portfolios.find(legacySlot(ownerId)).first();
                yield Collections.singletonMap("portfolio", item == null ? null : saved(item).portfolio());
            }
            default -> throw new ApiFailure(405, "request_invalid");
        };
    }

    private Saved create(ClientSession session, long ownerId, JsonNode draft, String name, boolean legacy) {
        var item = new Document("_id", store.allocate(session, "PORTFOLIO_ID")).append("ownerId", ownerId)
                .append("name", name).append("snapshot", Document.parse(draft.toString()))
                .append("savedAt", TIME.format(Instant.now()));
        if (legacy) item.append("legacy", true);
        store.portfolios.insertOne(session, item);
        return saved(item);
    }

    private Saved update(ClientSession session, Bson filter, JsonNode draft, String name) {
        List<Bson> changes = new ArrayList<>(3);
        if (draft != null) {
            changes.add(set("snapshot", Document.parse(draft.toString())));
            changes.add(set("savedAt", TIME.format(Instant.now())));
        }
        if (name != null) changes.add(set("name", name));
        var updated = store.portfolios.findOneAndUpdate(session, filter, combine(changes),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        return saved(updated);
    }

    public Object post(Account account, String action, JsonNode body) {
        long ownerId = account.id();
        if (action.equals("portfolio")) {
            JsonNode draft = body.has("portfolio") && body.get("portfolio").isNull() ? null : snapshot(body.get("portfolio"));
            return store.writePortfolio(account, session -> {
                var slot = legacySlot(ownerId);
                if (draft == null) {
                    store.portfolios.deleteOne(session, slot);
                } else if (store.portfolios.find(session, slot).projection(include("_id")).first() == null) {
                    create(session, ownerId, draft, "", true);
                } else {
                    update(session, slot, draft, null);
                }
                return Map.of("ok", true);
            });
        }
        Long id = body.has("id") ? id(body.get("id").asText()) : null;
        if (action.equals("portfolio-delete")) {
            if (id == null) throw invalid();
            return store.writePortfolio(account, session -> {
                if (store.portfolios.deleteOne(session, byId(ownerId, id)).getDeletedCount() == 0) throw missing();
                return Map.of("ok", true);
            });
        }
        String name = body.has("name") ? name(body.get("name")) : null;
        if (action.equals("portfolio-rename")) {
            if (id == null || name == null) throw invalid();
            return store.writePortfolio(account, session ->
                    Map.of("summary", update(session, byId(ownerId, id), null, name).summary()));
        }
        if (!action.equals("portfolio-save")) throw new ApiFailure(400, "request_invalid");
        JsonNode draft = snapshot(body.get("portfolio"));
        return store.writePortfolio(account, session -> {
            Saved written = id == null ? create(session, ownerId, draft, name == null ? "" : name, false)
                    : update(session, byId(ownerId, id), draft, name);
            return Map.of("summary", written.summary());
        });
    }
}
