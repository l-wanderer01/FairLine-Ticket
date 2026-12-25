# concert-service

공연 목록과 상세 정보, 회차별 좌석 배치를 제공하는 조회 서비스입니다. 예매 화면이 공연과 좌석 상태를 표시할 때 사용합니다.

## 책임과 연동

공연·회차의 관계와 아티스트 정보, 좌석 맵·구역별 조회를 제공합니다. 좌석 선점과 예약 변경은 `ticketing-service`가 담당합니다. 좌석 조회는 PostgreSQL의 좌석 상태와 Redis의 임시 선점을 조합합니다.

## 주요 처리 흐름

1. 공연 목록·상세 요청에서 공개 공연 데이터를 조회합니다.
2. 좌석 요청에서 회차의 좌석 배치와 DB 상태를 읽습니다.
3. 좌석별 Redis 소유자와 TTL을 일괄 조회해 본인 선점 여부·만료 시각·표시 상태를 구성합니다.
4. 내부 API는 대기열·티켓팅에 공연/회차 관계와 아티스트 ID를 제공합니다.

## 핵심 동작과 변경 시 확인할 점

- 공연 조회 캐시의 기본 TTL은 5분입니다. 데이터 변경 직후에는 캐시 만료 시점도 확인합니다.
- DB의 `status`와 화면용 `displayStatus`는 구분됩니다. DB가 `AVAILABLE`이어도 타인이 Redis로 선점한 좌석은 `HELD_BY_OTHER`로 표시될 수 있습니다.
- 공연 목록·상세는 공개 경로이며 좌석 관련 경로는 인증 설정과 컨트롤러의 접근 검사도 확인해야 합니다.
- 조회 결과는 조회 시점의 상태입니다. 실제 확보 가능 여부는 티켓팅의 선점 요청에서 다시 판단합니다.

## 주요 인터페이스

| 경로 | 역할 |
| --- | --- |
| `GET /api/concerts`, `/api/concerts/{concertId}` | 공연 목록·상세 |
| `GET /api/concerts/schedules/{scheduleId}/seats` | 회차별 좌석 맵 |
| `GET /api/concerts/schedules/{scheduleId}/seat-summary` | 구역 요약 |
| `GET /api/concerts/schedules/{scheduleId}/sections/{section}/seats` | 구역별 상세 |
| `/internal/concerts` | 회차 관계·아티스트 조회 |

요청 필드와 응답 형식은 아래 컨트롤러·DTO를 기준으로 확인합니다.

## 실행과 설정

PostgreSQL `concert` 스키마와 Redis를 사용합니다. `DB_*`, `REDIS_*`, `JWT_SECRET`, `CONCERT_INTERNAL_API_TOKEN`을 확인합니다.

명령은 저장소 루트에서 실행합니다. `.env`, DB 초기화, CDC 등록 순서는 [로컬 실행 가이드](../infra/README.md#로컬-실행-및-단계별-검증)를 따릅니다. `.env`에 값을 추가할 때는 Compose의 `environment` 전달 여부도 확인합니다.

```bash
docker compose up -d --build concert-service
docker compose logs --tail=100 concert-service
```

Compose 호스트 포트는 `18082`입니다. 이미지를 다시 빌드할 때 필요한 의존 서비스는 먼저 실행해야 합니다.

## 코드를 읽는 순서

1. [ConcertController.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/concerts/controller/ConcertController.java): 공연 API
2. [ConcertQueryService.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/concerts/service/ConcertQueryService.java): 조회·캐시 흐름
3. [ConcertSeatController.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/seats/controller/ConcertSeatController.java): 좌석 API와 접근 조건
4. [SeatMapService.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/seats/service/SeatMapService.java): DB·Redis 상태 조합
5. [InternalConcertController.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/concerts/controller/InternalConcertController.java): 내부 API

## 검증

`curl -fsS http://localhost:18082/api/concerts`로 목록을 확인합니다. [초기화 데이터](../infra/postgres/README.md) 기준으로 공개 공연은 3개이며 비공개 공연은 목록에서 제외되어야 합니다. 좌석 검증은 로그인·대기열 입장 후 본인 선점, 타인 선점, 만료 상태를 비교합니다. 현재 이 모듈에는 별도 테스트 소스가 없습니다.

[전체 서비스 개요](../README.md)
