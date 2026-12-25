# Fairline Ticket

공연 조회부터 대기열 입장, 좌석 선점, 결제, 예매 확정까지 제공하는 공연 예매 플랫폼입니다. 예매 기능을 서비스별로 나누고, 결제·예매 이벤트를 이용한 장애 탐지와 LLM 분석을 운영 화면에 연결합니다.

![Fairline Ticket 메인 화면](./README/Fairline_Ticket_main_page.png)

- [서비스 접속](https://skala3-cloud1-team4.cloud.skala-ai.com/main)
- [시연 영상](https://drive.google.com/file/d/16pOwPNfq1nIm6pTwDAJfiJxaOWNPq4Ff/view?usp=sharing)

## 서비스가 다루는 문제

예매 요청이 집중되는 상황에서 좌석 화면 진입 인원을 조절하고, 사용자가 선택한 좌석을 일정 시간 선점한 뒤 결제로 연결합니다. 여러 서비스에 나뉜 결제·예매 처리 결과는 이벤트로 전달하며, 그 과정에서 발생하는 이상 징후를 운영자가 확인할 수 있게 합니다.

팬 점수를 대기 순서의 보정값으로 반영하는 우선 입장, Redis 기반 임시 선점, Outbox·CDC 기반 이벤트 전달이 주요 구성입니다. 처리량·동시성 보장 범위는 실제 검증 결과와 구분해야 하며, 좌석 정합성 검증은 [별도 테스트 문서](./test-docs/seat-hold/README.md)에서 다룹니다.

## 사용자와 운영자의 이용 흐름

| 단계 | 동작 | 담당 영역 |
| --- | --- | --- |
| 1 | 이메일 인증·가입 후 로그인 | 사용자 인증 |
| 2 | 공연과 회차를 선택하고 좌석 배치 확인 | 공연 조회 |
| 3 | 대기열에 등록하고 입장 가능 상태 확인 | 대기열 |
| 4 | 좌석 선점 후 예약 생성 | 티켓팅 |
| 5 | Toss Payments로 결제 진행 | 결제 |
| 6 | 결제 결과가 반영된 예약·예매 내역 확인 | 결제·티켓팅 |
| 운영 | 이상 징후·분석 결과 조회, 장애 확인·해결·재분석 요청 | 장애 탐지·분석·운영 API |

좌석 선점은 임시 확보이며 예약·결제 확정과 별도입니다. 결제 확정 이벤트를 티켓팅이 소비해 예약을 확정하므로, 결제 화면과 예약의 최종 상태는 반영 시점이 다를 수 있습니다.

## 전체 구성과 서비스 경계

![시스템 아키텍처](./README/Fairline_Ticket_Architecture.png)

사용자 화면은 인증·공연·대기열·티켓팅·결제 API를 호출합니다. 대기열은 입장 토큰을 발급하고, 티켓팅은 토큰 소비와 좌석·예약 처리를 담당합니다. 결제 서비스는 PG를 연동하고 티켓팅은 실제 예약 상태를 변경합니다.

결제·티켓팅의 DB 이벤트 기록은 Debezium CDC → Kafka로 전달됩니다. 티켓팅은 결제 이벤트를 소비하고, 장애 탐지 서비스는 결제·예매 이벤트를 비교합니다. 탐지된 장애는 같은 `incident` 스키마를 사용하는 분석 서비스와 운영 API를 통해 화면으로 이어집니다. 서비스는 모듈로 분리되어 있지만 로컬 Compose는 하나의 PostgreSQL 안에 여러 스키마를 구성하며, 일부 조회는 다른 도메인의 테이블을 함께 사용합니다.

| 디렉토리 | 책임 | 개발 문서 |
| --- | --- | --- |
| `frontend` | 사용자 예매·운영 화면 | [화면 흐름과 API 연결](./frontend/README.md) |
| `user-auth-service` | 계정·JWT·이메일 인증·팬 점수 내부 조회 | [인증 서비스](./user-auth-service/README.md) |
| `concert-service` | 공연·회차·좌석 상태 조회 | [공연 서비스](./concert-service/README.md) |
| `queue-service` | 대기 순서·입장 인원·입장 토큰 | [대기열 서비스](./queue-service/README.md) |
| `ticketing-service` | 좌석 선점·예약·확정·정합성 보정 | [티켓팅 서비스](./ticketing-service/README.md) |
| `payment-service` | PG 승인·취소·웹훅·환불 후속 처리 | [결제 서비스](./payment-service/README.md) |
| `incident-detector` | 이벤트 기반 이상 징후 탐지 | [장애 탐지](./incident-detector/README.md) |
| `incident-agent` | LLM 분석과 결과 버전 저장 | [장애 분석](./incident-agent/README.md) |
| `incident-api` | 장애 조회·상태 변경·재분석 접수 | [장애 운영 API](./incident-api/README.md) |
| `shared-kernel` | 공통 인증·Redis·예외·설정 | [공통 모듈 사용 안내](./shared-kernel/README.md) |

### 데이터 구조

![데이터베이스 ERD](./README/Fairline_Ticket_ERD.png)

현재 로컬 초기 스키마와 검증용 데이터는 [DB 초기화 안내](./infra/postgres/README.md)와 [init.sql](./infra/postgres/init.sql)을 기준으로 확인합니다.

## 로컬에서 시작하기

Docker 엔진과 Docker Compose가 필요합니다. 처음 실행할 때는 [환경변수 템플릿](./.env.example)을 복사해 값을 설정하고 [로컬 실행 및 단계별 검증 가이드](./infra/README.md#로컬-실행-및-단계별-검증)를 따릅니다.

```bash
# 기존 .env가 없다면 복사한 뒤 값을 설정합니다.
test -e .env || cp .env.example .env
# DB 초기화·외부 연동 설정을 확인한 다음 실행합니다.
docker compose up -d --build
```

프론트엔드는 `http://localhost:5173/main`에서 확인합니다. 테스트 계정·공연·좌석 데이터는 [DB 문서](./infra/postgres/README.md)에 있습니다. 예매 이벤트 전달까지 확인하려면 [CDC 커넥터 등록](./infra/README.md#6-예매-서비스-실행-후-cdc-연결)도 수행해야 합니다.

| 로컬 포트 | 대상 |
| --- | --- |
| `5173` | 프론트엔드 |
| `18081` ~ `18085` | 인증·공연·대기열·티켓팅·결제 순서 |
| `18086` ~ `18088` | 장애 탐지·분석·운영 API 순서 |
| `5433`, `6379`, `9092`, `8083` | PostgreSQL·Redis·Kafka·Kafka Connect |

SMTP, Toss 테스트 키, OpenAI 키 등 외부 연동 설정과 성공 기준은 인프라 문서에서 확인합니다. 컨테이너 기동, 결제 승인, 예약 확정, LLM 분석은 각각 검증해야 합니다.

## 기술 스택

### Language

![Java](https://img.shields.io/badge/Java_21-ED8B00?style=for-the-badge&logo=openjdk&logoColor=white)
![TypeScript](https://img.shields.io/badge/TypeScript-3178C6?style=for-the-badge&logo=typescript&logoColor=white)
![SQL](https://img.shields.io/badge/SQL-336791?style=for-the-badge&logo=postgresql&logoColor=white)
![JavaScript](https://img.shields.io/badge/JavaScript-F7DF1E?style=for-the-badge&logo=javascript&logoColor=black)

### Frontend

![Vue.js](https://img.shields.io/badge/Vue_3-4FC08D?style=for-the-badge&logo=vuedotjs&logoColor=white)
![Vite](https://img.shields.io/badge/Vite_5-646CFF?style=for-the-badge&logo=vite&logoColor=white)
![Vue Router](https://img.shields.io/badge/Vue_Router-42B883?style=for-the-badge&logo=vuedotjs&logoColor=white)
![Tailwind CSS](https://img.shields.io/badge/Tailwind_CSS_3-06B6D4?style=for-the-badge&logo=tailwindcss&logoColor=white)
![Toss Payments](https://img.shields.io/badge/Toss_Payments_SDK-0064FF?style=for-the-badge&logoColor=white)

### Backend

![Spring Boot](https://img.shields.io/badge/Spring_Boot_3.4.2-6DB33F?style=for-the-badge&logo=springboot&logoColor=white)
![Spring Data JPA](https://img.shields.io/badge/Spring_Data_JPA-6DB33F?style=for-the-badge&logo=spring&logoColor=white)
![Spring Security](https://img.shields.io/badge/Spring_Security-6DB33F?style=for-the-badge&logo=springsecurity&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-4169E1?style=for-the-badge&logo=postgresql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-DC382D?style=for-the-badge&logo=redis&logoColor=white)
![Apache Kafka](https://img.shields.io/badge/Apache_Kafka-231F20?style=for-the-badge&logo=apachekafka&logoColor=white)
![Debezium](https://img.shields.io/badge/Debezium-1A1F71?style=for-the-badge&logoColor=white)

### Infra / DevOps

![Docker](https://img.shields.io/badge/Docker-2496ED?style=for-the-badge&logo=docker&logoColor=white)
![Docker Compose](https://img.shields.io/badge/Docker_Compose-2496ED?style=for-the-badge&logo=docker&logoColor=white)
![Jenkins](https://img.shields.io/badge/Jenkins-D24939?style=for-the-badge&logo=jenkins&logoColor=white)
![Kubernetes](https://img.shields.io/badge/Kubernetes-326CE5?style=for-the-badge&logo=kubernetes&logoColor=white)
![Amazon EKS](https://img.shields.io/badge/Amazon%20EKS-FF9900?style=for-the-badge&logo=amazoneks&logoColor=white)
![Amazon ECR](https://img.shields.io/badge/Amazon_ECR-FF9900?style=for-the-badge&logo=amazonaws&logoColor=white)
![Prometheus](https://img.shields.io/badge/Prometheus-E6522C?style=for-the-badge&logo=prometheus&logoColor=white)
![Grafana](https://img.shields.io/badge/Grafana-F46800?style=for-the-badge&logo=grafana&logoColor=white)
![KEDA](https://img.shields.io/badge/KEDA-326CE5?style=for-the-badge&logo=keda&logoColor=white)

### AI / Operations

![OpenAI API](https://img.shields.io/badge/OpenAI_API-412991?style=for-the-badge&logo=openai&logoColor=white)
![Incident Analysis](https://img.shields.io/badge/Incident_Analysis_Pipeline-0F172A?style=for-the-badge&logoColor=white)

## 팀

| 이름 | 역할 | GitHub |
| --- | --- | --- |
| 서지윤 | User, Concert 서비스 구현, k8s 구현, CI/CD 파이프라인 구축 | [Github](https://github.com/jyo0ny) |
| 양예원 | 결제 서비스 구현, AI 기반 서비스 구현 | [Github](https://github.com/YangYangYewon) |
| 박지현 | 팬 우선 입장, 대기열 서비스 구현, k8s 구현, Observability | [Github](https://github.com/pjhyun0225) |
| 장재훈 | 티켓팅 서비스 구현, Outbox 패턴 도입, CDC 구축 | [Github](https://github.com/l-wanderer01) |

## 개발 참여와 문서 안내

Java 모듈은 루트 [settings.gradle](./settings.gradle)과 [build.gradle](./build.gradle)에서 관리합니다. IDE 실행과 Kafka 주소·환경변수 주입 방법은 [인프라 문서](./infra/README.md#ide로-실행할-경우)에 있습니다.

브랜치는 `main`, `dev`, 개인 기능 브랜치를 사용하며 개인 개발 브랜치 이름은 `dev-{name}` 형식입니다. 팀의 PR 병합 절차는 팀원 1명의 승인을 기준으로 합니다.

- 담당 기능을 수정할 때: 각 서비스 README의 책임·흐름·정책·코드 진입점·검증 방법을 먼저 확인합니다.
- 실행 환경을 준비할 때: [인프라 실행 안내](./infra/README.md), [DB 초기화 안내](./infra/postgres/README.md)를 확인합니다.
- 좌석 경합·만료를 검증할 때: [테스트 설계와 실행 순서](./test-docs/seat-hold/README.md)를 확인합니다. 문서에 케이스가 있다는 사실과 실행 통과 여부는 구분합니다.
- 설계 보조 자료를 볼 때: [MSA 자료 안내](./msa-docs/README.md)를 확인합니다.

README에는 현재 책임과 동작, 실행·검증 방법 및 상세 문서의 위치를 기록합니다. 향후 구현 작업과 완료 조건은 이슈에서, 테스트 결과와 증거는 테스트 결과 문서에서 관리합니다.
