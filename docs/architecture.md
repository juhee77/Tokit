# 비즈니스 흐름과 개발 규칙

TOKIT STO 플랫폼은 온-오프체인 데이터의 정합성을 보장하며 크게 3가지 비즈니스 플로우로 작동합니다.

## 1) 회원가입 및 KYC 화이트리스트 등록
```mermaid
sequenceDiagram
    autonumber
    actor User as 투자자 (김토킷)
    participant FE as 프론트엔드 (Next.js)
    participant BE as 백엔드 (Spring Boot)
    participant DB as 데이터베이스 (PostgreSQL)
    participant BC as 블록체인 (Hardhat Node)

    User->>FE: 마이페이지 접속
    FE->>BE: GET /api/users/me/mypage
    BE-->>FE: 회원 정보 및 지갑 잔고 반환 (미가입 시 자동 가입)
    User->>FE: KYC인증 토글 클릭
    FE->>BE: PUT /api/users/{id}/kyc?kycStatus=true
    BE->>BC: ERC-1400.addToWhitelist(userAddress) (온체인 화이트리스트 등록)
    BE->>DB: 사용자 KYC 상태 업데이트 (true)
    BE-->>FE: 성공 응답 반환
```
- **화이트리스트 통제**: 블록체인 온체인 상의 자산 이동은 화이트리스트에 등록된 지갑 주소 간에만 승인되므로, 오프체인 KYC 인증 성공 시 즉시 스마트 컨트랙트의 `addToWhitelist` 함수를 동기적으로 호출하여 온체인 규제를 준수합니다.

## 2) 공모 청약 신청 (Primary Market)
```mermaid
sequenceDiagram
    autonumber
    actor User as 투자자 (김토킷)
    participant FE as 프론트엔드 (Next.js)
    participant BE as 백엔드 (Spring Boot)
    participant DB as 데이터베이스 (PostgreSQL/Redis)
    participant BC as 블록체인 (Hardhat Node)

    User->>FE: 마켓 페이지 접속 및 공모 상품 선택
    FE->>BE: GET /api/assets
    BE-->>FE: 자산 목록 및 실시간 모집액/달성률 반환
    User->>FE: 청약 금액 입력 (하단에 실시간 한글 금액 변환 출력)
    FE->>BE: POST /api/assets/{symbol}/subscribe (X-Idempotency-Key 헤더)
    Note over BE: Redis 분산 락을 이용한 멱등성 검증<br/>예치금(KRW) 잔액 확인 및 차감
    BE->>DB: KRW 지갑 잔액 차감 & STO 토큰 지갑 잔고 추가
    BE->>BC: ERC-1400.transferByPartition() (온체인 토큰 배정)
    BE-->>FE: 성공 및 배정 완료 응답 반환
```
- **멱등성 및 온-오프체인 정합성**: 사용자의 이중 결제 방지를 위해 API 요청 헤더에 멱등성 키(`X-Idempotency-Key`)를 필수 포함하고, 예치금 차감 완료 즉시 블록체인의 `transferByPartition` 함수를 실행하여 온체인 증권 배정을 즉시 결산합니다.

## 3) 상장 자산 실시간 거래 (Secondary Market)
```mermaid
sequenceDiagram
    autonumber
    actor User as 투자자
    participant FE as 프론트엔드 (Next.js)
    participant BE as 백엔드 (Spring Boot)
    participant DB as 데이터베이스 (PostgreSQL/Redis)
    participant MQ as RabbitMQ / 매칭 엔진

    FE->>BE: GET /api/trades/asset/{symbol} (최근 체결 조회)
    FE->>BE: STOMP WebSocket 및 SSE 연결 구독
    User->>FE: 매수 / 매도 주문 제출 (지정가/시장가)
    FE->>BE: POST /api/orders (X-Idempotency-Key 헤더)
    BE->>DB: 주문 접수 및 잔고 홀딩(Lock) 처리
    BE->>MQ: Order_Placed 이벤트 발행 및 매칭 엔진 처리
    Note over MQ: 매칭 완료 시 Trade_Success 이벤트 발행
    MQ->>BE: 체결 정보 전송 및 DB 반영
    BE->>FE: WebSocket/SSE 브로드캐스팅 (호가창 및 체결 갱신)
```
- **소유권 검증 및 잔고 반환**: 주문 취소는 반드시 주문 소유자 본인만 요청할 수 있도록 검증하며, 취소 시점의 미체결 잔량만큼만 정확히 홀딩 해제하여 예치금/자산 잔고를 되돌립니다. 이미 체결 완료(FILLED)되었거나 취소된 주문의 재취소는 차단됩니다.

## 4) 배당금 자동 계산 및 원화 분배 배치 흐름 (Spring Batch 5)
```mermaid
sequenceDiagram
    autonumber
    actor Admin as 관리자
    participant FE as 프론트엔드 (Next.js)
    participant BE as 백엔드 (Spring Boot)
    participant Batch as Spring Batch 5
    participant DB as 데이터베이스 (PostgreSQL)

    Admin->>FE: 특정 STO 배당 재원 입력 및 분배 실행
    FE->>BE: POST /api/admin/dividends (X-Idempotency-Key 헤더)
    Note over BE: DividendPayout 마스터 로그 생성 (status: RUNNING)
    BE-->>FE: 비동기 처리 응답 반환 (200 OK)
    BE->>Batch: dividendPayoutJob 비동기 실행 (CompletableFuture)
    loop Paging Reader (Chunk Size: 10)
        Batch->>DB: 해당 STO 보유한 주주 지갑 페이징 조회
        Batch->>Batch: 지분율(보유량 / 총발행량) 계산 및 배당금 산출 (원화 첫째자리 절사)
        Batch->>DB: 주주 KRW 지갑 비관적 배타 락 (FOR UPDATE) 획득 및 배당금 증액
        Batch->>DB: DividendPayoutDetail 상세 로그 영속화 (status: SUCCESS)
    end
    Batch->>DB: DividendPayout 마스터 상태 COMPLETED 변경
    FE->>BE: GET /api/admin/dividends/{payoutId}/details (배치 결과 실시간 조회)
    BE-->>FE: 상세 분배 현황 반환 (지분율, 지급 금액 등)
```
- **데이터 정합성 및 동시성 방어**: 다수의 주주 지갑에 예치금을 일괄 입금하는 동안 발생할 수 있는 동시 충전/출금 이슈를 예방하기 위해, 각 주주의 KRW 지갑을 비관적 배타 락(`PESSIMISTIC_WRITE`)으로 잠금 처리한 후 입금 트랜잭션을 실행합니다.

## 5) 온-오프체인 데이터 대사 배치 흐름 (Reconciliation Batch)
```mermaid
sequenceDiagram
    autonumber
    participant Scheduler as Spring Scheduler (@Scheduled Cron)
    participant Batch as Spring Batch 5
    participant DB as 데이터베이스 (PostgreSQL)
    participant BC as 블록체인 (Hardhat Node)
    participant Slack as 관리자 (Slack Alert)

    Scheduler->>Batch: 일일 정합성 대사 잡 실행 (reconciliationJob)
    loop Paging Reader
        Batch->>DB: 유효 주주 지갑 및 오프체인 토큰 잔고 조회
    end
    loop Processor / Validator
        Batch->>BC: ERC-1400.balanceOfByPartition(walletAddress) 호출 (온체인 잔고 조회)
        Batch->>Batch: 오프체인 잔고 vs 온체인 잔고 1:1 대조 검증
    end
    alt 잔고 불일치 발생
        Batch->>DB: reconciliation_logs에 불일치 원장 기록 저장
        Batch->>Slack: 관리자 채널로 크리티컬 경고 메세지 발송
    end
```
- **온-오프체인 잔고 대사**: 매 영업일 정해진 스케줄러에 따라 오프체인 RDBMS 잔액과 블록체인 온체인 컨트랙트 원장을 상호 대조하며, 불일치가 발견되면 즉시 관리자 채널에 긴급 알림을 전송합니다. *(스케줄러 동작은 단위 테스트로 검증했으나, 대량 데이터 기준 대사 정확도 검증은 미실시)*

- **실시간 비차단 결합**: 거래소 화면 진입 시 STOMP WebSocket (`ws-tokit`) 채널과 SSE (`/api/trades/subscribe/{symbol}`)를 동시 구독하여, 오프체인 매칭 엔진에서 연산된 체결 및 호가 정보를 화면에 실시간으로 반영합니다.

## 6) 스택 간 개발 규칙

아키텍처 붕괴 방지를 위해 아래 3가지 개발 대원칙을 엄격하게 고수합니다.

### 1) API Contract First (계약 우선 개발)
- 백엔드 개발 전에 무조건 JSON 응답 구조(`ApiResponse<T>`)를 확정합니다.
- 프론트엔드는 확정된 계약서(명세)를 기반으로 Mock 데이터를 만들어 UI 바인딩과 상태 관리(Zustand)를 먼저 완성합니다.

### 2) Event-Driven Sync (이벤트 기반 동기화)
- 체결은 매칭 트랜잭션에서 PostgreSQL에 바로 반영하고, 외부 전송은 커밋 이후 이벤트로 분리합니다.
- `[체결 완료]` $\rightarrow$ 백엔드 PostgreSQL 반영 $\rightarrow$ RabbitMQ에 `Trade_Success` 이벤트 발행.
  1. **WebSocket Worker**: 이벤트를 수신하여 Next.js 클라이언트로 실시간 호가 및 시세 갱신 푸시.
  2. **Web3j Worker**: 이벤트를 수신하여 Hardhat 블록체인 노드로의 ERC-1400 전송 트랜잭션 실행.

### 3) 멱등성 (Idempotency) 보장
- 중복 주문/연타로 인한 사고 방지를 위해 프론트엔드는 주문 전송 시 UUID 기반의 `X-Idempotency-Key`를 HTTP 헤더에 실어 보냅니다.
- 백엔드는 Redis `SETNX`(TTL 120초) 기반 선점으로 중복 요청을 차단해 **이중 결제를 막습니다**.
- 단, 이 Redis 락은 **멱등성 전용**입니다. 매칭 경합은 성격이 달라 DB 행 락으로 처리하며,
  그 이유는 [동시성 문제 해결 과정](engineering/concurrency.md)에 적었습니다.
