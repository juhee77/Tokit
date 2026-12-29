# 락 보유 시간 단축

> "남은 병목은 종목 락으로 직렬화되는 매칭 구간"이라고 적어두었지만, **락 안에서 실제로
> 무엇을 하고 있는지**는 들여다보지 않았습니다. 확인해보니 성능보다 큰 문제가 있었습니다.

## 발견: 락을 쥔 채 네트워크 I/O를 네 번 한다

매칭은 종목 행 배타 락을 쥔 채 진행되고, 락은 **커밋 시점에** 풀립니다. 그런데 그 안에서
외부로 나가는 통신을 네 번 하고 있었습니다.

| 위치 | 작업 |
| :--- | :--- |
| `TradeService` | RabbitMQ 체결 이벤트 발행 |
| `TradeService` | SSE 구독자 전원에게 전송 |
| `MatchingService` | Redis 호가창 저장 |
| `MatchingService` | STOMP 브로드캐스트 |

네트워크 지연이 그대로 종목별 매칭 처리량의 상한이 됩니다. 구독자가 많아질수록 SSE 전송
시간이 늘어나 **매칭이 느려지는** 구조이기도 합니다.

## 더 큰 문제: 롤백되어도 이미 나간 뒤다

성능보다 심각한 것은 정확성이었습니다.

```text
체결 저장 → RabbitMQ 발행 → (이후 실패) → 롤백
                 ↑
        이미 나간 뒤. 온체인 이체가 트리거된다
```

발행된 체결 이벤트는 `ContractService`를 거쳐 **온체인 이체를 트리거**합니다.
트랜잭션이 롤백되면 오프체인 원장에는 없는 체결이 블록체인에 기록됩니다.
**오프체인은 되돌릴 수 있어도 온체인은 되돌릴 수 없습니다.**

## 해결: 커밋 이후로 미룬다

트랜잭션 안에서는 이벤트만 발행하고, 실제 전송은
`@TransactionalEventListener(phase = AFTER_COMMIT)`에서 수행합니다.

```java
// 트랜잭션 안 — 발행만
eventPublisher.publishEvent(new PostCommitEvents.TradeSettled(...));

// 커밋 이후 — 실제 전송
@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
@Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
public void onTradeSettled(PostCommitEvents.TradeSettled event) { ... }
```

`REQUIRES_NEW`가 필요한 이유는 커밋 이후 리스너가 원래 트랜잭션을 쓸 수 없기 때문입니다.
클래스에 걸린 `@Transactional`을 그대로 물려받으면 컨텍스트 기동 단계에서 거부됩니다.

리스너는 커밋 후에 실행되므로 엔티티가 준영속 상태입니다. 지연 로딩이 터지지 않도록
이벤트에는 엔티티가 아니라 **필요한 값만** 담습니다.

## 측정

단일 종목·컨슈머 4개 조건입니다. 종목 락으로 직렬화되는 **최악의 경우**이므로,
락 보유 시간 단축의 효과가 가장 잘 드러납니다.

| 회차 | 트랜잭션 안에서 전송 | 커밋 이후로 이동 |
| :--- | ---: | ---: |
| 1차 | 154.3 건/s | **176.6 건/s** |
| 2차 | 151.7 건/s | **204.9 건/s** |
| 평균 | ~153 건/s | **~191 건/s (+25%)** |

다종목 조건은 이번에 다시 재지 못했습니다. 처리량이 올라가면서 적재한 큐(약 9,300건)를
30초 안에 모두 비워버려, 남은 시간이 분모에 섞이기 때문입니다. 하한값만 나오는 측정은
비교에 쓸 수 없으므로 [증분 호가창 문서](incremental-order-book.md)의 기존 수치를
그대로 둡니다.

## 검증

성능보다 **롤백 시 발행되지 않는지**가 핵심입니다.

```bash
cd backend && ./gradlew test --tests '*PostCommitBroadcastTest'
```

발행을 트랜잭션 안으로 되돌리면 롤백 테스트가 실패합니다. 이 경로가 실재했다는 뜻입니다.

