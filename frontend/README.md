# frontend

Vue 3·TypeScript 기반의 사용자 예매 화면과 운영 대시보드입니다. 공연 조회 → 대기열 → 좌석 선택 → 예약 → 결제 결과 확인을 연결하고 장애 목록·상세·분석 결과를 표시합니다.

## 책임과 화면 흐름

화면 상태와 사용자 입력, API 호출, 결제 SDK 연결을 담당합니다. 좌석 소유권·예약 상태·결제 승인 여부는 백엔드 응답으로 확인합니다.

1. 로그인 상태를 읽고 공연 목록·상세와 회차를 표시합니다.
2. 대기열 API를 조회하다 입장 토큰을 받으면 티켓팅의 좌석 진입 API로 전달합니다.
3. 좌석 선점과 예약 생성 후 결제 세션을 구성하고 Toss SDK를 연결합니다.
4. 성공·실패 리다이렉트를 처리하고 예약·결제 결과를 조회합니다.
5. 운영 화면은 장애 API로 목록·분석 이력을 조회하고 상태 변경·재분석을 요청합니다.

## API 연결과 상태 관리

| 프록시 경로 | 대상 서비스 | 호스트 개발 시 기본 포트 |
| --- | --- | --- |
| `/api/users` | user-auth-service | 18081 |
| `/api/concerts` | concert-service | 18082 |
| `/api/ticketing` | queue-service | 18083 |
| `/api/seats`, `/api/bookings` | ticketing-service | 18084 |
| `/api/payments` | payment-service | 18085 |
| `/ops/incidents` | incident-api | 18088 |

[vite.config.ts](./vite.config.ts)의 `VITE_*_API_URL`은 Vite 서버가 사용하는 프록시 대상입니다. Compose에서는 서비스 이름을, 호스트 개발에서는 `localhost`의 호스트 포트를 사용합니다. 운영 화면 주소 `/ops`와 API 경로 `/ops/incidents`를 구분합니다.

인증 정보는 `localStorage`, 진행 중 결제 세션은 `sessionStorage`를 사용합니다. 브라우저 상태와 서버 상태가 달라질 수 있으므로 결제 리다이렉트와 로컬 내역만으로 최종 예매 상태를 판단하지 않습니다.

## 로컬 개발

전체 실행은 [인프라 가이드](../infra/README.md#로컬-실행-및-단계별-검증)를 따릅니다. 프론트만 호스트에서 개발하려면 Node 20과 실행 중인 백엔드를 준비하고, Compose 프론트와 5173 포트를 동시에 사용하지 않도록 합니다.

```bash
cd frontend
npm ci --legacy-peer-deps
VITE_TOSS_CLIENT_KEY='여기에_테스트_클라이언트_키' npm run dev -- --host 0.0.0.0
```

`http://localhost:5173/main`에서 시작합니다. 루트 `.env`의 값은 호스트에서 실행한 Vite에 자동 전달되지 않습니다. `VITE_TOSS_CLIENT_KEY`는 브라우저용 테스트 키이며 PG 서버 시크릿은 결제 서비스에 설정합니다.

## 코드를 읽는 순서

1. [src/main.ts](./src/main.ts), [src/App.vue](./src/App.vue): 앱 진입과 실제 화면 전환. 화면 흐름을 변경할 때 `src/router/`만 확인해서는 충분하지 않습니다.
2. [src/components](./src/components): 사용자 페이지와 결제 리다이렉트 화면.
3. [src/services/api.ts](./src/services/api.ts), [src/services/auth.ts](./src/services/auth.ts): 요청·인증 공통 처리.
4. [src/services/paymentSession.ts](./src/services/paymentSession.ts): 진행 중 결제 복원.
5. [src/components/ops](./src/components/ops), [src/services/incidents.ts](./src/services/incidents.ts): 운영 화면과 API.
6. [vite.config.ts](./vite.config.ts): 개발 프록시. `dist/`와 `node_modules/`는 생성 결과입니다.

## 검증

`frontend`에서 `npm run build`로 번들을 빌드합니다. 빌드 스크립트는 Vite 빌드이며 별도의 타입 검사나 E2E 테스트를 대신하지 않습니다. 현재 `package.json`에는 테스트 스크립트가 없습니다.

수동으로 로그인 → 공연/회차 → 대기열 → 좌석 선점 → 예약 → 결제를 확인하고, 취소·만료·새로고침 시 상태도 확인합니다. 운영 화면은 장애 목록·상세와 재분석 접수 후 결과 갱신을 확인합니다. 테스트 데이터와 전체 흐름의 통과 기준은 [실행 가이드](../infra/README.md#9-브라우저로-전체-기능-검증)에 있습니다.

[전체 서비스 개요](../README.md)
