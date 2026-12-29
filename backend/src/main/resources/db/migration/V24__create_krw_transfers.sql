-- 원화 입출금 원장 (#46).
--
-- 충전·출금은 지갑 잔액만 바꾸고 기록을 남기지 않아, 플랫폼 안의 원화가 어디서 들어왔는지
-- 추적할 수 없었다. 외부에서 들어오고 나간 모든 원화를 이 표에 남긴다.
CREATE TABLE krw_transfers (
    id              BIGSERIAL PRIMARY KEY,
    user_id         BIGINT         NOT NULL,
    direction       VARCHAR(20)    NOT NULL, -- DEPOSIT / WITHDRAWAL
    source          VARCHAR(20)    NOT NULL, -- MOCK(모의 입출금) / DEMO_GRANT(가입·시드 지급)
    amount          NUMERIC(20, 4) NOT NULL,
    idempotency_key VARCHAR(255),
    status          VARCHAR(20)    NOT NULL, -- PENDING / CONFIRMED
    created_at      TIMESTAMP      NOT NULL DEFAULT CURRENT_TIMESTAMP,
    confirmed_at    TIMESTAMP,
    CONSTRAINT fk_krw_transfers_user FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT ck_krw_transfers_amount CHECK (amount > 0),
    -- Redis 멱등 키는 만료되므로 같은 요청이 두 번 반영되는 것은 여기서 최종적으로 막는다.
    CONSTRAINT uq_krw_transfers_idempotency UNIQUE (user_id, direction, idempotency_key)
);

CREATE INDEX idx_krw_transfers_user_created ON krw_transfers (user_id, created_at);

-- 원장이 생기기 전에 들어온 원화는 개별 기록을 되살릴 수 없다. 도입 시점의 순유입 총액을
-- 기준값으로 한 번 남기고, 이후의 총량 보존은 이 값과의 차이로 검증한다.
CREATE TABLE krw_ledger_baseline (
    id         SMALLINT PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    net_inflow NUMERIC(24, 4) NOT NULL,
    taken_at   TIMESTAMP      NOT NULL DEFAULT CURRENT_TIMESTAMP
);

INSERT INTO krw_ledger_baseline (net_inflow)
SELECT (SELECT COALESCE(SUM(balance + locked_balance), 0) FROM wallets WHERE asset_id IS NULL)
     + (SELECT COALESCE(SUM(fee_amount), 0) FROM trade_fees)
     + (SELECT COALESCE(SUM(amount), 0) FROM subscriptions)
     - (SELECT COALESCE(SUM(payout_amount), 0) FROM dividend_payout_details WHERE status = 'SUCCESS')
     - (SELECT COALESCE(SUM(undistributed_amount), 0) FROM dividend_payouts);
