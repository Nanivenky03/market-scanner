package com.trading.scanner.controller;

import com.trading.scanner.service.data.HistoricalDailyBackfillService;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Starts, monitors and stops the daily-candle history pull. It never starts by itself. */
@RestController
@RequestMapping("/admin/runtime/historical-daily")
@RequiredArgsConstructor
public class HistoricalDailyBackfillController {

    private final HistoricalDailyBackfillService service;

    @Operation(summary = "Start the daily history pull (days defaults to 1825, maximum 2000)")
    @PostMapping("/start")
    public ResponseEntity<?> start(@RequestParam(required = false) Integer days) {
        try {
            return ResponseEntity.accepted().body(service.start(days));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(409).body(Map.of("error", ex.getMessage()));
        }
    }

    @Operation(summary = "Progress of the current or last daily history run")
    @GetMapping("/status")
    public ResponseEntity<?> status() {
        return ResponseEntity.ok(service.status());
    }

    @Operation(summary = "Stop after the current symbol; rows already stored are kept and a later start resumes")
    @PostMapping("/stop")
    public ResponseEntity<?> stop() {
        return ResponseEntity.ok(service.stop());
    }
}
