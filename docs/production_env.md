# 운영 환경 변수

`application.yml`은 로컬 개발 편의를 위해 비밀값마다 기본값을 둡니다. 운영 배포는 반드시 `prod` 프로필로 띄웁니다.

```bash
SPRING_PROFILES_ACTIVE=prod java -jar backend-0.0.1-SNAPSHOT.jar
```

`prod` 프로필의 동작은 두 가지입니다.

- `application-prod.yml`이 아래 비밀값의 기본값을 모두 비웁니다.
- `SecretsGuard`가 다른 빈이 만들어지기 전에 값을 검사합니다. 하나라도 걸리면 위반 항목을 모두 나열한 메시지와 함께 기동을 중단합니다.

## 필수 비밀값

| 환경 변수 | 설정 키 | 거부되는 경우 |
| :--- | :--- | :--- |
| `JWT_SECRET` | `tokit.jwt.secret` | 비어 있음, 로컬 기본값과 같음, 32바이트(256비트) 미만 |
| `BLOCKCHAIN_PRIVATE_KEY` | `tokit.blockchain.private-key` | 비어 있음, 공개된 Hardhat 기본 계정의 개인키 |
| `DB_PASSWORD` | `spring.datasource.password`, `spring.flyway.password` | 비어 있음, 로컬 기본값(`tokit`) |
| `RABBITMQ_PASSWORD` | `spring.rabbitmq.password` | 비어 있음, 로컬 기본값(`tokit`) |

JWT 시크릿은 아래 명령처럼 무작위로 생성해 비밀 저장소에 보관합니다.

```bash
openssl rand -base64 48
```

## 시연용 기능과 시드 계정

| 환경 변수 | `prod` 기본값 | 설명 |
| :--- | :--- | :--- |
| `KYC_ALLOW_STUB` | `false` | 본인확인 서비스가 연동되어 있지 않으면 모든 신청을 통과시키는 스텁이 쓰입니다. `false`이면 스텁으로는 기동하지 않습니다. |

- `BlockchainInitializer`(시연용 자산·계정 생성)는 `prod` 프로필에서 실행되지 않습니다.
- 마이그레이션 V4, V13, V14는 비밀번호가 저장소에 공개된 관리자 계정을 만듭니다. `SeedAccountLockdown`이 기동할 때마다 그 비밀번호를 쓰는 계정의 로그인과 관리자 권한을 해제합니다.
- 운영 관리자는 일반 가입 후 DB에서 직접 승격합니다.

  ```sql
  UPDATE users SET role = 'ADMIN' WHERE email = '운영자 이메일';
  ```

- 로컬이나 시연용 DB를 운영으로 옮겨 쓰지 않습니다. 시드 잔고와 시연용 자산이 그대로 남습니다.

## 연결 정보 (기본값은 로컬용)

| 환경 변수 | 기본값 |
| :--- | :--- |
| `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_USERNAME` | `localhost` / `5432` / `tokit` / `tokit` |
| `REDIS_HOST` / `REDIS_PORT` | `localhost` / `6379` |
| `RABBITMQ_HOST` / `RABBITMQ_PORT` / `RABBITMQ_USERNAME` | `localhost` / `5672` / `tokit` |
| `BLOCKCHAIN_RPC_URL` | `http://localhost:8545` |
| `BLOCKCHAIN_CONTRACT_ADDRESS` | Hardhat 로컬 첫 배포 주소 |
| `PORT` / `MANAGEMENT_PORT` | `8080` / `8081` |

## 원화 입출금

| 환경 변수 | 기본값 | `prod` 기본값 | 설명 |
| :--- | :--- | :--- | :--- |
| `MOCK_DEPOSIT_ENABLED` | `true` | `false` | 실제 입금 확인 없이 잔액을 늘리는 모의 충전 |
| `DEMO_SIGNUP_GRANT_ENABLED` | `true` | `false` | 가입 시 원화 1,000만 원과 대표 종목 토큰 지급 |
| `DEPOSIT_LIMIT_PER_TRANSACTION` / `DEPOSIT_LIMIT_PER_DAY` | `10000000` / `50000000` | 같음 | 사용자별 충전 한도(원) |

## 로컬 개발

프로필을 지정하지 않으면 기본값으로 바로 기동됩니다. 이때 `SecretsGuard`는 기동을 막지 않고, 운영 프로필이었다면 거부됐을 항목을 경고 로그로 한 번 남깁니다.
