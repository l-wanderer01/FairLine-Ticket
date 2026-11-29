# queue-service

예매 요청을 공연·회차별 대기열로 관리하고 좌석 화면으로 들어갈 수 있는 인원을 제어하는 서비스입니다.

## 책임과 연동

사용자·공연 검증은 인증/공연 서비스의 내부 HTTP API를 사용하고 대기 상태는 Redis에 저장합니다. 현재 런타임은 DB 직접 조회를 사용하지 않습니다. 입장 토큰을 발급한 뒤 토큰 소비와 좌석 처리는 `ticketing-service`로 이어집니다.

## 주요 처리 흐름

1. `start` 요청에서 사용자와 공연/회차 관계를 확인하고 팬 점수에 따른 우선순위를 구합니다.
2. 요청 시각과 우선순위를 조합해 Redis Sorted Set에 사용자를 등록합니다.
3. 클라이언트의 `status` 조회에서 순번과 활성 인원을 확인합니다. 여유가 있으면 Lua로 대기열 제거·활성 인원 증가·입장 토큰 발급을 함께 처리합니다.
4. 클라이언트는 토큰으로 티켓팅의 좌석 진입 API를 호출합니다. 스케줄러는 heartbeat가 끊긴 대기 사용자와 활성 인원 상태를 정리합니다.

## 핵심 동작과 변경 시 확인할 점

- 정렬 점수는 `현재 시각 - 우선순위 보정값 + 0~49ms 난수`입니다. 팬 점수 보정은 0~5,000ms로 제한되며 점수 조회 실패 시 0으로 처리합니다.
- 회차별 입장 정원 기본값은 `QUEUE_MAX_SEAT_CAPACITY=500`입니다.
- 입장 토큰 TTL은 180초, 대기 heartbeat TTL은 10분입니다. 상태 조회가 heartbeat를 갱신합니다.
- 실제 입장은 상태 조회에서 처리합니다. `QueueScheduler`는 승급 작업이 아닌 오래된 대기 사용자 정리 작업입니다.
- Redis 키·입장 토큰 payload를 바꾸면 티켓팅과 공통 모듈의 소비·정리 로직도 함께 확인합니다.

## 주요 인터페이스

| 경로 | 역할 |
| --- | --- |
| `POST /api/ticketing/start` | 대기열 등록 |
| `GET /api/ticketing/status` | 순번 조회·입장 판단·토큰 발급 |
| `POST /api/ticketing/leave` | 대기열 이탈 |

공통 요청 매개변수는 `concertId`, `scheduleId`이며 JWT로 사용자를 식별합니다.

요청 필드와 응답 형식은 아래 컨트롤러·DTO를 기준으로 확인합니다.

## 실행과 설정

Redis, `user-auth-service`, `concert-service`를 먼저 준비합니다. `JWT_SECRET`, 두 서비스의 `*_SERVICE_BASE_URL`·내부 API 토큰, `QUEUE_MAX_SEAT_CAPACITY`와 `QUEUE_*_DELAY_MS` 설정을 확인합니다.

명령은 저장소 루트에서 실행합니다. `.env`, DB 초기화, CDC 등록 순서는 [로컬 실행 가이드](../infra/README.md#로컬-실행-및-단계별-검증)를 따릅니다. `.env`에 값을 추가할 때는 Compose의 `environment` 전달 여부도 확인합니다.

```bash
docker compose up -d --build queue-service
docker compose logs --tail=100 queue-service
```

Compose 호스트 포트는 `18083`입니다. 이미지를 다시 빌드할 때 필요한 의존 서비스는 먼저 실행해야 합니다.

## 코드를 읽는 순서

1. [QueueController.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/waiting/controller/QueueController.java): 입장·상태·이탈 API
2. [QueueService.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/waiting/service/QueueService.java): Redis 대기열과 Lua 입장 처리
3. [QueuePriorityPolicy.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/waiting/service/QueuePriorityPolicy.java): 외부 팬 점수 조회와 폴백
4. [QueuePriorityService.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/waiting/service/QueuePriorityService.java): 보정값 상한
5. [QueueScheduler.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/waiting/service/QueueScheduler.java): 대기 사용자 정리
6. [ActiveSeatCleanupScheduler.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/waiting/service/ActiveSeatCleanupScheduler.java): 활성 인원 보정

## 검증

`./gradlew :queue-service:test`로 우선순위, 대기열, 정리 스케줄러의 기존 단위 테스트를 실행합니다. 실제 Redis의 원자적 입장·토큰 만료와 다중 인스턴스 경합은 별도 통합 검증이 필요합니다. 수동 검증에서는 두 사용자로 등록·상태 조회 후 정원과 토큰 소비 결과를 확인합니다.

[전체 서비스 개요](../README.md)
