# 좌석 선점 HTTP 부하와 Redis 장애 재현 (#39)

티켓팅 서비스를 실제로 실행해 두 가지를 확인합니다.

- `http_load.py`: k6로 도착률을 고정해 HTTP 요청을 보내고, 단계가 끝날 때마다 Redis와 DB의 정합성을 검사합니다.
- `redis_failure.py`: 선점과 예약이 있는 상태에서 Redis를 종료하고, 다시 시작한 뒤 남은 선점과 DB 예약의 상태를 비교합니다.

좌석 행 잠금(PR #30)의 비용과 확정·취소와의 경합은 HTTP 없이 서비스 메서드를 직접 호출해 측정합니다. `:ticketing-service:seatRowLockBenchmark`를 사용합니다.

측정 결과는 [RESULTS.md](RESULTS.md), 원본은 `results/`에 있습니다.

## 실행

JDK 21, Docker Compose v2, Python 3이 필요합니다. 좌석 테스트 Compose와 같은 포트(DB 15432, Redis 16379)와 서비스 포트 28090을 사용하므로, 다른 테스트 환경을 먼저 종료합니다.

```bash
cd test-infra/seat-hold/load
# 처리 가능한 도착률 찾기
python3 http_load.py steps --rates 250 500 750 1000 1250 --seconds 20 --output /tmp/steps.csv
# 정한 도착률을 3분씩 3번 유지
python3 http_load.py sustained --stores redis --rates 750 --seconds 180 --repeats 3 --output /tmp/sustained.csv
# 선점, 예약 생성, 내부 확정 API를 차례로 호출
python3 http_load.py sustained --stores redis --mode flow --rates 100 --seconds 180 --repeats 3 --output /tmp/flow.csv
# Redis 장애 재현 (약 2분)
python3 redis_failure.py --output /tmp/redis-failure.json
# 좌석 행 잠금 측정 (약 11분, 결과: ticketing-service/build/reports/seat-row-lock/)
cd ../../.. && bash gradlew :ticketing-service:seatRowLockBenchmark
```

두 스크립트는 전용 Compose 프로젝트 `fairline-seat-load`를 만들고, 시작할 때와 끝날 때 그 프로젝트의 볼륨을 삭제합니다. `.env.example`의 공개 테스트 값만 사용합니다.

## 선점 저장소 선택

`--stores`는 `POST /api/seats/hold`가 선점을 저장하는 곳을 고릅니다. JWT 인증, 좌석 조회, 응답 처리는 모두 같은 코드입니다.

| 값 | 선점 저장 방식 |
|---|---|
| `redis` | 서비스 코드 그대로 |
| `pg-user-lock` | `storage-comparison`의 사용자 단위 advisory lock 구현 |
| `pg-schedule-lock` | `storage-comparison`의 회차 행 `FOR UPDATE` 구현 |

PostgreSQL 방식은 선점 전용 커넥션 풀 30개를 서비스의 풀 30개와 별도로 사용합니다. 서비스는 요청이 끝날 때까지 JPA 세션의 커넥션을 유지할 수 있어, 같은 풀에서 두 번째 커넥션을 기다리면 모든 요청이 멈출 수 있기 때문입니다. 그만큼 PostgreSQL 방식에 유리한 조건입니다. 예약 생성과 확정은 Redis의 선점을 읽으므로 `--mode flow`는 `redis`에서만 실행합니다.

## 부하 종류

| `--mode` | 요청 |
|---|---|
| `independent` | 매번 다른 좌석을 선점합니다. 사용자 한 명이 좌석 4개를 잡습니다. |
| `hot` | 매번 다른 사용자가 좌석 1,000개 중 하나를 무작위로 선점합니다. 대부분 409로 거절됩니다. |
| `flow` | 좌석 하나의 선점, 예약 생성, 내부 확정 API를 차례로 호출합니다. 도착률은 흐름의 수이고 HTTP 요청은 그 3배입니다. |

## 안정 판정 기준

측정 전에 정했습니다. 네 가지를 모두 만족해야 `stable`입니다.

- 오류율 0.1% 미만. 오류는 200, 201, 400, 409가 아닌 응답과 10초 시간 초과입니다. 400과 409는 정상 거절로 따로 셉니다.
- 보내지 못한 요청 0.1% 미만. k6의 가상 사용자 400개가 모두 응답을 기다리는 중이면 예정된 요청을 보내지 못합니다.
- 전체 응답의 p95 500ms 미만.
- 부하 뒤 정합성 검사 통과: 한 좌석의 활성 예약 2건 이상, 4매 초과 선점, 확정 예약과 좌석 상태의 불일치가 모두 0건이고, 저장된 선점 수가 성공 응답 수와 같으며, 확정 예약·판매 좌석·`booking.confirmed` Outbox의 수가 같아야 합니다.

`redis_failure.py`가 만드는 상황은 스크립트의 설명을 참고하세요.
