# 이슈 #14, #15 수정 및 재검증 결과

## 실행 조건

- 실행일: 2026-12-14 UTC. 분기 기준: develop `7d12af2`.
- JDK 21 (OpenJDK 21.0.13), Gradle wrapper, Testcontainers. PostgreSQL `postgres:17`, Redis `redis:7`.
- 관리 환경(클라우드 컨테이너)에서 실행했다. 사용자 로컬 실행 결과가 아니다.

```bash
bash gradlew :ticketing-service:test :ticketing-service:seatIntegrationTest --no-daemon --console=plain
```

## 원인

`TicketingFinalizationService.confirmBooking`은 `SeatRepository.reserveSeatsByBookingId` 호출 뒤에
이미 조회한 `Booking`의 상태를 바꿨다. 이 메서드의 `@Modifying(clearAutomatically = true)`가
UPDATE 직후 영속성 컨텍스트를 비우므로 `Booking`은 준영속 상태가 되고, 상태 변경은 flush되지 않았다.
응답은 메모리 객체의 값(`CONFIRMED`)으로 만들어져 DB(`HOLDING`)와 달라졌다.

## 수정

1. UPDATE 이후 `Booking`을 다시 조회해 관리 상태 인스턴스에 상태·확정 시각을 기록한다.
   팬 점수, Outbox, 응답도 이 인스턴스를 사용한다.
2. Redis 선점이 유효하지 않은(5분 TTL 만료 또는 소유자 불일치) 확정 요청은, 좌석 겹침 여부와 관계없이
   확정하지 않는다. 예약을 CANCELED로 정리하고 `booking.expired` Outbox 이벤트를 기록한 뒤 `INVALID_HOLD`로 응답한다.
   기존 `ReconciliationTaskService`가 `INVALID_HOLD` 정합성 작업을 기록한다. 좌석은 다른 예약이 이미 선점·확정했을 수
   있으므로 해제하지 않는다. (오너 의도 정책: 만료된 선점은 TTL에 의해 취소된다.)

## 단계별 TC-20 결과

| 단계 | A→B 응답 / DB / CONFIRMED 수 | B→A 응답 / DB / CONFIRMED 수 | 판정 |
| --- | --- | --- | --- |
| 수정 전 | CONFIRMED·CONFIRMED / HOLDING·HOLDING / 0 | CONFIRMED·CONFIRMED / HOLDING·HOLDING / 0 | FAIL |
| 1차(재조회만) | CONFIRMED·CONFIRMED / CONFIRMED·CONFIRMED / 2 | CONFIRMED·CONFIRMED / CONFIRMED·CONFIRMED / 2 | FAIL (중복 확정) |
| 2차(충돌 시에만 거절, 폐기안) | INVALID_HOLD·CONFIRMED / HOLDING·CONFIRMED / 1 | CONFIRMED·INVALID_HOLD / CONFIRMED·HOLDING / 1 | PASS |
| 최종(만료 선점은 항상 거절) | INVALID_HOLD·CONFIRMED / CANCELED·CONFIRMED / 1 | CONFIRMED·INVALID_HOLD / CONFIRMED·CANCELED / 1 | PASS |

## 추가한 검사

- TC-20: 예약별 `booking.confirmed` Outbox 건수가 커밋된 상태와 일치하는지, 거절된 A에
  `INVALID_HOLD` 정합성 작업이 1건 기록되는지 검사한다.
- `validConfirmationPersistsStatusSeatAndOutboxTogether`: 선점이 유효한 정상 확정에서
  응답·DB 상태, `confirmed_at`, 좌석 RESERVED, Outbox 1건을 함께 검사한다.
- `expiredHoldIsNeverConfirmedEvenWithoutCompetingBooking`: 경쟁 예약이 없어도 만료 선점 확정은
  INVALID_HOLD·CANCELED, 좌석 미확정, `booking.confirmed` 0건, `booking.expired` 1건, 정합성 작업 1건인지 검사한다.
- 수정 전 코드에 위 검사를 실행하면 모두 실패함을 확인했다. 정상 확정도 응답 CONFIRMED / DB HOLDING,
  `confirmed_at` 미저장이었고, TC-20에서는 HOLDING 예약에 `booking.confirmed` Outbox가 1건씩 기록됐다.

## 전체 결과

| 작업 | 실행 | PASS | FAIL |
| --- | --- | --- | --- |
| 단위·설정 테스트 | 7 | 7 | 0 |
| 통합 테스트 (신규 2건 포함) | 49 | 48 | 1 |

남은 실패 1건은 TC-19 동시 예약 중복(#13)으로, 이번 수정 범위가 아니다. 수정 전 통합 결과는 47건 중 44 PASS(#6 결과 문서)였다.

## 범위 밖

- `INVALID_HOLD` 이후 결제 환불·취소 처리는 결제 서비스와 정합성 작업 처리 흐름에서 다룬다.
- 선점 유효성 판단은 기존 `validateHold`(Redis 소유자·TTL)를 그대로 사용한다.
