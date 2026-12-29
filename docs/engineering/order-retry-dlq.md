# 주문 유실 방지

> [매칭 락](concurrency.md)을 넣다가 부수적으로 드러난 문제입니다. 로그에 `Error processing order matching
> event` 2건이 찍혔지만, **아무도 그 사실을 알 수 없는 구조**였습니다.

## 문제: 실패한 주문이 자금을 묶은 채 사라진다

```java
// 수정 전
try {
    matchingService.matchOrder(order);
} catch (Exception e) {
    log.error("Error processing order matching event", e);   // ← 메시지는 ACK되고 끝
}
```

주문은 **접수 시점에 이미 예치금 또는 자산을 홀딩**합니다. 매칭이 실패하면 주문은 체결도
취소도 되지 않은 채 자금만 묶인 상태로 남습니다. 그런데 예외를 삼키면 메시지가 ACK되어
사라지므로, 재처리할 방법도 실패를 인지할 방법도 없습니다.

체결(`TradeEvent`) 실패는 다릅니다. 체결은 오프체인 원장에 이미 확정되어 있고, 슬랙 알림과
일일 대사 배치가 불일치를 다시 잡아냅니다. **주문 실패에는 그런 안전망이 없습니다.**

## 해결: 재시도 → DLQ → 알림

예외를 밖으로 던져 리스너의 재시도와 Dead Letter 경로가 동작하게 했습니다.

| 실패 유형 | 처리 |
| :--- | :--- |
| 일시적 (락 대기, 커넥션 순단) | 최대 3회 재시도 (0.5s → 1s → 2s) |
| 영구적 (주문 행 없음) | `AmqpRejectAndDontRequeueException`으로 재시도 없이 즉시 DLQ |
| 재시도 소진 | `tokit.order.dlq`로 이동 후 운영자 알림 |

DLQ에 메시지를 쌓아두기만 하면 아무도 보지 않아 유실과 다를 바 없으므로, 전용 리스너가
도착 즉시 슬랙으로 알리고 `tokit.orders.matching.failures` 메트릭을 올립니다. 알림 본문에는
복구에 필요한 주문 ID·종목·수량·사용자가 모두 담깁니다.

`default-requeue-rejected: false`가 핵심입니다. 기본값(`true`)이면 실패한 메시지가 원본 큐로
되돌아가 **무한 루프**가 됩니다.

## 검증

테스트는 큐 깊이가 아니라 **운영자가 인지하는가**를 검증합니다. DLQ 컨슈머가 큐를 즉시
비우기 때문이기도 하지만, 근본적으로 "메시지가 큐에 있다"는 것이 "사람이 안다"를
의미하지 않기 때문입니다.

```bash
cd backend && ./gradlew test --tests '*OrderEventDeadLetterTest'
```

`OrderEventConsumer`를 예외 삼키던 코드로 되돌리면 테스트 3건이 모두 실패합니다.

> **운영 주의**: 기존 `tokit.order.queue`에는 Dead Letter 설정이 없어 인자가 달라졌습니다.
> RabbitMQ는 인자가 다른 큐의 재선언을 거부(`PRECONDITION_FAILED`)하므로, 배포 전 기존 큐를
> 삭제해야 합니다. `rabbitmqctl delete_queue tokit.order.queue`

