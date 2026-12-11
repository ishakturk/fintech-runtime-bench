package com.fintech.ledger.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.dto.HealthResponse;
import com.fintech.ledger.service.SanctionsService;

@RestController
public class HealthController {

    private final AppProperties properties;
    private final SanctionsService sanctionsService;

    public HealthController(AppProperties properties, SanctionsService sanctionsService) {
        this.properties = properties;
        this.sanctionsService = sanctionsService;
    }

    @GetMapping("/health")
    public ResponseEntity<HealthResponse> health() {
        return ResponseEntity.ok(new HealthResponse(
                "UP",
                properties.getRuntimeName(),
                sanctionsService.getLoadedCount()
        ));
    }
}
