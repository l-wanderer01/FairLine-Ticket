# shared-kernel

여러 Spring 서비스가 사용하는 인증·Redis·예외 처리와 설정을 모은 Java 라이브러리 모듈입니다. 독립 서버나 별도 포트가 없으며 Gradle 의존성으로 사용합니다.

## 제공 기능과 사용처

| 영역 | 제공 기능 | 연관 서비스 |
| --- | --- | --- |
| JWT | 토큰 생성·검증, 인증 필터, 로그아웃 블랙리스트 | 인증·공연·대기열·티켓팅·결제 |
| 좌석 Redis | 소유권·TTL·선점 제한·해제, 공통 키 규칙 | 공연 조회·대기열·티켓팅 |
| 이메일 Redis | 인증 코드·재발송 제한·인증 완료 상태 | 사용자 인증 |
| 공통 설정·응답 | Redis, CORS, Swagger, 전역 예외 처리 | 의존 서비스별 구성 |

서비스별 비즈니스 흐름과 접근 권한은 각 서비스가 조립합니다. 공통 코드의 변경은 여러 서비스의 인증·좌석 동작에 영향을 줄 수 있습니다.

## 사용 방법

Spring 서비스의 `build.gradle`에서 모듈을 참조합니다.

```groovy
dependencies {
    implementation project(':shared-kernel')
}
```

각 애플리케이션의 컴포넌트 스캔과 `SecurityConfig`에서 공통 빈과 JWT 필터를 사용하는 구성을 함께 확인합니다. 이 모듈은 JPA·메일 등도 `api` 의존성으로 노출합니다. 대기열처럼 사용하지 않는 의존성을 제외하는 예는 [queue-service/build.gradle](../queue-service/build.gradle)에 있습니다.

## 동작 계약과 변경 시 확인할 점

- JWT 필터는 `Authorization: Bearer ...`에서 토큰을 추출하고 검증 후 사용자 ID를 principal로 설정합니다. JWT 유효 시간과 시크릿은 사용하는 서비스에 주입해야 합니다.
- Redis 키는 `RedisKeyGenerator`를 공유합니다. 키·payload·TTL 변경 시 생산자와 소비자, 조회·정리 스케줄러를 함께 변경해야 합니다.
- 좌석 선점 Lua는 소유권·사용자별 제한을 검사하며, 좌석 키의 값(`userId:holdToken`)이 해제하려는 선점과 같을 때만 해제합니다. 여러 좌석은 `lockSeatsWithLimit`이 Lua 한 번으로 전부 선점하거나 하나도 선점하지 않습니다. Lua는 실행 중 오류가 나면 앞선 쓰기를 되돌리지 않으므로 모든 검사를 쓰기 전에 합니다. 이 원자성은 DB 트랜잭션을 포함하지 않습니다.
- 좌석 Lua는 키 여러 개를 사용하고 키에 hash tag가 없으므로 단일 노드 Redis를 전제로 합니다. Redis Cluster로 바꾸려면 키 형식을 먼저 변경해야 합니다.
- 이메일 인증 저장소의 Redis 오류 시 메모리 폴백은 같은 프로세스 안에서만 유지됩니다. 재시작·다중 인스턴스의 상태 공유 범위를 고려해야 합니다.
- 공통 예외 응답이나 CORS 변경 시 각 서비스의 별도 예외 처리·보안 설정과 프론트의 응답 해석도 확인합니다.

## 코드를 읽는 순서

1. [JwtUtil.java](src/main/java/com/example/SKALA_Mini_Project_1/global/jwt/JwtUtil.java): JWT 서명·파싱
2. [JwtAuthenticationFilter.java](src/main/java/com/example/SKALA_Mini_Project_1/global/jwt/JwtAuthenticationFilter.java): 인증 컨텍스트 생성
3. [RedisKeyGenerator.java](src/main/java/com/example/SKALA_Mini_Project_1/global/redis/RedisKeyGenerator.java): 서비스 간 키 규칙
4. [RedisLockRepository.java](src/main/java/com/example/SKALA_Mini_Project_1/global/redis/RedisLockRepository.java): 좌석 선점·해제·TTL
5. [RedisEmailVerificationRepository.java](src/main/java/com/example/SKALA_Mini_Project_1/global/redis/RedisEmailVerificationRepository.java): 인증 코드와 폴백
6. [GlobalExceptionHandler.java](src/main/java/com/example/SKALA_Mini_Project_1/common/GlobalExceptionHandler.java): 공통 예외 응답

## 빌드와 검증

저장소 루트에서 Java 21로 실행합니다.

```bash
./gradlew :shared-kernel:build
```

기존 테스트는 좌석 저장소의 stale 참조 정리와 이메일 저장소 동작을 검증합니다. Mockito 기반 테스트이므로 실제 Redis Lua·TTL·다중 요청 경합은 [좌석 선점 테스트 설계](../test-docs/seat-hold/README.md)에 따라 별도로 확인합니다. 소비 서비스의 관련 테스트도 함께 실행합니다.

[전체 서비스 개요](../README.md)
