package com.example.demo.account;

import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import org.bson.Document;
import org.springframework.stereotype.Component;
import static com.mongodb.client.model.Filters.eq;

@Component
class AccountAttempts {
    private final MongoStore store;

    AccountAttempts(MongoStore store) {
        this.store = store;
    }

    void limit(String scope, String address, int maximum) {
        store.ensureReady();
        // Reset expired windows during the update, even when TTL cleanup has not run yet.
        var previousEnd = new Document("$ifNull", List.of("$expiresAt", new Date(0)));
        var expired = new Document("$lte", List.of(previousEnd, "$$NOW"));
        var incremented = new Document("$add", List.of(new Document("$ifNull", List.of("$attempts", 0)), 1));
        var capped = new Document("$min", List.of(maximum + 1, incremented));
        var count = new Document("$cond", List.of(expired, 1, capped));
        var newEnd = new Document("$add", List.of("$$NOW", 600_000));
        var end = new Document("$cond", List.of(expired, newEnd, "$expiresAt"));
        var update = new Document("$set", new Document("attempts", count).append("expiresAt", end));
        var result = store.attempts.findOneAndUpdate(eq("_id", bucket(scope, address)), List.of(update),
                new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
        if (MongoStore.number(result, "attempts") > maximum) throw new ApiFailure(429, "rate_limited");
    }

    private static String bucket(String scope, String address) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((scope + ":" + address).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
