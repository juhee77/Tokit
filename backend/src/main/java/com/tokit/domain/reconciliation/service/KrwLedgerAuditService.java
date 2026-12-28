package com.tokit.domain.reconciliation.service;

import com.tokit.domain.reconciliation.dto.KrwLedgerAudit;
import com.tokit.domain.wallet.repository.KrwTransferRepository;
import com.tokit.infra.alert.SlackAlertService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/** 플랫폼 안의 원화 총량이 입출금 원장과 맞는지 점검한다 (#46). 아무것도 바꾸지 않는다. */
@Service
@RequiredArgsConstructor
@Slf4j
public class KrwLedgerAuditService {

    private final KrwTransferRepository krwTransferRepository;
    private final SlackAlertService slackAlertService;

    public KrwLedgerAudit audit() {
        KrwTransferRepository.LedgerTotals t = krwTransferRepository.readLedgerTotals();
        BigDecimal inside = t.getWalletTotal().add(t.getFeeTotal())
                .add(t.getSubscriptionTotal()).subtract(t.getDividendTotal());
        BigDecimal netInflow = t.getBaseline().add(t.getDepositTotal()).subtract(t.getWithdrawalTotal());
        return new KrwLedgerAudit(t.getWalletTotal(), t.getFeeTotal(), t.getSubscriptionTotal(), t.getDividendTotal(),
                t.getDepositTotal(), t.getWithdrawalTotal(), t.getBaseline(), inside.subtract(netInflow));
    }

    /** 점검하고, 맞지 않으면 운영자에게 알린다. */
    public void auditAndAlert() {
        KrwLedgerAudit audit = audit();
        if (audit.balanced()) {
            log.info("[KRW Ledger Audit] balanced");
            return;
        }
        log.error("[KRW Ledger Audit] CRITICAL: mismatch {}", audit);
        slackAlertService.sendAlert("원화 총량 불일치",
                "지갑·수수료·청약·배당 합계가 입출금 원장과 " + audit.difference().toPlainString() + "원 다릅니다. " + audit);
    }
}
