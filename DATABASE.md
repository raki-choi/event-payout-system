# Event Payout System — 데이터베이스 기준 문서

> 검토 기준: 2026-11-22 GitHub `main`의 마이그레이션 V1–V7 및 Entity/Repository 소스. 이 문서는 **스키마 참조 문서**이며 실제 DB 스키마 또는 테스트 실행 완료의 증거가 아닙니다. SQL 변경 전에는 실제 마이그레이션을 확인하세요.

## 1. 물리 테이블 7개

| 버전 | 테이블 | 역할 및 키 |
|---|---|---|
| V1 | `customers` | 고객 PK `customer_no`, 상태 `ACTIVE/SUSPENDED/CLOSED`, 인덱스 `(join_date,status)` |
| V2 | `accounts` | 계좌 PK `account_no`, FK `customer_no`, `balance BIGINT NOT NULL DEFAULT 0`, 인덱스 `(customer_no)` |
| V3 | `account_entries` | PK `entry_id`, 계좌 FK, UNIQUE `(account_no,tran_date,tran_seq)`, 인덱스 `(customer_no,tran_date,account_no)` 및 `(tran_uuid)` |
| V4 | `event_main` | PK `event_id`, 이벤트 지급계좌 FK, 기간·상태·참고용 예산 |
| V5 | `event_products` | PK `event_product_id`, 이벤트 FK, UNIQUE `(event_id,product_code)` 및 `(event_id,event_product_id)` |
| V6 | `events_payouts` | PK `payout_id`, 고객·상품·기간별 하나의 업무 지급 건 |
| V7 | `events_payouts_history` | PK `payout_history_id`, 지급 시도 UUID별 상태 변경 이력(INSERT 전용) |

모든 테이블은 MySQL InnoDB/utf8mb4 기반이며 일시 컬럼에는 `DATETIME(6)`을 사용합니다.

## 2. V6 EVENTS_PAYOUTS — 컬럼 15개

| 컬럼 | 타입 | 의미 |
|---|---|---|
| payout_id | BIGINT AUTO_INCREMENT PK | 지급 마스터 ID |
| event_id | BIGINT NOT NULL | 이벤트 ID |
| event_product_id | BIGINT NOT NULL | 상품 ID |
| customer_no | VARCHAR(20) NOT NULL | 지급 대상 고객 |
| payout_period_key | VARCHAR(10) NOT NULL | `ONCE` / `YYYY-MM` / `YYYY-MM-DD` |
| debit_account_no | VARCHAR(30) NOT NULL | 지급 출금계좌 |
| credit_account_no | VARCHAR(30) NOT NULL | 수취계좌 |
| tran_uuid | BINARY(16) NOT NULL | 현재 실제 이체 시도 |
| tran_date | DATE NOT NULL | 거래 업무일자 |
| payout_amount | BIGINT NOT NULL | 확정 지급금액, CHECK > 0 |
| payout_status | VARCHAR(20) NOT NULL | PROCESSING / COMPLETED / FAILED / REVIEW_REQUIRED |
| processing_started_datetime | DATETIME(6) NOT NULL | 지급 시도 시작일시 |
| completed_datetime | DATETIME(6) NULL | 성공 확정일시 |
| created_datetime | DATETIME(6) NOT NULL | 최초 INSERT 일시 |
| updated_datetime | DATETIME(6) NOT NULL | 최종 변경일시 |

- **업무 UNIQUE:** `(customer_no,event_product_id,payout_period_key)`. 승인된 별도 고객 재거래에서도 동일 업무 지급 건은 하나의 마스터 ROW를 유지합니다.
- **FK:** `(event_id,event_product_id)` → `event_products(event_id,event_product_id)`; `customer_no` → `customers`; 출금/입금 계좌번호 → `accounts(account_no)`.
- **인덱스:** `(event_id,event_product_id,tran_date)`, `(tran_date,payout_status,processing_started_datetime)`, `(payout_status,processing_started_datetime)`, `(tran_uuid)`.
- DB CHECK는 지급금액 양수 및 허용 상태를 강제합니다. 현재 스키마는 기간키 형식이나 적법한 상태 전이를 검증하지 않습니다.
- 지급 마스터의 UUID 인덱스는 **비고유**입니다. UUID는 *실제 지급 시도*를 구분하며 업무 멱등키가 아닙니다.
- **스키마만으로 보장되지 않는 애플리케이션 검증:** `debit_account_no`가 해당 `event_main.event_account`와 같아야 하며, `credit_account_no`는 `customer_no`의 소유 계좌여야 합니다. 현재 FK는 계좌 존재 여부를 검증할 뿐 이러한 업무 관계까지 보장하지 않습니다.
- 일일 캐시 TX1은 V5의 `payout_max_amount`를 상한으로 사용해 1원부터 상한까지 균등 추첨합니다. 커밋된 최초 `payout_amount`는 이후 처리에서 고정합니다.
- 일일 캐시의 `payout_period_key`와 `tran_date`는 최초 접수 시각의 KST 날짜로 고정합니다. `DATETIME(6)`은 UTC 저장 규약을 따릅니다. V6의 제약조건은 기간키 형식을 강제하지 않습니다.
- 상태 전이 검증은 V6의 상태 CHECK가 아니라 애플리케이션이 담당합니다. 제안된 상태 전이표와 트랜잭션 보호 조건은 `ARCHITECTURE.md`를 참고하세요.

## 3. V7 EVENTS_PAYOUTS_HISTORY — 컬럼 16개

| 컬럼 | 타입 | 의미 |
|---|---|---|
| payout_history_id | BIGINT AUTO_INCREMENT PK | 지급이력 ROW |
| tran_date | DATE NOT NULL | 거래 업무일자 |
| payout_id | BIGINT NOT NULL | V6 마스터 FK |
| attempt_no | INT UNSIGNED NOT NULL | 고객 지급 시도번호(CHECK > 0) |
| tran_uuid | BINARY(16) NOT NULL | 시도 UUID |
| tran_seq | INT UNSIGNED NOT NULL | UUID별 상태 이벤트 순번(CHECK > 0) |
| tran_status | VARCHAR(20) NOT NULL | PROCESSING / COMPLETED / FAILED / REVIEW_REQUIRED |
| error_code | VARCHAR(30) NULL | 오류코드 |
| error_message | VARCHAR(255) NULL | 오류 상세 |
| customer_no | VARCHAR(20) NOT NULL | 업무키 스냅샷 |
| event_product_id | BIGINT NOT NULL | 업무키 스냅샷 |
| payout_period_key | VARCHAR(10) NOT NULL | 업무키 스냅샷 |
| processed_by_type | VARCHAR(20) NOT NULL | CUSTOMER / SYSTEM / OPERATOR |
| processed_by_id | VARCHAR(64) NOT NULL | 처리 주체 ID |
| created_datetime | DATETIME(6) NOT NULL | INSERT 일시 |
| updated_datetime | DATETIME(6) NOT NULL | INSERT 시 created와 동일 |

- UNIQUE **`(tran_uuid,tran_seq)`**. `tran_status`를 이 고유키에 포함하지 않는 것은 의도적인 결정입니다.
- FK `payout_id` → `events_payouts(payout_id)`.
- 인덱스 `(tran_date,tran_status)` 및 `(payout_id,attempt_no)`. 별도의 중복 업무키 인덱스는 두지 않습니다.
- 최초 시도 예: UUID A / 시도 1 / 순번 1 PROCESSING → 실패 후 UUID A / 시도 1 / 순번 2 FAILED → **별도의 고객 요청에 한해** UUID B / 시도 2 / 순번 1 PROCESSING 생성 가능.
- `account_entries.tran_seq`는 *계좌·일자별* 순번이며 지급이력의 *UUID별* 상태 이벤트 순번과 다릅니다.
- JPA의 `EventPayoutHistory`에 선언된 `@Immutable`은 Hibernate 계층의 보호 장치이며, DB 차원의 쓰기 금지는 아닙니다.

## 4. 현재 설계와 구현의 차이 및 주의사항

1. 실제 V2 `accounts`에는 이전 설계 요약에 포함되었던 `CHECK(balance >= 0)`가 없습니다. Java의 잔액 검증은 DB 전체의 제약조건과 동일하지 않습니다. 이를 추가하려면 승인된 신규 마이그레이션(V8 이상)이 필요하며 **이미 적용된 V2를 수정하면 안 됩니다**.
2. V4의 이벤트 일시 CHECK는 `event_start_datetime <= event_end_datetime`이므로 시작과 종료 시각이 같아도 허용합니다.
3. V7의 FK만으로는 이력에 복사한 고객·상품·기간이 마스터와 동일한지 보장할 수 없습니다. `EventPayoutHistory.fromPayout()`은 필드를 복사하지만 직접 SQL을 사용할 때는 주의가 필요합니다.
4. V7의 UNIQUE만으로 연속된 `tran_seq` 값을 보장할 수 없습니다. TX 서비스에서 올바른 잠금 전략으로 순번을 발급해야 합니다.
5. 공통 지급계좌는 의도적으로 감수한 Hot Row입니다. 계좌번호 순서 잠금은 데드락 가능성을 완화하지만 직렬 처리를 없애지 않습니다.
6. MySQL 기본 및 JDBC 세션은 UTC로 설정합니다. 일일 캐시의 업무일은 서버 접수 시각을 KST로 변환해 계산합니다. 기존 `DATETIME(6)` 데이터의 저장 규약 변경은 별도 검토 대상입니다.

## 계좌 버전과 쓰기 규칙

V8은 `accounts.version BIGINT NOT NULL DEFAULT 0`을 추가한다. Hibernate의 JPA `@Version`이 잔액과 상태를 포함한 계좌 변경의 버전을 관리한다. 버전은 계좌별 충돌 감지에 쓰이며 거래순번과는 별도다.

일반 이체와 지급 TX2는 계좌번호 오름차순으로 비관적 잠금을 잡는다. 상위 트랜잭션에서 앞서 읽은 계좌의 버전이 DB와 다르면 같은 물리 트랜잭션 전체를 롤백한다. 일반 이체가 기존 트랜잭션에 참여하는 경우 실제 격리 수준은 호출자가 정한다. 이체에 참여하는 호출자는 READ COMMITTED를 사용한다.

소스의 계좌 쓰기는 일반 이체의 JPA 변경 감지를 사용한다. 향후 직접 SQL·벌크 쓰기를 추가할 경우 기대 버전을 WHERE에 포함하고 같은 문장에서 버전을 증가시켜야 한다. 갱신 행 수가 예상과 다르면 관련 물리 트랜잭션 전체를 롤백한다. 구버전 쓰기는 버전을 관리하지 않으므로 실제 DB 전환에서는 모든 기존 계좌 쓰기를 중단한 후 V8을 적용하고 신버전을 기동한다.

## 계좌원장 UUID와 V9 적용

V9에서 `account_entries`의 UUID 단일 인덱스를 `UNIQUE (tran_uuid, tran_type)`으로 교체한다. 계좌별 거래일자·순번 UNIQUE는 유지한다. 이체는 같은 UUID에 DEBIT 음수와 CREDIT 양수 각 1행을 원자적으로 기록한다. 복합 UNIQUE는 같은 UUID와 거래종류의 중복을 막는다. 거래종류, 금액 부호·일치, 입출금 쌍의 완전성은 이체 경로와 대사에서 검증한다.

V9는 [읽기 전용 진단 SQL](src/main/resources/db/diagnostics/account_entry_pair_anomalies.sql)로 기존 원장을 검사한 다음 단일 ALTER를 실행한다. 적용 전 계좌원장 쓰기를 중단하고 진단 결과를 확인한다. 같은 UUID의 행 수, 거래종류와 부호, 합계, 계좌·거래일·소유자가 일관되지 않으면 인덱스 변경 전에 중단한다. 해당 UUID의 보존 및 원인 조사 후 재적용 판단은 운영 검토를 따른다.

일반 이체는 기존 확정 UUID를 사전 조회로 거절한다. 서로 다른 계좌쌍이 함께 도달할 수 있는 경쟁은 DB가 제어한다. MySQL 1062의 실제 제약명이 확인되면 UUID 중복과 계좌별 순번 중복을 구분하고 상위 물리 트랜잭션의 롤백을 보장한다. 지급 실패 확정과 대사는 기존 TX3·TX4 증거 규칙을 적용한다.

## 5. Flyway 관리 원칙과 읽기 전용 확인

**DB에 적용된 V1–V7 마이그레이션은 수정하지 마세요.** 과거 V6의 체크섬 불일치는 원래 파일을 복원하여 해결했습니다. 이력 차이를 숨기기 위해 메타데이터를 `repair`하지 마세요. 승인된 스키마 변경은 V8 이상 신규 SQL로 작성해야 합니다.

```sql
SELECT installed_rank, version, description, script, checksum, success
FROM flyway_schema_history ORDER BY installed_rank;
SHOW CREATE TABLE events_payouts;
SHOW CREATE TABLE events_payouts_history;
```

위 SQL은 현재 DB 스키마를 조회할 뿐 변경하지 않습니다. `DB_USERNAME`과 `DB_PASSWORD` 값을 문서나 로그에 노출하지 마세요.

### Local Development Setup

`.env.example`을 `.env`로 복사한다. `MYSQL_DATABASE=event_payout`을 유지하고 `MYSQL_USER`에 개발용 MySQL 앱 계정을 지정한다. `MYSQL_ROOT_PASSWORD`와 `MYSQL_PASSWORD`에는 각각 별도의 로컬 비밀번호를 설정한다. 이 값은 새 개발 볼륨 초기화에 적용된다. 기존 볼륨에는 현재 설정된 계정을 사용한다.

Gradle을 실행하는 셸에 `DB_USERNAME`과 `DB_PASSWORD`를 설정한다. 각각 개발용 `.env`의 `MYSQL_USER`와 `MYSQL_PASSWORD`에 대응한다. Compose의 `--env-file` 설정은 Gradle 실행 셸의 환경변수를 설정하지 않으므로 두 값을 셸에서 별도로 내보낸다. 자격 파일과 비밀번호는 비공개로 관리한다.
