# Event Payout System — Architecture (A안)

> 기준 GitHub `main`의 Step 8-1 병합 커밋 `9468e60`과 Step 8-2 작업 브랜치.
> 이 문서는 개인 Spring Boot 포트폴리오의 설계 기준이며, 과거 은행 실무의 Oracle/XA 구조를 그대로 사용한다고 주장하지 않는다.

## 1. 목표 및 현재 형상

Java 21, Spring Boot 4.1.2, Gradle, Spring Data JPA, MySQL 8.4/InnoDB, Flyway, JUnit 기반 이벤트 당첨금 실시간 지급 시스템.

- **IMPLEMENTED:** V1~V7 원장(Migration/Entity/Repository), 일반 계좌 간 이체 `DepositTransferService.transfer(TransferCommand)`, 관련 단위·DB 통합 테스트 코드.
- **PR #1:** 이벤트 지급 마스터(V6)와 이력(V7) 구현.
- **PR #2:** `DepositTransferRetryService`와 해당 테스트 삭제. **금융거래의 자동 데드락 재시도는 사용하지 않는다.**
- **Step 7-1:** 일일 캐시 최초 지급 선점 TX1과 UTC 런타임 설정. TX1은 계좌이체를 호출하지 않는다.
- **Step 7-2:** 지급 TX2 원자적 이체·완료 및 실행 결과 구분.
- **Step 7-3:** 미지급을 재검증한 TX3 실패 확정 및 원래 TX2 결과 보존.
- **Step 7-4:** 명시적 FAILED 고객 재거래 선점과 시도번호를 사용하는 TX2·TX3.
- **Step 8-1:** 고객 요청 기반의 내부 TX4 대사·상태 기록 및 지급 트랜잭션별 timeout.
- **Step 8-2:** 기존 고객 지급 요청에 TX4 판정을 연결하고 명시적 재거래의 원장 검증을 보강한다.
- **PLANNED:** Codex 변경 검증 루프.
- **범위 밖:** Redis/Kafka/Outbox, AWS, 분개·배치 정산 기반 재설계. 추가하려면 사용자 승인 필요.

## 2. 불변조건

1. 업무 멱등키 `(customer_no, event_product_id, payout_period_key)`는 `events_payouts`의 DB UNIQUE로 보증. 동일 고객·상품·기간은 마스터 한 ROW.
2. `event_main.event_amount`는 참고용 예산이며 거래마다 차감하거나 잠그지 않는다. 실제 지급계좌 잔액을 차감한다. 공통 지급계좌 Hot Row 경합은 A안의 알려진 한계.
3. TX1의 PROCESSING 마스터 + 최초 지급이력은 **독립 COMMIT**. 이후 TX2 실패로 소멸하면 안 된다.
4. TX2의 출금·입금 잔액 변경 + `account_entries` DEBIT/CREDIT 2건 + 마스터 COMPLETED + COMPLETED 이력은 **하나의 물리적 DB 트랜잭션**에서 전부 COMMIT하거나 전부 ROLLBACK한다.
5. TX2 데드락 시 **자동 재시도하지 않는다**. 전체 롤백·미지급이 확정된 경우에만 TX3에서 FAILED를 기록한다.
6. TX2 COMMIT 응답 유실·연결 단절 등 결과가 불명확할 때는 FAILED로 단정하거나 재송금하지 않는다. UUID 기준 대사 또는 REVIEW_REQUIRED로 관리한다.
7. `events_payouts_history`는 상태 변경마다 INSERT만 한다. `attempt_no`는 고객의 새 금융거래 시도 번호, 이력 `tran_seq`는 **같은 UUID 안의 상태 사건 순번**. `account_entries.tran_seq`(계좌/일자별 순번)와 혼동 금지.
8. 고객 재거래는 **확정 FAILED 및 미지급 검증 후** 새 UUID와 증가한 `attempt_no`로 같은 지급 마스터 ROW에서 수행. 금액·출금계좌·입금계좌·업무기간 등 경제적 입력은 임의 변경 금지.
9. REVIEW_REQUIRED에서 고객 자동 재거래 금지. 처리 중인 TX2를 대사 작업이 오류로 오판하지 않도록 마스터 잠금과 상태를 재확인한다.

### 2.1 그룹별 채번 및 동시성 제어 (2026-11-24 승인)

그룹별 MAX + 1은 동시 요청이 같은 최댓값을 읽으면 중복 채번될 수 있다. 일반화된 실무 로그 적재 실패 사례에서 얻은 교훈을 적용하며, 기존 A안의 업무 순번 의미와 스키마를 유지한다.

| 채번 대상 | 그룹 범위 | 배타적 잠금 대상 |
| --- | --- | --- |
| `account_entries.tran_seq` | `account_no, tran_date` | 해당 `accounts` ROW |
| `events_payouts_history.attempt_no` | `payout_id` | 해당 `events_payouts` ROW |
| `events_payouts_history.tran_seq` | `tran_uuid` | 해당 `events_payouts` ROW |

- 모든 작성 경로에서 공통 부모 ROW를 먼저 잠근 뒤 최신 상태·UUID·업무 조건을 재검증하고, 최신 MAX 조회 → 채번 → INSERT를 동일 물리 DB 트랜잭션에서 수행한다. 잠금은 COMMIT/ROLLBACK까지 유지한다. 마스터가 없는 최초 요청은 기존 업무 UNIQUE로 선점하고 최초 이력(시도번호 1, 상태순번 1)을 함께 기록한다.
- 지급 이력의 `tran_seq`는 운영 조회에서 UUID별 상태 이벤트 순서를 나타낸다. 새 UUID의 첫 PROCESSING 이력은 순번 1이고 이후에는 최신 순번 + 1로 채번한다. 과거 이력은 엄격한 증가와 중복 금지를 검증하며, 중간 순번 누락은 허용한다. 기존 이력은 보존하고 UUID·ATTEMPT_NO·상태 전이·계좌원장 검증은 엄격히 유지한다.
- 현재 `DepositTransferService`는 계좌번호 오름차순 잠금 후 `findMaxTranSeq`와 `Math.addExact(maxSeq, 1)`을 수행하며 `AccountRepository`는 `PESSIMISTIC_WRITE`를 사용한다. 모든 작성 경로의 잠금 준수와 최신 조회가 보호의 전제다. 기존 동시 이체 테스트는 존재하지만 이번 문서 검토에서 재실행하지 않았다.
- TX1 재거래는 마스터를 잠근 뒤 FAILED 및 미지급을 재검증하고 새 UUID와 증가한 ATTEMPT_NO를 발급한다. 서로 다른 UUID가 같은 시도번호를 가져도 UNIQUE `(tran_uuid,tran_seq)`는 이를 차단하지 못한다. TX2/TX3/Step 8 대사는 같은 마스터 잠금 후 현재 UUID와 상태를 다시 확인하고 허용된 상태 전이에만 다음 TRAN_SEQ를 발급한다. 이전 시도의 지연된 처리가 새 시도를 변경하지 않도록 한다.
- 잠금 획득 이후 직전 커밋을 반영하는 데이터 가시성이 필요하다. TX2 외부 물리 트랜잭션에서 READ_COMMITTED를 명시하고 검증한다. 내부 `REQUIRED` 서비스의 격리수준 선언이 외부 트랜잭션을 변경하지 않는다. TX1/TX3/대사에도 같은 최신 조회 원칙을 적용한다.
- UNIQUE는 최종 방어선이며 잠금과 상태 재검증을 대체하지 않는다. 그룹별 순번 의미를 유지하기 위해 공통 Sequence나 신규 채번 테이블을 도입하지 않는다. 동일 그룹 직렬화와 기존 공통 지급계좌 Hot Row 경합은 감수·측정한다. 기존 마스터 → 계좌번호 오름차순 잠금 순서, TX 경계, 자동 재시도 및 대사 재이체 금지 정책은 유지한다.

## 3. 트랜잭션 흐름

**TX1 — 최초 지급 선점 (Step 7-1)**
- 내부 진입점은 `NEVER`, 별도 선점 빈은 `REQUIRES_NEW / READ_COMMITTED`. 서버가 `EVENT_PAYOUT_DAILY_PRODUCT_ID`로 지정한 DAILY 상품을 사용한다. 기존 업무키는 결과를 조회하고, 신규 후보만 시간과 자격을 검증한다.
- 최초 요청이면 새 UUID와 PROCESSING 마스터 및 이력(`attempt_no=1`, `tran_seq=1`) INSERT 후 COMMIT.
- 고객 ROW 배타 잠금 없이 DB 업무 UNIQUE로 선점한다. 동시 최초 후보는 각각 추첨할 수 있으며 커밋된 금액만 유효하다. 해당 UNIQUE 충돌은 TX1 종료 후 별도 조회로 확인한다.
- FAILED 지급의 명시적 고객 재요청에는 아래 Step 7-4의 접수 시간 및 최초 지급 조건을 적용한다.
- **TX1 COMMIT 응답 유실/결과 불명확:** 동일 업무키로 기존 마스터·UUID·첫 PROCESSING 이력의 존재와 일관성을 먼저 조회한다. 사전 확인 없이 새 마스터를 INSERT하거나 같은 지급 시도를 자동 재실행/중복 TX2 호출하지 않는다. 일치하는 마스터와 최초 이력이 확인되면 기존 건으로 반환하고, 행이 없거나 조회가 실패하면 결과 보류를 반환한다. 별도 영속 관리나 운영 처리는 Step 7-1 범위 밖이다.
- `hasInitialHistory()`는 마스터의 현재 UUID에 대해 `attempt_no=1`, `tran_seq=1`, `PROCESSING` 이력을 확인하는 최초 선점 전용 검사다. FAILED 재거래의 불명확 결과를 조회할 때는 해당 시도의 UUID·시도번호와 순번 1의 PROCESSING 이력을 일치시켜야 한다. 최초 시도 전용 검사를 그대로 적용하면 정상 커밋된 재거래도 보류될 수 있다.

**별도 TX1 — FAILED 고객 재거래 선점 (Step 7-4)**
- 신뢰된 내부 호출자가 확인된 고객번호와 기존 지급 ID, 이전 FAILED UUID를 전달한다. KST [00:00:00, 23:56:00)에만 접수하며 일반 출석체크는 재거래를 시작하지 않는다.
- 별도 `REQUIRES_NEW / READ_COMMITTED`에서 마스터를 잠근 뒤 고객·FAILED 상태·UUID, 전체 시도 이력과 계좌원장의 부재를 확인한다. 이전 및 현재 시도 UUID가 다른 마스터나 다른 지급의 이력에 연결돼 있으면 거부한다. 기존 상품·이벤트·고객이 현재 자격을 충족하고, 출금계좌가 이벤트에 연결되며 수취계좌가 본인 소유 ACTIVE 계좌이고 출금계좌와 달라야 한다.
- 같은 마스터에서 최대 `attempt_no + 1`, 새 UUID, `tran_seq=1`을 발급한다. 기존 거래일·기간키·금액·계좌·생성일과 모든 과거 이력을 보존하며 PROCESSING 마스터와 새 이력을 함께 커밋한다.
- 커밋 결과가 불명확하면 후보 UUID와 새 시도의 최초 이력을 별도 읽기 트랜잭션으로 확인한다. 일치하면 `EXISTING`, 증거를 확인하지 못하면 `OUTCOME_PENDING`이다. 두 결과 모두 TX2를 시작하지 않는다. 다음 명시적 요청도 잠금 후 현재 UUID와 상태를 검증한다.

**TX1 입력값의 업무 검증 책임 (서버 측):**
- ACTIVE 이벤트·상품·고객을 확인한다. 출금은 `event_main.event_account`로 조회한 실제 `accounts` PK를 사용하고, 수취는 고객 소유 ACTIVE 계좌 중 Java 문자열 오름차순 첫 계좌를 사용한다. 두 PK가 같으면 거부하며 별도 당첨자 원장은 사용하지 않는다.
- 최초 후보에서 1원부터 `payout_max_amount`까지 균등 추첨한다. 기존 원장 조회, 커밋 불명확 확인, 별도 재거래에는 재추첨이 없다.
- 서버 접수 `Instant`에서 UTC 처리일시와 KST 업무일을 도출한다. KST [00:00:00, 23:56:00)에 접수하고, 최초 KST 날짜를 기간키와 거래일로 고정한다. 이벤트는 EVENT_MAIN의 UTC 시작 포함·종료 미포함 구간을 검사한다. 승인된 이벤트 값은 UTC `2026-11-01 00:00:00`부터 `2026-12-31 14:59:00`까지다. Docker, MySQL 기본 및 JDBC 세션, JVM의 시간대는 UTC로 설정한다.

**TX2 — 출금·입금 (Step 7-2)**
- TX1이 정상 COMMIT되어 CLAIMED가 반환된 호출만 별도 REQUIRES_NEW / READ_COMMITTED 경계에서 시작한다. EXISTING과 OUTCOME_PENDING은 조회 결과로 반환한다.
- 지급 마스터 `FOR UPDATE` 후 UUID 및 PROCESSING 확인. 이후 계좌번호 오름차순 잠금.
- 최초 또는 재거래 선점의 CLAIMED가 전한 현재 UUID와 시도번호를 잠긴 마스터 및 동일 UUID의 PROCESSING 이력과 대조한다. TX2는 해당 UUID의 다음 순번을 사용한다.
- 기존 `DepositTransferService.transfer()`를 **같은 TX2 트랜잭션에 참여**시킨다. 해당 메서드는 현재 `@Transactional(isolation = READ_COMMITTED)`이며 기본 전파 `REQUIRED`다. TX2도 격리수준·전파 설정을 일관되게 정의하고 테스트한다.
- 계좌 잔액 및 `account_entries` 2건 처리 후 마스터 COMPLETED, 동일 UUID의 COMPLETED 이력 INSERT. 하나의 COMMIT으로 확정.
- 데드락이면 TX2 전체를 ROLLBACK한 뒤 종료. 반복문, 백오프, `@Retryable`, 기존 삭제된 RetryService의 재도입 금지.
- 호출 본문의 오류와 전체 롤백이 함께 확인되면 호출자에게 ROLLED_BACK을 보고한다. 커밋 경로 오류 또는 완료 여부가 불명확하면 OUTCOME_UNKNOWN을 보고한다. 1213과 1205는 원인으로 구분하며 Step 7-2에서는 두 결과 모두 실패 이력을 작성하거나 이체를 재실행하지 않는다.

**TX3 — 확정 오류 후처리 (Step 7-3)**
- 오케스트레이터는 TX2 프록시가 종료되고 `ROLLED_BACK`으로 판정된 뒤 주 DB의 독립 조회에서 해당 UUID의 계좌 원장 흔적을 확인한다. 흔적이 없을 때만 별도 빈의 `REQUIRES_NEW / READ_COMMITTED` TX3를 시작한다.
- TX3는 TX2와 같은 지급 마스터 행을 잠근다. 현재 UUID의 최초 이력은 `tran_seq=1`의 PROCESSING이고 TX2가 전한 시도번호와 일치해야 한다. 동일 UUID의 모든 이력이 현재 시도·업무키·업무일과 일치하는 PROCESSING인지 확인한다. 해당 UUID에 COMPLETED·FAILED·REVIEW_REQUIRED 이력이나 계좌 원장 흔적이 한 건이라도 있으면 실패 확정을 거부한다. 검증 성공 시 기존 이력을 보존하고 마지막 `tran_seq + 1`에 FAILED 이력을 INSERT한 뒤 마스터 변경과 함께 커밋한다.
- 마스터의 최초 접수 시각, 거래일, 금액과 계좌는 유지한다. 실패 확정 UTC 시각과 실제 TX2 분류에 대응하는 제한된 코드·메시지를 저장한다.
- `ROLLED_BACK`은 **이번 TX2 호출**의 롤백을 뜻한다. 이미 완료된 지급에 예전 CLAIMED를 전달해도 현재 호출은 상태 검증에서 롤백될 수 있다. TX3는 이 결과만으로 FAILED를 확정할 수 없다. 잠긴 마스터가 동일 UUID의 PROCESSING이며 최신 이력과 일치하는지 확인하고, 해당 UUID의 계좌 원장을 대조해 미지급을 확정해야 한다. 기존 COMPLETED 마스터·이력이나 지급 증거가 있으면 FAILED를 기록하지 않는다.
- MySQL 1213(데드락)은 보통 희생 트랜잭션 전체가 롤백되지만, MySQL 1205(잠금 대기 초과)는 기본 동작에서 문장만 롤백될 수 있다. 예외 종류만 보고 TX3 진입하지 말고 Spring의 실제 전체 트랜잭션 종료를 보장할 것.
- COMMIT 불명확, DB 연결 단절: TX3 즉시 FAILED 금지. 기존 UUID 대사·REVIEW_REQUIRED 후보로 관리.
- **오류 후처리 분기:** `catch (RuntimeException)` 등으로 포착한 모든 오류를 기계적으로 TX3로 넘기지 않는다. TX2가 Spring 트랜잭션 프록시 경계를 완전히 빠져나왔는지, 실패한 거래의 전체 ROLLBACK이 확정되었는지, COMMIT 결과를 알 수 있는지 구분한다. TX3를 수행하더라도 마스터 UUID·상태 재검증 실패 시 FAILED를 덮어쓰지 않는다.
- 호출자는 원래 TX2 예외와 별도의 실패 기록 결과를 읽는다. `RECORDED`는 TX3 정상 커밋이다. `REJECTED`는 검증 불일치 또는 지급 흔적 발견이다. `UNAVAILABLE`은 조회·기록 장애로 실패가 기록되지 않은 경우이며, `OUTCOME_UNKNOWN`은 TX3 쓰기의 커밋 결과를 확인할 수 없는 경우다. TX2 자체가 불명확하면 TX3는 `NOT_ATTEMPTED`다. 검증 거부·장애·불명확 결과는 지급 ID와 UUID를 기준으로 필요한 후속 대사에서 확인하며 자동 재이체 및 재기록은 하지 않는다.

**TX4 — 고객 요청 기반 지급 대사 (Step 8-1)**

- `PayoutReconciliationService`의 내부 `NEVER` 진입점에 검증된 고객번호, 지급 ID, 대상 UUID, 접수 `Instant` 및 가능한 경우 예상 시도번호를 넘긴다. 별도 Spring 프록시의 쓰기 가능 `REQUIRES_NEW / READ_COMMITTED` TX4는 최초 마스터 조회에 `SELECT * FROM events_payouts WHERE payout_id = ? FOR UPDATE NOWAIT`를 사용한다. TX2·TX3·재선점은 동일 마스터를 기존 대기형 `FOR UPDATE`로 잠근다. TX4의 계좌 및 이력 조회는 일반 읽기이며, TX2는 마스터 잠금 다음에 계좌번호 오름차순으로 계좌를 잠근다.
- 잠금 타임아웃 QueryHint의 SQL 변환은 JPA 제공자와 Dialect에 의존한다. 이 경로는 MySQL의 NOWAIT 구문을 명시하는 Native Query를 사용하고, 실제 SQL은 MySQL `performance_schema`에서 검사한다.
- 최초 NOWAIT 조회 실패는 예외를 재전파해 TX4를 롤백한다. 외부 서비스는 Spring의 롤백 완료 통지, 최초 조회에서 나온 동일 예외와 JDBC 원인·연결 예외의 vendor code 3572를 모두 확인할 때 `PAYOUT_BUSY`를 반환한다. 별도 JDBC 오류, 연결 장애 또는 종료 경로 오류가 있으면 결과는 `OUTCOME_UNKNOWN`이다. 경합 메시지는 “지급 처리 중입니다. 잠시 후 다시 시도해 주세요.”이며, 경합으로 종료된 호출은 상태 변경, 이력 기록, 자동 재실행·재선점·이체로 이어지지 않는다.
- 소유권·UUID·상태를 확인하고, PROCESSING은 해당 시도의 UTC 시작시각에서 접수 시각까지 600초 이상일 때 대사한다. 이전 시도의 시작시각과 최초 KST 업무일은 만료 계산에 사용하지 않는다.
- 마스터와 전체 HISTORY의 지급 ID·업무키·업무일, UUID와 ATTEMPT_NO의 일대일 대응, 최초 PROCESSING #1, 최신 상태와 이전 시도 FAILED를 확인한다. TRAN_SEQ는 엄격히 증가해야 하며 중간 누락을 허용한다. 다른 지급 마스터와 이력이 해당 UUID를 공유하는지도 확인한다.
- 모든 시도의 ACCOUNT_ENTRIES를 UUID만으로 조회한다. 정상 입출금은 DEBIT·CREDIT 각 1건과 최초 거래일, 일치하는 양쪽 계좌·소유자·고객, 정확한 금액·부호로 확인한다. 계좌잔액은 대사 판정 근거에 포함하지 않는다.
- 아래 판정에 따라 현재 시도의 상태를 변경하며, 마스터 UPDATE와 기존 UUID·ATTEMPT_NO에 최신 TRAN_SEQ + 1의 HISTORY INSERT를 함께 커밋한다. 기록시각은 UTC다. 기존 거래 조건과 과거 이력은 보존한다. REVIEW_REQUIRED 기록은 현재 UUID·시도번호에 모순이 없고 최초 이력부터 안전하게 이어 쓸 수 있을 때만 허용한다. 격리 이력에는 `PAYOUT_LEDGER_INCONSISTENT`와 처리 주체 `SYSTEM / PAYOUT_RECONCILIATION`을 기록한다.
- `RETRY_ALLOWED`는 TX4 커밋이 정상 반환되거나 별도의 대사 요청에서 이미 커밋된 FAILED와 전체 미지급을 확인한 경우의 결과다. 다음 명시적 재거래는 기존 TX1이 독립 검증한다. TX4는 그 밖의 조회·잠금·커밋 오류를 `OUTCOME_UNKNOWN`으로 반환한다. 이상거래 판정과 저장된 지급 상태는 별도 값으로 반환한다.

| 잠금 후 확인한 조건 | 대사 결과 | 지급 상태 |
|---|---|---|
| COMPLETED, 정상 이력 및 정확한 입출금 쌍, 이전 시도 미지급 | ALREADY_COMPLETED | 유지 |
| FAILED, 정상 이력 및 전체 시도 미지급 | RETRY_ALLOWED | 유지 |
| PROCESSING, 접수 기준 600초 미만 | STILL_PROCESSING | 유지 |
| PROCESSING, 600초 이상, 정상 검증 및 전체 시도 미지급 | RETRY_ALLOWED | FAILED, `PAYOUT_PROCESSING_EXPIRED` 이력 추가 |
| 만료 PROCESSING에서 자금 이동 흔적 또는 정합성 오류 | REVIEW_REQUIRED | 안전한 이력 추가가 가능하면 REVIEW_REQUIRED |
| COMPLETED·FAILED의 정합성 오류 또는 기존 REVIEW_REQUIRED | REVIEW_REQUIRED | 유지 |
| 현재 UUID 변경 또는 확인된 예상 시도번호 불일치 | ATTEMPT_CHANGED | 유지 |
| 최초 NOWAIT의 MySQL 3572 및 정상 롤백 | PAYOUT_BUSY | 유지 |
| 그 밖의 잠금·조회 오류 또는 트랜잭션 종료 확인 실패 | OUTCOME_UNKNOWN | 재거래 승인 보류 |

- 지급 관련 독립 트랜잭션 여덟 메서드(TX1 최초·재선점, TX2, TX3, 독립 확인 3개 및 TX4)에 각 60초를 설정한다. Hikari 커넥션 획득 대기는 30,000ms, Connector/J 소켓 읽기 timeout은 180,000ms다. Spring 트랜잭션 기한, 풀 대기, 소켓 읽기와 InnoDB 잠금 대기는 별개이며 정확한 종료 시각이나 실패 확정을 보장하지 않는다.

**고객 지급 요청과 TX4 연계 (Step 8-2)**

- `EventPayoutService.requestCheckIn`은 서버 접수 `Instant`를 한 번 읽어 TX1과 필요한 TX4에 전달한다. `CLAIMED`는 기존 TX2·TX3 흐름을 타고, `OUTCOME_PENDING`과 이번 TX1의 불명확한 커밋을 읽기 조회로 확인한 결과는 그대로 반환한다.
- 정상 `EXISTING` 조회에서 `PROCESSING`은 현재 시도의 UTC 시작시각 기준 600초 미만이면 조회 당시 상태를 반환하고, 정확히 600초부터 TX4에 전달한다. `COMPLETED`와 `FAILED`는 TX4로 검증하고 `REVIEW_REQUIRED`는 운영 검토 상태를 반환한다. TX4는 잠금 후 현재 시도를 다시 확인한다.
- `PayoutClaimResult`의 기존 지급 필드는 잠금 전 조회 스냅샷이다. TX4를 호출하면 별도 `reconciliation`에 판정·사유·대상 및 현재 UUID와 확인된 상태가 담긴다. `ATTEMPT_CHANGED`, `PAYOUT_BUSY`, `OUTCOME_UNKNOWN`은 현재 호출을 종료한다.
- 당일 업무키의 기존 지급은 KST 23:56 이후에도 대사할 수 있다. 전일 지급은 내부 `recheckPayout`에 지급 ID와 대상 UUID를 지정하며, 신규 지급과 명시적 재거래 접수는 기존 KST `[00:00, 23:56)`을 적용한다.
- 대사 요청에 횟수 카운터를 두지 않는다. NOWAIT와 같은 마스터의 상태·UUID 검증으로 동일 시도의 FAILED 이력을 한 번만 기록한다. `RETRY_ALLOWED` 이후 고객이 별도로 요청하면 재거래 TX1이 자격을 다시 검증하며, 동일 FAILED UUID로 새 시도를 최대 한 번 선점한다. 재요청이 없는 미완료 지급은 요청 기반 대사의 탐지 대상에 포함되지 않는다.

## 4. 지급상태 전이와 장애 분류

| 현재 상태 | 다음 상태 | 처리 책임 | 허용 조건 |
|---|---|---|---|
| 원장 없음 | PROCESSING | TX1 | 새로운 업무키 선점·최초 이력 원자적 INSERT 및 COMMIT |
| PROCESSING | COMPLETED | TX2 | 동일 UUID의 계좌 이체·완료 원장을 단일 COMMIT |
| PROCESSING | FAILED | TX3 | **동일 UUID의 전체 TX2 ROLLBACK 및 미지급 확정** |
| PROCESSING | FAILED | TX4 | 현재 시도 만료, 잠금 아래 정상 이력과 미지급 확인 후 실행 권한 종결 |
| PROCESSING | REVIEW_REQUIRED | TX4 | 만료 이후 이상 발견 및 현재 시도에 안전한 후속 이력 기록 가능 |
| FAILED | PROCESSING | 별도 고객 TX1 | 이전 미지급 검증, 새 UUID·증가한 `attempt_no`, 같은 업무키 마스터 재사용 |
| REVIEW_REQUIRED | COMPLETED 또는 FAILED | 운영 판단 (후속 범위) | 별도 승인·구현 필요 |
| COMPLETED | PROCESSING/FAILED | **금지** | 지급완료 후 자동 재시도·실패 상태 덮어쓰기 금지 |

- TX4에서 만료는 대사 진입 조건이다. FAILED 전이는 같은 마스터 잠금 아래 전체 시도의 미지급을 검증하고 기존 시도의 실행 권한을 종료한다. TX3는 기존대로 TX2 전체 롤백 확인이 필요하다.

| 오류·결과 | 권장 처리 |
|---|---|
| TX2 데드락 (MySQL 1213/40001), 전체 ROLLBACK 확인 | 자동 재시도 없이 TX3 FAILED |
| TX2 잠금 대기 시간 초과 (MySQL 1205) | 문장 롤백 가능성을 감안하여 **TX2 전체 트랜잭션을 확실하게 종료·롤백**한 후에만 TX3 판단 |
| TX2 업무 오류/SQL 오류, 전체 ROLLBACK 및 미지급 확인 | TX3 FAILED |
| TX1 COMMIT 응답 유실 | 동일 업무키·UUID·최초 이력 조회, 중복 INSERT/지급 실행 금지; 불확실하면 보류 |
| TX2 COMMIT 결과 불명확/연결 장애 | TX3 즉시 FAILED 및 재송금 금지; UUID 대사 또는 REVIEW_REQUIRED |
| TX3 실패 | TX1 PROCESSING이 남을 수 있음; 다시 이체하지 않고 대사 대상으로 관리 |

## 5. 완료 검증 기준 (아직 통과 주장 금지)

- TX2 강제 ROLLBACK 후 TX1 PROCESSING 마스터·최초 이력 유지.
- TX2 계좌 잔액·DEBIT/CREDIT 2건·COMPLETED 마스터·이력이 원자적 COMMIT 또는 ROLLBACK.
- 동일 업무키 병행 요청에 중복 지급 0건.
- **TX1 COMMIT 응답 유실:** 업무키 기준 기존 원장을 조회하고 중복 마스터/중복 TX2 실행 없이 보류·확인.
- **금액·계좌·기간키 변조:** 상한 초과·0원·비대상 고객 계좌·이벤트 지급계좌 불일치·잘못된 지급기간키 요청을 서버에서 차단.
- **상태 전이:** 허용 전이만 수행하고 COMPLETED에서 재처리/FAILED로의 전이를 거부.
- 데드락 유도 시 TX2 **정확히 1회** 실행, TX3 FAILED, 부분 잔액 변경 없음.
- FAILED 고객 재거래는 새 UUID/`attempt_no`, 이전 이력 보존.
- COMMIT 결과 불명확 시 재이체·성급한 FAILED 확정 없음.
- 계좌 잠금 경합·Hot Row에 대한 실제 TPS, p95, DB 잠금 대기 측정은 별도 검증.
- 기존 수신 이체 회귀 테스트 유지 및 전체 Gradle 테스트 실제 실행 로그 확보.

- 그룹별 채번: 동일 계좌·일자 동시 이체 시 순번 중복 없음, FAILED 동시 재요청 시 하나의 새 시도만 선점 및 ATTEMPT_NO 중복 없음, TX2/TX3/대사 경합 시 UUID별 TRAN_SEQ 중복 및 잘못된 상태 전이 없음. 이전 UUID의 지연 처리 방지, 외부 TX2 격리수준·최신 MAX 조회도 실제 MySQL 통합 테스트로 확인한다.

## 6. 설계와 구현의 차이

- V2 `accounts`의 물리 DDL에는 `CHECK(balance >= 0)`가 없다(과거 설계 노트의 표현과 차이). 수정 필요 시 V2 재작성 금지, 별도 승인을 거친 새 Migration.
- V4의 실제 시간 CHECK는 `event_start_datetime <= event_end_datetime`이다.
- JPA `@Immutable`는 HISTORY에 대한 직접 SQL UPDATE까지 금지하지 않는다.
- 정확한 컬럼 및 인덱스는 `DATABASE.md`와 적용된 Flyway 파일이 기준.
- 비공개 노션 설계 기록: **Event Payout System — A안 아키텍처·원장·트랜잭션 설계 기준서 v1.0**. 다른 채팅에서는 Notion에서 제목으로 조회하되 원문이 확인되지 않으면 추측하지 않는다.
