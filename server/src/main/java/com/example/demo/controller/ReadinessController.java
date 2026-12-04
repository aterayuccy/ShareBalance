package com.example.demo.controller;

import com.example.demo.account.MongoStore;
import com.mongodb.MongoException;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReadinessController {
    private final MongoStore store;

    public ReadinessController(MongoStore store) {
        this.store = store;
    }

    @GetMapping("/api/ready")
    public ResponseEntity<?> ready() {
        try {
            store.checkReady();
            return ResponseEntity.ok(Map.of("status", "ready"));
        } catch (MongoException unavailable) {
            return ResponseEntity.status(503).body(Map.of("status", "unavailable"));
        }
    }
}
