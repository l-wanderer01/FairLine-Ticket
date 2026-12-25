# incident-api

운영 화면에서 장애 목록·상세와 분석 이력을 조회하고 확인·해결·재분석을 요청할 수 있게 하는 API 서비스입니다.

## 책임과 연동

`incident` 스키마를 읽고 운영 상태·재분석 대기 버전을 변경합니다. 탐지는 `incident-detector`, LLM 호출은 `incident-agent`가 수행합니다. 재분석 요청 응답은 분석 완료 응답이 아닙니다.

## 주요 처리 흐름

1. 운영 화면이 장애 목록·상세·분석 버전을 요청합니다.
2. 확인 요청은 장애를 `ACKNOWLEDGED`, 해결 요청은 `RESOLVED`로 갱신합니다.
3. 재분석 요청은 새 `PENDING` 분석 버전을 저장합니다.
4. agent가 새 버전을 처리한 뒤 운영 화면에서 결과와 분석 상태를 조회합니다.

## 핵심 동작과 변경 시 확인할 점

- 확인 처리는 `OPEN` 또는 `ANALYZED`에서 허용합니다. 이미 해결한 장애를 다시 해결하려는 요청은 거절합니다.
- 장애 상태와 분석 버전의 상태는 별도입니다. API 소비자는 재분석 접수와 분석 완료를 구분해야 합니다.
- detector·agent·api가 같은 `incident` 테이블을 사용합니다. 엔티티·응답·분석 스키마 변경 시 세 모듈을 함께 확인합니다.

## 주요 인터페이스

| 경로 | 역할 |
| --- | --- |
| `GET /ops/incidents` | 페이지 목록·필터 |
| `GET /ops/incidents/{incidentId}` | 상세 |
| `GET /ops/incidents/{incidentId}/analyses` | 분석 버전 |
| `POST /ops/incidents/{incidentId}/reanalyze` | 재분석 접수 |
| `POST /ops/incidents/{incidentId}/acknowledge` | 장애 확인 |
| `POST /ops/incidents/{incidentId}/resolve` | 해결 처리 |

요청 필드와 응답 형식은 아래 컨트롤러·DTO를 기준으로 확인합니다.

## 실행과 설정

PostgreSQL `incident` 스키마와 `DB_*` 설정이 필요합니다. 목록 조회만 확인할 때는 agent나 OpenAI 키 없이 초기화 데이터를 사용할 수 있습니다. 프론트는 Vite의 `/ops/incidents` 프록시를 통해 접근합니다.

명령은 저장소 루트에서 실행합니다. `.env`, DB 초기화, CDC 등록 순서는 [로컬 실행 가이드](../infra/README.md#로컬-실행-및-단계별-검증)를 따릅니다. `.env`에 값을 추가할 때는 Compose의 `environment` 전달 여부도 확인합니다.

```bash
docker compose up -d --build incident-api
docker compose logs --tail=100 incident-api
```

Compose 호스트 포트는 `18088`입니다. 이미지를 다시 빌드할 때 필요한 의존 서비스는 먼저 실행해야 합니다.

## 코드를 읽는 순서

1. [IncidentController.java](src/main/java/com/example/incident/api/controller/IncidentController.java): API·요청 DTO
2. [IncidentQueryService.java](src/main/java/com/example/incident/api/service/IncidentQueryService.java): 목록·상세 조회
3. [IncidentCommandService.java](src/main/java/com/example/incident/api/service/IncidentCommandService.java): 상태 변경·재분석 접수
4. [GlobalExceptionHandler.java](src/main/java/com/example/incident/api/controller/GlobalExceptionHandler.java): 없는 장애·상태 충돌의 응답

## 검증

`curl -fsS "http://localhost:18088/ops/incidents?page=0&size=20"`로 목록을 확인합니다. [목업 데이터](../infra/postgres/README.md)로 상세·분석 이력을 확인할 수 있습니다. 실제 재분석은 agent 실행 후 새 버전의 완료까지 확인합니다. 현재 이 모듈에는 별도 테스트 소스가 없습니다.

[전체 서비스 개요](../README.md)
