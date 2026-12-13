# Event Payout System

## 01. Overview

이벤트 당첨금을 고객 계좌에 지급하는 금융 백엔드 시스템이다.

중복 지급 방지, 금융거래 원자성, 동시거래 제어 및 거래 결과 불명확 상황에서의 원장 기반 대사를 중심으로 설계하였다.

## 02. Requirements

| 구분 | 업무 요구사항 |
|---|---|
| 지급 조건 | 고객별 이벤트 상품의 지급 기간 내 1회 지급 |
| 접수 시간 | KST 00:00 이상 23:56 미만 |
| 지급 금액 | 1원부터 상품별 최대 지급금액까지 균등 추첨 |
| 중복 지급 | 동일 업무 식별키의 중복 지급 방지 |
| 거래 정합성 | 출금·입금·금융 원장·지급 상태의 원자적 처리 |
| 장애 처리 | 거래 결과 불명확 시 원장 기반 대사 |
| 재거래 | 미지급 확인 이후 명시적 재요청 허용 및 최초 지급금액 유지 |

## 03. Tech Stack

| 구분 | 기술 |
|---|---|
| Language | Java 21 |
| Framework | Spring Boot 4.1.2 |
| Data Access | Spring Data JPA, JDBC |
| Database | MySQL 8.4.13.1 |
| Migration | Flyway |
| Build | Gradle 9.8.2 |
| Test | JUnit, AssertJ |
| Environment | Docker Compose |

## 04. Architecture

![Event Payout System Architecture](docs/images/event-payout-architecture.png)

| 구분 | 주요 역할 |
|---|---|
| TX1 | 지급 선점 및 처리중 상태 기록 |
| TX2 | 출금·입금·금융 원장·지급 완료 처리 |
| TX3 | 롤백 및 미지급 확인 이후 실패 기록 |
| TX4 | 원장 기반 거래 대사 및 후속 처리 |

## 05. Database Design

```mermaid
erDiagram
    customers ||--o{ accounts : "소유"
    accounts ||--o{ account_entries : "입출금"
    accounts ||--o{ event_main : "지급계좌"
    event_main ||--o{ event_products : "상품"
    event_products ||--o{ events_payouts : "지급조건"
    customers ||--o{ events_payouts : "지급대상"
    accounts ||--o{ events_payouts : "출금·수취계좌"
    events_payouts ||--o{ events_payouts_history : "시도이력"
```

| 테이블 | 역할 |
|---|---|
| CUSTOMERS | 고객 정보 |
| ACCOUNTS | 계좌 정보 및 잔액 |
| ACCOUNT_ENTRIES | 입출금 거래 원장 |
| EVENT_MAIN | 이벤트 정보 |
| EVENT_PRODUCTS | 이벤트 상품 및 지급 조건 |
| EVENTS_PAYOUTS | 지급 마스터 |
| EVENTS_PAYOUTS_HISTORY | 지급 상태 및 거래 시도 이력 |

## 06. Design Decisions

| 기술적 과제 | 적용 방식 |
|---|---|
| 중복 지급 방지 | 복합 업무 식별키 및 UNIQUE 제약 |
| 금융거래 원자성 | 독립 트랜잭션 경계 및 TX2 원자적 처리 |
| 동시거래 제어 | 비관적 잠금 및 계좌번호순 잠금 |
| 갱신 유실 방지 | JPA @Version 기반 버전 검증 |
| 금융 원장 정합성 | 거래 UUID 및 거래 유형별 UNIQUE 제약 |
| 거래 결과 불명확 | UUID 및 금융 원장 기반 거래 대사 |
| 안전한 재거래 | 미지급 확인 이후 명시적 재요청 허용 |

## 07. Test & Verification

**전체 회귀 검증: 283/283 PASS**

| 검증 영역 | 주요 검증 내용 | 건수 |
|---|---|---:|
| TX1 지급 선점 | 업무키 경합 및 중복 지급 방지 | 33 |
| TX2 본거래 | 금융거래 원자성 | 20 |
| TX3 실패 처리 | 롤백 및 실패 상태 기록 | 24 |
| TX4 거래 대사 | 거래 결과 판별 및 후속 처리 | 83 |
| 명시적 재거래 | 재요청 조건 및 거래 시도 관리 | 41 |
| 일반 이체 | 동시성 및 원장 정합성 | 21 |
| 모델·Repository·기본 구동 | 데이터 모델 및 영속성 검증 | 44 |
| 환경 안전성 | 테스트 환경 격리 및 보호 | 16 |
| 물리 DB 접속 안전성 | 잘못된 MySQL 인스턴스 접속 차단 및 데이터 보존 | 1 |

- 검증 기준: 2026-12-13, PR #21 검증 형상 및 동일 Tree의 병합 형상
- 단일 MySQL 기반 실행 대상: 282건
- 물리 DB 접속 안전성 시험: 별도 대조 MySQL 인스턴스 및 초기 데이터 구성 필요

상세 테스트 실행 방법은 [TESTING.md](TESTING.md)를 참조한다.

## 08. Getting Started

Java 21 및 Docker Compose 환경이 필요하다.

`.env.example`을 참고하여 로컬 개발용 DB 계정 및 환경변수를 설정한다. 자세한 내용은 [로컬 개발 DB 설정](DATABASE.md#local-development-setup)을 참조한다.

```bash
docker compose --env-file .env up -d --wait
bash gradlew bootRun --args='--server.address=127.0.0.1'
```

- Health Check: `GET http://127.0.0.1:8080/api/v1/health`
- 지급·재거래·대사 기능은 내부 서비스 메서드로 제공한다.
- 테스트 환경 구성 및 실행 방법은 [TESTING.md](TESTING.md)를 참조한다.

## 09. Limitations & Trade-offs

- 공통 지급계좌의 잠금 경합에 따른 거래 직렬화
- 고객 요청 기반 거래 대사

## 10. Documentation

| 문서 | 주요 내용 |
|---|---|
| [ARCHITECTURE.md](ARCHITECTURE.md) | 시스템 아키텍처 및 트랜잭션 설계 |
| [DATABASE.md](DATABASE.md) | 데이터 모델 및 원장 설계 |
| [TESTING.md](TESTING.md) | 테스트 환경 구성 및 실행 절차 |
| [HANDOFF.md](HANDOFF.md) | 개발 및 검수 이력 |
| [Portfolio](http://pollen-toothpaste-183.notion.site/Portfolio-FULL-43307f4213598107801cf3274a1bdcff) | 상세 기술 설계 및 검증 사례 |
