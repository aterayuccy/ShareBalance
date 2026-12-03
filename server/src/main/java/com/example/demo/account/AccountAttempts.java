package com.example.demo.account;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

@Component
class AccountAttempts {
    private final DynamoDbClient client;
    private final String table;

    AccountAttempts(DynamoDbClient client, @Value("${sharebalance.dynamodb.table}") String table) {
        this.client = client;
        this.table = table;
    }

    void limit(String scope, String address, int maximum) {
        long now = Instant.now().getEpochSecond();
        Map<String, AttributeValue> key = Map.of(
                "pk", AttributeValue.fromS("RATE#" + bucket(scope, address)),
                "sk", AttributeValue.fromS("LIMIT"));
        var update = UpdateItemRequest.builder().tableName(table).key(key);
        try {
            client.updateItem(update.updateExpression("SET attempts = :one, expiresAt = :end")
                    .conditionExpression("attribute_not_exists(pk) OR expiresAt <= :now")
                    .expressionAttributeValues(Map.of(":one", AttributeValue.fromN("1"),
                            ":end", AttributeValue.fromN(Long.toString(now + 600)),
                            ":now", AttributeValue.fromN(Long.toString(now)))).build());
        } catch (ConditionalCheckFailedException activeWindow) {
            try {
                client.updateItem(update.updateExpression("ADD attempts :one")
                        .conditionExpression("attribute_exists(pk) AND attempts < :maximum")
                        .expressionAttributeValues(Map.of(":one", AttributeValue.fromN("1"),
                                ":maximum", AttributeValue.fromN(Integer.toString(maximum)))).build());
            } catch (ConditionalCheckFailedException exhausted) {
                throw new ApiFailure(429, "rate_limited");
            }
        }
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
