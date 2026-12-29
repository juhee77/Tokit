-- 매칭 후보 조회용 부분 인덱스 (#22).
--
-- 후보 조회는 종목 락을 쥔 채 실행된다. 활성 주문만 담아 체결이 끝난 과거 주문이 쌓여도 커지지 않고,
-- (종목, 방향)으로 고정한 뒤 가격, 접수 시각 순서로 읽으므로 LIMIT만큼만 읽고 멈춘다.
-- 매수 호가는 가격 내림차순, 접수 시각 오름차순이라 방향이 섞여 있어 인덱스를 따로 둔다.
CREATE INDEX idx_orders_active_sell
    ON orders (asset_id, price, created_at)
    WHERE type = 'SELL' AND status IN ('OPEN', 'PARTIAL');

CREATE INDEX idx_orders_active_buy
    ON orders (asset_id, price DESC, created_at)
    WHERE type = 'BUY' AND status IN ('OPEN', 'PARTIAL');
