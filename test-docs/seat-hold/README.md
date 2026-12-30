# 좌석 선점 테스트 문서

작성일: 2026-10-06 (Asia/Seoul)  
코드 분석 기준: `9b048e80d2eebd2a254044c50429578bd2405b4a`  
상태: 공통 환경·도구·자동 회귀 준비 완료 / 사용자 수동 smoke 실행 전

좌석 선점 → 예약 생성 → 확정·취소·만료 흐름의 정합성을 검증하기 위한 문서다. 테스트 결과와 코드 분석상 위험을 구분하며, 실행하지 않은 케이스는 통과로 기록하지 않는다.

## 대상 독자와 검증 범위

티켓팅·공통 Redis 코드를 변경하거나 좌석 경합을 검증하는 개발자를 위한 문서입니다. 구현 작업 목록과 실제 테스트 실행 결과는 구분합니다. 이 문서 묶음의 테스트 케이스는 실행 전 설계이며 코드 분석 기준 커밋 이후의 동작은 실행 전에 다시 확인해야 합니다.

- 검증 대상: 선점 소유권·수량·TTL, 예약 충돌, 확정·취소·만료와 정리 작업.
- 1차 환경: 실제 Redis·PostgreSQL과 티켓팅 코드. PG·Kafka 등 전체 MSA 연동은 별도 범위입니다.
- 현재 준비 자료: [로컬 실행 가이드](../../infra/README.md), [DB 초기화 SQL과 시연 데이터](../../infra/postgres/README.md).
- 별도 준비 대상: 본 문서의 fixture, test 프로필, 결정적 경합 hook·장애 주입 도구. 초기 SQL이 있다는 이유로 이 준비가 완료되지는 않습니다.

서비스의 현재 책임·처리 흐름은 [티켓팅 README](../../ticketing-service/README.md), 공통 Lua·키 규칙은 [shared-kernel README](../../shared-kernel/README.md)를 먼저 확인합니다.

## 문서와 사용 순서

1. [테스트 기준](01-test-basis.md): 범위, 불변 조건, 현재 동작, 결정할 정책 확인.
2. [환경 및 데이터 준비](02-environment-and-data.md): 독립된 환경과 반복 가능한 데이터 준비.
3. [테스트 케이스](03-test-cases.md): 사전 조건, 절차, 기대 결과를 케이스 ID로 관리.
4. [실행 시나리오](04-execution-scenarios.md): 순서, 경쟁 제어, 상태 검증에 따라 실행.
   기본 6개 케이스는 [사용자 수동 smoke](05-manual-smoke.md)와 [전용 결과 양식](results/MANUAL-SMOKE-TEMPLATE.md)으로 두 번 반복한다.
5. [결과 기록 양식](results/TEMPLATE.md): 실행별 복사하여 증거·결함·재검증 기록.

첫 실행은 SC-01 → SC-02 → SC-03 → SC-04 순서로 진행한다. 환경 의존성이 준비되지 않은 시나리오는 BLOCKED로 남기고 준비된 테스트를 계속한다. 성능 측정은 정합성 검증 이후 진행한다.

## 상태와 우선순위

- NOT_RUN: 실행 전. 이 문서의 모든 케이스의 초기 상태.
- PASS: 모든 기대 결과를 증거로 확인.
- FAIL: 기대 결과 위반. 결함 ID와 재현 증거 첨부.
- BLOCKED: 환경·도구·정책 미결정 등으로 판정 불가. 이유와 해제 조건 기록.
- P0: 중복 확정, 소유권 침해, 선점 제한 위반 등 핵심 정합성.
- P1: 재시도, 입력 검증, 정리, 장애 복구.
- P2: 성능 및 장시간 자원 사용.

정책 미결정 항목도 관찰 테스트는 실행할 수 있다. 현재 동작과 목표 동작을 따로 기록하고, 정책에 의존하는 최종 판정은 BLOCKED로 둔다. 핵심 불변 조건 위반은 정책 미결정을 이유로 보류하지 않는다.

## 관리 규칙

케이스 ID는 삭제하거나 재사용하지 않는다. 정책·코드가 바뀌면 관련 케이스와 시나리오를 함께 갱신한다. 결과 파일은 `results/YYYY-MM-DD-run-NN.md`로 저장하고 코드 커밋·환경·데이터 버전을 기록한다. 애플리케이션 코드를 개선한 뒤 실패 케이스와 관련 회귀 케이스를 재실행한다.

## 단독 실행 구현 및 검증 결과

- [티켓팅 단독 실행 의존성과 검증 범위 (#1)](01-standalone-dependencies.md)
- [이슈 #1 작업 및 실행 결과](results/issue-1.md)
- [좌석 수동 검증용 Compose (#2)](../../test-infra/seat-hold/README.md)
- [이슈 #2 구성 및 실행 결과](results/issue-2.md)
- [공통 SQL과 실제 fixture ID (#3)](../../test-infra/seat-hold/sql/README.md)
- [이슈 #3 스키마 및 fixture 검증 결과](results/issue-3.md)
- [JWT·API 요청·관찰·reset 도구 (#4)](../../test-infra/seat-hold/tools/README.md)
- [이슈 #4 도구 검증 결과](results/issue-4.md)
- [이슈 #5 수동 절차 준비 결과](results/issue-5.md)
- [Testcontainers 자동 회귀 실행 방법 (#6)](06-testcontainers.md)
- [이슈 #6 실제 자동 회귀 결과](results/issue-6.md)
- [이슈 #27 선점 토큰별 정리·재처리 결과](results/issue-27.md)
- [이슈 #24 다좌석 단일 Lua·재요청 결과](results/issue-24.md)
- [이슈 #29 Redis 장애 응답·화면 이탈 결과](results/issue-29.md)
- [이슈 #64~#68 결제 승인 확인·예약 정리 결과](results/issue-64-68.md)
- [이슈 #26 확정 좌석 수 확인·확정 경합 결과](results/issue-26.md)

이슈 #1~#4의 독립 환경·공통 SQL·도구 검증과 #6 자동 회귀 결과는 각 결과 문서에서 확인한다.
#5 사용자 수동 smoke는 아직 NOT_RUN이며 자동 테스트 결과로 대체하지 않는다.
자동화한 케이스 이외의 전체 설계 시나리오도 실행 완료로 간주하지 않는다.
