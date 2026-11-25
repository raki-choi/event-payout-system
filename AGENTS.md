# Codex 지침 — Event Payout System

> 적용 범위: 이 저장소. 이 지침은 AI의 구현 및 검토 작업에 적용되며, 재무·금융 정책을 변경하거나 승인 없이 변경사항을 Push할 권한을 부여하지 **않습니다**.

## 프로젝트 배경

- Java 21, Spring Boot 4.1.2, Gradle, MySQL 8.4/InnoDB, JPA, Flyway V1–V7, JUnit.
- 먼저 `ARCHITECTURE.md`, `DATABASE.md`, `HANDOFF.md`, 관련 마이그레이션과 실제 Java 코드를 읽으세요. 문서에 계획된 기능이 실제로 구현되었다고 간주하지 마세요.
- 기존 `DepositTransferService.transfer(TransferCommand)`: 계좌번호 순서에 따른 비관적 행 잠금, 출금·입금 잔액 변경 및 ACCOUNT_ENTRIES 2건 기록. Spring `@Transactional(isolation = READ_COMMITTED)`, 기본 전파속성 `REQUIRED` 사용.
- **GitHub PR #2에서 `DepositTransferRetryService`와 `DepositTransferRetryServiceTest`를 삭제했습니다. 두 클래스를 다시 만들거나 참조하지 마세요.**

## 필수 불변조건 및 금지사항

1. 업무 멱등성은 DB UNIQUE `(customer_no,event_product_id,payout_period_key)`로 보장합니다. 사전 SELECT만으로는 동시성 상황에서 고유성을 보장할 수 없습니다.
2. TX1은 PROCESSING 지급 마스터와 순번 1의 PROCESSING 이력을 독립적으로 COMMIT합니다. TX2는 계좌 잔액 이체 + DEBIT/CREDIT 거래내역 + COMPLETED 마스터 + COMPLETED 이력을 **하나의 물리적 DB 트랜잭션**에서 처리합니다. TX3는 전체 롤백이 확인된 실패만 기록하는 **별도 트랜잭션**입니다.
3. **데드락 발생 후 동일 TX2/이체를 자동 재시도하지 마세요.** 재시도 반복문, `@Retryable`, 백오프 또는 다른 래퍼 서비스를 사용하지 마세요. MySQL 데드락(일반적으로 오류코드 1213/SQLSTATE 40001)이 확정되면 TX2 전체 ROLLBACK → TX3 FAILED로 처리합니다. 별도의 *고객 재요청*은 FAILED 및 미지급이 확정된 후에만 새로운 UUID/시도번호로 시작할 수 있습니다.
4. **COMMIT 결과가 불명확한 경우**(예: COMMIT 전후 연결 단절) FAILED로 단정하거나 재시도해서는 안 됩니다. UUID, 출금·입금 거래내역 쌍, 계좌·금액·거래일자 근거를 대사하고, 결론을 내릴 수 없으면 REVIEW_REQUIRED로 관리합니다. 대사 과정에서는 **재이체하지 마세요.**
5. 데드락 1213과 잠금 대기 시간 초과 1205를 구분하세요. 후자는 트랜잭션 전체가 아니라 해당 SQL 문만 롤백될 수 있습니다. TX2 트랜잭션 종료와 전체 ROLLBACK이 확인된 경우에만 TX3에서 실패를 확정하세요.
6. 기존의 일관된 계좌번호 순서 잠금을 사용하세요. 공통 지급계좌의 Hot Row는 현재 구조의 알려진 동시성 병목입니다.
7. `events_payouts_history`는 INSERT 전용입니다. `attempt_no`는 고객이 새로 시작한 지급 시도 횟수이고, 이력의 `tran_seq`는 동일 UUID 내 상태 이벤트 순번입니다. `account_entries.tran_seq`는 계좌·일자별 거래순번입니다.
8. 같은 지급 건의 시도 간에 고객, 상품, 지급기간, 확정 지급금액, 출금·입금 계좌를 변경하지 마세요. 지급 마스터는 하나의 ROW를 유지합니다.
9. `event_main.event_amount`는 참고 정보이며, 원자적으로 차감하는 예산 카운터가 아닙니다. 예산 예약 기능을 임의로 구현하지 마세요.
10. 이미 적용한 Flyway V1–V7을 수정하거나 Flyway `repair`/`clean` 실행, 테이블 삭제, 강제 Push, 테스트 삭제, 권한 변경 또는 명시적 범위 승인 없는 신규 스키마 마이그레이션을 수행하지 마세요.
11. 승인되지 않은 Redis, Kafka, 클라우드 배포, 큐, 회계 구조 재설계, 신규 프레임워크 또는 관련 없는 리팩터링을 추가하지 마세요.
12. 비밀값을 노출하거나 .env 파일을 Diff에 포함하지 마세요. `@Immutable`은 SQL 차원의 불변 저장을 의미하지 않습니다.
13. **TX1의 COMMIT 결과 불명확성도 멱등성 위험입니다.** 응답 유실 시 선점 성공 여부를 판단하기 전에 업무키로 기존 마스터를 조회하고 UUID/최초 이력을 검증하세요. 무조건 다시 INSERT하거나 TX2를 자동 시작하지 말고, 결론이 나지 않으면 대사 대기 상태로 두세요.
14. `ARCHITECTURE.md`의 상태 전이표를 준수하세요. 특히 COMPLETED는 일반 고객 요청에 대해 최종 상태이며, FAILED → PROCESSING에는 미지급 확인 + 새 UUID/시도번호가 필요합니다. REVIEW_REQUIRED에서 고객의 자동 재지급이 시작되면 안 됩니다.
15. 서버에서 지급 출금계좌가 해당 이벤트의 지급계좌와 일치하는지, 수취계좌가 해당 고객에게 속하는지 검증해야 합니다. `payout_max_amount`는 실제 확정 지급액이 아니라 상한액입니다. 승인된 서버 측 지급 자격 규칙 없이 클라이언트가 제공한 금액이나 기간키를 신뢰하지 마세요. Step 7-1 일일 캐시는 1원부터 상품 상한까지 균등 추첨하고, KST 최초 접수일을 기간키와 거래일로 고정합니다. 신규 및 별도 재요청의 접수 구간은 KST [00:00:00, 23:56:00)입니다.
16. 포착한 모든 `RuntimeException`을 TX2 전체 ROLLBACK 확정으로 분류하지 마세요. TX1 COMMIT 결과 불명확, TX2 전체 ROLLBACK 확정, TX2 COMMIT 결과 불명확을 구분해야 합니다. 외부 트랜잭션이 완전히 종료되고 미지급이 확인된 뒤에만 TX3를 호출하세요.

17. **그룹별 채번 동시성 제어 (2026-11-24 승인):** `account_entries.tran_seq`는 해당 `accounts` ROW, `events_payouts_history.attempt_no` 및 `tran_seq`는 해당 `events_payouts` ROW의 배타적 잠금 획득 후 채번합니다. 모든 작성 경로에서 동일 잠금 규칙을 적용하고 상태·UUID 재검증, 최신 MAX 조회, 채번, INSERT를 동일 물리 트랜잭션에서 수행하며 잠금은 COMMIT/ROLLBACK까지 유지합니다. 최초 지급은 고객 ROW 배타 잠금 없이 기존 업무 UNIQUE 선점과 최초 이력(시도번호 1, 상태순번 1) 기록으로 처리합니다. 동시 최초 후보의 추첨 중 커밋된 금액만 유효합니다.
18. TX2 외부 트랜잭션의 실제 격리수준을 READ_COMMITTED로 명시·검증하세요. `REQUIRED`로 참여하는 내부 서비스의 격리수준 선언은 기존 트랜잭션을 변경하지 않습니다. TX1/TX3/Step 8도 잠금 후 최신 커밋 데이터 조회를 보장해야 합니다. 서로 다른 UUID의 동일 `attempt_no`는 현 HISTORY UNIQUE로 차단되지 않으므로 마스터 잠금 및 상태 검증이 필수입니다. 기존 잠금 순서와 자동 재시도 금지 정책을 유지하세요.

19. **Step 8-1 고객 요청 기반 TX4:** 기존 지급 ID와 대상 UUID를 지정하는 내부 대사 진입점을 사용합니다. 같은 지급 마스터를 잠근 뒤 소유권, UUID·상태, 요청 접수시각 기준 현재 시도의 600초 경계, 전체 HISTORY 및 각 UUID의 전체 ACCOUNT_ENTRIES를 확인합니다. 검증된 미지급 만료 시도는 FAILED와 `PAYOUT_PROCESSING_EXPIRED` 이력을 함께 커밋합니다. 이 전이는 잠금 아래 미지급을 확인하고 기존 시도의 실행 권한을 종결합니다. 이상거래는 현재 UUID·시도번호·다음 순번이 안전하게 확인된 PROCESSING만 REVIEW_REQUIRED로 격리하며, 종료 상태나 기존 이력은 수정하지 않습니다.
20. **TX4 전용 NOWAIT:** 최초 지급 마스터 조회에만 PK 기준 `SELECT ... FOR UPDATE NOWAIT`를 사용합니다. 재거래 TX1·TX2·TX3는 공통 `findByIdForUpdate`를 사용합니다. TX4의 최초 조회에서 JDBC 오류번호 3572가 확인되고 동일 예외가 정상 롤백 뒤 외부 서비스에 도달하면 `PAYOUT_BUSY`를 반환합니다. 1205·1213, 후속 SQL 오류 또는 트랜잭션 정리 중 장애는 `OUTCOME_UNKNOWN`으로 처리합니다. 경합 요청의 마스터·HISTORY·계좌원장에 변경을 기록하거나 재시도·이체하지 않습니다.
21. 지급 관련 독립 트랜잭션의 timeout은 각 메서드에서 60초로 설정합니다. Hikari 풀 획득 대기는 30,000ms, Connector/J `socketTimeout`은 180,000ms입니다. 그 밖의 DB 오류나 COMMIT 응답 유실은 판정 불가이며 해당 호출에서 다시 대사하거나 재거래하지 않습니다. 고객 경로 연계는 Step 8-2입니다.

## 작업 절차

1. **소스 확인 및 계획 수립:** 목표, 정확한 변경 파일, 트랜잭션 경계, 동시성 경합, ROLLBACK 확정과 결과 불명확의 구분, 테스트 합격 기준을 제시하세요. 금융 정책, 스키마, 상태 모델 또는 잠금 순서를 변경하려면 승인을 요청하세요.
2. **기능을 작은 단위로 개발 브랜치에 구현:** TX1·TX2·TX3의 기존 결과 불명확 처리 정책을 보존합니다. TX4의 상태 관리와 고객 요청 경로 연계는 Step 8-1과 Step 8-2에서 각각 다룹니다.
3. **테스트 실행 및 PASS 허위 주장 금지:** 관련 테스트와 Gradle 전체 테스트를 실제로 실행하고 stdout/stderr 및 MySQL 연결 가능 여부를 기록하세요. 사용자 로컬 MySQL은 127.0.0.1:3307이지만, 격리된 실행 환경에서 해당 DB에 접근할 수 있다고 가정하지 마세요.
4. **Git Diff 검토:** 중복 지급, COMMIT 유실·부분 COMMIT, Spring 프록시/자기 호출, 트랜잭션 전파속성/격리수준, 잠금 순서, UUID/상태 전이, Flyway 체크섬 무결성을 분석하세요.
5. **PR 병합 전 보고:** 변경 파일, 동작, 테스트 증거, 실패하거나 실행할 수 없었던 테스트, 설계 결정 및 남은 위험을 보고하세요. 해당 작업에 명시적으로 승인되지 않았다면 Commit/Push/Merge하지 마세요.

## 필수 오류 및 동시성 테스트

- TX2 강제 ROLLBACK 후에도 TX1의 PROCESSING 마스터 ROW와 최초 이력이 유지되는지 확인합니다.
- TX2 정상 COMMIT 시 출금·입금 잔액, `account_entries` 2건, COMPLETED 마스터 및 이력이 원자적으로 반영되는지 확인합니다.
- 오류 또는 데드락 이후 부분 변경이 남지 않고 TX2가 암묵적으로 재실행되지 않으며, 전체 ROLLBACK을 확인한 경우에만 FAILED로 확정하는지 검증합니다.
- 동일 업무키의 동시 지급 요청에서 성공한 지급은 최대 1건인지 검증합니다.
- FAILED 확정 후 고객이 다시 요청하면 과거 이력을 보존하면서 새 UUID와 시도번호가 생성되는지 검증합니다.
- TX1 COMMIT 응답 유실 시 업무키/기존 마스터 및 이력을 확인하고, 중복 선점 또는 검증되지 않은 TX2 실행을 하지 않는지 검증합니다.
- TX2 COMMIT 응답 유실 시 다시 이체하거나 즉시 FAILED로 확정하지 않는지 검증합니다.
- 금지된 COMPLETED → FAILED/PROCESSING 및 REVIEW_REQUIRED → 고객 재시도를 포함한 상태 전이 테스트를 수행합니다.
- 변조된 지급금액, 상한 초과 금액, 다른 고객 소유의 수취계좌, 이벤트 지급계좌와 불일치하는 출금계좌, 잘못된 기간키를 거부하는지 검증합니다. 업무 시간대 정책 확정 후 기간 경계 변경 시점도 테스트합니다.
- TX4 NOWAIT 실제 실행 SQL과 JDBC 오류번호 3572를 검증합니다. 선행 TX2·TX3·재선점·TX4의 잠금을 유지한 상태에서 후속 TX4의 종료와 원장 보존을 확인합니다. TX4가 먼저 잠글 때 TX2·TX3의 기존 FOR UPDATE 대기도 관측합니다.
- 신규 지급 테스트뿐 아니라 기존 수신 이체 회귀 테스트도 실행합니다.

- FAILED 마스터에 대한 동시 고객 재요청에서 하나의 새 지급 시도만 선점하고 동일 `attempt_no`가 서로 다른 UUID에 배정되지 않는지 검증합니다.
- TX2/TX3 및 Step 8 대사의 경합에서 동일 UUID의 `tran_seq` 중복, 허용되지 않은 상태 전이, 이전 UUID의 지연 처리에 의한 새 시도 변경이 없는지 검증합니다.
- TX2 외부 물리 트랜잭션의 실제 격리수준 및 잠금 후 최신 MAX 조회를 확인하고 기존 `concurrentTransfersKeepBalanceAndSequence()`를 회귀 검증합니다. 실제 MySQL 독립 트랜잭션으로 실행하며 미실행을 PASS로 기록하지 않습니다.

## 테스트 주석 표준

- 단위·Repository·서비스 통합·동시성·장애 주입을 포함한 모든 신규 테스트에 적용합니다. Step 7-2·7-3·7-4, Step 8, Step 9도 같은 기준을 따릅니다. 테스트 클래스에는 검증 범위를, 각 테스트 메서드의 한국어 JavaDoc에는 목적, 검증 배경, 사전 조건, 기대 결과, 실패 시 정합성 위험을 작성합니다. 단순 검증은 같은 내용을 간결하게 작성합니다.
- 복잡한 테스트는 본문을 Given / When / Then 주석으로 구분합니다. 사전 원장 상태, 요청·잠금·장애 발생 조건, 검증하는 상태·예외·금융 불변조건을 설명합니다. 코드에서 바로 읽을 수 있는 동작의 반복 설명은 피합니다.
- 관련 테스트에서는 관찰한 물리적 트랜잭션 경계와 `REQUIRES_NEW`·`REQUIRED` 관계, flush와 실제 COMMIT·ROLLBACK, 비관적 잠금과 업무 UNIQUE, UUID의 원장 대응, FAILED와 COMMIT 불명확의 구분, TX1·TX2·TX3 상태 전이, UTC 처리일시와 KST 업무일자의 차이를 필요한 범위에서 명시합니다.
- 실제 DB 조회·커밋·롤백, Mock·Spy·Spring 콜백 예외 주입, 실제 네트워크 장애의 증거를 구분합니다. Assertion으로 관찰한 사실과 확인 범위를 기록하고, 실행하지 않은 상태 전이나 검증하지 않은 결과를 통과로 표현하지 않습니다.

## 로컬 검증 명령어

Windows PowerShell(Gradle Wrapper):

```powershell
.\gradlew.bat test
.\gradlew.bat test --tests "com.portfolio.payout.deposit.service.DepositTransferServiceIntegrationTest"
```

`test`는 테스트 작업을 실행하고 `--tests`는 지정한 테스트 클래스/메서드만 실행하도록 필터링합니다. 위에 명시한 통합 테스트는 **실제로 존재**하며 `@ActiveProfiles("local")`을 사용합니다. 격리된 Codex 환경에서 해당 로컬 설정이 제공된다고 가정하지 마세요. 통합 테스트에는 연결 가능한 MySQL, 적절한 local 프로파일 및 `DB_USERNAME`/`DB_PASSWORD` 환경변수가 필요합니다. 실행하지 못하거나 차단된 테스트는 해당 상태 그대로 보고하고 PASS로 표기하지 마세요.

## 응답 형식

다음 사항을 보고하세요: **(1) 목표와 요약, (2) 변경 파일, (3) 검증한 트랜잭션 및 금융 정합성 불변조건, (4) 실제 실행한 테스트와 결과, (5) 위험·불확실성, (6) 개발자 승인이 필요한 다음 작업.**
