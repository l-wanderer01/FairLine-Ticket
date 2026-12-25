# incident-detector

결제·예매 이벤트를 비교해 운영 이상 징후를 규칙으로 탐지하고 장애 분석 대상을 만드는 서비스입니다.

## 책임과 연동

Kafka 입력, 이벤트 중복 관리, 상관관계 대기, 장애·상태 이력·분석 대기 버전 저장을 담당합니다. LLM 분석은 `incident-agent`, 운영자 조회·조치는 `incident-api`가 담당합니다. Redis는 좌석 선점 상태 확인 등에 사용합니다.

## 주요 처리 흐름

1. 결제·예매 Kafka 이벤트를 수신해 Inbox에 기록하고 규칙에 전달합니다.
2. 즉시 판단 가능한 이상은 장애로 생성·갱신하고 후속 이벤트가 필요한 경우 상관관계 대기로 저장합니다.
3. 스케줄러가 대기 시간과 Redis 선점 상태를 확인해 유령 주문·미확정 결제·좀비 홀드 등을 검사합니다.
4. 장애와 분석 대기 버전을 `incident` 스키마에 저장하면 agent가 분석 작업을 가져갑니다.

## 핵심 동작과 변경 시 확인할 점

- 탐지 규칙은 중복 결제, 유령 주문, 미확정 결제, 좀비 홀드를 다룹니다. 정상 이벤트만 발생하면 장애 목록이 비어 있을 수 있습니다.
- 유령 주문 임계값 기본 5분, 미확정 결제 임계값 기본 2분, 좀비 홀드 유예 기본 60초입니다. 실제 탐지 시점에는 스캔 간격도 영향을 줍니다.
- 대기·좀비 검사 기본 간격은 각 30초입니다. 임계값을 바꿀 때 정상 처리 지연이 오탐으로 분류되지 않는지 확인합니다.
- 현재 이 모듈은 Actuator 의존성이 없습니다. `/actuator/health` 대신 기동·소비 로그와 저장된 장애/분석 대기 데이터를 확인합니다.

## 주요 인터페이스

주 입력은 Kafka 결제·예매 이벤트이며 결과는 `incident` 스키마의 장애·이력·분석 버전입니다. 운영 화면용 HTTP API는 `incident-api`를 사용합니다.

입력·출력 데이터 형식은 아래 코드 진입점의 메시지·엔티티·분석 스키마를 기준으로 확인합니다.

## 실행과 설정

PostgreSQL `incident` 스키마, Redis, Kafka와 결제·티켓팅 Outbox CDC가 필요합니다. `DB_*`, `REDIS_*`, `KAFKA_BOOTSTRAP_SERVERS`, `DETECTOR_*` 설정을 확인합니다.

명령은 저장소 루트에서 실행합니다. `.env`, DB 초기화, CDC 등록 순서는 [로컬 실행 가이드](../infra/README.md#로컬-실행-및-단계별-검증)를 따릅니다. `.env`에 값을 추가할 때는 Compose의 `environment` 전달 여부도 확인합니다.

```bash
docker compose up -d --build incident-detector
docker compose logs --tail=100 incident-detector
```

Compose 호스트 포트는 `18086`입니다. 이미지를 다시 빌드할 때 필요한 의존 서비스는 먼저 실행해야 합니다.

## 코드를 읽는 순서

1. [PaymentEventConsumer.java](src/main/java/com/example/incident/detector/kafka/PaymentEventConsumer.java): 결제 입력
2. [TicketingEventConsumer.java](src/main/java/com/example/incident/detector/kafka/TicketingEventConsumer.java): 예매 입력
3. [IncidentWriteService.java](src/main/java/com/example/incident/detector/incident/IncidentWriteService.java): 장애·분석 대기 버전 저장
4. [PendingCorrelationCheckScheduler.java](src/main/java/com/example/incident/detector/scheduler/PendingCorrelationCheckScheduler.java): 시간 경과 후 상관관계 검사
5. [ZombieHoldCheckScheduler.java](src/main/java/com/example/incident/detector/zombie/ZombieHoldCheckScheduler.java): Redis 선점 검사

## 검증

현재 이 모듈에는 별도 테스트 소스가 없습니다. 격리된 로컬 환경에서 탐지 규칙을 만족하는 이벤트를 준비하고 소비 로그, 장애 유형·상태, 분석 `PENDING` 버전을 확인합니다. [초기화 SQL](../infra/postgres/README.md)의 목업 장애는 탐지 성공 증거로 사용하지 않습니다.

[전체 서비스 개요](../README.md)
