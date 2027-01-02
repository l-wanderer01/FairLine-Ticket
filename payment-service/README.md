# payment-service

Toss Payments와 연동해 결제를 생성·승인하고 실패·만료·취소·환불 후속 처리를 관리하는 서비스입니다.

## 책임과 연동

PG 결제 상태와 결제 이력은 이 서비스가 관리하고 실제 예약·좌석 상태는 `ticketing-service`가 관리합니다. 예약 내부 조회·종료 API를 호출하며 결제 이벤트를 DB에 기록해 Debezium으로 전달합니다.

## 주요 처리 흐름

1. 본인 예약 정보와 결제 가능 여부를 확인해 결제를 생성합니다.
2. 결제 제출에서 PG 주문과 멱등 키를 준비하고 Toss 승인 결과를 처리합니다.
3. 결제 확정 시 `PAYMENT_CONFIRMED` 이벤트를 기록합니다. Debezium → Kafka → 티켓팅 소비자가 예약 확정을 처리합니다.
4. 실패·사용자 취소·웹훅을 처리하고 만료 스케줄러는 티켓팅 내부 만료 API와 연계해 종료 상태를 정리합니다.
5. 만료 이후 승인 등 후속 조치가 필요한 결제는 환불 필요 상태로 관리합니다.

## 이벤트 전달을 분리하는 이유

결제 서비스가 예약 테이블을 직접 확정하는 대신 결과 이벤트를 기록하고 티켓팅이 자신의 예약 상태를 변경합니다. DB에 남긴 이벤트를 CDC가 전달하므로 전송 상태와 업무 상태를 추적할 수 있습니다. 이 구조는 즉시 일괄 확정을 보장하지 않으며 커넥터·Kafka·소비자의 준비와 중복 처리 확인이 필요합니다.

## 핵심 동작과 변경 시 확인할 점

- 결제의 `CONFIRMED`와 예약의 `CONFIRMED`는 별도 상태입니다. 이벤트 전달이 지연되면 두 상태의 반영 시점이 다를 수 있습니다.
- 웹훅 수신 이력과 중복 검사가 있으므로 승인 재요청·중복 웹훅·지연 웹훅을 구분해서 변경·검증합니다.
- 기본 15초 간격으로 만료 대상을 스캔합니다. 만료 시간 경과와 실제 정리 실행 사이에는 차이가 있습니다.
- 결제 상태는 토스의 승인 응답이나 결제 조회 결과로만 바꿉니다. 웹훅 본문의 상태는 사용하지 않으며, 조회에 실패하면 오류를 반환해 토스가 다시 보내게 합니다.
- 제출된 결제를 만료·실패·취소하기 전에 토스 상태를 조회합니다. 승인된 결제는 확정하고, 조회할 수 없으면 `PAYING`을 유지한 채 다음 주기에 다시 확인합니다.
- 가상계좌는 입금이 확인되어야 확정합니다. 발급하면 예약을 입금 기한(`PAYMENT_DEPOSIT_MINUTES`, 기본 30분)까지 연장하고, 기한이 지나면 토스 계좌를 닫고 예약을 만료시킵니다.
- 결제 만료 뒤 들어온 승인 결과는 환불 필요 상태로 이어질 수 있습니다. UI 리다이렉트만으로 예매 성공을 판정하지 않습니다.
- Toss 클라이언트 키는 프론트에, `TOSS_SECRET_KEY`는 서버에 주입합니다. 결제 운영 API는 `PAYMENT_OPS_API_TOKEN`을 사용합니다.

## 주요 인터페이스

| 경로 | 역할 |
| --- | --- |
| `POST /api/payments/create`, `GET /api/payments/{id}` | 결제 생성·조회 |
| `POST /api/payments/{paymentId}/submit`, `POST /api/payments/confirm` | 제출·승인 |
| `POST /api/payments/{paymentId}/fail`, `POST /api/payments/{paymentId}/cancel` | 토스 실패 화면 통지·사용자 취소 |
| `/api/payments/toss/success`, `/api/payments/toss/fail`, `/api/payments/toss/webhook` | PG 결과·웹훅 |
| `/api/payments/refunds/required`, `/api/payments/refunds/{paymentId}/request` | 환불 필요 건·요청 |
| `/api/payments/history` | 사용자 결제 내역 |

요청 필드와 응답 형식은 아래 컨트롤러·DTO를 기준으로 확인합니다.

## 실행과 설정

PostgreSQL `payment` 및 예약 조회 데이터, Redis, 티켓팅, Kafka/CDC, Toss 테스트 키가 필요합니다. `DB_*`, `REDIS_*`, `JWT_SECRET`, `TOSS_*`, `PAYMENT_*`, `TICKETING_SERVICE_BASE_URL`, `TICKETING_INTERNAL_API_TOKEN`, `KAFKA_BOOTSTRAP_SERVERS`를 확인합니다.

명령은 저장소 루트에서 실행합니다. `.env`, DB 초기화, CDC 등록 순서는 [로컬 실행 가이드](../infra/README.md#로컬-실행-및-단계별-검증)를 따릅니다. `.env`에 값을 추가할 때는 Compose의 `environment` 전달 여부도 확인합니다.

```bash
docker compose up -d --build payment-service
docker compose logs --tail=100 payment-service
```

Compose 호스트 포트는 `18085`입니다. 이미지를 다시 빌드할 때 필요한 의존 서비스는 먼저 실행해야 합니다.

## 코드를 읽는 순서

1. [PaymentController.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/payments/controller/PaymentController.java): 사용자·PG 인터페이스
2. [PaymentService.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/payments/service/PaymentService.java): 승인·웹훅·취소·환불 흐름
3. [PaymentEventRecorder.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/payments/service/PaymentEventRecorder.java): DB 이벤트 기록
4. [PaymentScheduler.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/payments/scheduler/PaymentScheduler.java): 만료와 티켓팅 연계
5. [PaymentOpsController.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/payments/controller/PaymentOpsController.java): 운영 조회

## 검증

현재 이 모듈에는 별도 테스트 소스가 없습니다. [통합 실행 가이드](../infra/README.md#로컬-실행-및-단계별-검증)에 따라 테스트 키로 정상 결제·실패·취소·만료를 검증합니다. 결제·예약 최종 상태와 CDC task를 함께 확인하며 외부 웹훅 검증에는 PG가 접근 가능한 수신 URL이 필요합니다.

[전체 서비스 개요](../README.md)
