package com.example.demo.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.TableStatus;
import java.util.Map;

@RestController
public class ReadinessController {
    private final DynamoDbClient database;
    private final String table;

    public ReadinessController(DynamoDbClient database, @Value("${sharebalance.dynamodb.table}") String table) {
        this.database = database;
        this.table = table;
    }

    @GetMapping("/api/ready")
    public ResponseEntity<?> ready() {
        try {
            if (database.describeTable(r -> r.tableName(table)).table().tableStatus() == TableStatus.ACTIVE) {
                return ResponseEntity.ok(Map.of("status", "ready"));
            }
        } catch (SdkException unavailable) {
            // The public readiness endpoint does not expose account, credential or table details.
        }
        return ResponseEntity.status(503).body(Map.of("status", "unavailable"));
    }
}
