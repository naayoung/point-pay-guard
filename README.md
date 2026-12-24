# PointPay Guard

[![백엔드 테스트](https://github.com/naayoung/point-pay-guard/actions/workflows/backend-test.yml/badge.svg?branch=main)](https://github.com/naayoung/point-pay-guard/actions/workflows/backend-test.yml?query=branch%3Amain)

- **해결한 문제:** 버튼 연타와 재시도, 동시 실행 때문에 결제나 포인트 차감이 두 번 일어나는 문제
- **해결 방법:** Redis 멱등성 키로 반복 요청을 먼저 막고, DB 트랜잭션·비관적 락·Unique 제약으로 정합성을 지킴
- **검증 결과:** 같은 키 요청 5,000건에서 결제와 차감은 1건(H2·메모리 구현), 잔액이 한 건분뿐인 지갑의 동시 주문 2건은 100회 모두 1건만 승인(PostgreSQL·Redis)
 
버튼 연타나 네트워크 재시도로 **같은 결제 요청이 여러 번 들어와도, 승인·정산·취소가 동시에
실행돼도** 결제와 포인트 차감이 정확히 한 번만 일어나도록 만든 포인트 결제 프로젝트입니다.
기능을 많이 만들기보다, 결제에서 틀리면 안 되는 정합성 문제를 직접 재현하고 검증하는 데
집중했습니다.
 
> 이 README 아래쪽에 실행 방법·API 명세·데모 화면이 이어집니다.
 
---
 
## 무엇을 해결하려 했나
 
### 1. 중복 결제 방지 — 멱등성 이중 방어
**문제.** 같은 승인 요청이 반복되면 결제가 두 번 생성되고 포인트가 중복 차감될 수 있습니다.
버튼 연타, 네트워크 재시도처럼 실제 서비스에서 흔한 상황입니다.
 
**설계.** Redis `SET NX`로 Idempotency Key를 선점해 반복 요청을 빠르게 차단하고, 처리 상태와
결과를 저장해 같은 키의 재요청에는 기존 결과를 그대로 돌려줍니다. 여기에 더해 DB Unique
Constraint를 최종 방어선으로 둬서, Redis 단계를 통과한 요청도 DB에서 한 번 더 막습니다.
빠른 차단(Redis)과 최종 정합성(DB)을 **두 겹으로** 나눈 이유는, 캐시 계층만으로는 장애·경합
상황에서 유실 가능성이 있기 때문입니다.
 
**검증.** 같은 키 요청 5,000건을 최대 동시성 200으로 실행해, 결제 레코드 생성과 지갑 차감이
각각 정확히 한 번만 발생하는지 확인했습니다.
 
**같은 키에 다른 주문이 들어오면.** 기존 결제를 키로만 찾으면, 주문 B를 요청한 클라이언트가 주문 A의
결제 결과를 성공 응답으로 받을 수 있습니다. 그래서 키로 찾은 결제의 주문 ID를 요청과 비교하고, 다르면
`422 IDEMPOTENCY_KEY_MISMATCH`로 거절합니다. 키가 살아 있는 경로와 만료 후 다시 선점한 경로를
모두 테스트합니다(H2와 메모리 구현에서 실행하며, 만료는 키를 지워 재현). 응답 기준은 [백엔드 README](backend/README.md#멱등성-키-응답-기준)에 있습니다.
 
### 2. 잘못된 상태 전이 차단 — 도메인 주도 상태 관리
**문제.** 정산이 끝난 결제를 취소하는 것처럼, 허용되면 안 되는 상태 전이가 서비스 곳곳에서
제각각 처리되면 원장이 어긋날 수 있습니다.
 
**설계.** 상태값을 서비스 코드에서 직접 바꾸지 않고 **도메인 메서드를 통해서만** 변경하도록
했습니다. 허용되지 않는 전이(예: `SETTLED` 이후 취소)는 도메인에서 막고, 모든 전이는
이전 상태·다음 상태·사유·발생 시각을 이벤트 이력으로 남겨 추적할 수 있게 했습니다.
 
허용 전이:
`READY → APPROVING → APPROVED → SETTLED` / `APPROVED → CANCELING → CANCELED`
 
### 3. 동시 경합 — 트랜잭션과 락 설계
결제·주문·지갑 잔액·이벤트 이력을 하나의 트랜잭션에서 변경하고, 지갑 잔액 갱신에는 비관적
락을 적용해 동시 차감이 어긋나지 않도록 했습니다.
 
**검증.** 잔액 100,000P 지갑에서 60,000P 주문 두 건을 서로 다른 키로 동시에 승인하면, 항상 한 건만
승인되고 40,000P가 남는지 확인했습니다. 실행 환경별 결과와 한계는
[서로 다른 주문의 동시 결제 테스트](#서로-다른-주문의-동시-결제-테스트)에 정리했습니다.
 
---
 
## 검증 시나리오
 
| 시나리오 | 확인한 것 |
|---|---|
| 동일 키 동시 승인 | 결제 생성과 잔액 차감이 한 번만 발생하는지 |
| 같은 키로 다른 주문 승인 | 422로 거절되고 기존 결제와 잔액이 유지되는지 |
| 잔액 부족 | 결제는 `FAILED`, 주문은 `PAYMENT_FAILED`가 되고 잔액이 유지되는지 |
| 승인 후 취소 | 결제 상태와 포인트 환불이 함께 반영되는지 |
| 서로 다른 주문 동시 승인 | 잔액이 한 건만 감당할 때 한 건만 승인되는지 |
| 정산과 취소 경합 | 허용된 상태 전이만 남는지 |
| 정산 후 취소 | 취소 요청이 규칙대로 거절되는지 |
| 키 선점 직후 중단 | 만료 전에는 409, 만료 후 재요청은 한 번만 승인되는지 |
| 커밋 후 완료 기록 실패 | 고객이 결제 결과를 200으로 받고, 재요청에도 기존 결제를 돌려받는지 |
| 커밋 전 처리 실패 | 오류를 돌려주고 키를 해제해 같은 키로 다시 결제할 수 있는지 |
| 승인된 주문에 새 키로 요청 | 409로 거절되고 추가 차감이 없는지 |
| 이벤트 이력 | 상태 변경 순서가 남는지 |
 
---
 
## 기술 스택
 
Java · Spring Boot · JPA · PostgreSQL · Redis · Docker · (프론트 데모: React, TypeScript)
 
정합성 흐름: **Redis Key/Lock → Transaction → Pessimistic Lock → DB Unique Constraint**
 
---

Spring Boot 백엔드와 React 데모 프론트엔드로 구성된 포인트 결제 상태 흐름 데모입니다. 핵심은 결제 승인 멱등성, 결제 취소 상태 전이, 정산 처리, 이벤트 이력 조회를 한 화면에서 확인하는 것입니다.

## 백엔드 실행

```bash
cd backend
docker compose up -d
./gradlew bootRun --args='--spring.profiles.active=local'
```

기본 H2 프로필로 실행할 수도 있지만 Redis가 필요하므로 로컬 데모에서는 `docker compose up -d` 후 `local` 프로필 실행을 권장합니다.

로컬 DB/Redis 접속값은 환경변수로 덮어쓸 수 있습니다. 예시 값은 `backend/.env.example`에 있으며, 실제 `.env` 파일은 `.gitignore`에 포함되어 커밋되지 않습니다.

앱 시작 시 데모 사용자와 지갑이 자동 생성됩니다.

```text
userId: 1
initial balance: 100000
```

Docker 없이 화면 데모만 빠르게 띄울 때는 Redis 대신 JVM 메모리 기반 멱등성/락을 쓰는 `demo` 프로필을 사용할 수 있습니다.

```bash
cd backend
./gradlew bootRun --args='--spring.profiles.active=demo --server.port=8081'
```

## 프론트엔드 실행

```bash
cd frontend
npm install
npm run dev
```

프론트엔드는 [http://localhost:5173](http://localhost:5173)에서 실행됩니다. Vite proxy가 `/api` 요청을 `http://localhost:8080`으로 전달하므로 백엔드 CORS 설정을 따로 변경하지 않습니다.

위 `demo` 백엔드를 8081에 띄웠다면 프론트도 데모 스크립트로 실행할 수 있습니다.

```bash
cd frontend
npm run dev:demo
```

이 경우 화면은 [http://localhost:5174](http://localhost:5174)에서 열리고, Vite proxy가 `/api` 요청을 `http://localhost:8081`로 전달합니다.

## 실제 백엔드 API

| 기능 | Method | Endpoint | Request |
| --- | --- | --- | --- |
| 주문 생성 | `POST` | `/api/orders` | `{ "userId": 1, "amount": 10000 }` |
| 결제 승인 | `POST` | `/api/payments/approve` | `{ "orderId": 1, "idempotencyKey": "demo-key" }` |
| 결제 취소 | `POST` | `/api/payments/{paymentId}/cancel` | `{ "reason": "사용자 요청" }` |
| 결제 상태 조회 | `GET` | `/api/payments/{paymentId}` | 없음 |
| 결제 이벤트 이력 조회 | `GET` | `/api/payments/{paymentId}/events` | 없음 |
| 전체 결제·정산 집계 조회 | `GET` | `/api/payments/summary` | 없음 |
| 정산 실행 | `POST` | `/api/settlements/run` | 없음 |

백엔드는 전체 결제 건수·금액, `SETTLED` 기준 누적 정산 건수·금액, 결제 상태별 건수·금액을 집계 API로 제공합니다. 프론트 대시보드의 결제·정산 지표는 이 서버 집계를 사용하며, 주문 수와 최근 결제·실패 목록은 목록 조회 API가 없어 현재 브라우저 세션을 기준으로 표시합니다.

## 예시 테스트 흐름

1. 주문 생성: 사용자 ID `1`, 주문 금액 `10000`으로 주문을 생성합니다.
2. 결제 승인: 생성된 주문 ID와 새 Idempotency Key로 승인을 요청합니다.
3. 중복 요청 테스트: 같은 Idempotency Key로 재요청 버튼을 눌러 기존 결제 결과가 반환되는지 확인합니다.
4. 결제 상태 조회: 결제 ID로 상태, 주문 ID, 금액, 승인일시를 확인합니다.
5. 결제 취소: 승인된 결제 ID와 취소 사유로 취소를 요청합니다.
6. 이벤트 이력 조회: 같은 결제 ID로 `beforeStatus`, `afterStatus`, `eventType`, `reason`, `createdAt`을 확인합니다.
7. 정산 실행: 취소하지 않은 `APPROVED` 결제를 만든 뒤 정산을 실행해 `SETTLED` 전이를 확인합니다.

## 백엔드 테스트

기본 백엔드 테스트는 H2 기반으로 결제 승인, 잔액 부족 실패, 취소 환불, 정산 후 취소 불가, 상태 전이 규칙, 전체 결제·정산 집계를 검증합니다.

동일 Idempotency Key 경합 테스트는 같은 주문과 같은 키로 요청 `5,000건`을 만들고, 최대 `200개` 동시성으로 실행합니다. 이 테스트는 승인 성공 `1건`, 중복 요청 `4,999건`, 결제 생성 `1건`, 잔액 `1회` 차감만 발생하는지 확인합니다.

### 서로 다른 주문의 동시 결제 테스트

잔액 `100,000P`인 지갑에서 `60,000P` 주문 두 건을 서로 다른 Idempotency Key로 동시에 승인합니다. 사용자, 지갑, 주문을 먼저 커밋하고, 두 작업의 트랜잭션이 모두 시작된 뒤에 처리를 진행시킵니다. 두 작업이 끝나면 DB를 새로 읽어 `APPROVED` 1건, `FAILED` 1건, 최종 잔액 `40,000P`인지 판정합니다. 어느 주문이 먼저 성공하는지는 고정하지 않습니다.

| DB | 멱등성·락 구현 | 실행 여부 | 반복 | 결과 |
|---|---|---|---|---|
| H2 (인메모리, PostgreSQL 모드) | JVM 메모리 (`demo` 프로필) | 실행함 | 100회 | 100회 통과 |
| PostgreSQL 16.16 | Redis 7.0.15 (`local` 프로필) | 실행함 | 100회 | 100회 통과 |

2026-12-22에 Java 17, 단일 애플리케이션 프로세스로 실행한 결과입니다. PostgreSQL과 Redis는 `docker-compose.yml`의 이미지가 아니라 같은 메이저 버전의 Ubuntu 패키지로 실행했습니다. 처리량과 응답 시간은 측정하지 않았습니다.

기본 `./gradlew test`는 H2 테스트만 실행하고 PostgreSQL 테스트는 건너뜁니다. PostgreSQL 테스트는 전용 스키마를 만들었다가 지우므로 개발용 데이터와 섞이지 않습니다.

```bash
cd backend
docker compose up -d
POINTPAY_POSTGRES_TEST=true ./gradlew test --rerun --tests '*ConcurrentOrderApproval*'
```

**H2 결과만으로는 지갑 락을 검증할 수 없습니다.** 테스트가 문제를 실제로 잡아내는지 보려고 지갑의 락을 임시로 제거하고 각각 100회씩 실행했습니다. 이 변경은 저장소에 남기지 않았습니다.

| 임시 변경 | H2 | PostgreSQL |
|---|---|---|
| 지갑 비관적 락 제거 (`@Version` 유지) | 100회 통과 | 99회 실패, 낙관적 락 예외 |
| 지갑 비관적 락과 `@Version` 모두 제거 | 100회 통과 | 95회 실패, 두 건 모두 승인 |

주문을 잠그는 쿼리는 사용자 테이블을 함께 조인합니다. H2에서는 `FOR UPDATE`가 조인된 사용자 행까지 잠가 같은 사용자의 두 주문이 지갑에 닿기 전에 순서대로 처리됩니다. PostgreSQL에서는 `FOR NO KEY UPDATE OF`로 주문 행만 잠그므로 지갑 락이 실제로 두 주문을 조정합니다.

### 장애 지점과 취소·정산 경합 테스트

처리가 특정 지점에서 끊기거나 두 작업이 겹친 상황을 순서를 고정해 재현합니다. 커밋 후 완료 기록 실패는 처음에 고객이 500을 받는 것으로 확인되어, 커밋된 결제 결과를 200으로 돌려주도록 고쳤습니다([이슈 #6](https://github.com/naayoung/point-pay-guard/issues/6)).

| 상황 | 재현 방법 | 결과 |
|---|---|---|
| 키 선점 직후 프로세스 중단 | 키만 선점하고 해제하지 않음 | 만료 전 재요청은 409, 결제 0건. 만료 후 재요청은 200, 결제 1건 |
| DB 커밋 후 완료 기록 실패 | 키 저장소의 완료 기록이 예외를 던짐 | 200과 결제 결과를 반환하고 실패는 오류 로그로 남김. 키 저장소가 복구된 뒤 같은 키는 만료 전후 모두 기존 결제를 반환 |
| DB 커밋 전 처리 실패 | 승인 트랜잭션이 예외를 던짐 | 500, 결제 0건. 키가 해제되어 같은 키로 다시 요청하면 200, 결제 1건 |
| DB 커밋 전 실패에 키 해제까지 실패 | 없는 주문을 요청하고 키 저장소의 해제가 예외를 던짐 | 원래 오류인 404를 유지. 같은 키는 만료 전 409, 만료 후 200, 결제 1건 |
| 승인된 주문에 새 키로 요청 | 다른 키로 같은 주문을 다시 승인 | 409 `INVALID_ORDER_STATE`, 추가 차감 없음 |
| 정산 중 취소 요청 | 정산 트랜잭션을 연 채 취소 시작 | 취소는 기다렸다가 거절되고 `SETTLED` 유지 |
| 취소 중 정산 실행 | 취소 트랜잭션을 연 채 정산 시작 | 정산은 기다렸다가 해당 결제를 건너뛰고 `CANCELED` 유지 |

각 테스트는 H2와 메모리 구현, PostgreSQL과 Redis에서 실행합니다. 키 만료는 Redis에서만 실제 TTL로 확인하고(만료 전 응답을 확인한 뒤 남은 시간을 단축), 메모리 구현에서는 키를 직접 지웁니다. 프로세스를 실제로 강제 종료하거나 Redis 서버를 끊지는 않았습니다.

취소·정산 경합은 뒤 작업이 결제 행의 잠금을 기다리는 것을 DB에서 확인한 뒤 앞선 트랜잭션을 끝냅니다. PostgreSQL은 `pg_blocking_pids`, H2는 `INFORMATION_SCHEMA.SESSIONS`를 봅니다.

```bash
POINTPAY_POSTGRES_TEST=true ./gradlew test --rerun --tests '*PaymentFailurePoint*' --tests '*CancelSettlementRace*'
```

## 프론트엔드 화면

- 대시보드: 서버 전체 결제 수, 승인 완료, 취소, 정산 완료, 실패 건수와 세션 기준 주문·최근 내역
- 주문 생성
- 결제 승인 및 같은 Idempotency Key 재요청
- 결제 취소
- 정산 처리
- 결제 상태 조회
- 결제 이벤트 이력 조회

## 데모 화면 캡처

아래 이미지는 `demo` 프로필 백엔드와 `npm run dev:demo` 프론트엔드를 실행한 뒤 실제 화면에서 주문 생성, 승인, 중복 요청, 취소, 정산, 이벤트 조회 흐름을 진행하며 캡처한 상태입니다.

### 1. 초기 대시보드

브라우저 세션에 아직 확인한 주문/결제가 없는 상태입니다. 결제·정산 지표는 서버 전체 집계 API를 기준으로 표시하고, 주문 수와 최근 내역은 현재 브라우저 세션을 기준으로 표시합니다.

![초기 대시보드](docs/images/demo-01-empty-dashboard.jpg)

### 2. 주문 생성 완료

기본 데모 사용자 `userId=1`로 주문을 생성하면 주문 ID, 금액, 주문 상태가 응답으로 표시됩니다.

![주문 생성 완료](docs/images/demo-02-order-created.jpg)

### 3. 결제 승인 완료

생성된 주문 ID와 Idempotency Key로 결제를 승인하면 `APPROVED` 상태의 결제 응답이 표시됩니다.

![결제 승인 완료](docs/images/demo-03-payment-approved.jpg)

### 4. 같은 Idempotency Key 재요청

같은 Idempotency Key로 다시 요청해도 새 결제를 만들지 않고 기존 결제 결과를 반환합니다.

![같은 Idempotency Key 재요청](docs/images/demo-04-idempotency-repeat.jpg)

### 5. 결제 취소 완료

`APPROVED` 상태인 다른 결제를 취소하면 `CANCELED` 상태로 전이되고 취소 사유와 취소 시각이 응답에 남습니다.

![결제 취소 완료](docs/images/demo-06-payment-canceled.jpg)

### 6. 정산 처리 완료

취소되지 않은 `APPROVED` 결제는 정산 실행 시 `SETTLED` 상태로 일괄 전이됩니다.

![정산 처리 완료](docs/images/demo-07-settlement-complete.jpg)

### 7. 결제 이벤트 이력 조회

결제 ID로 조회하면 `READY -> APPROVING -> APPROVED -> SETTLED` 상태 전이와 각 이벤트 사유를 한 번에 확인할 수 있습니다.

![결제 이벤트 이력 조회](docs/images/demo-05-payment-events.jpg)

## 연동 시 주의할 점

- 결제 승인 API는 현재 `orderId`, `idempotencyKey`만 받습니다. 프론트의 사용자 ID와 결제 금액 입력은 응답 검증용이며 요청 바디에는 포함하지 않습니다.
- 정산 후 결제는 `SETTLED` 상태가 되며, 백엔드 도메인 규칙상 취소할 수 없습니다.
- 대시보드는 서버 집계 API를 사용하지만, 주문 목록과 결제 목록 조회 API는 아직 없어 최근 내역은 현재 브라우저 세션 기준으로 표시합니다.
- 로컬 실행용 기본 계정과 비밀번호는 데모 편의를 위한 값입니다. 외부에 노출되는 환경에서는 `POINTPAY_DB_PASSWORD` 등 환경변수로 별도 값을 지정해야 합니다.
