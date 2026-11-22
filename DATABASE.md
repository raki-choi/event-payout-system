# Event Payout System — Database Reference

> Reviewed: GitHub `main` migrations V1–V7 and entity/repository sources, 2026-11-22. This is a **schema reference**, not proof of live DB schema or test execution. Inspect the actual migration before altering SQL.

## 1. Seven physical tables

| Version | Table | Role and keys |
|---|---|---|
| V1 | `customers` | customer PK `customer_no`, status `ACTIVE/SUSPENDED/CLOSED`, index `(join_date,status)` |
| V2 | `accounts` | account PK `account_no`, FK `customer_no`, `balance BIGINT NOT NULL DEFAULT 0`; index `(customer_no)` |
| V3 | `account_entries` | PK `entry_id`, account FK; UNIQUE `(account_no,tran_date,tran_seq)`, indexes `(customer_no,tran_date,account_no)`, `(tran_uuid)` |
| V4 | `event_main` | PK `event_id`, event source-account FK; date interval, status, informational budget |
| V5 | `event_products` | PK `event_product_id`, event FK; UNIQUE `(event_id,product_code)` and `(event_id,event_product_id)` |
| V6 | `events_payouts` | PK `payout_id`; one business payout per customer/product/period |
| V7 | `events_payouts_history` | PK `payout_history_id`; append-only status history for each payment attempt UUID |

These tables are MySQL InnoDB/utf8mb4; timestamps use `DATETIME(6)`.

## 2. V6 EVENTS_PAYOUTS — 15 columns

| Column | Type | Meaning |
|---|---|---|
| payout_id | BIGINT AUTO_INCREMENT PK | Master ID |
| event_id | BIGINT NOT NULL | Event ID |
| event_product_id | BIGINT NOT NULL | Product ID |
| customer_no | VARCHAR(20) NOT NULL | Beneficiary |
| payout_period_key | VARCHAR(10) NOT NULL | `ONCE` / `YYYY-MM` / `YYYY-MM-DD` |
| debit_account_no | VARCHAR(30) NOT NULL | Funding account |
| credit_account_no | VARCHAR(30) NOT NULL | Recipient account |
| tran_uuid | BINARY(16) NOT NULL | Current real transfer attempt |
| tran_date | DATE NOT NULL | Business date |
| payout_amount | BIGINT NOT NULL | Fixed amount; CHECK > 0 |
| payout_status | VARCHAR(20) NOT NULL | PROCESSING / COMPLETED / FAILED / REVIEW_REQUIRED |
| processing_started_datetime | DATETIME(6) NOT NULL | Attempt start |
| completed_datetime | DATETIME(6) NULL | Success confirmation |
| created_datetime | DATETIME(6) NOT NULL | Initial insert |
| updated_datetime | DATETIME(6) NOT NULL | Last change |

- **Business UNIQUE:** `(customer_no,event_product_id,payout_period_key)`. Same business payout keeps one master row across approved customer-initiated attempts.
- **FKs:** `(event_id,event_product_id)` → `event_products(event_id,event_product_id)`; `customer_no` → `customers`; debit/credit account numbers → `accounts(account_no)`.
- **Indexes:** `(event_id,event_product_id,tran_date)`, `(tran_date,payout_status,processing_started_datetime)`, `(payout_status,processing_started_datetime)`, `(tran_uuid)`.
- DB CHECK enforces amount positive and supported status. The schema does not validate the period-key format or legal transitions.
- Master UUID index is **nonunique**; a UUID identifies an *attempt*, not a business idempotency key.
- **Application-level validations not guaranteed by the schema:** `debit_account_no` must match the corresponding `event_main.event_account`; `credit_account_no` must belong to `customer_no`. Existing FKs validate account existence, not these business relationships.
- V5 `payout_max_amount` is an **upper bound**, not the actual award. The server must determine/verify the entitlement amount and enforce `0 < payout_amount <= payout_max_amount`. **Authoritative award calculation and eligibility source remain undecided**: do not infer a fixed payout or trust a client amount.
- `payout_period_key` is a business key to derive using the product payout cycle. DB V6 does not enforce the format. The business calendar/timezone for ONCE/MONTHLY/DAILY boundaries and `tran_date` must be agreed before implementation; this document does not silently choose UTC or KST.
- State transition validation is an application responsibility, not enforced by the V6 status CHECK. See `ARCHITECTURE.md` for the proposed transition matrix and transaction guard conditions.

## 3. V7 EVENTS_PAYOUTS_HISTORY — 16 columns

| Column | Type | Meaning |
|---|---|---|
| payout_history_id | BIGINT AUTO_INCREMENT PK | History row |
| tran_date | DATE NOT NULL | Business date |
| payout_id | BIGINT NOT NULL | V6 FK |
| attempt_no | INT UNSIGNED NOT NULL | Customer attempt number (CHECK > 0) |
| tran_uuid | BINARY(16) NOT NULL | Attempt UUID |
| tran_seq | INT UNSIGNED NOT NULL | Event sequence per UUID (CHECK > 0) |
| tran_status | VARCHAR(20) NOT NULL | PROCESSING / COMPLETED / FAILED / REVIEW_REQUIRED |
| error_code | VARCHAR(30) NULL | Failure code |
| error_message | VARCHAR(255) NULL | Failure detail |
| customer_no | VARCHAR(20) NOT NULL | Snapshot of business key |
| event_product_id | BIGINT NOT NULL | Snapshot of business key |
| payout_period_key | VARCHAR(10) NOT NULL | Snapshot of business key |
| processed_by_type | VARCHAR(20) NOT NULL | CUSTOMER / SYSTEM / OPERATOR |
| processed_by_id | VARCHAR(64) NOT NULL | Actor ID |
| created_datetime | DATETIME(6) NOT NULL | Insert time |
| updated_datetime | DATETIME(6) NOT NULL | Same as created at insert |

- UNIQUE **`(tran_uuid,tran_seq)`**; `tran_status` is intentionally not in this key.
- FK `payout_id` → `events_payouts(payout_id)`.
- Index `(tran_date,tran_status)` and `(payout_id,attempt_no)`. No redundant history business-key index.
- First attempt example: UUID A / attempt 1 / seq 1 PROCESSING; after failure UUID A / attempt 1 / seq 2 FAILED; **only a distinct customer request** may create UUID B / attempt 2 / seq 1 PROCESSING.
- `account_entries.tran_seq` is *per account and date* and is unrelated to history's *per UUID* sequence.
- `EventPayoutHistory` JPA `@Immutable` is a Hibernate-layer safeguard, not a DB write prohibition.

## 4. Current discrepancies / care points

1. V2 `accounts` physically lacks `CHECK(balance >= 0)` even though an earlier design summary included it. Java balance checks are not DB-wide enforcement. A future approved migration (V8+) would be required; **do not alter applied V2**.
2. V4 event time CHECK is `event_start_datetime <= event_end_datetime` (allows equality).
3. V7 FK does not by itself ensure history's copied customer/product/period equals the master. `EventPayoutHistory.fromPayout()` copies fields, but direct SQL requires caution.
4. V7 UNIQUE does not guarantee contiguous `tran_seq`. The TX service must assign sequence under a correct locking strategy.
5. The shared funding account is an intentional Hot Row. Account number lock ordering limits deadlock opportunities, not serialization.
6. Application JDBC config includes `connectionTimeZone=UTC`, but this does **not** select the business calendar/date used for payout period keys. Store instants and business dates consistently only after confirming the intended Korea business-date policy.

## 5. Flyway discipline and read-only verification

**Never edit V1–V7 migrations after application**; V6 checksum mismatch previously required restoring the original. Do not repair metadata to conceal drift. New approved schema changes require new V8+ scripts.

```sql
SELECT installed_rank, version, description, script, checksum, success
FROM flyway_schema_history ORDER BY installed_rank;
SHOW CREATE TABLE events_payouts;
SHOW CREATE TABLE events_payouts_history;
```

The SQL above inspects current DB schema; it does not change it. Keep `DB_USERNAME` and `DB_PASSWORD` out of documentation and logs.
