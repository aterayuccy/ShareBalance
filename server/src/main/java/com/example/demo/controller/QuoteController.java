package com.example.demo.controller;

import com.example.demo.service.YahooFinanceService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;
import java.util.Map;

@RestController
public class QuoteController {
    private final YahooFinanceService quotes;

    public QuoteController(YahooFinanceService quotes) {
        this.quotes = quotes;
    }

    @GetMapping({"/api/quote", "/api/quote.php"})
    public ResponseEntity<?> quote(@RequestParam(defaultValue = "") String symbol) {
        String ticker = symbol.trim().toUpperCase(Locale.ROOT);
        if (!ticker.matches("[A-Z0-9^=._-]{1,20}")) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid_symbol"));
        }
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(quotes.quote(ticker));
        } catch (IllegalArgumentException missing) {
            return ResponseEntity.status(404).body(Map.of("error", "quote_not_found"));
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            return ResponseEntity.status(502).body(Map.of("error", "quote_unavailable"));
        }
    }
}
