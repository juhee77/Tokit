import http from 'k6/http';
import { check } from 'k6';

/**
 * 체결이 실제로 일어나는 주문 흐름.
 *
 * 기존 order-placement.js 는 BUY 만 넣는다. 반대 방향 주문이 없으므로 매칭은 "후보 0건"으로
 * 끝나고 정산 코드는 한 번도 실행되지 않는다. 매칭 트랜잭션의 비용 구성을 보려면 체결이
 * 일어나야 하므로, 여기서는 VU 를 절반으로 갈라 같은 가격에 매수/매도를 넣는다.
 * 같은 가격이라 들어오는 주문은 반대편 대기 주문과 교차하고, 정상 상태에서는 주문 2건당
 * 1건이 체결된다.
 */
const BASE = __ENV.BASE_URL || 'http://host.docker.internal:18080';
const USERS = parseInt(__ENV.USERS || '20');
const VUS = parseInt(__ENV.VUS || '20');
const STEADY = __ENV.STEADY || '60s';
const PRICE = parseInt(__ENV.PRICE || '10000');

// 주문 수를 고정하면 회차마다 같은 양을 처리하므로 개선 전후를 비교할 수 있다. 0이면 시간 기준으로 넣는다.
const ORDERS = parseInt(__ENV.ORDERS || '0');

export const options = {
  scenarios: ORDERS > 0
    ? { fixed: { executor: 'per-vu-iterations', vus: VUS, iterations: Math.floor(ORDERS / VUS) } }
    : {
        ramp: {
          executor: 'ramping-vus',
          startVUs: 1,
          stages: [
            { duration: '10s', target: VUS },
            { duration: STEADY, target: VUS },
            { duration: '5s', target: 0 },
          ],
        },
      },
  // 적재 단계이므로 임계값을 세우지 않는다. 실패 건수는 요약에서 확인한다.
};

export function setup() {
  const tokens = [];
  for (let i = 1; i <= USERS; i++) {
    const res = http.post(`${BASE}/api/auth/login`, JSON.stringify({
      email: `loadtest-${i}@tokit.com`, password: 'loadtest123',
    }), { headers: { 'Content-Type': 'application/json' } });
    tokens.push(res.json('data.accessToken'));
  }
  return { tokens };
}

export default function (data) {
  // VU 번호의 짝/홀로 방향을 고정한다. 한 계정이 매수와 매도를 번갈아 하면
  // 자기 주문과 체결되어(self-trade) 측정이 비현실적으로 쏠린다.
  const isBuy = __VU % 2 === 1;
  const token = data.tokens[(__VU - 1) % data.tokens.length];

  const res = http.post(`${BASE}/api/orders`, JSON.stringify({
    assetSymbol: __ENV.SYMBOL || 'LOADTEST',
    orderType: isBuy ? 'BUY' : 'SELL',
    price: PRICE,
    quantity: 1,
  }), {
    headers: {
      'Content-Type': 'application/json',
      'Authorization': `Bearer ${token}`,
      'X-Idempotency-Key': `${__VU}-${__ITER}-${Date.now()}`,
    },
  });

  check(res, { 'status 200': (r) => r.status === 200 });
}
