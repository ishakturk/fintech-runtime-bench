package com.fintech.ledger.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fintech.ledger.dto.ReconciliationRequest;
import com.fintech.ledger.dto.ReconciliationResponse;
import com.fintech.ledger.service.ReconciliationService;

@RestController
@RequestMapping("/api/v1/reconciliation")
public class ReconciliationController {

    private final ReconciliationService reconciliationService;

    public ReconciliationController(ReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @PostMapping("/run")
    public ResponseEntity<ReconciliationResponse> runReconciliation(
            @RequestBody(required = false) ReconciliationRequest request) {
        Integer maxEntries = request != null ? request.getMaxEntries() : null;
        ReconciliationResponse response = reconciliationService.runReconciliation(maxEntries);
        return ResponseEntity.ok(response);
    }
}
