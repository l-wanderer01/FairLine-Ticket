# infra

이 디렉토리는 로컬 개발 환경에서 사용하는 데이터베이스와 CDC 연결 자산을 모아 둔 곳입니다. 애플리케이션 코드가 아니라 `docker-compose.yaml`에서 참조하는 보조 인프라 설정이 들어 있습니다.

## 이 디렉토리가 하는 일

- Postgres 초기 스키마와 접근 정책 제공
- Debezium Kafka Connect 커넥터 등록 파일 제공
- 로컬에서 아웃박스/CDC 흐름을 붙일 수 있게 지원

## 구성 요소와 데이터 흐름

| 구성 | 역할 | 설정·절차 |
| --- | --- | --- |
| PostgreSQL | 도메인별 스키마와 Outbox·장애 데이터 저장 | [DB 초기화 안내](./postgres/README.md), [접근 설정](./postgres/pg_hba.conf) |
| Redis | 대기열·입장 토큰·좌석 선점·인증 보조 상태 | 루트 [Compose](../docker-compose.yaml)의 `redis` |
| Kafka | 결제·예매 이벤트 전달 | Compose의 `kafka` |
| Kafka Connect / Debezium | DB 이벤트 기록의 CDC 전달 | [등록 스크립트](./debezium/register-connectors.sh), [결제 커넥터](./debezium/payment-outbox-connector.json), [티켓팅 커넥터](./debezium/ticketing-outbox-connector.json) |

결제 `payment_events`와 티켓팅 `ticketing_outbox` 기록을 Debezium이 Kafka로 전달합니다. 티켓팅과 장애 탐지 소비자가 후속 처리를 수행하므로 DB 기동뿐 아니라 publication·커넥터 task·소비 상태까지 연결되어야 합니다.

이 문서는 로컬 Compose 환경의 실행·검증 절차입니다. 서비스별 비즈니스 정책과 코드 진입점은 [루트 문서 목록](../README.md#전체-구성과-서비스-경계)에서 찾을 수 있습니다.

## 로컬 실행 및 단계별 검증

이 가이드는 현재 저장소의 Compose, Spring 설정, 컨트롤러, Vite 프록시를 기준으로 작성했습니다.
명령은 별도 언급이 없으면 **저장소 루트**에서 실행합니다.
컨테이너 기동, API 응답, 예매 완료, 장애 분석은 각각 따로 확인해야 합니다.

### 1. 실행 환경 확인

Docker Desktop 등 Docker 엔진을 실행한 뒤 확인합니다.

```bash
docker info
docker compose version
```

`Cannot connect to the Docker daemon`이면 엔진부터 켜야 합니다.
Docker 빌드에는 이미지·Gradle·npm 의존성을 다운로드할 네트워크가 필요합니다.
Docker 경로에서는 호스트에 Java/Node를 설치할 필요가 없습니다.
IDE 실행은 Java 21, 프론트엔드 별도 실행은 Dockerfile과 동일한 Node 20을 기준으로 합니다.

사용 포트: `5173`, `5433`, `6379`, `9092`, `8083`, `18081`~`18088`.
이미 다른 프로세스가 쓰는 포트가 있으면 중복을 해소하거나 Compose의 호스트 포트를 조정합니다.

### 2. 루트 .env 작성

기존 `.env`가 없을 때만 다음 명령으로 복사합니다.

```bash
test -e .env || cp .env.example .env
```

`.env`의 모든 `CHANGE_ME` 값을 교체합니다. 실제 키는 커밋하거나 로그에 공유하지 않습니다.
`.env.example`의 값은 실행용 실제 인증정보가 아닙니다.

| 키 | 설정 방법 / 사용처 |
| --- | --- |
| `DB_USER`, `DB_PASSWORD` | 새 로컬 DB에 사용할 계정과 비밀번호. 모든 서비스와 kafka-connect에 공통 주입 |
| `CDC_DB_HOST`, `CDC_DB_PORT`, `CDC_DB_NAME` | 커넥터가 접속할 DB 주소. kafka-connect 컨테이너 기준이며 Compose에서는 `postgres`, `5432`, `concert` |
| `JWT_SECRET` | UTF-8 기준 최소 32바이트. 인증·공연·대기열·티켓팅·결제에 같은 값 사용 |
| `USER_AUTH_INTERNAL_API_TOKEN` | 인증 서비스와 이를 호출하는 대기열·티켓팅 간 공통 토큰 |
| `CONCERT_INTERNAL_API_TOKEN` | 공연 서비스와 이를 호출하는 대기열·티켓팅 간 공통 토큰 |
| `TICKETING_INTERNAL_API_TOKEN` | 티켓팅 서비스와 이를 호출하는 결제 서비스 간 공통 토큰 |
| `PAYMENT_OPS_API_TOKEN` | 결제 운영 API 보호 토큰 |
| `MAIL_USERNAME`, `MAIL_PASSWORD` | 실제 SMTP 인증정보. 이메일 인증을 포함한 회원가입 검증에 필요 |
| `EMAIL_FROM_ADDRESS` | SMTP 서버에서 발송 가능한 발신 주소. 계정에 맞춰 지정 |
| `EMAIL_FROM_NAME` | 표시 이름. 기본값 `Fairline Ticket Team` |
| `VITE_TOSS_CLIENT_KEY` | 프론트 결제 SDK용 **테스트** 클라이언트 키. 브라우저에 공개되는 값 |
| `TOSS_SECRET_KEY` | 위 클라이언트 키와 짝이 맞는 서버용 **테스트** 시크릿 키 |
| `OPENAI_API_KEY` | incident-agent 분석 호출에 사용할 키 |

JWT와 내부 토큰은 아래 명령으로 값을 **각각 새로 생성**해서 붙여 넣을 수 있습니다.

```bash
openssl rand -hex 32
```

다음 키는 Compose 기본값이 있어 생략 가능하며 템플릿에는 명시해 두었습니다.

| 키 | 로컬 기본값 |
| --- | --- |
| `TOSS_API_BASE` | `https://api.tosspayments.com` |
| `TOSS_CONFIRM_URL` | `https://api.tosspayments.com/v1/payments/confirm` |
| `TOSS_CANCEL_BASE_URL` | `https://api.tosspayments.com/v1/payments` |
| `PAYMENT_SUCCESS_REDIRECT_URL` | `http://localhost:5173/payments/success` |
| `PAYMENT_FAIL_REDIRECT_URL` | `http://localhost:5173/payments/fail` |

메일·Toss·OpenAI 값이 유효하지 않으면 해당 외부 연동 검증은 통과할 수 없습니다.
메일 계정/비밀번호가 비어 있으면 현재 인증 서비스는 실제 발송을 생략하고 응답에 인증 코드를 포함합니다.
이 개발 경로의 인증 성공은 SMTP 수신 검증과 구분합니다.

**.env에 추가만 해서는 적용되지 않는 값:** Compose가 서비스 `environment`로 전달하는 키만
컨테이너에 주입됩니다. 현재 DB/Redis/Kafka 주소는 Compose 내부 주소로 고정되어 있습니다.
`MAIL_HOST`, `MAIL_PORT`를 바꾸려면 user-auth-service의 `environment`에도 추가해야 합니다
(현재 애플리케이션 기본값 `smtp.gmail.com:587`).
그 외 `AGENT_LLM_MODEL`, `JWT_EXPIRATION` 등 Spring 선택 설정도 같은 원칙입니다.

### 3. DB 초기화 파일 및 검증용 데이터 준비

`infra/postgres/init.sql`은 현재 MSA 코드에 맞는 6개 스키마, 20개 테이블,
테스트 계정 3개, 공개 공연 3개·회차 6개·좌석 7,800개와 운영 UI용 목업을 생성합니다.
테스트 계정과 수동 적용 절차는 [Postgres 초기화 안내](./postgres/README.md)를 확인하세요.

```bash
test -f infra/postgres/init.sql && echo 'init.sql 파일 확인 완료'
```

Compose의 Postgres는 **빈 데이터 볼륨의 최초 기동**에 이 SQL을 자동 실행합니다.
기존 볼륨에서는 자동 재실행되지 않으며, 기존 DB 계정도 `.env` 수정만으로 변경되지 않습니다.
SQL은 기존 `public.*` 구조를 이전하는 마이그레이션이 아닙니다. 별도의 빈 DB에서 사용하세요.
현재 5433에 기존 PostgreSQL이 실행 중이라면 Compose의 Postgres와 포트가 충돌하므로
두 서버를 동시에 같은 호스트 포트에 연결하지 마세요.

### 4. 장애 API 프록시 확인

현재 Compose는 프론트에 `VITE_INCIDENT_API_URL: http://incident-api:18088`을 전달합니다.
[vite.config.ts](../frontend/vite.config.ts)는 `/ops/incidents`만 이 주소로 프록시하므로 운영 화면 주소 `/ops`와 구분됩니다. 이 설정을 추가하기 위한 소스 수정은 필요하지 않습니다.

브라우저에서 확인할 API 주소는 `http://localhost:5173/ops/incidents`입니다.
호스트에서 Vite를 실행하면 프록시 기본 대상은 `http://localhost:18088`입니다.
컨테이너 안의 `localhost`는 해당 컨테이너 자신이므로 실행 위치에 맞는 프록시 대상을 사용해야 합니다.

### 5. 인프라부터 실행

3단계의 DB 초기화 방식을 확인한 다음 실행합니다.

```bash
docker compose config --quiet
docker compose up -d postgres redis kafka kafka-connect
docker compose ps -a
docker compose logs --tail=100 postgres kafka kafka-connect
docker compose exec -T redis redis-cli ping
curl -fsS http://localhost:8083/connectors
```

판정: Postgres/Redis/Connect가 healthy, Redis가 `PONG`, Connect가 JSON 배열 응답.
처음 Connect 응답이 `[]`인 것은 아직 커넥터를 등록하지 않았기 때문입니다.
Kafka와 Connect의 초기 기동에는 시간이 걸릴 수 있습니다.
`docker compose config` 전체 출력에는 시크릿이 포함될 수 있어 검증에는 `--quiet`를 사용합니다.

DB 스키마도 확인합니다. 아래 작은따옴표는 컨테이너 내부의 환경변수를 사용하기 위한 것입니다.

```bash
docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "\dn"'
docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "\dt incident.*"'
```

### 6. 예매 서비스 실행 후 CDC 연결

```bash
docker compose up -d --build user-auth-service concert-service queue-service ticketing-service payment-service
docker compose ps -a
docker compose logs --tail=100 user-auth-service concert-service queue-service ticketing-service payment-service
```

queue-service는 DB를 직접 사용하지 않고 다른 서비스에 HTTP로 요청합니다.
Compose의 `service_started`는 API 준비 완료를 뜻하지 않으므로 로그와 아래 health 검사를 함께 봅니다.

**CDC 등록 전 두 가지를 반드시 맞춥니다.**

1. `.env`에 `DB_USER`, `DB_PASSWORD`, `CDC_DB_*`가 있어야 합니다. 등록 스크립트는 DB 주소만 커넥터 설정에 넣고,
   계정과 비밀번호는 `${env:CDC_DB_USER}`, `${env:CDC_DB_PASSWORD}` 참조로 등록합니다.
   실제 값은 kafka-connect 컨테이너의 환경 변수에서 읽으므로, `.env`의 DB 계정을 바꾸면
   `docker compose up -d kafka-connect`로 컨테이너를 다시 만들어야 합니다.
2. 두 커넥터의 `publication.autocreate.mode=disabled`이므로 아래 publication이 있어야 합니다.
   `init.sql`이 두 publication을 생성합니다. 기존 별도 초기화 환경에서는 테이블 생성 성공을 확인한 뒤, 각 publication이 없을 때만 생성합니다.

```bash
docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT pubname FROM pg_publication;"'
```

DB SQL 콘솔에서 실행할 생성문:

```sql
CREATE PUBLICATION debezium_payment_pub FOR TABLE payment.payment_events;
CREATE PUBLICATION debezium_ticketing_pub FOR TABLE ticketing.ticketing_outbox;
```

등록 스크립트 실행에는 호스트의 `curl`, `jq`, `bash`가 필요합니다.
Connect가 응답하는 것을 먼저 확인하세요. 스크립트의 준비 대기는 시간 제한이 없습니다.

```bash
bash infra/debezium/register-connectors.sh
curl -fsS http://localhost:8083/connectors/payment-outbox-connector/status
curl -fsS http://localhost:8083/connectors/ticketing-outbox-connector/status
```

**각 응답의 connector와 모든 tasks의 state가 `RUNNING`이어야 통과**입니다.
커넥터 이름이 목록에 있는 것만으로는 성공이 아닙니다.
결제→티켓팅 이벤트가 전달되어야 하므로 CDC 확인을 생략하고 예매 완료를 판정하지 마세요.

#### 커넥터 설정을 바꿀 때

- **`topic.prefix`는 커넥터마다 달라야 합니다.** 같으면 JMX 메트릭 이름이 충돌해 한 커넥터의 시작이 약 110초 늦어집니다.
- Debezium은 읽은 위치(오프셋)를 `topic.prefix` 기준으로 저장합니다. REST API로 prefix만 바꾸면 초기 스냅샷이 다시 실행되어
  outbox에 남은 행이 모두 재발행됩니다. 등록 스크립트는 prefix가 바뀐 것을 확인하면 커넥터를 멈추고
  오프셋을 새 prefix로 옮긴 뒤 다시 시작하므로, 변경은 스크립트로 적용합니다. 중간에 실패하면 스크립트를 다시 실행합니다.
- 기존 환경에 비밀번호 참조를 처음 적용할 때는 `docker compose up -d kafka-connect`를 먼저 실행합니다.
  실행하지 않으면 스크립트가 설정 검증 단계에서 멈추고 기존 커넥터는 그대로 동작합니다.
- 이전에 평문으로 등록한 비밀번호는 Connect 설정 토픽(`_debezium_configs`)에 압축(compaction) 전까지 남습니다.
  참조로 바꾼 뒤 DB 비밀번호를 교체해야 노출된 값이 무효가 됩니다.

### 7. 프론트 및 장애 기능 실행

```bash
docker compose up -d --build frontend incident-detector incident-agent incident-api
docker compose ps -a
```

주입한 `.env` 값 또는 Compose environment를 바꾼 뒤에는 관련 서비스를
`docker compose up -d 서비스명`으로 다시 생성합니다. 단순 `restart`는 변경 값을 반영하지 않습니다.
프론트 이미지는 소스를 복사하므로 프록시 코드 등을 수정하면 `--build`도 필요합니다.

### 8. API 및 프록시 점검

```bash
for port in 18081 18082 18083 18084 18085 18087 18088; do
  echo "Checking $port"
  curl --max-time 10 -fsS "http://localhost:$port/actuator/health"
  echo
done
curl --max-time 10 -fsS http://localhost:18082/api/concerts
curl --max-time 10 -fsS http://localhost:5173/api/concerts
curl --max-time 10 -fsS 'http://localhost:18088/ops/incidents?page=0&size=20'
curl --max-time 10 -fsS 'http://localhost:5173/ops/incidents?page=0&size=20'
```

`incident-detector`는 현재 Actuator 의존성이 없어 이 health 반복 검사에서 제외합니다.
탐지 서비스는 기동·Kafka 소비 로그와 규칙 입력 후 생성된 장애 데이터를 확인합니다.

판정: 검사한 각 health가 HTTP 200 및 `status: UP`, 직접/프록시 공연 API가 동일한 JSON 배열,
직접/프록시 장애 API가 HTTP 200 및 페이지 JSON을 반환합니다.
공연 `[]`는 API 응답 성공일 뿐 예매 데이터 준비 성공은 아닙니다.
장애 목록이 비어 있어도 장애 조회 API는 정상일 수 있습니다.
health 통과만으로 SQL 테이블, SMTP 발송, Toss 승인, LLM 호출까지 검증되지는 않습니다.

### 9. 브라우저로 전체 기능 검증

`http://localhost:5173/main`에서 개발자 도구의 Network를 켜고 순서대로 확인합니다.

| 순서 | 동작 | 통과 기준 |
| --- | --- | --- |
| 1 | 본인 테스트 이메일로 인증 요청 → 수신 코드 검증 → 회원가입 | `/api/users/email/send`, `/email/verify` 성공 및 `/api/users/signup` 201 |
| 2 | 로그인 → 내 정보 확인 | `/api/users/login` 성공, JWT를 통한 `/api/users/me` 200 |
| 3 | 공연 목록 → 상세 → 회차/좌석 선택 | 실제 테스트 데이터가 표시되고 API가 200 |
| 4 | 예매 시작 및 대기열 확인 | `/api/ticketing/start`, `/status` 성공 후 입장 가능. 여유가 있으면 즉시 입장할 수 있음 |
| 5 | 좌석 선점 → 예약 생성 | 선점 성공, `/api/bookings` 201, 예약 ID 생성 및 본인 예약 조회 가능 |
| 6 | 같은 좌석을 다른 테스트 사용자로 선점 | 중복 예매가 성립하지 않고 충돌/불가 응답 |
| 7 | 테스트 키로 결제 진행 | 성공 리다이렉트 후 결제·예약의 최종 확정 상태와 내역 확인 |
| 8 | 결제 창 취소/실패, 미결제 예약 만료 | 확정으로 표시되지 않고 상태·좌석이 만료/해제 규칙에 맞게 반영 |
| 9 | 운영 대시보드 확인 | 장애 목록/상세 요청 200, 준비된 장애 시나리오가 있으면 탐지·분석까지 확인 |

결제 성공 화면만 보고 완료로 판정하지 않습니다. 예약 재조회와 서버 로그에서 확정 처리를 확인합니다.
외부 결제 웹훅까지 검증하려면 결제 제공자가 접근할 수 있는 수신 주소도 별도로 필요합니다.
localhost만으로 외부에서 보내는 웹훅의 도착까지 검증했다고 볼 수 없습니다.

장애 분석 전체 검증에는 룰을 만족하는 테스트 이벤트/장애 데이터가 필요합니다.
정상 예매만 하면 장애가 생성되지 않을 수 있습니다. 테스트 장애를 준비한 뒤
분석 상태가 `COMPLETED`가 되고 결과가 상세 화면에 표시되는지 확인합니다.
등록된 테스트 장애가 없으면 이 단계는 **미검증**으로 기록합니다.

### 10. 문제 확인 및 종료

```bash
docker compose logs --tail=200 ticketing-service payment-service
docker compose logs --tail=200 incident-detector incident-agent incident-api
docker compose down
```

| 증상 | 우선 확인 |
| --- | --- |
| `init.sql` 마운트 실패 | 해당 경로가 디렉터리가 아닌 실제 SQL 파일인지 |
| `schema/relation does not exist` | 초기화 SQL, 스키마·테이블 생성, 기존 볼륨의 초기화 여부 |
| `password authentication failed` / `role does not exist` | 기존 DB 계정과 `.env` 일치 여부, `.env` 변경 후 kafka-connect 재생성 여부 |
| `WeakKeyException` | JWT 시크릿 길이가 UTF-8 기준 32바이트 이상인지 |
| 내부 요청 401/403 | 호출·수신 서비스 내부 API 토큰 일치 여부 |
| 공연 목록이 비어 있음 | 테스트 데이터, 공개 조건, Redis 공연 캐시 TTL(기본 5분) |
| 운영 API 직접 호출 성공, 5173 경유 실패 | 4단계의 `VITE_INCIDENT_API_URL` 전달 여부 |
| 결제 후 예약이 확정되지 않음 | 커넥터 task 상태, publication, Kafka 소비 및 내부 확정 요청 로그 |
| 분석 실패 | OPENAI_API_KEY, 네트워크, API 응답 및 분석 입력/결과 검증 로그 |

`docker compose down`은 Postgres named volume을 유지합니다. `down -v`는 DB 데이터를 지우므로
일반 재시작에 사용하지 마세요. 현재 Redis와 Kafka는 Compose에 영구 데이터 볼륨을 연결하지 않아
컨테이너 재생성 뒤 대기열·이벤트 상태 보존을 기대할 수 없습니다.

### IDE로 실행할 경우

먼저 위 인프라와 DB/CDC 준비를 마친 뒤, 루트 `.env` 값을 IDE 실행 환경에 직접 주입합니다.
Spring Boot는 루트 `.env`를 자동 로딩하지 않습니다. 각 서비스의 `SERVER_PORT`를
`18081`~`18085`로 지정하고, DB URL은 `localhost:5433` 및 Compose와 같은 `currentSchema`를,
Redis는 `localhost:6379`, 서비스 간 URL은 각 호스트 포트를 사용하도록 재정의합니다.
incident 서비스는 `DETECTOR_PORT`/`AGENT_PORT`/`API_PORT`를 사용합니다.

현재 Kafka advertised listener는 `kafka:9092`이므로 호스트에서 Spring 서비스를 실행하려면
외부 접속용 Kafka listener 구성을 먼저 추가해야 합니다. `localhost:9092`만 설정하면
브로커 메타데이터의 `kafka:9092`에 다시 연결하다 실패할 수 있습니다.
처음 전체 흐름을 확인할 때는 위 Docker 통합 실행 경로를 권장합니다.

프론트만 호스트에서 개발할 때는 백엔드를 Docker로 띄우고 다음과 같이 실행합니다.
Compose의 프론트와 동시에 같은 포트로 실행하지 마세요.

```bash
cd frontend
npm ci --legacy-peer-deps
VITE_TOSS_CLIENT_KEY='여기에_테스트_클라이언트_키' npm run dev -- --host 0.0.0.0
```

프론트 API 프록시는 기본 호스트 포트 `18081`~`18085`, `18088`을 사용합니다.
호스트 실행에서도 루트 `.env`의 Vite 키는 자동으로 전달되지 않으므로 위처럼 별도 주입합니다.

## 관련 문서와 변경 범위

- [DB 문서](./postgres/README.md): 스키마·테스트 계정·SQL 적용과 검증.
- [좌석 테스트 문서](../test-docs/seat-hold/README.md): 경쟁·TTL·늦은 요청의 별도 검증.
- [프론트 문서](../frontend/README.md): 호스트 개발과 프록시 경로.

Compose 환경변수·호스트 포트·커넥터를 변경할 때 이 실행 절차와 소비 서비스의 설정 설명도 함께 갱신합니다. 실행 결과는 별도 기록하며 이 가이드의 존재만으로 연동 검증 완료를 의미하지 않습니다.
