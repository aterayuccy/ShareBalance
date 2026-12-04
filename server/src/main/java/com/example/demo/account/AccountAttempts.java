package com.example.demo.account;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import org.springframework.stereotype.Component;

@Component
class AccountAttempts {
    private final SqliteStore store;

    AccountAttempts(SqliteStore store) {
        this.store = store;
    }

    void limit(String scope, String address, int maximum) {
        var bucket = bucket(scope, address);
        long now = Instant.now().getEpochSecond();
        int count = store.write(db -> {
            try (var expired = db.prepareStatement("DELETE FROM attempts WHERE expires <= ?")) {
                expired.setLong(1, now);
                expired.executeUpdate();
            }
            try (var bump = db.prepareStatement("""
                    INSERT INTO attempts(bucket, attempts, expires) VALUES (?, 1, ?)
                    ON CONFLICT(bucket) DO UPDATE SET attempts = attempts + 1 RETURNING attempts
                    """)) {
                bump.setString(1, bucket);
                bump.setLong(2, now + 600);
                try (var row = bump.executeQuery()) {
                    row.next();
                    return row.getInt(1);
                }
            }
        });
        if (count > maximum) throw new ApiFailure(429, "rate_limited");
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
