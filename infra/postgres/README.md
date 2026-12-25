# 로컬 테스트 DB 초기화

`init.sql`은 PostgreSQL 17의 **빈 전용 DB**에 현재 MSA 코드용 스키마와 가상 데이터를 만듭니다.
Docker Compose에서는 `POSTGRES_DB=concert`이며, DB 계정은 루트 `.env`에서 주입합니다.
SQL에는 DB 비밀번호나 외부 서비스 키가 없습니다.

## 적용 범위와 연동

이 디렉토리는 로컬 개발자가 DB를 준비하고 검증할 때 사용하는 SQL과 접속 설정을 제공합니다. 애플리케이션의 비즈니스 정책은 각 서비스 문서에서 설명합니다.

| 스키마 | 주 사용처 |
| --- | --- |
| `auth` | 계정·인증 |
| `concert` | 공연 조회 및 티켓팅 좌석 처리 |
| `queue` | 아티스트별 팬 점수 데이터 |
| `ticketing` | 예약·Inbox/Outbox·정합성 작업 |
| `payment` | 결제·환불·결제 이벤트 |
| `incident` | 탐지·분석·운영 API의 공유 데이터 |

[init.sql](./init.sql)은 초기 환경 구성용이며 기존 DB의 버전별 마이그레이션 도구는 아닙니다. [pg_hba.conf](./pg_hba.conf)는 Compose PostgreSQL의 접속 정책이며, CDC 등록·애플리케이션 실행 순서는 [상위 가이드](../README.md#로컬-실행-및-단계별-검증)를 따릅니다.

## 생성 내용

- `auth`, `concert`, `queue`, `ticketing`, `payment`, `incident` 스키마와 총 20개 테이블.
- 현재 엔티티 및 네이티브 SQL에 필요한 컬럼, FK, 유일 제약과 조회 인덱스.
- `debezium_payment_pub`, `debezium_ticketing_pub` publication.
- BCrypt 비밀번호를 사용하는 테스트 계정 3개.
- 가상 아티스트 3명, 공개 공연 3개, 비공개 공연 1개, 회차 6개.
- 회차당 A~Z 구역 × 5행 × 10석 = 1,300석, 총 7,800석. 초기 상태는 모두 `AVAILABLE`.
- 운영 화면 조회용 장애 1건 및 명시적으로 `[MOCK]` 표시한 분석 결과 1건.

| 이메일 | 비밀번호 | 사용자 ID | 아티스트별 외부 팬 점수 |
| --- | --- | --- | --- |
| `test1@example.com` | `FairlineTest123!` | 1001 | 0 |
| `test2@example.com` | `FairlineTest123!` | 1002 | 50 |
| `test3@example.com` | `FairlineTest123!` | 1003 | 100 |

공연 ID는 1001~1003, 회차 ID는 1001~1006입니다. 공연당 회차 2개를 제공합니다.
공연 1004는 비공개 조회 조건 검증용이며 목록에 나오면 안 됩니다.
날짜는 최초 적용일(Asia/Seoul) 기준 7~12일 뒤 19:00~21:00으로 설정합니다.
구역 A~F는 VIP 165,000원, G~O는 R 143,000원, P~Z는 S 110,000원입니다.

계정은 가입이 끝난 상태이므로 로그인부터 예매 테스트를 진행할 수 있습니다.
이메일 인증·회원가입을 검증하려면 수신 가능한 별도 이메일과 SMTP 설정을 사용하세요.
예약·결제·Outbox·탐지 대기열은 비어 있습니다. 목업 분석은 `COMPLETED` 상태여서
agent 기동만으로 LLM을 호출하지 않습니다. 수동 재분석은 실제 API 호출을 수행합니다.
이 목업은 실제 장애 탐지나 LLM 분석의 성공 증거가 아닙니다.

## 이미 5433 포트에 PostgreSQL이 실행 중인 경우

기존 서버에 `ticketing_db` 등 이전 구조의 DB가 있어도 이 SQL이 해당 테이블을 옮기거나 데이터를 마이그레이션하지는 않습니다.
기존 DB를 보존하려면 **별도 DB `concert`**를 생성하고 적용하세요.
아래 `YOUR_DB_USER`를 해당 서버에서 DB·스키마·publication 생성 권한이 있는 역할 이름으로 바꿉니다. `-W`로 비밀번호를 대화형 입력합니다.

```bash
# 저장소 루트에서 실행. concert가 이미 있다면 먼저 해당 DB 용도를 확인하세요.
psql -h localhost -p 5433 -U YOUR_DB_USER -d postgres -W -v ON_ERROR_STOP=1 \
  -c 'CREATE DATABASE concert;'
psql -h localhost -p 5433 -U YOUR_DB_USER -d concert -W -v ON_ERROR_STOP=1 \
  -f infra/postgres/init.sql
```

스크립트는 접속한 DB에만 적용됩니다. DB 자체를 만들거나 계정·비밀번호를 변경하지 않습니다.
실행 계정은 스키마·테이블 생성 및 publication 생성 권한이 있어야 합니다.
5433을 사용하는 기존 PostgreSQL과 Compose의 `postgres`를 동시에 실행하면 포트가 충돌합니다.
위 수동 적용은 SQL만 준비하는 절차이며, Compose는 기본적으로 내부 호스트 `postgres`의
`concert` DB에 연결합니다. 기존 서버를 그대로 사용할 경우 별도로 서비스의 DB URL과
CDC 연결 주소를 맞춰야 합니다.

## Docker Compose의 새 PostgreSQL 볼륨을 사용하는 경우

Compose는 `init.sql`을 `/docker-entrypoint-initdb.d/init.sql`로 마운트합니다.
빈 데이터 디렉터리에서 PostgreSQL을 처음 시작할 때 자동 적용합니다.

```bash
docker compose up -d postgres
docker compose logs --tail=100 postgres
docker compose exec -T postgres sh -c \
  'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "\dn"'
```

기존 볼륨에서는 자동 재실행되지 않습니다. 아직 빈 전용 DB라면 수동으로 적용할 수 있습니다.

```bash
docker compose exec -T postgres sh -c \
  'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v ON_ERROR_STOP=1' \
  < infra/postgres/init.sql
```

## 검증

DB 콘솔에서 다음 결과를 확인합니다.

```sql
SELECT table_schema, count(*) FROM information_schema.tables
WHERE table_type = 'BASE TABLE'
  AND table_schema IN ('auth','concert','queue','ticketing','payment','incident')
GROUP BY table_schema ORDER BY table_schema;
-- auth=1, concert=4, queue=1, ticketing=5, payment=3, incident=6: 총 20개

SELECT count(*) FROM auth.users;                         -- 3
SELECT count(*) FROM concert.concerts WHERE is_visible;  -- 3
SELECT count(*) FROM concert.schedules;                  -- 6
SELECT count(*) FROM concert.seats;                      -- 7800
SELECT count(*) FROM queue.user_artist_fan_scores;        -- 9
SELECT count(*) FROM incident.incidents;                 -- 1
SELECT pubname FROM pg_publication;                      -- 두 Debezium publication
SHOW wal_level;                                         -- CDC에는 logical 필요
```

기존 서버의 `wal_level`이 `replica`라면 publication 생성만으로 CDC가 동작하지 않습니다.
해당 서버의 `wal_level=logical` 설정과 재시작이 필요합니다.
현재 Compose의 PostgreSQL 명령에는 이미 `wal_level=logical`이 설정되어 있습니다.
Kafka Connect 등록과 커넥터 task의 `RUNNING` 확인은 [상위 실행 가이드](../README.md)를 따릅니다.

스크립트는 트랜잭션으로 적용되며 같은 파일을 다시 실행해도 기존 행을 덮어쓰지 않습니다.
좌석 선점·예약 상태, 팬 점수, 계정 비밀번호와 최초 공연 날짜는 유지됩니다.
기존 테이블의 누락 컬럼을 추가하는 마이그레이션은 수행하지 않으므로, 다른 구조의 DB에
반복 적용해서 스키마가 업그레이드된다고 기대하면 안 됩니다.

## 기존 검증 기록과 재검증 기준

아래는 초기화 SQL 작성 당시의 검증 기록입니다. 현재 환경의 실행 결과는 적용 후 위 쿼리로 별도 확인합니다.

PostgreSQL 17.7 서버의 별도 임시 DB에서 최초 적용과 재적용을 검증했습니다.
행 개수·회차별 좌석 수·공연 시각, 선점 상태·팬 점수·날짜·시퀀스의 재실행 시 보존,
예약·결제·JSONB Outbox 쓰기와 이력 유지, 공연 조회 조인, 팬 점수 upsert가 통과했습니다.
또한 인증·공연·티켓팅·결제·장애 API·agent·detector의 엔티티를 Hibernate `validate`로
검증하고, Spring BCrypt로 테스트 비밀번호가 일치하는 것을 확인했습니다.
임시 DB는 검증 후 삭제했으며 기존 `ticketing_db`에는 적용하지 않았습니다.
이 검증은 전체 서비스 기동, Redis 선점, Kafka/CDC 전달, SMTP·Toss·LLM 연동까지 포함하지 않습니다.

SQL을 변경하면 새 임시 DB의 최초 적용과 재적용을 모두 확인하고, 엔티티·네이티브 쿼리·커넥터 publication 대상의 일치 여부도 검증합니다. [좌석 경합 테스트용 fixture](../../test-docs/seat-hold/02-environment-and-data.md)는 별도 계약이므로 이 예매 시연용 데이터만으로 준비가 완료되지는 않습니다.
