# 좌석 선점 응답 시간: Redis와 PostgreSQL 잠금 방식 비교 (2026-12-14)

`ReservationStore.hold` 호출 한 건의 응답 시간을 저장소 방식별로 측정했다. 목적은 두 가지다.

1. 기존 RDB 비교 구현(회차 행 `FOR UPDATE`)에서 **인덱스**와 **잠금 범위**가 응답 시간에 얼마나 영향을 주는지 확인한다.
2. Redis를 쓰지 않고 PostgreSQL 기능만으로 개선한 구현이 Redis와 어느 정도 차이가 나는지 확인한다.

과거 운영 환경의 RDB 구현을 복원한 것이 아니다. Redis 도입 이전 코드는 이 저장소에 없다. 아래 "인덱스 없음" 조건은 비교 구현에서 인덱스를 제거한 대조 실험이다.

## 비교 대상

| 이름 | 구현 | 4매 제한 보호 방법 | 사용자 보유 수 조회 인덱스 |
|---|---|---|---|
| `redis` | `RedisLockRepository.lockSeatWithLimit` (서비스 코드 그대로) | Lua 스크립트 원자 실행 | 해당 없음 |
| `pg-schedule-lock` | `JdbcReservationStore` (PR #17 기준 구현) | 회차 행 `SELECT ... FOR UPDATE` | `comparison_hold_owner (concert_id, schedule_id, user_id, expires_at)` |
| `pg-schedule-lock-no-index` | 위와 같음 | 위와 같음 | 없음 (기본 키 `(concert_id, schedule_id, seat_id)`만 사용) |
| `pg-user-lock` | `JdbcUserLockReservationStore` (이번에 추가) | (공연, 회차, 사용자) 단위 트랜잭션 advisory lock | 있음 |

`pg-user-lock`은 다음 관찰에서 출발했다.

- 좌석 한 개의 소유자는 기본 키와 `INSERT ... ON CONFLICT DO UPDATE ... WHERE expires_at <= now`가 이미 원자적으로 결정한다. PostgreSQL 문서는 `ON CONFLICT DO UPDATE`가 동시 실행에서도 INSERT 또는 UPDATE 중 하나의 결과를 원자적으로 보장한다고 설명한다.
- check-then-act 보호가 필요한 규칙은 "사용자당 4매 제한" 하나다. 이 규칙은 같은 사용자의 요청끼리만 충돌한다.
- 따라서 잠금 범위를 회차 전체에서 (공연, 회차, 사용자)로 줄였다. `pg_advisory_xact_lock(hashtextextended('공연:회차:사용자', 0))`은 트랜잭션이 끝날 때 자동으로 풀린다. 해시 충돌은 서로 다른 두 사용자를 불필요하게 기다리게 할 뿐 4매 제한을 깨지 않는다.
- 대기열 입장, 정원 관리, 토큰 소비는 기존 `JdbcReservationStore`의 회차 행 잠금을 그대로 쓴다.

`StorageComparisonTest`에 `postgresql-user-lock` 백엔드를 추가했고, 기존 9개 정확성 시나리오(동일 좌석 100건 경합, 4매 제한, 본인만 해제, 만료 후 재선점, 대기열, 정원, 토큰)를 모두 통과했다.

## 측정 조건

- 실행 위치: 클라우드 개발 컨테이너 1대(x86_64, 4 vCPU, 15 GiB). 부하 발생 JVM, Redis, PostgreSQL이 같은 머신에서 실행되며 컨테이너 CPU 제한은 없다.
- Redis 7.4.12 (`--save ''`, `--appendonly no`, 디스크 영속성 끔), PostgreSQL 17.12 (기본 설정, `synchronous_commit=on`)
- JDK 21, Hikari 커넥션 풀 32개 고정, `READ COMMITTED`
- closed-loop: 각 worker는 이전 요청이 끝나야 다음 요청을 보낸다. 고정 유입 TPS나 HTTP 부하가 아니다.
- 단계마다 10초, 전체 3회 반복, 짝수 회차는 실행 순서를 뒤집었다. 표의 값은 3회 결과의 중앙값이다.
- 측정 전 저장소마다 2,000건 워밍업
- PostgreSQL 단계마다 `comparison_hold`를 비우고, 다른 공연 데이터 50,000행을 넣은 뒤 `VACUUM ANALYZE`를 실행한다(이유는 아래 "1차 측정의 왜곡" 참고).
- 응답 시간: `hold` 호출 시작부터 끝까지. 트랜잭션과 커넥션 확보를 포함하고 HTTP·인증은 포함하지 않는다.

시나리오:

| 시나리오 | 설명 |
|---|---|
| `independent_seats` (worker 1/8/32) | 같은 공연·회차에서 각 요청이 서로 다른 좌석을 잡는다. 사용자 한 명이 좌석 4개씩 잡으므로 4매 제한 조회가 0~3행을 센다. |
| `independent_seats_preloaded` (worker 32) | 위와 같고, 시작 전에 같은 회차에 다른 사용자의 선점 50,000건이 있다. 좌석이 많이 팔린 인기 회차를 가정했다. |
| `same_seat` (worker 32) | 32개 worker가 같은 좌석 하나를 계속 요청한다. 1건만 성공하고 나머지는 정상 거절이다. |

## 결과 (3회 중앙값)

### 같은 회차, 서로 다른 좌석

| 방식 | worker | 요청/초 | 평균(ms) | p50(ms) | p95(ms) | p99(ms) |
|---|---:|---:|---:|---:|---:|---:|
| redis | 1 | 7,608.1 | 0.131 | 0.123 | 0.177 | 0.268 |
| redis | 8 | 32,490.9 | 0.246 | 0.221 | 0.372 | 0.591 |
| redis | 32 | 60,950.6 | 0.525 | 0.466 | 0.838 | 1.768 |
| pg-schedule-lock | 1 | 1,168.5 | 0.855 | 0.805 | 1.201 | 1.651 |
| pg-schedule-lock | 8 | 1,720.0 | 4.650 | 4.484 | 6.475 | 9.706 |
| pg-schedule-lock | 32 | 1,461.3 | 21.875 | 20.973 | 29.563 | 39.082 |
| pg-schedule-lock-no-index | 1 | 826.7 | 1.209 | 1.213 | 1.692 | 2.204 |
| pg-schedule-lock-no-index | 8 | 748.9 | 10.674 | 10.235 | 16.488 | 19.590 |
| pg-schedule-lock-no-index | 32 | 750.4 | 42.506 | 44.147 | 67.268 | 75.651 |
| pg-user-lock | 1 | 1,429.9 | 0.696 | 0.640 | 1.000 | 1.406 |
| pg-user-lock | 8 | 5,305.5 | 1.507 | 1.384 | 2.431 | 3.826 |
| pg-user-lock | 32 | 6,157.2 | 5.186 | 4.792 | 8.956 | 12.222 |

### 같은 회차에 선점 50,000건이 이미 있을 때 (worker 32)

| 방식 | 요청/초 | 평균(ms) | p50(ms) | p95(ms) | p99(ms) |
|---|---:|---:|---:|---:|---:|
| redis | 60,657.9 | 0.527 | 0.478 | 0.830 | 1.327 |
| pg-schedule-lock | 1,468.7 | 21.760 | 21.145 | 29.787 | 38.623 |
| pg-schedule-lock-no-index | 202.5 | 156.591 | 154.867 | 178.580 | 189.535 |
| pg-user-lock | 6,217.2 | 5.145 | 4.762 | 9.042 | 12.224 |

### 같은 좌석 하나에 32개 worker

| 방식 | 요청/초 | 평균(ms) | p50(ms) | p95(ms) | p99(ms) |
|---|---:|---:|---:|---:|---:|
| redis | 63,388.7 | 0.504 | 0.451 | 0.807 | 1.384 |
| pg-schedule-lock | 1,403.0 | 22.780 | 21.437 | 29.604 | 40.232 |
| pg-schedule-lock-no-index | 1,583.4 | 20.181 | 18.868 | 27.938 | 37.726 |
| pg-user-lock | 3,197.2 | 10.003 | 10.491 | 14.427 | 17.646 |

모든 단계에서 SQL 오류·timeout·4매 제한 초과는 0건이었다. 서로 다른 좌석 단계는 성공 수와 DB 행 수가 일치했고, 같은 좌석 단계는 성공이 1건이었다.

## 해석

1. **인덱스는 회차에 선점이 쌓일수록 효과가 커진다.** 사용자 보유 수 조회용 인덱스를 지우면, 4매 제한 조회가 기본 키 `(concert_id, schedule_id, ...)`로 해당 회차 행 전체를 훑는다. 같은 회차에 선점이 50,000건 있을 때 worker 32의 평균 응답은 21.760ms에서 156.591ms로, 처리량은 1,468.7에서 202.5 요청/초로 나빠졌다. 그런데 이 조회는 회차 행 잠금을 쥔 채 실행되므로, 느려진 조회 시간이 그대로 모든 대기 요청에 더해진다.
2. **잠금 범위가 회차 단위이면 worker를 늘려도 처리량이 늘지 않는다.** `pg-schedule-lock`은 worker 1→8→32에서 1,168.5→1,720.0→1,461.3 요청/초에 머물렀고, 평균 응답만 0.855→21.875ms로 늘었다. 이슈 #28의 결론과 같다.
3. **잠금 범위를 사용자 단위로 줄이면 같은 하드웨어에서 처리량과 응답 시간이 모두 개선된다.** worker 32에서 `pg-user-lock`은 6,157.2 요청/초, 평균 5.186ms, p95 8.956ms였다. `pg-schedule-lock` 대비 처리량 약 4.2배, 평균 응답 약 4.2배 단축이다. 회차에 선점 50,000건이 있어도 결과가 거의 같았다(6,217.2 요청/초, 평균 5.145ms).
4. **같은 좌석 하나에 몰리는 경우는 잠금 범위를 줄여도 대기가 남는다.** `ON CONFLICT DO UPDATE`는 `WHERE` 조건이 거짓이어도 충돌한 행을 잠그므로, 같은 좌석 요청은 그 좌석 행에서 차례로 기다린다. `pg-user-lock`의 평균은 10.003ms로 회차 잠금(22.780ms)보다 짧지만 Redis(0.504ms)와는 차이가 크다.
5. **Redis와의 차이는 줄었지만 남아 있다.** 서로 다른 좌석 worker 32 기준 평균 응답은 Redis 0.525ms, `pg-user-lock` 5.186ms다. 다만 이번 Redis는 디스크 영속성을 끈 상태이고 PostgreSQL은 커밋마다 WAL을 디스크에 기록한다. 이 차이를 분리하지 않았으므로 "PostgreSQL이 10배 느리다"로 일반화하지 않는다.

## 1차 측정의 왜곡: 빈 테이블 통계

처음에는 단계마다 테이블을 `TRUNCATE`한 뒤 빈 상태로 `VACUUM ANALYZE`를 실행했다. 이 경우 PostgreSQL 플래너는 테이블이 비어 있다는 통계를 바탕으로 4매 제한 조회에 순차 스캔을 선택했고, 측정 중 테이블이 커져도 그 계획으로 새 행 전체를 읽었다.

- `pg-user-lock`만 3초씩 실행했을 때 `comparison_hold`의 순차 스캔은 25,491회, 읽은 행은 59,444,355개였다.
- 그 결과 `pg-user-lock` worker 32의 p95가 62.841ms까지 올라갔다(p50은 5.109ms). 원본: `results/2026-12-14-hold-latency/results-empty-table-stats.csv`.
- 다른 공연 데이터 50,000행을 미리 넣어 통계를 현실적으로 만든 뒤에는 같은 단계의 순차 스캔이 297회로 줄었고 p95는 8.956ms(3회 중앙값)가 됐다.

PostgreSQL 문서는 플래너가 `pg_class.reltuples`와 `ANALYZE`가 수집한 통계로 실행 계획을 고른다고 설명한다. 운영 테이블은 이번처럼 매번 비우지 않으므로 같은 상황이 그대로 생기지는 않는다. 다만 대량 삭제 직후나 새 테이블처럼 통계와 실제 행 수가 크게 다를 때는 인덱스를 만들어 두어도 쓰이지 않을 수 있다는 점을 확인했다.

## 한계

- 부하 발생기와 두 저장소가 같은 4 vCPU 머신을 나눠 쓴다. 전용 서버나 운영 환경 수치가 아니다.
- `hold` 저장소 호출만 측정했다. HTTP, 인증, 서비스 로직, 네트워크 왕복은 포함하지 않는다.
- Redis 영속성 꺼짐과 PostgreSQL 기본 내구성 설정의 차이를 분리하지 않았다.
- 3회 반복의 중앙값이다. 단계 길이 10초 안의 JIT, 자동 vacuum, 체크포인트 영향이 섞여 있다.
- `pg-user-lock`은 좌석 선점·해제만 사용자 단위로 바꿨다. 대기열 입장과 정원 관리는 여전히 회차 행 잠금을 쓴다.
- 낙관적 락과 `SERIALIZABLE`, Redis 영속성을 켠 조건은 이 측정에 없다. 아래 [2026-12-25 추가 측정](#2026-12-25-추가-측정-redis-영속성-낙관적-락-serializable)에서 다뤘다.

## 재현

```bash
docker compose -p fairline-comparison -f storage-comparison/compose.yaml up -d --wait
bash gradlew :storage-comparison:storageComparison   # 정확성 (pg-user-lock 포함)
bash gradlew :storage-comparison:holdLatency          # 응답 시간, 약 12분
```

환경 변수: `HOLD_BENCH_SECONDS`(기본 10), `HOLD_BENCH_REPEATS`(기본 3), `HOLD_BENCH_PRELOAD`(기본 50000), `HOLD_BENCH_BACKGROUND`(기본 50000), `HOLD_BENCH_VARIANTS`(쉼표로 구분, 기본 전체). 결과는 `storage-comparison/build/reports/hold-latency/results.csv`에 기록된다. 이번 실행의 원본과 중앙값은 `results/2026-12-14-hold-latency/`에 있다.

## 참고

- PostgreSQL: [INSERT, ON CONFLICT](https://www.postgresql.org/docs/current/sql-insert.html), [Explicit Locking, Advisory Locks](https://www.postgresql.org/docs/current/explicit-locking.html), [Advisory Lock Functions](https://www.postgresql.org/docs/current/functions-admin.html), [Statistics Used by the Planner](https://www.postgresql.org/docs/current/planner-stats.html), [Routine Vacuuming](https://www.postgresql.org/docs/current/routine-vacuuming.html)
- Redis: [Scripting with Lua](https://redis.io/docs/latest/develop/programmability/eval-intro/), [SET](https://redis.io/docs/latest/commands/set/)

# 2026-12-25 추가 측정: Redis 영속성, 낙관적 락, SERIALIZABLE

앞 측정에서 남은 두 조건을 같은 부하 발생기로 측정했다(이슈 #39). 실행 환경이 앞 측정과 같은 사양의 다른 컨테이너여서, 기준 방식(`redis`, `pg-schedule-lock`, `pg-user-lock`)도 이번 실행에서 다시 측정했다. **표 안의 방식끼리만 비교한다.** 앞 측정의 수치와 직접 비교하지 않는다.

## 추가한 방식

| 이름 | 구현 | 4매 제한 보호 방법 |
|---|---|---|
| `redis-rdb` | `redis`와 같음, 이미지 기본 저장 조건(`save 3600 1 300 100 60 10000`) | Lua 스크립트 원자 실행 |
| `redis-aof-everysec` | `redis`와 같음, AOF를 1초마다 fsync. 저장소의 `docker-compose.yaml`도 AOF를 켜며 fsync 주기는 기본값인 1초 | 위와 같음 |
| `redis-aof-always` | `redis`와 같음, 응답하기 전에 AOF를 fsync | 위와 같음 |
| `pg-optimistic` | `JdbcOptimisticReservationStore` | (공연, 회차, 사용자)별 버전 번호를 읽고, 좌석을 잡은 뒤 버전이 그대로일 때만 1 증가. 달라졌으면 롤백 후 재시도 |
| `pg-serializable` | `JdbcSerializableReservationStore` | `SERIALIZABLE` 격리 수준. SQLSTATE 40001이면 트랜잭션 전체를 재시도 |

두 재시도 방식은 대기 없이 바로 재시도하고, 100번 실패하면 오류로 끝난다. 이번 실행에서 오류로 끝난 요청은 없다. 추가한 두 방식을 포함해 5개 백엔드가 정확성 시나리오 9개(45건)를 모두 통과했다.

측정 조건은 앞 측정과 같다(단계마다 10초, 3회 반복, 커넥션 32개). 다른 점은 다음과 같다.

- Redis 7.4 컨테이너를 영속성 설정마다 하나씩 띄웠고, 단계마다 `FLUSHDB`로 비웠다.
- `redis-rdb`는 저장 조건이 최소 60초 간격이어서 10초 단계 안에 저장이 일어나지 않을 수 있다. 단계를 시작할 때 `BGSAVE`를 한 번 실행해 저장 비용이 포함되게 했다.

## 결과 (3회 중앙값)

### 같은 회차, 서로 다른 좌석, worker 32

| 방식 | 요청/초 | 평균(ms) | p95(ms) | p99(ms) |
|---|---:|---:|---:|---:|
| redis (영속성 끔) | 43,368.7 | 0.737 | 1.255 | 2.170 |
| redis-rdb | 43,924.5 | 0.728 | 1.200 | 2.143 |
| redis-aof-everysec | 37,357.9 | 0.856 | 1.418 | 2.330 |
| redis-aof-always | 23,359.9 | 1.369 | 2.169 | 3.496 |
| pg-user-lock | 5,625.7 | 5.684 | 10.674 | 15.984 |
| pg-serializable | 4,099.7 | 7.801 | 14.173 | 29.061 |
| pg-optimistic | 3,806.8 | 8.399 | 15.124 | 20.825 |
| pg-schedule-lock | 1,255.5 | 25.445 | 38.243 | 51.667 |

### 같은 좌석 하나에 32개 worker

| 방식 | 요청/초 | 평균(ms) | p95(ms) | p99(ms) |
|---|---:|---:|---:|---:|
| redis (영속성 끔) | 56,642.9 | 0.565 | 0.948 | 1.764 |
| redis-aof-everysec | 57,472.3 | 0.556 | 0.929 | 1.545 |
| redis-aof-always | 54,713.8 | 0.584 | 1.010 | 1.808 |
| pg-user-lock | 2,220.4 | 14.402 | 23.897 | 33.829 |
| pg-serializable | 2,134.3 | 14.977 | 24.686 | 30.817 |
| pg-optimistic | 1,790.9 | 17.843 | 29.204 | 34.848 |
| pg-schedule-lock | 1,305.5 | 24.483 | 37.103 | 44.668 |

worker 1·8과 선점 50,000건 조건을 포함한 전체 값은 `results/2026-12-25-hold-latency/`에 있다.

## 해석

1. **AOF를 1초마다 fsync하는 조건에서도 Redis의 평균 응답은 0.856ms다.** 영속성을 끈 경우보다 16% 길고 처리량은 14% 낮다. 같은 실행의 `pg-user-lock`(5.684ms)과는 6.6배 차이다. 영속성을 끈 경우의 차이는 7.7배다.
2. **매 쓰기를 fsync하는 조건에서는 차이가 4.2배로 줄어든다.** `redis-aof-always`의 평균은 1.369ms, 처리량은 영속성을 끈 경우의 54%다. 커밋마다 WAL을 fsync하는 PostgreSQL과 내구성 조건이 가장 가깝다. 앞 측정의 "약 10배"에는 내구성 설정의 차이가 섞여 있었다.
3. **거절 요청은 영속성의 영향을 거의 받지 않는다.** 같은 좌석에 요청이 몰리면 첫 요청을 빼고는 키를 바꾸지 않으므로 AOF에 쓸 내용이 없다.
4. **D안은 두 방식 모두 `pg-user-lock`보다 느렸다.** 서로 다른 사용자의 요청끼리는 충돌이 없으므로 재시도로 얻는 이점이 없고, 낙관적 락은 버전 행을 읽고 쓰는 왕복이 늘어난다. `pg-optimistic`의 재시도는 0회였다.
5. **`SERIALIZABLE`은 실제 충돌이 없는 요청도 재시도했다.** worker 32에서 모두 다른 사용자, 다른 좌석인데 요청의 7.9~8.6%에 해당하는 재시도가 생겼고 가장 긴 응답은 355~531ms였다. PostgreSQL은 읽은 범위를 인덱스 페이지 같은 더 큰 단위로 추적할 수 있어서, 서로 다른 사용자의 행이 같은 단위에 있으면 충돌로 판정할 수 있다. 행이 거의 없는 정확성 테스트에서는 독립 좌석 요청 1,000건에 재시도가 3,384회 생겼다.

앞 측정과 마찬가지로 전용 서버나 운영 환경의 수치가 아니다. AOF 비용은 디스크의 fsync 속도에 따라 달라진다.

## 재현

```bash
docker compose -p fairline-comparison -f storage-comparison/compose.yaml up -d --wait
bash gradlew :storage-comparison:storageComparison
HOLD_BENCH_VARIANTS=redis,redis-rdb,redis-aof-everysec,redis-aof-always,pg-schedule-lock,pg-user-lock,pg-optimistic,pg-serializable \
  bash gradlew :storage-comparison:holdLatency   # 약 21분
```

## 참고

- Redis: [Persistence](https://redis.io/docs/latest/operate/oss_and_stack/management/persistence/)
- PostgreSQL: [Transaction Isolation, Serializable](https://www.postgresql.org/docs/current/transaction-iso.html)
