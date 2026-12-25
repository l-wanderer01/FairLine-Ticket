# user-auth-service

회원과 인증 정보를 관리하는 서비스입니다. 사용자는 이메일 인증 후 가입하고, 로그인으로 발급받은 JWT를 예매 과정에서 사용합니다.

## 책임과 연동

계정 생성·조회·수정, 이메일 인증, 로그인·로그아웃과 내부 사용자/팬 점수 조회를 담당합니다. 대기열과 티켓팅은 내부 HTTP API로 사용자 정보를 조회합니다. 예약과 결제 상태는 각 도메인 서비스에서 관리합니다.

## 주요 처리 흐름

1. 인증 코드를 생성해 Redis에 저장하고 이메일 발송을 요청합니다.
2. 코드 검증에 성공하면 인증 완료 상태를 기록합니다. 회원가입은 이 상태를 확인한 뒤 계정을 생성하고 인증 완료 플래그를 정리합니다.
3. 로그인 성공 시 사용자 ID를 담은 JWT를 발급합니다. 로그아웃 시 토큰의 남은 유효 시간 동안 블랙리스트에 등록합니다.
4. 대기열·티켓팅의 내부 요청에는 사용자 정보와 아티스트별 팬 점수를 제공합니다.

## 핵심 동작과 변경 시 확인할 점

- 인증 코드는 기본 6자리·5분 유효이며 재발송 간격은 60초입니다. 인증 완료 플래그는 30분 유지됩니다.
- JWT 기본 유효 시간은 2시간입니다. JWT를 검증하는 서비스들과 같은 `JWT_SECRET`을 사용합니다.
- 비밀번호는 BCrypt로 처리합니다. 내부 조회에는 `USER_AUTH_INTERNAL_API_TOKEN`이 필요합니다.
- 이메일 저장소의 Redis 오류 시 메모리 폴백은 인스턴스별 상태입니다. 다중 인스턴스에서 공유된 인증 상태로 간주하면 안 됩니다.

## 주요 인터페이스

| 경로 | 역할 |
| --- | --- |
| `POST /api/users/email/send`, `POST /api/users/email/verify` | 인증 코드 발급·검증 |
| `POST /api/users/signup`, `POST /api/users/login`, `POST /api/users/logout` | 가입·인증 |
| `GET /api/users/me`, `PUT /api/users/me` | 내 정보 조회·수정 |
| `/internal/` 아래 컨트롤러 | 사용자·팬 점수 내부 조회 |

요청 필드와 응답 형식은 아래 컨트롤러·DTO를 기준으로 확인합니다.

## 실행과 설정

PostgreSQL의 `auth`·`queue` 데이터, Redis, SMTP를 사용합니다. `DB_*`, `REDIS_*`, `JWT_SECRET`, `USER_AUTH_INTERNAL_API_TOKEN`, `MAIL_*`, `EMAIL_FROM_*` 설정을 확인합니다. 실제 메일 수신 검증에는 발송 가능한 SMTP 계정이 필요합니다. 메일 계정/비밀번호가 비어 있으면 현재 구현은 발송을 생략하고 인증 응답에 코드를 포함하는 개발 경로를 사용합니다. 이는 SMTP 발송 성공과 구분합니다.

명령은 저장소 루트에서 실행합니다. `.env`, DB 초기화, CDC 등록 순서는 [로컬 실행 가이드](../infra/README.md#로컬-실행-및-단계별-검증)를 따릅니다. `.env`에 값을 추가할 때는 Compose의 `environment` 전달 여부도 확인합니다.

```bash
docker compose up -d --build user-auth-service
docker compose logs --tail=100 user-auth-service
```

Compose 호스트 포트는 `18081`입니다. 이미지를 다시 빌드할 때 필요한 의존 서비스는 먼저 실행해야 합니다.

## 코드를 읽는 순서

1. [UserController.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/users/UserController.java): 외부 API와 DTO
2. [EmailVerificationService.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/users/service/EmailVerificationService.java): 인증 코드 발급·검증
3. [UserService.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/users/UserService.java): 가입·로그인·로그아웃
4. [InternalUserController.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/users/InternalUserController.java): 서비스 간 사용자 조회
5. [InternalFanScoreController.java](src/main/java/com/example/SKALA_Mini_Project_1/modules/fanscore/controller/InternalFanScoreController.java): 팬 점수 조회
6. [SecurityConfig.java](src/main/java/com/example/SKALA_Mini_Project_1/global/config/SecurityConfig.java): 공개·인증 경로 구분

## 검증

`./gradlew :user-auth-service:test :shared-kernel:test`로 팬 점수와 공통 Redis 저장소의 기존 테스트를 실행합니다. 가입부터 로그아웃까지는 별도 API 검증이 필요합니다. [테스트 계정 안내](../infra/postgres/README.md)의 계정으로 로그인하고, 별도 수신 이메일로 인증·회원가입을 확인합니다.

[전체 서비스 개요](../README.md)
