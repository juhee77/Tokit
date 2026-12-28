package com.tokit.domain.reconciliation.dto;

import java.math.BigDecimal;

/**
 * 원화 총량 보존 점검 결과 (#46).
 *
 * <pre>
 * 지갑 잔고 합 + 수수료 합 + 청약 납입 합 − 배당 지급 합 = 기준값 + 입금 합 − 출금 합
 * </pre>
 *
 * <p>청약 납입금은 지갑에서 나가 발행사로 가고, 배당 재원은 발행사에서 지갑으로 들어온다. 둘 다
 * 입출금이 아니면서 지갑 총액을 바꾸므로 식에 들어가야 한다.
 *
 * @param difference 좌변 − 우변. 양수면 원장에 없는 원화가 생겼고, 음수면 원화가 사라졌다.
 */
public record KrwLedgerAudit(
        BigDecimal walletTotal,
        BigDecimal feeTotal,
        BigDecimal subscriptionTotal,
        BigDecimal dividendTotal,
        BigDecimal depositTotal,
        BigDecimal withdrawalTotal,
        BigDecimal baseline,
        BigDecimal difference
) {
    public boolean balanced() {
        return difference.signum() == 0;
    }
}
