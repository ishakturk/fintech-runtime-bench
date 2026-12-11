package com.fintech.ledger.web;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.dto.HealthResponse;
import com.fintech.ledger.service.SanctionsService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {

    private final AppProperties properties;
    private final SanctionsService sanctionsService;

    public HealthController(AppProperties properties, SanctionsService sanctionsService) {
        this.properties = properties;
        this.sanctionsService = sanctionsService;
    }

    @GetMapping("/health")
    public HealthResponse health() {
        return new HealthResponse(
                "UP",
                properties.runtime(),
                sanctionsService.getLoadedCount()
        );
    }
}
