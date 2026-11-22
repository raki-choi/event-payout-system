# Codex instructions — Event Payout System

> Scope: this repository. These instructions govern AI implementation and review; they are **not** permission to revise economic/financial policy or push changes without authorization.

## Project background

- Java 21, Spring Boot 4.1.2, Gradle, MySQL 8.4/InnoDB, JPA, Flyway V1–V7, JUnit.
- First read `ARCHITECTURE.md`, `DATABASE.md`, `HANDOFF.md`, related migrations and actual Java code. Do not treat documentation as proof that a planned feature has been implemented.
- Existing `DepositTransferService.transfer(TransferCommand)`: account-number ordered pessimistic row locks, balance debit/credit and two ACCOUNT_ENTRIES; Spring `@Transactional(isolation = READ_COMMITTED)`, standard `REQUIRED` propagation.
- **GitHub PR #2 removed `DepositTransferRetryService` and `DepositTransferRetryServiceTest`. Do not recreate or reference them.**

## Mandatory invariants and prohibited behaviors

1. Business idempotency is DB UNIQUE `(customer_no,event_product_id,payout_period_key)`. A preliminary SELECT alone is not sufficient to guarantee uniqueness under concurrency.
2. TX1 independently commits PROCESSING master + seq 1 PROCESSING history. TX2 transfer balances + DEBIT/CREDIT entries + COMPLETED master + COMPLETED history share **one physical DB transaction**. TX3 is a **separate transaction** that only records proven rolled-back failures.
3. **Never automatically retry the same TX2/transfer after a deadlock.** No retry loop, `@Retryable`, backoff, or alternate wrapper. Confirmed MySQL deadlock (typically error 1213/SQLSTATE 40001) → TX2 full rollback → TX3 FAILED; a fresh *customer-initiated* request may start another UUID/attempt only after confirmed FAILED/nonpayment.
4. **Uncertain COMMIT outcomes** (e.g., connection lost near COMMIT) cannot be assumed FAILED or retried. Reconcile UUID, paired account entries, account/amount/date evidence; if inconclusive set REVIEW_REQUIRED. **Do not retransfer** during reconciliation.
5. Distinguish deadlock 1213 from lock wait timeout 1205, which may roll back a statement rather than the entire DB transaction. Only finalize TX3 once TX2 transaction termination and full rollback are proven.
6. Use existing consistent account-number lock order. A shared funding account Hot Row remains a known concurrency bottleneck.
7. `events_payouts_history` is append-only. `attempt_no` counts newly initiated customer payment attempts; history `tran_seq` counts status events for one UUID; `account_entries.tran_seq` counts entries per account/date.
8. Do not mutate customer, product, business period, fixed payout amount, debit/credit accounts between attempts for one payout. The master stays one row.
9. `event_main.event_amount` is informational, not an atomic decrementable budget counter. Do not silently implement budget reservations.
10. Do not edit already applied Flyway V1–V7, run Flyway `repair`/`clean`, drop tables, force-push, erase tests, change permissions, or add schema migrations without explicit scope approval.
11. No unauthorized Redis, Kafka, cloud deployment, queues, accounting redesign, new frameworks or unrelated refactors.
12. Do not reveal secret values or include .env files in diffs. `@Immutable` is not SQL-level immutable storage.
13. **TX1 unknown COMMIT result is also an idempotency hazard:** on lost acknowledgment, look up the existing master by business key and verify UUID / initial history before deciding whether the claim succeeded. Do not blindly insert again or automatically start TX2; keep unresolved cases pending reconciliation.
14. Enforce the state transition matrix in `ARCHITECTURE.md`. In particular COMPLETED is terminal for ordinary customer requests, FAILED → PROCESSING needs verified nonpayment + new UUID/attempt, and REVIEW_REQUIRED cannot trigger automated customer repayment.
15. Server-side validation must compare the payout debit account to the event funding account and verify recipient account ownership. `payout_max_amount` is a cap, not a fixed award. Do not trust a client-supplied amount or period key without an approved server-side entitlement rule. **Payout amount source/formula, business-date timezone and period cutoff remain open decisions**; request a decision in plan-only work, do not invent one.
16. Do not classify every caught `RuntimeException` as a confirmed TX2 rollback; differentiate TX1 uncertain COMMIT, TX2 confirmed full rollback, and TX2 uncertain COMMIT outcome. Only call TX3 after the outer transaction has fully exited and nonpayment is established.

## Working process

1. **Read source and prepare plan:** state goal, exact files, transaction boundaries, concurrency races, rollback/unknown-outcome distinctions, and test acceptance criteria. Seek approval if changing financial policy, schema, status model, or lock order.
2. **Implement one vertical slice on a feature branch:** first TX1, then TX2, then TX3; leave Step 8 reconciliation as a separate milestone but do not misclassify uncertain outcomes in Step 7.
3. **Run tests, do not invent PASS:** execute focused and full Gradle tests with actual stdout/stderr and document whether MySQL was reachable. The user's local MySQL uses 127.0.0.1:3307; do not pretend an isolated environment has this DB.
4. **Review Git diff:** analyze double payment, lost/partial commit, Spring proxy/self-invocation, transaction propagation/isolation, lock order, UUID/state transitions and Flyway checksum integrity.
5. **Report before PR merge:** changed files, behavior, test evidence, failing/blocked tests, design decisions and residual risks. Do not commit/push/merge unless explicitly authorized for the task.

## Required failure and concurrency tests

- TX1 durable PROCESSING row and first history survive forced TX2 rollback.
- TX2 successful COMMIT is atomic across source/recipient balances, two `account_entries`, COMPLETED master and history.
- No partial writes after error or deadlock, no implicit re-execution of TX2, and FAILED only when full rollback is known.
- Concurrent same-business-key payout requests produce at most one successful payment.
- A confirmed FAILED/customer re-request creates a new UUID and attempt number without destroying previous history.
- TX1 COMMIT acknowledgment lost: inspect business key / existing master and history, do not duplicate the claim or issue an unverified TX2.
- TX2 COMMIT acknowledgment lost: do not issue another transfer and do not immediately finalize FAILED.
- State transition tests including prohibited COMPLETED → FAILED/PROCESSING and REVIEW_REQUIRED → customer retry.
- Reject tampered payout amount, over-cap payments, a recipient account owned by a different customer, mismatched event funding account, and malformed period key; test period rollover after business timezone policy is chosen.
- Live TX2 versus reconciliation must not incorrectly finalize failure.
- Run preexisting deposit-transfer regression tests as well as new payout tests.

## Local verification commands

Windows PowerShell (Gradle Wrapper):
```powershell
.\gradlew.bat test
.\gradlew.bat test --tests "com.portfolio.payout.deposit.service.DepositTransferServiceIntegrationTest"
```
`test` runs the test task; `--tests` filters to specified test classes/methods. The referenced integration test **actually exists** and uses `@ActiveProfiles("local")`; do not assume its local configuration is supplied in an isolated Codex environment. Actual integration tests need reachable MySQL, a suitable local profile, and configured `DB_USERNAME`/`DB_PASSWORD` environment variables. Report skipped/blocked tests as such, never PASS.

## Response format

Report: **(1) goal and summary, (2) files changed, (3) transaction and money invariants verified, (4) exact executed tests and results, (5) risks/unknowns, (6) next work requiring human approval.**
