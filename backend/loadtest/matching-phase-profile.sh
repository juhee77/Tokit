#!/bin/bash
# 단일 종목 매칭 구간별 비용 측정 (#22 1단계). 체결이 일어나는 주문 흐름(order-matching-mix.js)으로 큐를 채우고,
# 큐가 빌 때까지 소진시킨 뒤 /actuator/prometheus 의 tokit.matching.phase 타이머를 수집한다.
set -e
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT="${OUT:-${TMPDIR:-/tmp}/tokit-phase-${CONC:-4}}"
mkdir -p "$OUT"
PG="docker exec -i tokit-postgres psql -U tokit -d tokit -q"
depth(){ curl -s -u tokit:tokit "http://localhost:15672/api/queues/%2F/tokit.order.queue" \
         | python3 -c "import sys,json;print(json.load(sys.stdin)['messages'])"; }
stop_app(){ PID=$(lsof -ti :18080 2>/dev/null || true); [ -n "$PID" ] && kill $PID 2>/dev/null || true
            while lsof -ti :18080 >/dev/null 2>&1; do sleep 1; done; }
start_app(){ cd "$REPO/backend"
             PORT=18080 MANAGEMENT_PORT=18081 SPRING_PROFILES_ACTIVE=loadtest \
               MATCHING_PROFILING_ENABLED=true \
               SPRING_RABBITMQ_LISTENER_SIMPLE_CONCURRENCY=${CONC:-4} \
               SPRING_RABBITMQ_LISTENER_SIMPLE_MAX_CONCURRENCY=${CONC:-4} \
               java -jar build/libs/backend-0.0.1-SNAPSHOT.jar > "$OUT/app.log" 2>&1 &
             while ! grep -qE "Started TokitApplication|APPLICATION FAILED" "$OUT/app.log" 2>/dev/null; do sleep 2; done
             grep -q "APPLICATION FAILED" "$OUT/app.log" && { echo "app failed"; exit 1; } || true; }

stop_app
docker exec tokit-rabbitmq rabbitmqctl purge_queue tokit.order.queue >/dev/null 2>&1 || true
docker exec tokit-rabbitmq rabbitmqctl purge_queue tokit.order.dlq   >/dev/null 2>&1 || true
# 처음 띄울 때 Flyway가 스키마를 최신으로 올린다.
start_app; stop_app
$PG <<SQL
DELETE FROM order_book_levels;
DELETE FROM trade_fees WHERE trade_id IN (SELECT t.id FROM trades t JOIN assets a ON a.id=t.asset_id WHERE a.symbol LIKE 'LOADTEST%');
DELETE FROM trades  WHERE asset_id IN (SELECT id FROM assets WHERE symbol LIKE 'LOADTEST%');
DELETE FROM orders  WHERE asset_id IN (SELECT id FROM assets WHERE symbol LIKE 'LOADTEST%');
DELETE FROM wallets WHERE user_id IN (SELECT id FROM users WHERE email LIKE 'loadtest-%');
DELETE FROM wallets WHERE asset_id IN (SELECT id FROM assets WHERE symbol LIKE 'LOADTEST%');
DELETE FROM users   WHERE email LIKE 'loadtest-%';
DELETE FROM assets  WHERE symbol LIKE 'LOADTEST%';
DELETE FROM issuers WHERE biz_reg_no='loadtest-issuer';
INSERT INTO issuers (company_name, biz_reg_no) VALUES ('LoadTest Issuer','loadtest-issuer');
INSERT INTO assets (issuer_id,name,symbol,total_supply,issue_price,status,contract_address)
SELECT i.id,'LoadTest','LOADTEST',100000000,10000,'거래중','0xLT1' FROM issuers i WHERE i.biz_reg_no='loadtest-issuer';
SQL
start_app
for i in $(seq 1 20); do
  curl -s -o /dev/null -X POST http://localhost:18080/api/users/signup -H "Content-Type: application/json" \
    -d "{\"email\":\"loadtest-$i@tokit.com\",\"name\":\"LT $i\",\"password\":\"loadtest123\",\"walletAddress\":\"0xLT$(printf '%06d' $i)\"}"
done
$PG <<'SQL'
DELETE FROM wallets w USING wallets w2
WHERE w.user_id=w2.user_id AND w.asset_id IS NULL AND w2.asset_id IS NULL AND w.id>w2.id
  AND w.user_id IN (SELECT id FROM users WHERE email LIKE 'loadtest-%');
-- 주문은 실명확인을 마친 사용자만 낼 수 있다. 측정 계정은 온체인과 무관하므로 DB에서 직접 승인한다.
UPDATE users SET kyc_status=true WHERE email LIKE 'loadtest-%';
UPDATE wallets SET balance=100000000000, locked_balance=0
WHERE asset_id IS NULL AND user_id IN (SELECT id FROM users WHERE email LIKE 'loadtest-%');
-- 매도 측이 토큰을 가져야 체결이 일어난다. 매수 측도 미리 만들어 체결 중 지갑 생성 insert를 뺀다.
INSERT INTO wallets (user_id, asset_id, balance, locked_balance)
SELECT u.id, a.id, 1000000, 0 FROM users u, assets a
WHERE u.email LIKE 'loadtest-%' AND a.symbol='LOADTEST';
SQL
echo "seeded: $($PG -At -c "SELECT count(*) FROM wallets w JOIN users u ON u.id=w.user_id WHERE u.email LIKE 'loadtest-%'") wallets"

T0=$SECONDS
cd "$REPO/backend/loadtest"
docker run --rm -i --add-host=host.docker.internal:host-gateway -v "$PWD:/scripts" \
  -e VUS="${VUS:-20}" -e STEADY="${STEADY:-60s}" \
  grafana/k6:latest run --summary-trend-stats "avg,p(95)" /scripts/order-matching-mix.js > "$OUT/k6.log" 2>&1 || true
echo "k6 done in $((SECONDS-T0))s, queue=$(depth)"
# 큐가 빌 때까지 소진 (최대 10분)
LIMIT=$((SECONDS+600))
while [ "$(depth)" -gt 0 ] && [ $SECONDS -lt $LIMIT ]; do sleep 5; done
sleep 5
echo "drained at $((SECONDS-T0))s, queue=$(depth)"
curl -s http://localhost:18081/actuator/prometheus > "$OUT/prometheus.txt"
$PG -At -c "SELECT 'orders',count(*) FROM orders o JOIN assets a ON a.id=o.asset_id WHERE a.symbol='LOADTEST'
            UNION ALL SELECT 'trades',count(*) FROM trades t JOIN assets a ON a.id=t.asset_id WHERE a.symbol='LOADTEST'
            UNION ALL SELECT 'open', count(*) FROM orders o JOIN assets a ON a.id=o.asset_id WHERE a.symbol='LOADTEST' AND o.status IN ('OPEN','PARTIAL')" > "$OUT/db.txt"
cat "$OUT/db.txt"
python3 "$REPO/backend/loadtest/matching-phase-report.py" "$OUT/prometheus.txt"
stop_app
uptime
