# Event Payout System — New ChatGPT / Codex Handoff

> Updated: 2026-11-22 (KST). This is a **handoff snapshot**, not a claim that every local database or build is verified. Inspect the current GitHub branch, migrations, and executed tests before implementing changes.

## Source of truth and access

- GitHub repository: `raki-choi/event-payout-system` (private); code and committed Flyway SQL define the **implemented** state.
- Repository guidance: `ARCHITECTURE.md` (financial design), `DATABASE.md` (schema), `AGENTS.md` (Codex implementation/review rules), `HANDOFF.md` (current milestone).
- Private Notion design record titled **Event Payout System — A안 아키텍처·원장·트랜잭션 설계 기준서 v1.0** records decisions and rationale. Search for that page in the connected Notion workspace when authorized. Never guess text you cannot inspect.
- GitHub PR #1: V6 payout master and V7 history, merged to main on 2026-11-22.
- GitHub PR #2: removed automatic retry service and its tests, merged to main on 2026-11-22. Main commit at this handoff: `5b11dca8145114d1b3764e338a09fd48af08106b`. Verify current commit before new work.

## Already implemented

- Java 21, Spring Boot 4.1.2, Gradle, Spring Data JPA, MySQL 8.4 in local Docker (host port `3307`), Flyway V1–V7, JUnit tests.
- V1 CUSTOMERS, V2 ACCOUNTS, V3 ACCOUNT_ENTRIES, V4 EVENT_MAIN, V5 EVENT_PRODUCTS, V6 EVENTS_PAYOUTS, V7 EVENTS_PAYOUTS_HISTORY.
- Corresponding JPA entities, repositories, and existing unit/integration test files.
- `DepositTransferService.transfer(TransferCommand)` runs an atomic deposit transfer, locks account rows in account-number order, updates both balances, inserts DEBIT/CREDIT account entries. It uses `@Transactional(isolation = READ_COMMITTED)`.
- `DepositTransferRetryService` and `DepositTransferRetryServiceTest` **do not exist** after PR #2. Do **not** restore them or substitute a different automatic retry wrapper.
- User previously reported ledger test success; CI or fresh full-suite PASS is **not independently established**.

## Approved financial behavior (2026-11-22)

- **One-shot financial execution:** on a confirmed MySQL deadlock, do **not** automatically retry TX2, its inner transfer, or the same UUID.
- **TX1 (planned):** independently COMMIT a payout master PROCESSING record and an append-only PROCESSING history row. DB UNIQUE on `(customer_no,event_product_id,payout_period_key)` is authoritative for duplicate business claims. **If TX1 COMMIT acknowledgment is lost**, query existing business-key master/UUID/initial history before any further action; no duplicate claim or automatic TX2.
- **TX2 (planned):** in a new physical transaction, lock the payout master; verify PROCESSING/UUID; call existing deposit transfer within the **same DB transaction**; atomically COMMIT two balance updates, DEBIT/CREDIT account entries, COMPLETED master, and COMPLETED history.
- **TX3 (planned):** only after *complete TX2 rollback and confirmed nonpayment*, independently lock the master, verify UUID/state, and COMMIT FAILED + FAILED history. No automatic TX2 re-execution.
- **Unknown COMMIT result:** connection loss or missing acknowledgment is not proof of failure. Do not immediately write FAILED or pay again. Reconcile UUID, account entries, dates/accounts/amount; when inconclusive hold for REVIEW_REQUIRED.
- **Fresh customer re-request:** when the prior attempt is demonstrably FAILED/nonpaid, the same master business row may move to new PROCESSING attempt with a **new UUID** and increasing `attempt_no`; old history remains immutable.
- Historical rationale: reproduces the developer's prior real-world deposit operations policy. Choosing not to retry is a deliberate **business behavior**, not elimination of recovery/reconciliation.
- A shared event funding account creates a known Hot Row; no unapproved Redis/Kafka or batch settlement redesign.

## Important known risks, not implementation authorization

1. Existing V2 `accounts` DDL **does not include** `CHECK(balance >= 0)`; an earlier design summary suggested it did. Do not modify applied V2; any new migration requires approval.
2. V4 event date CHECK allows `start <= end`; do not silently change this policy.
3. Flyway V6 checksum mismatch occurred during development and was resolved by restoring the original script. **Do not modify already applied V1–V7 or run repair/clean.**
4. `events_payouts_history.tran_seq` is per UUID status-event sequence, **not** `account_entries.tran_seq`, which is per account/business date.
5. Hibernate `@Immutable` does not prohibit raw SQL UPDATE on the history table.
6. MySQL 1213 deadlock and 1205 lock wait timeout differ; ensure the **full TX2 transaction** actually rolled back before TX3, not just one failed statement.
7. Spring proxy boundaries, `REQUIRED` propagation, and self-invocation need integration tests. A nested transaction that commits the transfer separately from payout completion violates TX2 atomicity.
8. A test mocking an exception proves call count, **not** physical rollback, uncertain COMMIT handling, or correct TX3 behavior.
9. Financial state transitions are defined in `ARCHITECTURE.md`: COMPLETED is terminal; FAILED customer re-request requires confirmed nonpayment, a new UUID and increased `attempt_no`; REVIEW_REQUIRED prohibits automatic customer repayment.
10. **Unresolved before TX1 implementation:** the authoritative award amount/eligibility calculation (`payout_max_amount` is a cap only), the business date/timezone used for DAILY/MONTHLY period keys and `tran_date`, and validation of payout debit account against event funding account and credit account against customer owner. Codex must present alternatives and seek a developer decision instead of inventing rules.

## Next development stage — Step 7 (not implemented)

1. Confirm Git branch, Flyway validation, local MySQL availability, and existing full test suite.
2. Have Codex produce a **plan only** for TX1/TX2/TX3: proposed services/classes, Spring transaction boundaries, isolation, lock acquisition order, state transitions, no-retry behavior, failure classification, and exact integration test matrix. **No code changes during planning.**
3. Developer/ChatGPT review plan; ask for approval on any schema, policy, or status changes.
4. Implement one slice per reviewable PR: TX1 durable claim → TX2 atomic transfer/completion → TX3 confirmed failure → subsequent Step 8 reconciliation → concurrency and failure regression.
5. Capture genuine run output, test counts, Git Diff risk analysis, Codex/human decision history, and unresolved edge cases. Merge only after developer review.

## Suggested new ChatGPT session prompt

> Continue my financial backend portfolio `raki-choi/event-payout-system`. With the connected GitHub integration, inspect latest `main` and read the root `AGENTS.md`, `ARCHITECTURE.md`, `DATABASE.md`, `HANDOFF.md`, plus actual V1–V7 SQL, `DepositTransferService`, payout entities/repositories, and tests. Search the private connected Notion record named “Event Payout System — A안 아키텍처·원장·트랜잭션 설계 기준서 v1.0” for rationale. We explicitly removed automatic retry in PR #2: do not recreate it. First provide a **plan-only** Step 7 TX1/TX2/TX3 architecture, no code modifications; preserve independent TX1 COMMIT, single atomic TX2, independent TX3 only for certain rollback, and unknown-COMMIT reconciliation. Identify source-vs-doc discrepancies and a concrete integration test matrix.

## Suggested Codex plan-only prompt

> Read the repository root AGENTS.md, ARCHITECTURE.md, DATABASE.md, HANDOFF.md and current Git branch/source/test files. Do not modify files. Design the minimum-change TX1/TX2/TX3 payout implementation that reuses DepositTransferService in one physical TX2 transaction. There is **NO automatic deadlock retry**. Distinguish confirmed rollback from ambiguous COMMIT, prevent duplicate payments, preserve DB UNIQUE business idempotency and append-only history, and list full MySQL integration tests for every failure outcome, including TX1 acknowledgment loss and invalid payout amount/account/period inputs. Explain transaction proxy/propagation pitfalls and call out choices requiring developer approval. Do not edit Flyway V1–V7. Report assumptions, evidence, and unknowns.
