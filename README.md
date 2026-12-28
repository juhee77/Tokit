# 🏛️ TOKIT — STO 토큰증권 매칭 엔진 & 거래소 플랫폼

[![CI](https://github.com/juhee77/Tokit/actions/workflows/ci.yml/badge.svg)](https://github.com/juhee77/Tokit/actions/workflows/ci.yml)

부동산 같은 실물 자산을 토큰으로 나눠 발행하고, 투자자가 공모 청약과 호가 거래를 할 수 있게 하는 토큰증권(STO) 거래 플랫폼입니다.
**동시에 주문이 몰려도 원화와 토큰의 총량이 보존되는가**를 제1 기준으로 삼고, 이 불변식을 자동 테스트로 검증합니다.

> 학습과 포트폴리오를 위한 프로젝트입니다. 실제 결제와 본인확인은 연동되어 있지 않으며, 입출금은 모의 기능입니다.

## 핵심 문제와 해결

| 문제 | 해결 | 결과 |
| :--- | :--- | :--- |
| 컨슈머를 늘리면 같은 매도 주문이 중복 체결됨 | 종목 행 배타 락으로 같은 종목의 매칭을 직렬화 | 공급량 10개에 **80개가 체결**되던 것을 10개로 ([상세](docs/engineering/concurrency.md)) |
| 누적 주문이 쌓일수록 매칭 조회가 느려짐 | 등가 조건과 정렬 키를 묶은 복합 인덱스 | 50만 건에서 34.555 ms → **0.031 ms** ([상세](docs/engineering/concurrency.md)) |
| 접수는 578건/s인데 매칭은 8.7건/s | 호가창을 물리화하고 증감만 반영 | 매칭 **111.7건/s(12.8배)** ([상세](docs/engineering/incremental-order-book.md)) |
| 락을 쥔 채 외부로 전송하고, 롤백돼도 온체인 이체가 나감 | 외부 전송을 커밋 이후로 이동 | 롤백 시 발행 0건, 처리량 **+25%** ([상세](docs/engineering/post-commit-broadcast.md)) |
| 락 안에서 같은 행을 체결마다 다시 조회함 | 지갑을 한 번만 잠가 재사용, 후보 조회 전용 인덱스 | 락 보유 10.36 ms → **8.45 ms** ([상세](docs/engineering/matching-cost.md)) |
| 매칭이 실패하면 자금이 묶인 채 주문이 사라짐 | 재시도 → DLQ → 알림, 관리자 재처리 | 실패한 주문을 모두 추적 ([상세](docs/engineering/order-retry-dlq.md)) |
| 배당이 재원보다 많이 지급됨 | 중간 반올림을 없애고 잔액은 발행사에 반환 | 600명 기준 20만 원 초과 지급 → **0원** ([상세](docs/engineering/dividend-integrity.md)) |
| 표준 ERC20 전송으로 KYC 화이트리스트를 우회 | 모든 이동이 지나는 `_update`에서 검사 | 우회 차단, 두 원장 잔고 일치 ([상세](docs/engineering/erc1400-compliance.md)) |
| 구독자 한 명의 오류가 다른 구독자의 체결 알림을 막음 | 구독자별 격리, 엔티티 대신 DTO 전파 | 투자자 정보 노출도 함께 차단 ([상세](docs/engineering/sse-fanout.md)) |

처리량 수치는 모두 로컬 단일 인스턴스에서 측정했습니다. 측정 시점과 조건이 서로 달라 표의 행끼리 비교할 수는 없습니다. 조건과 한계는 각 문서에 적었습니다.

## 아키텍처

```mermaid
flowchart LR
    FE["Frontend<br/>Next.js"] -- "REST" --> BE["Backend<br/>Spring Boot"]
    BE -- "STOMP 호가 / SSE 체결" --> FE
    BE --> PG[("PostgreSQL<br/>원장")]
    BE --> RD[("Redis<br/>호가 스냅샷, 멱등성 키")]
    BE -- "주문 이벤트" --> MQ[["RabbitMQ"]]
    MQ -- "매칭 컨슈머" --> BE
    BE -- "체결 동기화, 일일 대사" --> BC["Blockchain<br/>ERC-1400"]
```

주문 하나는 이렇게 처리됩니다.

1. `POST /api/orders`가 예치금이나 토큰을 홀딩하고 주문을 저장합니다. 커밋된 뒤 RabbitMQ로 매칭 이벤트를 보냅니다.
2. 컨슈머가 종목 행을 잠그고, 가격-시간 우선순위로 체결한 뒤 지갑과 수수료, 호가 집계를 한 트랜잭션으로 정산합니다.
3. 커밋이 끝나면 호가창과 체결 내역을 화면에 보내고, 온체인 이체를 요청합니다.

| 레이어 | 기술 |
| :--- | :--- |
| Backend | Java 25, Spring Boot 4, JPA, Spring Batch, Flyway |
| Frontend | Next.js 16 (App Router), TypeScript, Tailwind CSS, Zustand |
| 데이터와 메시징 | PostgreSQL 17, Redis 7, RabbitMQ 4 |
| Blockchain | Solidity 0.8.28, Hardhat, web3j |
| 관측과 부하 테스트 | Micrometer/Prometheus, k6 |

가입부터 배당까지의 시퀀스 다이어그램은 [비즈니스 흐름과 개발 규칙](docs/architecture.md)에 있습니다.

## 검증하는 불변식

- 체결 총량은 공급량을 넘지 않고, 지갑 잔고는 음수가 되지 않습니다.
- 체결 전후로 토큰 총량이 같고, 원화는 `지갑 잔고 + 수수료`가 보존됩니다.
- 호가창의 증분 집계는 어느 시점에 원장으로 다시 계산해도 같습니다.
- 같은 멱등성 키로 동시에 요청해도 한 번만 반영됩니다.
- 배당은 `재원 = 분배 총액 + 미분배 잔액`이 성립합니다.
- 화이트리스트 밖의 지갑은 어떤 경로로도 토큰을 받지 못합니다.

백엔드 통합 테스트는 실제 PostgreSQL, Redis, RabbitMQ에서 실행됩니다. CI가 PR마다 백엔드 테스트, Hardhat 테스트, 프론트엔드 lint와 빌드를 실행합니다.

## Quick Start

필요한 도구: Java 25, Node.js 22 이상, Docker

```bash
docker compose up -d postgres redis rabbitmq
```

```bash
cd blockchain && npm install && npx hardhat node
```

```bash
cd backend && ./gradlew bootRun
```

```bash
cd frontend && npm install && npm run dev
```

- 화면: http://localhost:3000
- API 문서(Swagger): http://localhost:8080/swagger-ui/index.html

macOS에서는 `./start.sh`로 네 가지를 한 번에 띄울 수 있습니다.

### 테스트

```bash
cd backend && ./gradlew test
```

```bash
cd blockchain && npx hardhat test
```

백엔드 테스트에는 위에서 띄운 PostgreSQL, Redis, RabbitMQ가 필요합니다. 컨트랙트 테스트에는 필요 없습니다.

## 한계와 남은 과제

- **단일 종목 처리량**: 같은 종목의 매칭은 종목 락으로 직렬화되므로 컨슈머를 늘려도 빨라지지 않습니다. 락 안의 비용을 줄이는 작업은 [#22](https://github.com/juhee77/Tokit/issues/22)에서 진행합니다.
- **다종목 확장 배수**: 종목을 1개에서 4개로 늘리면 처리량이 늘어나지만, 배수는 적재량에 따라 1.56~2.66배로 달라졌습니다. 원인은 [#10](https://github.com/juhee77/Tokit/issues/10)에서 확인합니다.
- **외부 연동**: 결제와 본인확인은 모의 구현입니다. 블록체인은 로컬 Hardhat 노드 기준이며 퍼블릭 네트워크의 수수료와 재조직은 다루지 않습니다.
- **단일 인스턴스**: 애플리케이션을 여러 대로 늘린 구성은 측정하지 않았습니다.

## 문서

| 문서 | 내용 |
| :--- | :--- |
| [비즈니스 흐름과 개발 규칙](docs/architecture.md) | 가입, 청약, 거래, 배당, 대사 흐름 |
| [동시성](docs/engineering/concurrency.md) | 중복 체결 재현과 종목 락, 인덱스 |
| [API 부하 테스트](docs/engineering/load-test.md) | 접수와 매칭 처리량의 격차 |
| [증분 호가창](docs/engineering/incremental-order-book.md) | 집계 물리화, 다종목 확장성 측정 |
| [커밋 이후 전송](docs/engineering/post-commit-broadcast.md) | 락 보유 시간 단축과 롤백 안전성 |
| [매칭 비용](docs/engineering/matching-cost.md) | 락 안의 구간별 비용 |
| [주문 유실 방지](docs/engineering/order-retry-dlq.md) | 재시도, DLQ, 알림 |
| [배당 정합성](docs/engineering/dividend-integrity.md) | 초과 지급 결함과 잔액 처리 |
| [체결 스트리밍](docs/engineering/sse-fanout.md) | SSE 다중 구독자 결함 세 가지 |
| [온체인 컴플라이언스](docs/engineering/erc1400-compliance.md) | ERC-1400 우회 차단 |
| [인프라 구성](docs/docker_setup.md), [운영 환경 변수](docs/production_env.md) | 실행과 배포 설정 |
| [API 작성 규칙](docs/api_guidelines.md) | 컨트롤러와 응답 형식 규칙 |

## License

MIT License
