# Event Payout System — 새 ChatGPT / Codex 세션 인수인계

> 갱신일: 2026-11-26 (KST). 이 문서는 **인수인계 시점의 상태 기록**이며, 모든 로컬 DB나 빌드가 검증되었다는 주장이 아닙니다. 변경을 구현하기 전에 GitHub 현재 브랜치, 마이그레이션 및 실제 테스트 실행 내역을 확인하세요.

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
- Step 8-1 작업의 기준은 PR #9 병합 커밋 `de75145b84633f50d5c409945a0977bbca213f68`입니다. 작업 브랜치는 `step-8-1-reconciliation`입니다.
- Step 8-2의 기준은 Step 8-1을 병합한 GitHub `main` 커밋 `9468e607ebd4770256218c23565fc78fb4e7c1d7`입니다. 구현 브랜치는 `step-8-2-customer-reconciliation`입니다.

## 1단계 격리 MySQL에서 통합 테스트 실행

개발 환경은 `127.0.0.1:3307`, 검수 전용 환경은 `127.0.0.1:3308`을 사용한다. 단계별 실행은 [README의 격리 통합 테스트](README.md#격리-통합-테스트)와 [Phase 6-5 실행](#phase-6-5-증거-보존형-시험-실행)을 따른다. Java 21, Python 3.11 이상, 고정 MySQL 8.4.13.1 이미지 및 검수 전용 자격·표식이 필요하다.

과거 2026-11-28 Linux amd64 검증에서는 빈 테스트 환경에 Flyway V1~V7이 적용됐다. 8.4.13.0 테스트 볼륨을 8.4.13.1로 기동한 뒤 완료 지급, 양쪽 잔액, 원장, 지급 이력 및 Flyway 이력이 동일했고 해당 형상의 244건과 신규 8건이 통과했다.

## Phase 2 계좌 버전 보호

V8의 `accounts.version`을 Hibernate가 관리한다. 일반 이체와 지급 TX2에서 기존 계좌번호 정렬 잠금에 더해 오래된 관리 객체의 변경을 롤백한다. 이체 서비스는 호출자의 물리 트랜잭션에 참여하며 버전 충돌 후 자동 재이체하지 않는다.

계좌 갱신 규칙과 개발 DB 전환 시 쓰기 중단 조건은 [DATABASE.md](DATABASE.md#계좌-버전과-쓰기-규칙)에 있다. 버전 충돌은 수신 이체 통합 테스트에서 독립 JDBC로 검증한다. 지급 통합 테스트는 실제 완료 이력 INSERT 오류와 TX2 COMMIT 성공 응답 유실 이후 TX4의 대사를 검증한다.

## Phase 3 금융거래 UUID

V9의 복합 UNIQUE는 일반 이체와 지급 TX2가 공유하는 계좌원장에 적용한다. 적용 전 진단과 쓰기 중단 절차는 [DATABASE.md](DATABASE.md#계좌원장-uuid와-v9-적용)를 참조한다. 동일 UUID 경쟁과 롤백은 일반 이체 통합 테스트에서 확인하고, 지급 TX2가 일반 이체에 패한 경우에는 TX3 실패 확정 거부와 TX4 검토 격리를 확인한다.

## Phase 4 TX2·TX3 TCP 장애 회귀

`PayoutReconciliationIntegrationTest`는 격리 MySQL의 실제 연결에 COMMIT 전달 전 단절과 COMMIT 성공 응답 유실을 각각 주입한다. 독립 JDBC로 지급 상태, 이력, 원장, 잔액·버전을 확인한 뒤 TX4를 한 번 호출해 대사 결과를 검증한다. TX3 시험은 완료 이력 flush 이후 예외로 TX2를 롤백시키고, TX3 단계에서 실제 TCP 장애를 주입한다.

## Phase 5 README와 테스트 환경 복구

[README.md](README.md)의 격리 환경 명령으로 Linux amd64의 새 체크아웃에서 빈 테스트 DB에 V1–V9를 적용했습니다. 전체 271건과 UUID·TCP 대표 시험 6건이 통과했습니다. 대표 시험은 전체 회귀에서 다시 실행한 사례입니다. 루트 `df`는 빌드와 문서에서 참조가 없는 과거 diff 사본으로 정리했습니다.

같은 셸에서 Compose 프로젝트를 전환하면 셸에 export한 값이 `--env-file`의 값보다 우선합니다. 기존 테스트 볼륨을 이어 쓸 때는 그 볼륨의 원래 자격정보와 인스턴스 표식을 사용하고, 다른 프로젝트의 자격정보가 셸에 남아 있으면 해제한 뒤 재기동합니다. 이번 복구에서는 원래 테스트 볼륨, 서버 UUID, 적용 이력과 합성 지급 스냅샷을 대조했습니다.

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

## Step 8-1 및 Step 8-2 구현

- 고객 요청 기반 TX4는 내부 `PayoutReconciliationService`에 구현했습니다. `REQUIRES_NEW / READ_COMMITTED / timeout=60`에서 지급 ID 기준 `FOR UPDATE NOWAIT`에 성공한 뒤 소유권·UUID, 현재 시도의 600초 경계, 전체 이력과 모든 시도의 계좌원장을 대조합니다.
- 전체 이력 정상·계좌원장 없음이 확인된 만료 시도는 FAILED로 전환하며, 같은 UUID와 ATTEMPT_NO에 `PAYOUT_PROCESSING_EXPIRED`를 추가합니다. 실행 권한은 동일 마스터 잠금과 상태 검증으로 차단합니다. 이상거래는 안전한 이력 추가가 가능한 경우 `PAYOUT_LEDGER_INCONSISTENT`로 격리합니다.
- 최초 NOWAIT 조회의 JDBC 3572가 정상 롤백된 뒤 `PAYOUT_BUSY`를 반환합니다. 이후 조회 오류, 다른 잠금 오류, 롤백·커밋 장애는 `OUTCOME_UNKNOWN`입니다. 별도의 대사 요청으로 커밋된 FAILED 상태와 원장 부재를 다시 검증할 수 있습니다.
- `requestCheckIn`은 현재 시도의 UTC 시작시각과 서버 접수시각을 비교합니다. 기존 PROCESSING은 600초 미만이면 조회 스냅샷을 반환하고, 600초 이상과 기존 COMPLETED·FAILED는 TX4로 확인합니다. 기존 REVIEW_REQUIRED와 이번 TX1의 불명확한 커밋 복구 응답은 TX4를 추가 호출하지 않습니다.
- `PayoutClaimResult.reconciliation()`은 TX4 판정과 근거를 별도로 제공합니다. `requestRetry`는 별도의 고객 요청이며, 잠금 아래 같은 UUID, 기존 시도 전체의 미지급 및 타 마스터·이력과의 UUID 중복을 확인합니다. 동일 FAILED UUID로 새 시도를 한 번만 선점하며 요청 횟수 카운터는 두지 않습니다.
- 당일 기존 건은 접수 마감 뒤에도 확인할 수 있습니다. 과거 지급은 내부 `recheckPayout`에 기존 지급 ID와 대상 UUID를 지정합니다. 고객이 다시 요청하지 않은 미완료 거래는 요청 기반 대사의 탐지 대상에 들어오지 않습니다.

### Step 8-1 NOWAIT 적용 전 기준 결과 (2026-11-26 KST)

- MySQL 8.4.13에서 서버·JDBC 세션을 UTC(`+00:00`)로 확인했습니다. `test --rerun bootJar`로 기존 168건과 신규 41건, 전체 209건이 통과했고 실패·건너뜀은 0건입니다. `bootJar` 생성 및 Flyway V1–V7 적용을 확인했습니다.
- 독립 커넥션의 `performance_schema.data_lock_waits`와 `data_locks`로 실제 지급 마스터 경합을 관측했습니다. TX2 선행 커밋·롤백, TX4 선행 만료 확정 뒤 지연 TX2·TX3 차단, 동시 TX4, 재선점 UUID 변경, MySQL 1205 및 이력 INSERT 실패 시 전체 롤백을 확인했습니다.
- 실제 TCP에서 COMMIT 요청 전달 전 단절은 PROCESSING을 보존했고, 서버 성공 응답 유실은 FAILED와 이력을 보존했습니다. 응답을 보류하고 시험 커넥션에 1초 읽기 제한을 적용한 경우에도 MySQL은 FAILED를 커밋했습니다. 세 호출은 `OUTCOME_UNKNOWN`을 반환했고 후속 이체·재시도를 실행하지 않았습니다.
- 지급 메서드별 60초 설정과 물리 TX4의 JDBC 트랜잭션 기한, 커넥션 풀의 30,000ms 대기, Connector/J의 180,000ms 읽기 제한을 확인했습니다. 운영 설정인 60초·180초를 모두 소진하는 장시간 장애 시험은 실행하지 않았습니다.


### Step 8-1 NOWAIT 보완 검증 (2026-11-26 KST)

- MySQL 8.4.13, 서버·JDBC 세션 UTC(`+00:00`)에서 `test --rerun bootJar`를 실행했습니다. 기존 기준 209건에서 실행 사례 11건 추가, 10건 수정, 0건 삭제로 전체 220건이 통과했고 실패·건너뜀은 0건입니다. 수정 사례는 TX4·TX2·재선점 경합, 1205 발생 위치, 롤백 후 재요청, TCP 및 timeout 검증의 TX4 조회 경계입니다.
- `performance_schema`에서 `select * from events_payouts where payout_id = 751 for update nowait`, 3572(`ER_LOCK_NOWAIT`), HY000 및 후속 ROLLBACK 성공을 확인했습니다. 메시지는 “Statement aborted because lock(s) could not be acquired immediately and NOWAIT is set.”이었습니다. 예외는 JDBC `SQLException`에서 Hibernate `LockAcquisitionException`, Spring `CannotAcquireLockException`으로 전달됐습니다.
- 선행 TX4가 잠금을 유지하는 동안 동일 지급의 9건이 모두 `PAYOUT_BUSY`로 종료됐습니다. 독립 지급 ID, TX2·TX3·재선점 선행 잠금, TX4 선행 종료 후 지연 TX2·TX3 차단, 이전 UUID 격리 및 커밋·롤백 후 재요청을 검증했습니다. 관측된 경합에서는 마스터·HISTORY·계좌원장·잔액을 보존했습니다.
- 정상 롤백 후 Hikari 활성 커넥션 수가 호출 전 값으로 복귀했고 후속 SQL이 성공했습니다. 실제 ROLLBACK 전송 중 단절은 3572에 이어 08007이 발생해 `OUTCOME_UNKNOWN`으로 반환됐습니다. 실제 1205·1213, 후속 조회의 3572, 조회 실패 및 기존 TCP COMMIT 세 시나리오도 판정 불가로 검증했습니다.
- NOWAIT는 대상 행 잠금 대기를 다룹니다. 운영 부하, 커넥션 풀 포화, 메타데이터 잠금 상황의 종단 응답시간은 이번 시험 범위에 포함되지 않았습니다.

### Step 8-2 고객 경로 검증 (2026-11-26 KST)

- MySQL 8.4.13에서 Java 컴파일 및 Gradle 전체 회귀 244건을 통과했습니다. 기존 기준 220건 대비 24건을 추가했고 실패와 건너뜀은 각각 0건입니다.
- 같은 지급의 고객 요청 10건에서 선행 TX4를 잠근 상태로 후속 9건의 `PAYOUT_BUSY` 반환을 확인했습니다. 실제 NOWAIT SQL과 MySQL 3572를 `performance_schema`에서 확인했고, 선행 요청은 같은 UUID의 FAILED 이력을 한 건만 커밋했습니다. 별도 지급 ID는 진행됐고, 동일 FAILED UUID의 명시적 재거래 경합에서는 새 시도를 한 건만 선점했습니다.
- 고객 경로의 TX1·TX4 COMMIT 요청 전달 전과 서버 성공 응답 유실을 실제 TCP에서 재현했습니다. 별도 DB 연결에서 각 커밋 결과와 계좌원장을 확인했고, 해당 요청에서 자동 재선점·재대사·이체가 실행되지 않았습니다.

### Step 7·8 추가 검증 — 그룹별 채번 (2026-11-24 승인)

- `ARCHITECTURE.md`의 2.1절과 `AGENTS.md`의 그룹별 채번 규칙을 참조한다. 기존 수신 이체는 계좌 잠금 후 MAX + 1을 사용한다. 지급 시도번호 및 UUID별 상태순번은 지급 마스터 잠금 후 최신 상태·UUID·채번값을 확인해야 한다. 최초 지급은 업무 UNIQUE 선점과 최초 이력을 함께 기록한다.
- Step 7: FAILED 마스터 동시 재요청 시 하나의 새 시도만 선점하고 같은 ATTEMPT_NO가 여러 UUID에 부여되지 않는지 검증한다. TX2/TX3 경합 시 UUID별 TRAN_SEQ 중복과 잘못된 상태 전이 및 이전 시도의 지연 처리를 방지한다.
- Step 7: TX2 외부 물리 트랜잭션의 READ_COMMITTED 및 잠금 후 최신 MAX 조회를 검증하고, 기존 수신 동시 이체 테스트 `concurrentTransfersKeepBalanceAndSequence()`를 회귀 실행한다.
- Step 8: TX2와 대사 경합 시 잘못된 실패 확정 및 중복 이력·새 시도 오염이 발생하지 않는지 검증한다. 대사 재이체 금지 정책을 유지한다.
- 실제 MySQL 독립 트랜잭션의 동시 실행 결과와 미실행 검증을 기록한다. 그룹별 채번의 확정 규칙은 유지한다.

## 새로운 ChatGPT 세션에서 사용할 권장 프롬프트

> 금융권 백엔드 포트폴리오 `raki-choi/event-payout-system` 작업을 이어가겠습니다. 연결된 GitHub를 사용하여 최신 `main`을 확인하고 루트의 `AGENTS.md`, `ARCHITECTURE.md`, `DATABASE.md`, `HANDOFF.md`와 실제 V1–V7 SQL, `DepositTransferService`, 지급 Entity/Repository, 테스트 코드를 읽으세요. 연결된 비공개 Notion에서 “Event Payout System — A안 아키텍처·원장·트랜잭션 설계 기준서 v1.0”을 검색하여 설계 근거를 확인하세요. PR #2에서 자동 재시도를 명시적으로 제거했으므로 재구현하지 마세요. 이번 요청 범위를 먼저 확인하세요. Step 8-2에서는 기존 TX1·TX2·TX3와 TX4의 트랜잭션 경계를 유지하면서 고객 요청 연계를 검토하세요. 문서와 코드의 차이 및 구체적인 통합 테스트 매트릭스를 제시하세요.

## Codex에 사용할 권장 Plan-only 프롬프트

> 저장소 루트의 `AGENTS.md`, `ARCHITECTURE.md`, `DATABASE.md`, `HANDOFF.md`와 현재 Git 브랜치/소스/테스트를 읽으세요. 파일을 변경하지 마세요. 기존 `DepositTransferService`를 하나의 물리적 TX2 트랜잭션 안에서 재사용하는 최소 변경 TX1/TX2/TX3 지급 구조를 설계하세요. **데드락 자동 재시도는 없습니다.** 확정 ROLLBACK과 불명확한 COMMIT을 구분하고, 중복 지급을 방지하며, DB UNIQUE 업무 멱등키와 INSERT 전용 이력을 보존하세요. TX1 COMMIT 응답 유실 및 잘못된 지급금액/계좌/기간 입력을 포함하여 오류 상황별 MySQL 통합 테스트 전체 목록을 제시하세요. 트랜잭션 프록시/전파속성의 함정과 개발자 승인이 필요한 선택사항을 설명하세요. Flyway V1–V7을 수정하지 마세요. 가정, 검증 근거 및 미확정 사항을 보고하세요.

## Phase 6-1 검증 및 인수인계

이 절은 과거 검수 기록이다. 현재 명령은 Phase 6-5 절을 따른다.

기준 SHA는 `0ca7c5a1b96567ca7551bbf30e15447e26b93b24`, 작업 브랜치는 `fix/fixture-cleanup-integrity`입니다. Fixture 정리는 REPEATABLE READ의 새 트랜잭션에서 지급 마스터와 계좌번호 오름차순 계좌 잠금을 잡고, 잠금 읽기로 원장 쌍 및 지급 UUID 역참조를 확인합니다. 기존 FK에 걸리는 의존 관계도 해당 정리 트랜잭션 전체의 실패로 이어집니다. 범위를 확정할 수 없는 경우에는 진단 메시지와 SQL 예외를 호출자에게 전달합니다.

- `FixtureCleanupIntegrationTest`가 교차 fixture 정리 거부, 정상 소유 원장 정리, 미등록 불완전 원장, 외부 지급 UUID 참조, 실제 이체와 정리의 두 경합 순서를 검증합니다. 시험이 직접 만든 교차 데이터는 소유한 계좌와 UUID를 확인해 한 트랜잭션에서 후처리합니다.
- `PhysicalMysqlProxyIntegrationTest`는 정상 인스턴스와 신규 대조 인스턴스가 같은 테스트 스키마·계정·자격·표식·권한과 다른 서버 UUID를 가진 경우를 검증합니다. 대조군은 V1–V7을 실제 Flyway로 적용하고 합성 계좌 및 입출금 원장을 준비합니다. 두 인스턴스는 각각 새 프로젝트와 새 볼륨을 사용합니다. 기본 3308과 별도 루프백 포트(예시 3318)를 사용합니다.
- 대조군에는 같은 테스트용 자격 파일을 적용하되 Compose 프로젝트 이름을 별도로 지정합니다. Compose 포트 오버라이드의 `mysql-test.ports`에는 `!override ["127.0.0.1:3318:3306"]`을 지정합니다. 검수 산출물의 `SeedProxyControl.java`는 독립 연결로 두 서버 UUID를 확인하고 대조군 초기 데이터를 만듭니다. 운영 runtime classpath와 테스트 자격을 로드한 JDK 21로 실행합니다.
- 두 인스턴스가 준비된 셸에서 `PAYOUT_TEST_CONTROL_PORT=3318 bash gradlew test` 또는 같은 환경 변수와 `--tests '*PhysicalMysqlProxyIntegrationTest'`로 실행합니다. 시험은 정상 TCP 프록시의 UUID, 잘못된 프록시의 연결 예외, Flyway 연결 실패와 양쪽 DB의 테이블·금융 행·스키마 이력 스냅샷을 비교합니다.
- 사용한 대조군은 디스크 제약 때문에 공식 Linux amd64 이미지에서 복사한 동일 MySQL 8.4.13.1 배포 파일을 읽기 전용으로 마운트한 별도 컨테이너에서 실행했습니다. 대조군의 컨테이너 이미지 ID는 정상 컨테이너와 다릅니다.
- 기존 Phase 6의 91.51점과 HOLD는 이전 기준 형상의 기록입니다. 수정된 형상의 최종 Quality Gate는 별도의 독립 검수에서 판정합니다.

Phase 6-1 실제 검증 결과는 전체 278건(기존 271건, 신규 7건), 별도 영향 범위 23건, 각 실패·오류·건너뜀 0건입니다. 대조 DB는 Flyway V7을 유지했고, 접속 차단 시험 전후 binlog 파일과 위치도 동일했습니다. Phase 6의 별도 재현 코드를 수정 형상에서 다시 실행해 정리 전후의 90/110원과 두 원장 행이 동일함을 관측했습니다.

## Phase 6-3 fixture 정리 및 지급 증거 보존

기준은 main `000f740cd57ec88de0af4fbea98c24ef6c193b06`이다. 일반 정리는 REQUIRES_NEW / REPEATABLE READ 트랜잭션에서 지급 마스터와 계좌를 기존 순서로 잠근다. 이후 최신 전체 HISTORY와 각 시도 UUID의 전체 원장, 외부 참조를 검사하고 삭제한다.

- PROCESSING과 FAILED는 최초 PROCESSING 및 현재 상태와 일치하는 이력이 있고 모든 시도의 원장이 비어야 한다. 완료는 현재 시도에 마스터의 계좌·고객·업무일·금액과 일치하는 DEBIT/CREDIT 각 1건과 완료 이력의 일시가 필요하다. 이전 시도는 FAILED이며 원장이 없어야 한다.
- REVIEW_REQUIRED, 미지원 상태, 불완전한 이력·원장 및 외부 참조를 발견하면 정리를 거부한다. 일반 이체는 기존 정상 입출금 쌍과 소유권을 확인한다.
- `insertSyntheticEntry`는 fixture 소유 지급 ID·시도 UUID를 확인하고, 독립 INSERT의 실제 행 전체를 커밋 확인 뒤 등록한다. `cleanAfterSyntheticEntries`는 행이 등록 당시와 같고 이를 제외한 실제 증거가 일반 정리 기준에 맞을 때만 실행한다.
- 지급 마스터·이력을 의도적으로 훼손한 시험, 실제 TX4가 보류 이력을 기록한 시험 및 교차 fixture 증거는 새 검수 DB에 보존한다. 이 시험들의 상품 ID는 실행별로 분리한다. F02의 충돌 대조는 상품 700004를 사용한다. 회귀에는 새 Compose 프로젝트와 새 테스트 볼륨을 사용한다.

전체 회귀 시 `PAYOUT_TEST_CONTROL_PORT`를 설정하고 별도의 MySQL 서버 UUID와 데이터 볼륨을 사용하는 V7 대조 인스턴스를 준비한다. `FixturePayoutEvidenceIntegrationTest`는 N02-T01~T07의 정리 전후를 독립 JDBC로 확인한다. `PayoutExecutionIntegrationTest`의 두 정리 경합 사례는 실제 TX2와 InnoDB 행 잠금을 사용한다. N02-T08은 물리 프록시를 포함한 전체 JUnit 결과를 기준으로 집계한다. 최종 독립 재검수 전 Quality Gate는 HOLD다.

2026-11-30 KST 자체 검증에서 기존 278개 실행 사례와 신규 44개가 모두 통과했다. 별도 영향 범위는 기존 23개와 신규 44개로 총 67개다. 두 실행 모두 실패·오류·건너뜀은 각각 0개다. 전체 회귀는 MySQL 8.4.13.1 물리 대조 프록시를 포함했다. 원시 증거와 검수 패치는 /workspace/work/event-payout-phase6-3에 보존했다.

## Phase 6-3 N03·N04 추가 보완

이 절은 과거 검수 기록이다. 아래의 정리·종료 정책과 시험명은 당시 형상에만 해당한다.

N03은 정리 대상 밖 지급의 이력에 기록된 고객번호와 상품 ID를 각각 검사한다. V7 이력에 두 키의 FK나 인덱스가 없으므로 REPEATABLE READ에서 이력 PRIMARY 인덱스 전체를 잠금 읽기한다. 정리 시작 전에 진행 중인 외부 이력 UPDATE의 커밋을 기다려 최신 참조를 검사하며, 최초 DELETE 직전 시작한 외부 INSERT는 다음 키 잠금에 대기한다. 이 잠금은 정리 트랜잭션 종료까지 유지된다. 시험이 종료된 fixture에는 추가 쓰기를 하지 않는다. 다른 이력 작업과의 교착 또는 타임아웃은 정리 실패와 전체 롤백으로 전파된다.

N04는 검증된 주 MySQL 8.4.13.1에서 매 실행마다 새 증거 스키마와 최소 권한 계정을 만든다. 일반 테스트 계정과 증거 스키마 계정의 교차 조회 권한은 없다. 동일 그룹에서 Spring DataSource, Hikari, Flyway, 직접 JDBC와 실제 TCP 프록시 모두 같은 스키마로 접속한다. 관측 전용 계정의 InnoDB 대기는 실제 스키마와 연결 식별자로 범위를 제한한다.

| 스키마 그룹 | 시험 클래스 · 할당 이유 |
| --- | --- |
| tx2 | PayoutExecutionIntegrationTest · TX4 보류, 이력 혼입 및 TX2 경합 |
| tx3 | PayoutFailureIntegrationTest · 의도적 상태·이력 오류와 합성 원장 |
| tx4 | PayoutReconciliationIntegrationTest · 실제 TX4 보류, 불완전 이력·원장, 700004 충돌과 실제 TCP |
| n01 | FixtureCleanupIntegrationTest · 교차 소유 금융거래와 정리 거부 증거 |
| n02 | FixturePayoutEvidenceIntegrationTest · N02와 N03의 불완전·외부 참조 및 커밋 불명확 증거 |
| probea, probeb | EvidenceMysqlIsolationIntegrationTest의 두 순서 · 각 순서마다 독립 보존 스키마 |
| event_payout_test | 정상 정리·롤백이 가능한 나머지 일반 시험과 실제 물리 프록시의 주 DB 관측 |

각 그룹 내부의 기존 단언과 SQL을 확인했다. 클래스 그룹 내 금융 조회는 고객, 계좌, 상품, 지급 ID 또는 UUID로 제한된다. 고정 상품 700004는 tx4 그룹의 한 충돌 대조 시험에서만 사용하며 정상 정리한다. 전역 Repository 조회를 검증하는 두 순서는 별도 probe 스키마를 사용한다. 일반 DB에는 트랜잭션이 끝나면 롤백되는 정상 대조 지급을 사용한다. 전체 회귀 직후 같은 주 서버에서 영향 범위 시험을 다시 실행해도 새 실행 ID를 사용한다.

Python 3.11 이상과 Docker Compose 환경에서 새 주 인스턴스 및 V7 물리 대조 인스턴스를 준비하고 테스트 자격 환경과 PAYOUT_TEST_CONTROL_PORT를 로드한 뒤 실행한다.

    python3 docker/test-mysql/run-evidence-tests.py \
      --container <주-테스트-컨테이너> --output /절대경로/검수/phase6-3-full

필터 실행에는 출력 경로를 새로 지정하고 명령 끝에 다음처럼 Gradle 필터를 전달한다.

    -- --tests '*FixturePayoutEvidenceIntegrationTest' --tests '*EvidenceMysqlIsolationIntegrationTest'

실행 도구는 일반 인스턴스 표식과 UUID를 검사한 뒤 새 스키마만 생성한다. 출력 경로에 실행 ID·서버·스키마 목록, 실제 관련 행 SQL 덤프, Gradle 로그, JUnit XML 및 SHA-256을 보존한다. Gradle이 정상 종료하고 증거 무결성과 그룹 연결 0개를 확인한 경우, 해당 실행 계정을 잠그고 이 실행의 스키마와 계정만 종료한다. Gradle 실패·중단·소유권 또는 저장 검증 실패 시 생성한 증거 스키마를 보존한다. 일반 DB나 이전 검수 볼륨은 이 작업의 종료 대상에서 제외한다.

2026-11-30 KST에 전체 332건(기존 322건, 신규 10건)과 별도 영향 범위 77건(기존 67건, 신규 10건)을 통과했다. 두 실행 모두 실패·오류·건너뜀 0건이며 실제 물리 프록시를 실행했다. 일반 DB에는 실행 전후 금융 행과 전역 조회 결과가 모두 0건이었다. 실패 수명 시험에서 의도적인 물리 포트 오류 후 증거 스키마와 덤프를 보존했고, 같은 일반 DB로 새 스키마를 만들어 영향 범위를 다시 통과했다. 증거는 /workspace/work/event-payout-phase6-3/n03-n04에 둔다.


## Phase 6-5 증거 보존형 시험 실행

새 실행마다 `ordinary`(롤백 기반 Repository 및 기본 연결), `transfer`, `tx1`–`tx4`, `safety`, `probea`, `probeb` 스키마와 서로 다른 전용 계정을 구성한다. 업무용 실제 커밋은 해당 클래스 그룹에 남는다. 각 시험의 고객·계좌·상품·UUID가 분리되며 보존 행을 다음 실행의 데이터로 재사용하지 않는다. 실제 물리 프록시 검증은 두 서버의 공통 부트스트랩 계정과 표식을 확인하고 독립 UUID를 비교한다.

새 검수용 Compose 프로젝트와 전용 Volume에서 주 인스턴스를 시작한다. 전체 회귀에는 같은 고정 이미지로 별도 프로젝트·Volume의 물리 대조 인스턴스를 시작한다. 예를 들어 대조용 포트 override 파일에서 `services.mysql-test.ports`에 `!override ["127.0.0.1:3318:3306"]`을 지정한다. 두 인스턴스에 같은 검수 전용 부트스트랩 자격과 표식을 적용한다. [Phase 6-1에 기록한 대조 데이터 준비](#phase-6-1-검증-및-인수인계)처럼 별도 서버의 UUID를 확인하고 대조 스키마에 Flyway V1–V7과 양성 계좌·원장을 준비한다. 대조용 준비 코드는 Phase 6-4 및 Phase 6-5 검수 증거의 `SeedProxyControl.java`를 참조한다.

```bash
export PAYOUT_TEST_CONTROL_PORT=3318
primary=$(docker compose --env-file .env.test -f compose.test.yaml ps -q mysql-test)
python3 docker/test-mysql/run-evidence-tests.py --container "$primary" --output /절대경로/검수/full
```

영향 범위를 재실행하려면 새 출력 경로를 지정하고 끝에 `-- --tests '*EvidenceMysqlIsolationIntegrationTest' --tests '*PhysicalMysqlProxyIntegrationTest'`처럼 필터를 전달한다. 필터를 생략한 전체 실행에는 물리 대조 포트가 필요하다. JUnit XML, 메서드·매개변수 호출 ID, 로그와 스키마별 SQL 덤프를 외부 경로에 저장한다. `lifecycle.json`은 실행 결과와 증거 저장 여부를 따로 기록한다. Gradle의 0 종료와 별개로 실패·오류·건너뜀 및 필수 ID의 누락·중복을 판정한다.

성공·실패·오류·건너뜀·중단 이후에도 커밋된 행과 신규 스키마·계정이 보존된다. 접속 대상과 소유권이 맞지 않거나, 연결 종료와 증거 저장을 확인하지 못하면 해당 상태를 기록한다. 이전 검수 및 개발 DB와 Volume의 수명은 별개다. 독립 재검수 이전까지 Quality Gate는 HOLD다.

### Phase 6-5 자체 검증 및 완료 기준

B안 구조 단순화로 행·스키마·계정 자동 삭제를 폐지했다. 금융거래 증거는 시험 종료 뒤에도 보존한다. Gradle 종료 코드가 0이고 JUnit에 건너뜀이 있으면 실행을 미통과로 기록하고 금융 증거와 환경을 보존한다. 이로써 N05의 삭제 경로를 제거했다.

기존 332건 중 승인된 정리 전용 59건을 제외하고 환경 안전성 8건과 TX4 금융 검증 2건을 추가했다. 검수한 실행 형상 `884f3426b500fa2ac3c0c39a9214cb3eaac18cb3`의 전체 283건과 별도 영향 범위 61건은 서로 다른 실행 ID에서 통과했다. 두 실행 모두 실패·오류·건너뜀·필수 시험 누락 0건이며, 별도 MySQL 두 인스턴스의 로컬 소켓 관리 경로와 실제 물리 MySQL TCP 프록시를 검증했다.

Docker 정상 관리 경로는 저장 공간 제약으로 미검증이다. 2026-11-30 사용자 승인으로 프로젝트 최종 완료 필수 조건에서 제외했으며, 위 Docker 실행 절차는 선택적 후속 검증에 사용한다. 금융 검증과 환경 안전성 기준은 유지한다. 병합 형상의 최종 독립 검수는 별도 수행할 예정이며 그때까지 Quality Gate는 HOLD다.
