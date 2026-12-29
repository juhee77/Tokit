package com.tokit.domain.reconciliation.controller;

import com.tokit.domain.reconciliation.dto.KrwLedgerAudit;
import com.tokit.domain.reconciliation.service.KrwLedgerAuditService;
import com.tokit.global.dto.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 원화 총량 보존 점검 (#46). {@code /api/admin/**}이므로 ADMIN만 호출할 수 있다. */
@Tag(name = "08. Reconciliation (온-오프체인 데이터 대사)", description = "온-오프체인 잔고 대조 및 배치 실행 API")
@RestController
@RequestMapping("/api/admin/reconciliation/krw-ledger")
@RequiredArgsConstructor
public class KrwLedgerAuditController {

    private final KrwLedgerAuditService krwLedgerAuditService;

    @GetMapping
    @Operation(summary = "원화 총량 보존 점검",
            description = "지갑·수수료·청약·배당 합계가 입출금 원장과 맞는지 조회합니다. 아무것도 바꾸지 않습니다.")
    public ResponseEntity<ApiResponse<KrwLedgerAudit>> audit() {
        return ResponseEntity.ok(ApiResponse.success(krwLedgerAuditService.audit()));
    }
}
