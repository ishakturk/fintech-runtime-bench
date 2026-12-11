package com.fintech.ledger.controller;

import com.fintech.ledger.dto.CreateTransferRequest;
import com.fintech.ledger.service.TransferService;
import com.fintech.ledger.service.TransferService.TransferExecutionResult;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/transfers")
public class TransferController {

    private final TransferService transferService;

    public TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> createTransfer(
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody CreateTransferRequest request
    ) {
        TransferExecutionResult result = transferService.executeTransfer(idempotencyKey, request);
        return ResponseEntity.status(result.httpStatus())
                .header("X-Idempotency-Replayed", result.replayed() ? "true" : "false")
                .contentType(MediaType.APPLICATION_JSON)
                .body(result.jsonBody());
    }
}
