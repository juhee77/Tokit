package com.tokit.domain.wallet.repository;

import com.tokit.domain.wallet.entity.KrwTransfer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

public interface KrwTransferRepository extends JpaRepository<KrwTransfer, Long> {

    Optional<KrwTransfer> findByUserIdAndDirectionAndIdempotencyKey(
            Long userId, KrwTransfer.Direction direction, String idempotencyKey);

    /** 1일 충전 한도 검증용. 시연 지급액은 사용자가 충전한 것이 아니므로 뺀다. */
    @Query("SELECT COALESCE(SUM(t.amount), 0) FROM KrwTransfer t WHERE t.userId = :userId "
            + "AND t.direction = com.tokit.domain.wallet.entity.KrwTransfer.Direction.DEPOSIT "
            + "AND t.source = com.tokit.domain.wallet.entity.KrwTransfer.Source.MOCK "
            + "AND t.createdAt >= :since")
    BigDecimal sumUserDepositsSince(@Param("userId") Long userId, @Param("since") LocalDateTime since);

    /**
     * 원화 총량 보존식의 각 항.
     *
     * <p>항마다 따로 조회하면 그 사이에 커밋된 체결이 섞여 거짓 불일치가 나온다.
     * 한 문장은 한 스냅샷을 읽으므로 모든 항을 한 번에 가져온다.
     */
    @Query(value = """
            SELECT (SELECT COALESCE(SUM(balance + locked_balance), 0) FROM wallets WHERE asset_id IS NULL) AS "walletTotal",
                   (SELECT COALESCE(SUM(fee_amount), 0) FROM trade_fees) AS "feeTotal",
                   (SELECT COALESCE(SUM(amount), 0) FROM subscriptions) AS "subscriptionTotal",
                   (SELECT COALESCE(SUM(payout_amount), 0) FROM dividend_payout_details WHERE status = 'SUCCESS')
                     + (SELECT COALESCE(SUM(undistributed_amount), 0) FROM dividend_payouts) AS "dividendTotal",
                   (SELECT COALESCE(SUM(amount), 0) FROM krw_transfers
                     WHERE status = 'CONFIRMED' AND direction = 'DEPOSIT') AS "depositTotal",
                   (SELECT COALESCE(SUM(amount), 0) FROM krw_transfers
                     WHERE status = 'CONFIRMED' AND direction = 'WITHDRAWAL') AS "withdrawalTotal",
                   (SELECT net_inflow FROM krw_ledger_baseline) AS "baseline"
            """, nativeQuery = true)
    LedgerTotals readLedgerTotals();

    interface LedgerTotals {
        BigDecimal getWalletTotal();
        BigDecimal getFeeTotal();
        BigDecimal getSubscriptionTotal();
        BigDecimal getDividendTotal();
        BigDecimal getDepositTotal();
        BigDecimal getWithdrawalTotal();
        BigDecimal getBaseline();
    }
}
