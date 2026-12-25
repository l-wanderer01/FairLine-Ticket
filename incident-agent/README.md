# incident-agent

탐지된 장애의 문맥을 조합해 LLM 분석을 요청하고 검증된 결과를 버전으로 저장하는 서비스입니다.

## 책임과 연동

`incident` 스키마의 분석 대기 버전을 폴링합니다. 탐지 규칙과 운영 API는 다른 incident 서비스가 담당합니다. OpenAI 호출 결과는 분석 보조 정보이며 예약·결제 데이터를 직접 복구하는 흐름은 없습니다.

## 주요 처리 흐름

1. 스케줄러가 `PENDING` 분석 버전을 가져옵니다.
2. 장애 데이터로 입력 스냅샷과 시스템 프롬프트를 구성하고 분석을 `RUNNING`으로 처리합니다.
3. OpenAI를 호출하고 응답 형식을 검증합니다. 호출·검증 실패 시 설정된 횟수만큼 재시도합니다.
4. 성공하면 분석을 `COMPLETED`, 장애를 `ANALYZED`로 갱신합니다. 최종 실패 시 분석을 `FAILED`, 장애를 `OPEN`으로 기록합니다.

## 핵심 동작과 변경 시 확인할 점

- 기본 폴링 간격은 10초, 배치 크기는 5개입니다.
- `application.properties`의 기본 모델은 `gpt-4o`, 최대 출력 토큰은 2,048, 재시도는 2회입니다. `AGENT_LLM_*`로 설정합니다.
- 입력 스냅샷, 결과, 실패 이유와 토큰·지연 정보를 분석 버전별로 저장합니다. 입력/출력 스키마 변경 시 API·화면의 결과 해석도 확인합니다.
- 수동 재분석도 OpenAI 호출을 수행합니다. 초기화된 `[MOCK]` 결과 조회와 실제 분석 실행을 구분합니다.

## 주요 인터페이스

분석 작업 입력은 DB의 `PENDING` 버전이며 출력은 분석 버전과 장애 상태입니다. 수동 재분석 요청은 `incident-api`가 새 버전을 생성하는 방식으로 전달됩니다.

입력·출력 데이터 형식은 아래 코드 진입점의 메시지·엔티티·분석 스키마를 기준으로 확인합니다.

## 실행과 설정

PostgreSQL `incident` 스키마와 `OPENAI_API_KEY`가 필요합니다. 실제 분석에는 네트워크 연결과 유효한 키가 필요합니다. Kafka·Redis를 직접 사용하지 않습니다. `DB_*`, `AGENT_POLL_*`, `AGENT_LLM_*`를 확인합니다.

명령은 저장소 루트에서 실행합니다. `.env`, DB 초기화, CDC 등록 순서는 [로컬 실행 가이드](../infra/README.md#로컬-실행-및-단계별-검증)를 따릅니다. `.env`에 값을 추가할 때는 Compose의 `environment` 전달 여부도 확인합니다.

```bash
docker compose up -d --build incident-agent
docker compose logs --tail=100 incident-agent
```

Compose 호스트 포트는 `18087`입니다. 이미지를 다시 빌드할 때 필요한 의존 서비스는 먼저 실행해야 합니다.

## 코드를 읽는 순서

1. [AnalysisJobScheduler.java](src/main/java/com/example/incident/agent/scheduler/AnalysisJobScheduler.java): 대기 분석 폴링
2. [AnalysisInputBuilder.java](src/main/java/com/example/incident/agent/analysis/AnalysisInputBuilder.java): 입력 구성
3. [SystemPromptBuilder.java](src/main/java/com/example/incident/agent/prompt/SystemPromptBuilder.java): 시스템 지시문
4. [OpenAiLlmClient.java](src/main/java/com/example/incident/agent/llm/OpenAiLlmClient.java): 외부 호출
5. [AnalysisOutputValidator.java](src/main/java/com/example/incident/agent/analysis/AnalysisOutputValidator.java): 출력 검증
6. [AnalysisService.java](src/main/java/com/example/incident/agent/analysis/AnalysisService.java): 상태·결과 저장

## 검증

`curl -fsS http://localhost:18087/actuator/health`로 기본 상태를 확인합니다. 실제 검증은 재분석 요청 후 새 버전의 `COMPLETED` 또는 `FAILED`와 결과/실패 이유를 확인합니다. 현재 이 모듈에는 별도 테스트 소스가 없으며 health 성공은 LLM 호출 성공을 뜻하지 않습니다.

[전체 서비스 개요](../README.md)
