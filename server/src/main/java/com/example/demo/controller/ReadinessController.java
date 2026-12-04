package com.example.demo.controller;

import com.example.demo.account.SqliteStore;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReadinessController {
    private final SqliteStore store;

    public ReadinessController(SqliteStore store) {
        this.store = store;
    }

    @GetMapping("/api/ready")
    public ResponseEntity<?> ready() {
        try {
            store.checkReady();
            return ResponseEntity.ok(Map.of("status", "ready"));
        } catch (SqliteStore.Unavailable unavailable) {
            return ResponseEntity.status(503).body(Map.of("status", "unavailable"));
        }
    }
}
