package com.fintech.ledger.controller;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fintech.ledger.dto.CreateTransferRequest;
import com.fintech.ledger.service.TransferService;

@RestController
@RequestMapping("/api/v1/transfers")
public class TransferController {

    private final TransferService transferService;

    public TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    @PostMapping
    public ResponseEntity<String> executeTransfer(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) CreateTransferRequest request) {
        TransferService.TransferExecutionResult result = transferService.executeTransfer(idempotencyKey, request);
        return ResponseEntity.status(result.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Idempotency-Replayed", result.isReplayed() ? "true" : "false")
                .body(result.getBody());
    }
}
