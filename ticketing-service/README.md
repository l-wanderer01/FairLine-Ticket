# ticketing-service

좌석 임시 선점부터 예약 생성, 결제 결과에 따른 예매 확정·취소·만료까지 처리하는 예매 도메인 서비스입니다.

## 책임과 연동

공연 조회는 `concert-service`, PG 승인은 `payment-service`가 담당합니다. 이 서비스는 Redis 임시 선점과 PostgreSQL 예약·좌석 상태를 변경합니다. 인증/공연 내부 API, 결제 내부 요청과 Kafka 이벤트를 연동하며 팬 점수·Inbox/Outbox·정합성 재처리도 담당합니다.

## 주요 처리 흐름

1. 좌석 진입에서 대기열 토큰을 소비하고 접근 상태를 구성합니다.
2. 좌석 선점 요청에서 좌석 상태와 Redis 소유권·수량 제한을 확인합니다.
3. 예약 생성 시 본인 선점과 남은 TTL, 기존 예약 충돌을 검사하고 `HOLDING` 예약과 좌석 항목을 저장합니다.
4. 결제 내부 요청 또는 `payment.events.v1` 이벤트에 따라 예약을 확정·취소·만료하고 Outbox에 결과를 기록합니다.
5. 예약 상태와 정리 작업(`seat_cleanup_tasks`)을 같은 트랜잭션에 기록하고, DB 커밋 이후 그 예약의 Redis 선점·접근 세션을 정리합니다. 정합성 작업은 불일치 대상을 점검하고 재처리합니다.

## 상태를 나눠 관리하는 이유

Redis는 만료되는 임시 소유권과 사용자별 선점 목록을, PostgreSQL은 예약·좌석의 지속 상태를 관리합니다. TTL 기반 선점과 예약 트랜잭션을 분리한 구조이므로 DB 트랜잭션이 Redis까지 원자적으로 묶어 주지는 않습니다. Inbox는 입력 이벤트의 중복 처리를 줄이고 Outbox는 예약 변경과 결과 이벤트 기록을 같은 DB 작업에 포함하는 역할입니다. 전송·소비와 상태 보정은 후속 단계입니다.

## 핵심 동작과 변경 시 확인할 점

- 선점 TTL은 5분, 사용자별 같은 공연·회차의 선점은 최대 4석입니다. Lua에서 소유권과 수량을 검사합니다.
- 단일 선점(`POST /api/seats/hold`)은 이미 본인이 선점한 좌석이면 기존 선점을 유지하고 성공을 반환합니다. 만료 시각은 연장하지 않습니다. 해제는 `DELETE /api/seats/hold`만 수행합니다.
- 일괄 선점은 Lua 한 번으로 모든 좌석의 소유자와 4매 제한을 확인한 뒤 전체를 선점하거나 하나도 선점하지 않습니다. 이미 본인이 선점한 좌석은 성공으로 처리하므로 응답을 받지 못했을 때 같은 요청을 다시 보낼 수 있습니다. DB의 판매 상태 확인은 Lua 실행 전의 별도 단계입니다.
- 예약에는 같은 회차의 본인 선점 좌석만 포함하며 만료 시각은 선택 좌석 중 최소 잔여 TTL을 기준으로 정합니다.
- 확정 여부는 DB 예약으로 판단합니다. 예약이 만료 전(`expires_at`)이고 같은 좌석에 다른 활성 예약이 없으면 Redis 선점이 없어도 확정합니다. 만료됐으면 좌석 겹침 여부와 관계없이 확정을 거절하고(`INVALID_HOLD`) 예약을 취소하며 정합성 작업을 기록합니다. 확정할 때 변경된 좌석 수가 예약 좌석 수와 다르면 예외를 던져 예약·좌석·Outbox를 모두 롤백하고 결제 이벤트를 재시도합니다. 동시 예약은 예약 생성 시 좌석 행 잠금으로 막습니다. 관련 경계 조건은 테스트 문서에서 확인합니다.
- 결제 이벤트는 Inbox로 중복을 확인하고 예약 결과는 Outbox로 기록합니다. DB 커밋과 Redis 정리는 별도 단계이므로 응답뿐 아니라 양쪽 상태를 함께 검증합니다.
- 좌석 키의 값은 `userId:holdToken`이고 토큰은 선점할 때마다 새로 만듭니다. 접근 키의 값은 입장할 때마다 새로 만드는 세션 ID입니다. 예약은 생성 시점의 토큰과 세션 ID를 저장하며, 예약 종료 정리는 현재 값이 저장한 값과 같을 때만 삭제합니다. 같은 사용자의 새 선점과 새 세션은 유지됩니다.

## 예약 종료 후 정리와 재시도

- 커밋 직후 한 번 정리를 시도합니다. 스케줄러가 5초 간격으로 남은 작업을 다시 실행하고, 성공하면 작업 행을 삭제합니다. 정리는 여러 번 실행해도 결과가 같습니다.
- 실패하면 5, 10, 20, 40초 후, 그다음부터 60초 간격으로 총 10회(약 6분 15초) 시도합니다. 정리 대상 키의 TTL이 최대 5분이므로 재시도 기간이 끝나기 전에 키는 만료됩니다.
- 10회 모두 실패하면 `FAILED`로 남기고 오류 로그를 기록합니다. 자동으로 다시 시도하지 않으며 운영 API로 재시도합니다.
- 간격과 횟수는 `TICKETING_SEAT_CLEANUP_*` 환경변수로 바꿉니다.
- 만료되거나 새 입장으로 대체된 세션의 active 차감은 queue-service의 `ActiveSeatCleanupScheduler`가 보정합니다.

## 주요 인터페이스

| 경로 | 역할 |
| --- | --- |
| `GET /api/seats/seats` | 입장 토큰을 사용한 좌석 진입 |
| `POST /api/seats/hold`, `DELETE /api/seats/hold` | 단일 선점·해제 |
| `POST /api/seats/holds`, `POST /api/seats/leave` | 일괄 선점·화면 이탈 |
| `POST /api/bookings`, `GET /api/bookings/{bookingId}` | 예약 생성·조회 |
| `POST /api/bookings/{bookingId}/cancel` | 결제를 시작하지 않은 본인 예약 취소 |
| `/internal/finalizations` | 확정·취소·만료·입금 대기 연장 |
| `/internal/ops/inbox`, `/internal/ops/reconciliations` | 이벤트·정합성 운영 |
| `/internal/ops/seat-cleanups` | 정리 작업 요약(`/summary`), 실패 목록(`/failed-tasks`), 재시도(`/failed-tasks/{taskId}/retry`) |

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
