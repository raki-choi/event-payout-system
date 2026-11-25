# Event Payout System — 새 ChatGPT / Codex 세션 인수인계

> 갱신일: 2026-11-22 (KST). 이 문서는 **인수인계 시점의 상태 기록**이며, 모든 로컬 DB나 빌드가 검증되었다는 주장이 아닙니다. 변경을 구현하기 전에 GitHub 현재 브랜치, 마이그레이션 및 실제 테스트 실행 내역을 확인하세요.

## 기준 자료와 접근 경로

- GitHub 저장소: `raki-choi/event-payout-system`(비공개). 소스코드와 커밋된 Flyway SQL이 **실제 구현 상태**의 기준입니다.
- 저장소 가이드: `ARCHITECTURE.md`(금융 설계), `DATABASE.md`(스키마), `AGENTS.md`(Codex 구현·리뷰 규칙), `HANDOFF.md`(현재 개발 단계).
- 비공개 Notion 설계 기록 **Event Payout System — A안 아키텍처·원장·트랜잭션 설계 기준서 v1.0**에는 설계 결정과 근거가 있습니다. 권한이 있을 때 연결된 Notion 워크스페이스에서 이 제목을 검색하세요. 직접 확인하지 못한 내용을 추측하지 마세요.
- GitHub PR #1: V6 지급 마스터와 V7 지급이력 원장. 2026-11-22에 main으로 병합되었습니다.
- GitHub PR #2: 자동 재시도 서비스와 테스트를 제거했습니다. 2026-11-22에 main으로 병합되었습니다. 이 인수인계 시점의 main 커밋: `5b11dca8145114d1b3764e338a09fd48af08106b`. 새 작업 전에는 현재 커밋을 확인하세요.

## 이미 구현된 사항

- Java 21, Spring Boot 4.1.2, Gradle, Spring Data JPA, 로컬 Docker MySQL 8.4(호스트 포트 `3307`), Flyway V1–V7, JUnit 테스트.
- V1 CUSTOMERS, V2 ACCOUNTS, V3 ACCOUNT_ENTRIES, V4 EVENT_MAIN, V5 EVENT_PRODUCTS, V6 EVENTS_PAYOUTS, V7 EVENTS_PAYOUTS_HISTORY.
- 각 원장에 대응하는 JPA Entity, Repository와 기존 단위·통합 테스트 파일.
- `DepositTransferService.transfer(TransferCommand)`는 계좌번호 오름차순으로 잠금한 뒤 두 계좌 잔액을 변경하고 DEBIT/CREDIT 거래이력 2건을 INSERT하여 원자적으로 계좌이체를 수행합니다. `@Transactional(isolation = READ_COMMITTED)`를 사용합니다.
- PR #2 이후 `DepositTransferRetryService`와 `DepositTransferRetryServiceTest`는 **존재하지 않습니다**. 이를 복원하거나 다른 자동 재시도 래퍼로 대체하지 마세요.
- 사용자는 이전에 원장 테스트 성공을 보고했지만, CI 또는 최신 전체 테스트의 PASS는 **독립적으로 확인되지 않았습니다**.

## 승인된 금융거래 정책 (2026-11-22)

- **금융거래 1회 실행:** MySQL 데드락이 확인되어도 TX2, 내부 이체 또는 동일 UUID를 **자동 재시도하지 않습니다**.
- **최초 TX1(Step 7-1):** 지급 마스터 PROCESSING ROW와 INSERT 전용 PROCESSING 이력 ROW를 독립적으로 COMMIT합니다. `(customer_no,event_product_id,payout_period_key)`의 DB UNIQUE가 중복 업무 선점의 최종 판단 기준입니다. **TX1 COMMIT 응답이 유실되면** 다른 작업 전에 동일 업무키로 기존 마스터/UUID/최초 이력을 조회합니다. 중복 선점이나 자동 TX2 실행은 금지합니다.
- **TX2(Step 7-2):** 별도 물리적 트랜잭션에서 지급 마스터를 잠그고 PROCESSING/UUID를 확인합니다. 기존 계좌이체를 **동일한 DB 트랜잭션 내**에서 호출합니다. 두 계좌 잔액 변경, DEBIT/CREDIT 거래이력, COMPLETED 마스터 및 완료이력을 한 번에 COMMIT합니다. 정상 커밋은 COMPLETED 결과를 반환합니다. 오류는 ROLLED_BACK 또는 OUTCOME_UNKNOWN으로 구분합니다.
- **TX3(Step 7-3):** *TX2 전체 ROLLBACK과 미지급이 확정된 경우에만* 독립 트랜잭션에서 마스터를 잠그고 현재 UUID·상태·최신 이력·계좌 원장을 확인한 뒤 FAILED와 실패 이력을 함께 커밋합니다. 호출자에게 TX2 원인과 별도의 TX3 기록 결과를 전달합니다.
- **COMMIT 결과가 불명확한 경우:** 연결 단절이나 응답 유실을 실패의 증거로 취급하지 않습니다. 즉시 FAILED로 확정하거나 재지급하지 마세요. UUID 및 계좌 거래이력, 날짜·계좌·금액을 대사하고, 결론을 낼 수 없으면 REVIEW_REQUIRED로 관리합니다.
- **고객의 별도 재요청(Step 7-4):** 내부 `requestRetry(customerNo, payoutId, failedUuid)`가 마스터 잠금 아래 기존 시도의 확정 FAILED와 미지급을 확인합니다. 같은 마스터를 새 UUID와 증가한 `attempt_no`의 PROCESSING으로 전환하고 기존 지급 조건과 이력을 보존합니다. 선점 커밋이 불명확하면 조회만 수행하고 TX2를 시작하지 않습니다.
- 정책의 배경: 개발자가 실제로 운영했던 은행 수신 업무 정책을 재현합니다. 자동 재시도 제거는 **의도적인 업무 처리 원칙**이며, 장애 복구·대사 제거를 뜻하지 않습니다.
- 공통 이벤트 지급계좌에는 알려진 Hot Row 경합이 있습니다. 승인되지 않은 Redis/Kafka 또는 배치 정산 구조로 재설계하지 않습니다.

## 알려진 위험 및 유의사항 — 구현 승인과는 별개

1. 실제 V2 `accounts` DDL에는 이전 설계 요약에 언급된 `CHECK(balance >= 0)`가 **없습니다**. 적용된 V2를 수정하지 마세요. 신규 마이그레이션은 별도 승인이 필요합니다.
2. V4 이벤트 일시 CHECK는 `start <= end`를 허용합니다. 이 정책을 임의로 바꾸지 마세요.
3. 개발 중 Flyway V6 체크섬 불일치가 발생했으며 원본 SQL을 복원하여 해결했습니다. **적용된 V1–V7을 수정하거나 repair/clean을 실행하지 마세요.**
4. `events_payouts_history.tran_seq`는 운영 조회를 위한 UUID별 상태 이벤트 순번이며, 계좌·업무일자별 `account_entries.tran_seq`와 구분합니다. 첫 PROCESSING은 순번 1에 기록하고 이후에는 최신 순번 + 1을 사용합니다. 과거 순번이 엄격히 증가하면 중간 누락을 허용하며 기존 이력을 보존합니다. 재거래와 Step 8에서는 UUID·ATTEMPT_NO·상태 전이·계좌원장을 계속 검증합니다.
5. Hibernate `@Immutable`은 직접 SQL UPDATE까지 금지하는 DB 제약조건이 아닙니다.
6. MySQL 1213 데드락과 1205 잠금 대기 초과는 다릅니다. TX3 수행 전에 실패한 SQL 문만이 아니라 **TX2 전체 트랜잭션이 실제로 ROLLBACK되었는지** 확인하세요.
7. Spring 프록시 경계, `REQUIRED` 전파속성 및 자기 호출(self-invocation)은 통합 테스트로 검증해야 합니다. 내부 트랜잭션이 이체를 지급완료 처리와 별도로 COMMIT하면 TX2 원자성이 깨집니다.
8. Mock 예외 단위 테스트는 호출 횟수를 증명할 수 있어도 실제 ROLLBACK, COMMIT 불확실성 처리 또는 TX3의 정확한 동작까지 증명하지는 않습니다.
9. 금융거래 상태 전이는 `ARCHITECTURE.md`에 정의되어 있습니다. COMPLETED는 최종 상태이고, 고객의 FAILED 재거래에는 미지급 확인·새 UUID·증가한 `attempt_no`가 필요합니다. REVIEW_REQUIRED에서 고객 자동 재지급은 금지합니다.
10. **일일 캐시 TX1:** ACTIVE 고객과 본인 ACTIVE 계좌를 확인하고, 지정 DAILY 상품의 상한 내 균등 추첨으로 금액을 확정합니다. KST [00:00:00, 23:56:00)에 접수하며, 최초 KST 업무일과 양쪽 계좌·금액을 보존합니다. 운영 전에 `EVENT_PAYOUT_DAILY_PRODUCT_ID`와 EVENT_MAIN의 UTC 유효기간 값을 확인하세요. 이 단계의 진입점은 인증된 고객번호를 넘기는 내부 서비스입니다.

## 다음 개발 단계 — Step 8

1. Git 브랜치, Flyway 검증, 로컬 MySQL 연결 여부, 기존 전체 테스트 결과를 확인합니다.
2. Step 7-4 검토 후, 결과 불명확 건의 대사 경로를 별도 승인받아 구현합니다. 지급 ID와 해당 시도의 UUID·시도번호, 직전 커밋 이력 및 계좌원장을 동일 마스터 잠금 아래 확인하세요. 선점·TX2·TX3 결과가 불명확하더라도 자동 재이체나 재기록은 하지 않습니다.
3. 개발자와 ChatGPT가 계획을 검토하고, 스키마·정책·상태 변경에는 승인을 받습니다.
4. 검토하기 쉬운 작은 PR 단위로 TX1 선점 영속화 → TX2 원자적 이체/완료 → TX3 확정 실패 → Step 8 대사 → 동시성·장애 회귀 테스트 순서로 구현합니다.
5. 실제 테스트 실행 출력과 건수, Git Diff 위험 분석, Codex와 개발자의 의사결정 이력, 미해결 예외사항을 기록합니다. 개발자 검토 이후에만 병합합니다.

### Step 7·8 추가 검증 — 그룹별 채번 (2026-11-24 승인)

- `ARCHITECTURE.md`의 2.1절과 `AGENTS.md`의 그룹별 채번 규칙을 참조한다. 기존 수신 이체는 계좌 잠금 후 MAX + 1을 사용한다. 지급 시도번호 및 UUID별 상태순번은 지급 마스터 잠금 후 최신 상태·UUID·채번값을 확인해야 한다. 최초 지급은 업무 UNIQUE 선점과 최초 이력을 함께 기록한다.
- Step 7: FAILED 마스터 동시 재요청 시 하나의 새 시도만 선점하고 같은 ATTEMPT_NO가 여러 UUID에 부여되지 않는지 검증한다. TX2/TX3 경합 시 UUID별 TRAN_SEQ 중복과 잘못된 상태 전이 및 이전 시도의 지연 처리를 방지한다.
- Step 7: TX2 외부 물리 트랜잭션의 READ_COMMITTED 및 잠금 후 최신 MAX 조회를 검증하고, 기존 수신 동시 이체 테스트 `concurrentTransfersKeepBalanceAndSequence()`를 회귀 실행한다.
- Step 8: TX2와 대사 경합 시 잘못된 실패 확정 및 중복 이력·새 시도 오염이 발생하지 않는지 검증한다. 대사 재이체 금지 정책을 유지한다.
- 실제 MySQL 독립 트랜잭션의 동시 실행 결과를 기록한다. 이번 변경은 문서 보완이며 Java/Flyway/테스트 코드 변경이나 테스트 통과를 의미하지 않는다. 그룹별 채번의 확정 규칙은 유지한다.

## 새로운 ChatGPT 세션에서 사용할 권장 프롬프트

> 금융권 백엔드 포트폴리오 `raki-choi/event-payout-system` 작업을 이어가겠습니다. 연결된 GitHub를 사용하여 최신 `main`을 확인하고 루트의 `AGENTS.md`, `ARCHITECTURE.md`, `DATABASE.md`, `HANDOFF.md`와 실제 V1–V7 SQL, `DepositTransferService`, 지급 Entity/Repository, 테스트 코드를 읽으세요. 연결된 비공개 Notion에서 “Event Payout System — A안 아키텍처·원장·트랜잭션 설계 기준서 v1.0”을 검색하여 설계 근거를 확인하세요. PR #2에서 자동 재시도를 명시적으로 제거했으므로 재구현하지 마세요. 먼저 **Plan-only**로 Step 7 TX1/TX2/TX3 설계안을 작성하고 코드는 수정하지 마세요. TX1 독립 COMMIT, TX2 단일 원자적 트랜잭션, 확정 ROLLBACK에 한정한 TX3, COMMIT 결과 불명확 시 대사를 유지하세요. 문서와 코드의 차이 및 구체적인 통합 테스트 매트릭스를 제시하세요.

## Codex에 사용할 권장 Plan-only 프롬프트

> 저장소 루트의 `AGENTS.md`, `ARCHITECTURE.md`, `DATABASE.md`, `HANDOFF.md`와 현재 Git 브랜치/소스/테스트를 읽으세요. 파일을 변경하지 마세요. 기존 `DepositTransferService`를 하나의 물리적 TX2 트랜잭션 안에서 재사용하는 최소 변경 TX1/TX2/TX3 지급 구조를 설계하세요. **데드락 자동 재시도는 없습니다.** 확정 ROLLBACK과 불명확한 COMMIT을 구분하고, 중복 지급을 방지하며, DB UNIQUE 업무 멱등키와 INSERT 전용 이력을 보존하세요. TX1 COMMIT 응답 유실 및 잘못된 지급금액/계좌/기간 입력을 포함하여 오류 상황별 MySQL 통합 테스트 전체 목록을 제시하세요. 트랜잭션 프록시/전파속성의 함정과 개발자 승인이 필요한 선택사항을 설명하세요. Flyway V1–V7을 수정하지 마세요. 가정, 검증 근거 및 미확정 사항을 보고하세요.
