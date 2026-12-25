# ticketing-service

좌석 임시 선점부터 예약 생성, 결제 결과에 따른 예매 확정·취소·만료까지 처리하는 예매 도메인 서비스입니다.

## 책임과 연동

공연 조회는 `concert-service`, PG 승인은 `payment-service`가 담당합니다. 이 서비스는 Redis 임시 선점과 PostgreSQL 예약·좌석 상태를 변경합니다. 인증/공연 내부 API, 결제 내부 요청과 Kafka 이벤트를 연동하며 팬 점수·Inbox/Outbox·정합성 재처리도 담당합니다.

## 주요 처리 흐름

1. 좌석 진입에서 대기열 토큰을 소비하고 접근 상태를 구성합니다.
2. 좌석 선점 요청에서 좌석 상태와 Redis 소유권·수량 제한을 확인합니다.
3. 예약 생성 시 본인 선점과 남은 TTL, 기존 예약 충돌을 검사하고 `HOLDING` 예약과 좌석 항목을 저장합니다.
4. 결제 내부 요청 또는 `payment.events.v1` 이벤트에 따라 예약을 확정·취소·만료하고 Outbox에 결과를 기록합니다.
5. DB 커밋 이후 Redis 선점·접근 상태를 정리합니다. 정합성 작업은 불일치 대상을 점검하고 재처리합니다.

## 상태를 나눠 관리하는 이유

Redis는 만료되는 임시 소유권과 사용자별 선점 목록을, PostgreSQL은 예약·좌석의 지속 상태를 관리합니다. TTL 기반 선점과 예약 트랜잭션을 분리한 구조이므로 DB 트랜잭션이 Redis까지 원자적으로 묶어 주지는 않습니다. Inbox는 입력 이벤트의 중복 처리를 줄이고 Outbox는 예약 변경과 결과 이벤트 기록을 같은 DB 작업에 포함하는 역할입니다. 전송·소비와 상태 보정은 후속 단계입니다.

## 핵심 동작과 변경 시 확인할 점

- 선점 TTL은 5분, 사용자별 같은 공연·회차의 선점은 최대 4석입니다. Lua에서 소유권과 수량을 검사합니다.
- 단일 선점은 같은 사용자가 재요청하면 해제되는 토글입니다. 재시도를 무조건 멱등한 선점으로 취급하면 안 됩니다.
- 일괄 선점은 좌석별 Lua 호출과 실패 보상으로 구성됩니다. 전체 요청이 하나의 Redis 원자 연산인 것은 아닙니다.
- 예약에는 같은 회차의 본인 선점 좌석만 포함하며 만료 시각은 선택 좌석 중 최소 잔여 TTL을 기준으로 정합니다.
- 확정 여부는 DB 예약으로 판단합니다. 예약이 만료 전(`expires_at`)이고 같은 좌석에 다른 활성 예약이 없으면 Redis 선점이 없어도 확정합니다. 만료됐으면 좌석 겹침 여부와 관계없이 확정을 거절하고(`INVALID_HOLD`) 예약을 취소하며 정합성 작업을 기록합니다. 동시 예약은 예약 생성 시 좌석 행 잠금으로 막습니다. 관련 경계 조건은 테스트 문서에서 확인합니다.
- 결제 이벤트는 Inbox로 중복을 확인하고 예약 결과는 Outbox로 기록합니다. DB 커밋과 Redis 정리는 별도 단계이므로 응답뿐 아니라 양쪽 상태를 함께 검증합니다.

## 주요 인터페이스

| 경로 | 역할 |
| --- | --- |
| `GET /api/seats/seats` | 입장 토큰을 사용한 좌석 진입 |
| `POST /api/seats/hold`, `DELETE /api/seats/hold` | 단일 선점·해제 |
| `POST /api/seats/holds`, `POST /api/seats/leave` | 일괄 선점·화면 이탈 |
| `POST /api/bookings`, `GET /api/bookings/{bookingId}` | 예약 생성·조회 |
| `/internal/finalizations` | 확정·취소·만료 |
| `/internal/ops/inbox`, `/internal/ops/reconciliations` | 이벤트·정합성 운영 |

요청 필드와 응답 형식은 아래 컨트롤러·DTO를 기준으로 확인합니다.

## 실행과 설정

PostgreSQL `ticketing`·`concert` 데이터, Redis, Kafka, 인증/공연 서비스가 필요합니다. `DB_*`, `REDIS_*`, `JWT_SECRET`, `KAFKA_BOOTSTRAP_SERVERS`, 내부 API 토큰과 서비스 URL을 확인합니다. 결제 이벤트 연동에는 Debezium 커넥터도 필요합니다.

명령은 저장소 루트에서 실행합니다. `.env`, DB 초기화, CDC 등록 순서는 [로컬 실행 가이드](../infra/README.md#로컬-실행-및-단계별-검증)를 따릅니다. `.env`에 값을 추가할 때는 Compose의 `environment` 전달 여부도 확인합니다.

```bash
docker compose up -d --build ticketing-service
docker compose logs --tail=100 ticketing-service
```

Compose 호스트 포트는 `18084`입니다. 이미지를 다시 빌드할 때 필요한 의존 서비스는 먼저 실행해야 합니다.

## 코드를 읽는 순서

1. [SeatController.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/seats/controller/SeatController.java): 좌석 API·토큰 진입
2. [SeatReservationService.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/seats/service/SeatReservationService.java): 선점·해제·이탈
3. [BookingService.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/bookings/service/BookingService.java): 예약 생성·상세
4. [TicketingFinalizationService.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/finalization/service/TicketingFinalizationService.java): 예약 상태 전이
5. [PaymentEventConsumer.java](src/main/java/com/example/SKALA_Mini_Project_1/kafka/PaymentEventConsumer.java): 결제 이벤트 처리
6. [ReconciliationTaskService.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/reconciliation/service/ReconciliationTaskService.java): 불일치 점검·재처리

## 좌석 테스트용 단독 실행

Redis·PostgreSQL만 사용하는 `seat-test` 프로필과 기능별 검증 한계는
[단독 실행 의존성 안내](../test-docs/seat-hold/01-standalone-dependencies.md)를 참고하세요.

## 검증

`./gradlew :ticketing-service:test :shared-kernel:test`는 팬 점수·Redis 저장소 등 단위 테스트를 실행합니다. 실제 Redis·PostgreSQL로 좌석 선점·동시 예약·늦은 확정을 검증하는 통합 회귀는 `./gradlew :ticketing-service:seatIntegrationTest`(Testcontainers, Docker 필요)로 실행합니다. [좌석 선점 테스트 문서](../test-docs/seat-hold/README.md)에 따라 소유권·TTL·예약·좌석·이벤트를 함께 검증하고, 결제 이후에는 성공 화면 외에 예약의 `CONFIRMED` 상태를 재조회합니다.

[전체 서비스 개요](../README.md)
