# 이슈 #26 예약 확정의 좌석 수 확인과 확정 경합 결과

## 실행 조건

- 실행일: 2026-12-28 UTC. 비교 기준: develop `01e5cdc`.
- JDK 21, Testcontainers. PostgreSQL `postgres:17`, Redis `redis:7` 단일 노드.
- 관리 환경(클라우드 컨테이너)에서 실행했다. 사용자 로컬 실행 결과가 아니다.

```bash
bash gradlew :ticketing-service:seatIntegrationTest --tests '*BookingConfirmation*' --console=plain
bash gradlew :ticketing-service:test :ticketing-service:seatIntegrationTest --console=plain
```

## 수정 전후 결과

2좌석 예약(401, 402)에서 402를 SQL로 미리 `RESERVED`로 바꾼 뒤 확정했다. 확정 UPDATE는 1건만 변경한다.

| 검사 | 수정 전 | 수정 후 |
| --- | --- | --- |
| 일부 좌석만 변경된 확정 | `CONFIRMED` 반환, 예약 확정과 `booking.confirmed` 저장 | 예외, 예약·좌석·Outbox·정리 작업 모두 롤백 |
| 실패한 결제 확정 이벤트를 좌석 복구 후 다시 처리 | 첫 처리에서 확정됨 | Inbox 기록도 롤백되어 다시 처리하면 1회 확정 |
| 실패한 결제 확정 이벤트를 예약 만료 후 다시 처리 | 첫 처리에서 확정됨 | `INVALID_HOLD`로 취소, 환불용 정합성 작업 1건 |

다음 검사는 수정 전에도 통과했다. 자동 테스트가 없어 추가했다.

| 검사 | 결과 |
| --- | --- |
| TC-21 같은 확정 요청 6건 동시 실행 후 반복 | `CONFIRMED` 1건, 나머지 `ALREADY_CONFIRMED`. Outbox 1건, 팬 점수 반영 호출 1회 |
| TC-22 확정과 취소, 확정과 만료 (각각 양쪽 순서) | 먼저 잠금을 얻은 요청의 결과만 저장. 예약·좌석·Outbox 일치 |

동시 실행은 예약 행을 잠근 상태에서 요청을 하나씩 대기시킨 뒤 잠금을 풀어 만든다. 모든 요청이 PostgreSQL 잠금을 기다리는 것을 `pg_stat_activity`로 확인한다.

수정 후 전체 통합 테스트 160건(실제 5분 TTL을 기다리는 TC-15 포함)과 단위 테스트 11건이 모두 통과했다.

## 한계

- 애플리케이션 코드에서 일부 좌석만 변경되는 경로는 찾지 못했다. 데이터를 직접 수정했거나 이후 결함이 생긴 경우를 막는 검사다.
- 이벤트 재처리는 소비자를 직접 호출해 확인했다. 실제 Kafka의 재시도 간격은 실행하지 않았다.
- 기본 재시도 설정(14회, 대기 합계 301초)에서는 예약이 만료된 뒤에도 재시도가 남아 환불로 이어진다. 재시도하는 동안 해당 파티션의 다음 이벤트는 처리되지 않는다. 재시도 횟수나 간격을 줄이면 만료 전에 DLT로 이동해 자동 환불되지 않을 수 있다.
- 팬 점수는 user-auth-service 호출 횟수만 확인했다. 해당 서비스의 저장 결과는 범위 밖이다.
