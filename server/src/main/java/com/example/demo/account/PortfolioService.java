package com.example.demo.account;

import com.example.demo.account.SqliteStore.Account;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class PortfolioService {
    private static final Pattern SYMBOL = Pattern.compile("[A-Z0-9^=._-]{1,20}");
    private static final Pattern NAME = Pattern.compile("[^\\p{Cc}\\p{Zl}\\p{Zp}]{0,80}");
    private static final Pattern DECIMAL = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[Ee][+-]?[0-9]+)?");
    private final SqliteStore store;
    private final ObjectMapper mapper;

    public PortfolioService(SqliteStore store, ObjectMapper mapper) {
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

    private JsonNode parseSnapshot(ResultSet result) throws SQLException {
        try {
            return mapper.readTree(result.getString("snapshot"));
        } catch (JsonProcessingException error) {
            throw new SQLException("Invalid stored portfolio snapshot", error);
        }
    }

    private Saved saved(ResultSet result) throws SQLException {
        JsonNode draft = parseSnapshot(result);
        JsonNode rows = draft.get("rows");
        List<String> symbols = new ArrayList<>(2);
        for (int i = 0; i < Math.min(2, rows.size()); i++) symbols.add(rows.get(i).get("symbol").asText());
        return new Saved(draft, new Summary(result.getLong("id"), result.getString("name"),
                result.getString("saved_at"), symbols, rows.size()));
    }

    private static void bind(PreparedStatement statement, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
    }

    private Saved fetchOne(Connection db, String sql, Object... values) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            bind(statement, values);
            try (var result = statement.executeQuery()) {
                if (!result.next()) throw missing();
                return saved(result);
            }
        }
    }

    private static int execute(Connection db, String sql, Object... values) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            bind(statement, values);
            return statement.executeUpdate();
        }
    }

    private List<Summary> summaries(Connection db, long ownerId) throws SQLException {
        try (var statement = db.prepareStatement("""
                SELECT id, name, saved_at, snapshot FROM portfolios
                WHERE account_id = ? ORDER BY saved_at DESC, id DESC
                """)) {
            statement.setLong(1, ownerId);
            try (var result = statement.executeQuery()) {
                List<Summary> summaries = new ArrayList<>();
                while (result.next()) summaries.add(saved(result).summary());
                return summaries;
            }
        }
    }

    private JsonNode legacyPortfolio(Connection db, long ownerId) throws SQLException {
        try (var statement = db.prepareStatement("SELECT snapshot FROM portfolios WHERE account_id = ? AND legacy_slot = 1")) {
            statement.setLong(1, ownerId);
            try (var result = statement.executeQuery()) {
                return result.next() ? parseSnapshot(result) : null;
            }
        }
    }

    public Object get(long ownerId, String action, String id) {
        return store.read(db -> switch (action) {
            case "portfolios" -> Map.of("portfolios", summaries(db, ownerId));
            case "portfolio-get" -> fetchOne(db, """
                    SELECT id, name, saved_at, snapshot FROM portfolios WHERE account_id = ? AND id = ?
                    """, ownerId, id(id));
            case "portfolio" -> Collections.singletonMap("portfolio", legacyPortfolio(db, ownerId));
            default -> throw new ApiFailure(405, "request_invalid");
        });
    }

    public Object post(Account account, String action, JsonNode body) {
        long ownerId = account.id();
        if (action.equals("portfolio")) {
            JsonNode draft = body.has("portfolio") && body.get("portfolio").isNull() ? null : snapshot(body.get("portfolio"));
            return store.writePortfolio(account, db -> {
                if (draft == null) {
                    execute(db, "DELETE FROM portfolios WHERE account_id = ? AND legacy_slot = 1", ownerId);
                } else {
                    execute(db, """
                            INSERT INTO portfolios(account_id, snapshot, legacy_slot, saved_at)
                            VALUES (?, ?, 1, strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
                            ON CONFLICT(account_id, legacy_slot) DO UPDATE SET
                                snapshot = excluded.snapshot, saved_at = excluded.saved_at
                            """, ownerId, draft.toString());
                }
                return Map.of("ok", true);
            });
        }

        Long id = body.has("id") ? id(body.get("id").asText()) : null;
        if (action.equals("portfolio-delete")) {
            if (id == null) throw invalid();
            return store.writePortfolio(account, db -> {
                if (execute(db, "DELETE FROM portfolios WHERE account_id = ? AND id = ?", ownerId, id) == 0) throw missing();
                return Map.of("ok", true);
            });
        }

        String name = body.has("name") ? name(body.get("name")) : null;
        if (action.equals("portfolio-rename")) {
            if (id == null || name == null) throw invalid();
            return store.writePortfolio(account, db -> Map.of("summary", fetchOne(db, """
                    UPDATE portfolios SET name = ? WHERE account_id = ? AND id = ?
                    RETURNING id, name, saved_at, snapshot
                    """, name, ownerId, id).summary()));
        }
        if (!action.equals("portfolio-save")) throw new ApiFailure(400, "request_invalid");
        String draft = snapshot(body.get("portfolio")).toString();
        return store.writePortfolio(account, db -> {
            Saved written;
            if (id == null) {
                written = fetchOne(db, """
                        INSERT INTO portfolios(account_id, name, snapshot, saved_at)
                        VALUES (?, ?, ?, strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
                        RETURNING id, name, saved_at, snapshot
                        """, ownerId, name == null ? "" : name, draft);
            } else {
                written = fetchOne(db, """
                        UPDATE portfolios SET name = COALESCE(?, name), snapshot = ?,
                            saved_at = strftime('%Y-%m-%dT%H:%M:%fZ', 'now')
                        WHERE account_id = ? AND id = ? RETURNING id, name, saved_at, snapshot
                        """, name, draft, ownerId, id);
            }
            return Map.of("summary", written.summary());
        });
    }
}
