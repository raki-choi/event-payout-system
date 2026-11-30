package com.portfolio.payout.event.service;

import com.portfolio.payout.testsupport.CommittedFixtures;
import com.portfolio.payout.testsupport.IsolatedMysqlTest;
import com.portfolio.payout.testsupport.TestMysql;
import com.portfolio.payout.deposit.service.DepositTransferService;
import com.portfolio.payout.deposit.service.TransferCommand;
import com.portfolio.payout.deposit.service.TransferConflictException;
import com.portfolio.payout.event.domain.EventPayoutHistory;
import com.portfolio.payout.event.repository.EventPayoutHistoryRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.CLAIMED;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.COMPLETED;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.EXISTING;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.OUTCOME_PENDING;
import static com.portfolio.payout.event.service.PayoutExecutionException.FailureRecordOutcome.NOT_ATTEMPTED;
import static com.portfolio.payout.event.service.PayoutExecutionException.FailureRecordOutcome.RECORDED;
import static com.portfolio.payout.event.service.PayoutExecutionException.Outcome.OUTCOME_UNKNOWN;
import static com.portfolio.payout.event.service.PayoutExecutionException.Outcome.ROLLED_BACK;
import static com.portfolio.payout.event.service.PayoutExecutionException.Reason.DEADLOCK;
import static com.portfolio.payout.event.service.PayoutExecutionException.Reason.LOCK_TIMEOUT;
import static com.portfolio.payout.event.service.PayoutExecutionException.Reason.OTHER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MySQL에서 TX1 독립 커밋과 TX2 단일 커밋의 경계를 검증한다. 장애 위치·시간·난수는
 * 테스트에서 제어하고, 지급 원장과 계좌 원장의 커밋·롤백은 실제 DB의 독립 JDBC 연결에서 관찰한다.
 */
@IsolatedMysqlTest
@TestPropertySource(properties = "payout.test.evidence-group=tx2")
@Execution(ExecutionMode.SAME_THREAD)
@SpringBootTest
class PayoutExecutionIntegrationTest {

    private static final long AMOUNT = 100;
    private static final Instant RECEPTION = Instant.parse("2026-11-24T14:55:00Z");
    private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 11, 24);

    @Autowired ApplicationContext context;
    private EventPayoutService service;
    @MockitoSpyBean PayoutClaimService claims;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @PersistenceContext EntityManager entityManager;
    @MockitoBean Clock payoutClock;
    @MockitoBean SecureRandom payoutRandom;
    @MockitoSpyBean PayoutExecutionService execution;
    @MockitoSpyBean DepositTransferService transfers;
    @MockitoSpyBean EventPayoutHistoryRepository histories;

    JdbcTemplate observer;
    String customer;
    String otherCustomer;
    String funder;
    String debit;
    String credit;
    String otherCredit;
    String guard;
    long eventId;

    @Autowired TestMysql testMysql;
    private CommittedFixtures fixtures;
    private long productId;
    // 지급 마스터/이력의 이상 증거는 행 단위 후처리 대신 검수 DB에 보존한다.
    private boolean retainInjectedEvidence;

    @BeforeEach
    void setUp() {
        productId = java.util.concurrent.ThreadLocalRandom.current().nextLong(1L << 40, 1L << 52);
        observer = testMysql.directJdbc();
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        customer = "TC" + suffix;
        otherCustomer = "TO" + suffix;
        funder = "TF" + suffix;
        debit = "D-" + suffix;
        credit = "C-" + suffix;
        otherCredit = "O-" + suffix;
        guard = "G-" + suffix;
        fixtures = new CommittedFixtures(jdbc);
        fixtures.create(() -> {
            insertCustomer(customer);
            insertCustomer(otherCustomer);
            insertCustomer(funder);
            insertAccount(debit, funder, 10000);
            insertAccount(credit, customer, 500);
            insertAccount(otherCredit, otherCustomer, 500);
            insertAccount(guard, funder, 0);

            var key = new GeneratedKeyHolder();
            jdbc.update(connection -> {
                var statement = connection.prepareStatement("""
                        INSERT INTO event_main (
                            event_dept_code, event_type, event_year, event_name, event_status,
                            event_start_datetime, event_end_datetime, event_account,
                            event_amount, created_datetime, updated_datetime
                        ) VALUES ('TEST', 'CASH', 2026, '일일 캐시 지급 이벤트', 'ACTIVE',
                            '2026-11-01 00:00:00', '2026-12-31 14:59:00', ?, 0,
                            UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                        """, Statement.RETURN_GENERATED_KEYS);
                statement.setString(1, debit);
                return statement;
            }, key);
            eventId = Objects.requireNonNull(key.getKey()).longValue();
            jdbc.update("""
                    INSERT INTO event_products (
                        event_product_id, event_id, product_code, product_name, product_status,
                        payout_cycle, payout_max_amount, created_datetime, updated_datetime
                    ) VALUES (?, ?, 'TX2', '일일캐시', 'ACTIVE', 'DAILY', ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """, productId, eventId, 500);
            return new CommittedFixtures.Owner(List.of(customer, otherCustomer, funder), eventId, productId);
        });
        service = PayoutFixtureRequests.forProduct(context, productId);
        when(payoutClock.instant()).thenReturn(RECEPTION);
        when(payoutRandom.nextLong(500L)).thenReturn(AMOUNT - 1);
    }

    @AfterEach
    void cleanTestFixtures() {
        if (fixtures != null && !retainInjectedEvidence) {
            fixtures.clean();
        }
    }

    /**
     * <p><strong>목적</strong> TX2의 물리적 격리수준과 네 가지 원장 변경의 공동 커밋을 확인한다.</p>
     * <p><strong>검증 배경</strong> REQUIRED 이체가 먼저 커밋되면 마스터 완료 없이 잔액만 바뀔 수 있다.</p>
     * <p><strong>사전 조건</strong> 잔액 10,000원과 500원의 계좌에 100원 지급을 선점하고 완료 이력 flush를 관찰한다.</p>
     * <p><strong>기대 결과</strong> READ-COMMITTED인 TX2 안에서만 네 변경이 보이다가 서비스 반환 후 독립 연결에서도 함께 보인다.</p>
     * <p><strong>정합성 위험</strong> 잔액·원장·지급 상태가 서로 다른 시점에 확정되면 대사 결과가 어긋날 수 있다.</p>
     */
    @Test
    void commitsTransferMasterAndHistoryTogetherAtReadCommitted() {
        // Given. 완료 이력 flush 직후 같은 트랜잭션과 독립 연결의 관측값을 비교한다.
        afterHistoryFlush(entry -> {
            if ("COMPLETED".equals(entry.getTranStatus())) {
                assertThat(jdbc.queryForObject("SELECT @@session.transaction_isolation", String.class))
                        .isEqualTo("READ-COMMITTED");
                assertCompleted(jdbc, entry.getPayoutId(), entry.getTranUuid(), credit);
                assertProcessing(observer, entry.getPayoutId(), entry.getTranUuid());
                assertThat(balance(observer, debit)).isEqualTo(10000);
                assertThat(balance(observer, credit)).isEqualTo(500);
            }
        });

        // When. TX1 선점 COMMIT 이후 TX2를 호출하는 정상 진입점을 사용한다.
        var result = service.requestCheckIn(customer);

        // Then. 동일 UUID, 양쪽 잔액, 원장 두 건 및 완료 이력이 독립 연결에 반영된다.
        assertThat(result.outcome()).isEqualTo(COMPLETED);
        assertCompleted(observer, result.payoutId(), result.tranUuid(), credit);
        verify(transfers).transfer(new TransferCommand(debit, credit, AMOUNT, result.tranUuid(), BUSINESS_DATE));
        verify(payoutRandom).nextLong(500L);
    }

    /**
     * <p><strong>목적</strong> 이체 호출이 끝난 뒤 마스터 완료 전에 생긴 업무 오류의 롤백 범위를 검증한다.</p>
     * <p><strong>검증 배경</strong> 이체 SQL이 DB에 전달돼도 외부 TX2가 실패하면 전체 이체를 되돌려야 한다.</p>
     * <p><strong>사전 조건</strong> 완료 시각을 계산하는 Clock 호출 시점에 이체가 보이는지 확인하고 예외를 주입한다.</p>
     * <p><strong>기대 결과</strong> TX2 ROLLED_BACK과 TX3 RECORDED를 보고한다. 최초 이력은 보존되고 잔액과 계좌원장은 원복된다.</p>
     * <p><strong>정합성 위험</strong> 이체가 먼저 확정되면 완료 상태가 없는 지급으로 운영 대사가 꼬일 수 있다.</p>
     */
    @Test
    void rollsBackWhenAnErrorFollowsTheTransfer() {
        // Given. 첫 Clock 호출은 TX1 접수 시각, 두 번째 호출은 이체 직후다.
        when(payoutClock.instant()).thenReturn(RECEPTION).thenAnswer(invocation -> {
            assertThat(balance(jdbc, debit)).isEqualTo(9900);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_entries WHERE account_no IN (?, ?)",
                    Integer.class, debit, credit)).isEqualTo(2);
            throw new IllegalStateException("injected after transfer");
        }).thenReturn(RECEPTION);

        // When. REQUIRED 이체가 끝난 TX2 본문에서 업무 오류를 발생시킨다.
        var error = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));

        // Then. 실제 TX2 변경은 철회되고 최초 이력 뒤에 별도 실패 이력만 남는다.
        assertFailedAfterRollback(error, OTHER, "TX2_ROLLED_BACK");
        verify(transfers).transfer(any());
    }

    /**
     * <p><strong>목적</strong> 마스터·완료 이력까지 flush한 뒤에도 네 변경을 모두 되돌릴 수 있는지 확인한다.</p>
     * <p><strong>검증 배경</strong> flush는 같은 트랜잭션에 SQL을 보내며 커밋을 대신하지 않는다.</p>
     * <p><strong>사전 조건</strong> 완료 이력을 실제 MySQL에 flush한 후 같은 연결에서 완료 상태를 확인한다.</p>
     * <p><strong>기대 결과</strong> TX2의 완료 변경은 모두 롤백된다. TX3 커밋 전에는 TX1만 보이고 이후 실패 이력이 추가된다.</p>
     * <p><strong>정합성 위험</strong> 커밋되지 않은 완료 이력 또는 잔액 변경이 부분 반영될 수 있다.</p>
     */
    @Test
    void rollsBackAllWritesAfterCompletionHistoryFlush() {
        // Given. Spy는 실제로 완료 행과 마스터를 flush한 뒤 DB를 읽는다.
        afterHistoryFlush(entry -> {
            if ("COMPLETED".equals(entry.getTranStatus())) {
                assertCompleted(jdbc, entry.getPayoutId(), entry.getTranUuid(), credit);
                throw new IllegalStateException("injected after completion flush");
            }
        });

        // When. TX2 본문이 완료 상태 SQL 이후에 예외를 던진다.
        var error = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));

        // Then. 자금 이동과 완료 상태가 독립 연결에 남지 않았는지 함께 확인한다.
        assertFailedAfterRollback(error, OTHER, "TX2_ROLLED_BACK");
        verify(transfers).transfer(any());
    }

    /**
     * TX2가 계좌·원장을 flush한 후 완료 이력의 실제 MySQL UNIQUE 오류를 일으킨다.
     * 앞선 이체의 잔액과 버전까지 롤백되어야 하며 TX3의 실패 이력만 별도로 남아야 한다.
     */
    @Test
    void duplicateCompletionHistoryInsertRollsBackTransferAndVersions() {
        doAnswer(invocation -> {
            EventPayoutHistory entry = invocation.getArgument(0);
            if ("COMPLETED".equals(entry.getTranStatus())) {
                assertThat(accountVersion(jdbc, debit)).isOne();
                assertThat(accountVersion(jdbc, credit)).isOne();
                assertEntries(jdbc, entry.getTranUuid(), credit);
                insertHistory(entry.getPayoutId(), entry.getAttemptNo(), entry.getTranSeq(), "COMPLETED");
            }
            entityManager.persist(entry);
            entityManager.flush();
            return entry;
        }).when(histories).saveAndFlush(any(EventPayoutHistory.class));

        var error = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));

        assertThat(error).rootCause().isInstanceOfSatisfying(SQLException.class,
                sql -> assertThat(sql.getErrorCode()).isEqualTo(1062));
        assertFailedAfterRollback(error, OTHER, "TX2_ROLLED_BACK");
        assertThat(accountVersion(observer, debit)).isZero();
        assertThat(accountVersion(observer, credit)).isZero();
        verify(transfers, times(1)).transfer(any());
    }

    /**
     * 일반 이체와 이벤트 TX2가 같은 UUID로 다른 계좌쌍에 기록하도록 경합시킨다.
     * 지급이 복합 UNIQUE에서 패하면 TX3는 타 이체 증거로 실패 확정을 보류하고 TX4가 검토로 격리한다.
     */
    @Test
    void payoutLosingUuidRaceDoesNotClaimOrdinaryTransferAsPayment() throws Exception {
        retainInjectedEvidence = true;
        String ordinaryDebit = guard + "-D";
        String ordinaryCredit = guard + "-C";
        insertAccount(ordinaryDebit, funder, 1_000);
        insertAccount(ordinaryCredit, otherCustomer, 400);
        var claim = claimOnly(customer);
        // 실제 TX1이 커밋한 결과를 사용해 정상 오케스트레이터의 TX2·TX3로 진입한다.
        doReturn(claim).when(claims).claim(any(PayoutClaimAttempt.class));
        var ordinaryFlushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        PayoutExecutionException failure;

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var ordinary = workers.submit(() -> transaction().executeWithoutResult(status -> {
                transfers.transfer(new TransferCommand(ordinaryDebit, ordinaryCredit, 25, claim.tranUuid(),
                        BUSINESS_DATE));
                ordinaryFlushed.countDown();
                await(release);
            }));
            try {
                await(ordinaryFlushed);
                var payout = workers.submit(() -> assertThrows(PayoutExecutionException.class,
                        () -> service.requestCheckIn(customer)));
                testMysql.awaitLockWait("account_entries", "uk_account_entries_uuid_type");
                assertThat(payout).isNotDone();
                release.countDown();
                ordinary.get(10, TimeUnit.SECONDS);
                failure = payout.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }

        assertThat(failure.getOutcome()).isEqualTo(ROLLED_BACK);
        assertThat(failure.getFailureRecordOutcome()).isEqualTo(PayoutExecutionException.FailureRecordOutcome.REJECTED);
        assertThat(failure.getCause()).isInstanceOfSatisfying(TransferConflictException.class,
                conflict -> assertThat(conflict.getReason()).isEqualTo(TransferConflictException.Reason.DUPLICATE_UUID));
        assertThat(masterStatus(observer, claim.payoutId())).isEqualTo("PROCESSING");
        assertThat(history(observer, claim.payoutId(), claim.tranUuid()))
                .extracting(row -> row.get("tran_status")).containsExactly("PROCESSING");

        when(payoutClock.instant()).thenReturn(RECEPTION.plusSeconds(601));
        var reconciliation = service.recheckPayout(customer, claim.payoutId(), claim.tranUuid());
        assertThat(reconciliation.outcome()).isEqualTo(PayoutReconciliationResult.Outcome.REVIEW_REQUIRED);
        assertThat(reconciliation.reason()).isEqualTo(PayoutReconciliationResult.Reason.PAYMENT_EVIDENCE);
        assertThat(history(observer, claim.payoutId(), claim.tranUuid()))
                .extracting(row -> row.get("tran_status")).containsExactly("PROCESSING", "REVIEW_REQUIRED");
        assertThat(balance(observer, debit)).isEqualTo(10_000);
        assertThat(balance(observer, credit)).isEqualTo(500);
        assertThat(accountVersion(observer, debit)).isZero();
        assertThat(accountVersion(observer, credit)).isZero();
        assertThat(balance(observer, ordinaryDebit)).isEqualTo(975);
        assertThat(balance(observer, ordinaryCredit)).isEqualTo(425);
        assertThat(accountVersion(observer, ordinaryDebit)).isOne();
        assertThat(accountVersion(observer, ordinaryCredit)).isOne();
        assertThat(observer.queryForList("""
                SELECT account_no, tran_type, tran_amount FROM account_entries
                WHERE tran_uuid = UUID_TO_BIN(?) ORDER BY tran_type DESC
                """, claim.tranUuid().toString())).containsExactly(
                Map.of("account_no", ordinaryDebit, "tran_type", "DEBIT", "tran_amount", -25L),
                Map.of("account_no", ordinaryCredit, "tran_type", "CREDIT", "tran_amount", 25L));
        verify(transfers, times(2)).transfer(any());
    }

    /**
     * UUID뿐 아니라 계좌, 소유자, 금액, 거래일이 모두 일치하는 일반 이체를 먼저 커밋한다.
     * 지급 완료 이력이 없는 경우 TX4는 일치하는 원장 쌍을 지급 성공으로 판정하지 않아야 한다.
     */
    @Test
    void matchingOrdinaryLedgerPairDoesNotProvePayoutCompletion() {
        retainInjectedEvidence = true;
        var claim = claimOnly(customer);
        var command = new TransferCommand(debit, credit, AMOUNT, claim.tranUuid(), BUSINESS_DATE);
        transfers.transfer(command);
        assertEntries(observer, claim.tranUuid(), credit);
        doReturn(claim).when(claims).claim(any(PayoutClaimAttempt.class));

        var failure = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));
        assertThat(failure.getOutcome()).isEqualTo(ROLLED_BACK);
        assertThat(failure.getFailureRecordOutcome()).isEqualTo(PayoutExecutionException.FailureRecordOutcome.REJECTED);
        assertThat(failure.getCause()).isInstanceOfSatisfying(TransferConflictException.class,
                conflict -> assertThat(conflict.getReason()).isEqualTo(TransferConflictException.Reason.DUPLICATE_UUID));
        assertThat(masterStatus(observer, claim.payoutId())).isEqualTo("PROCESSING");

        when(payoutClock.instant()).thenReturn(RECEPTION.plusSeconds(601));
        var result = service.recheckPayout(customer, claim.payoutId(), claim.tranUuid());
        assertThat(result.outcome()).isEqualTo(PayoutReconciliationResult.Outcome.REVIEW_REQUIRED);
        assertThat(result.reason()).isEqualTo(PayoutReconciliationResult.Reason.PAYMENT_EVIDENCE);
        assertThat(masterStatus(observer, claim.payoutId())).isEqualTo("REVIEW_REQUIRED");
        assertThat(history(observer, claim.payoutId(), claim.tranUuid()))
                .extracting(row -> row.get("tran_status")).containsExactly("PROCESSING", "REVIEW_REQUIRED");
        assertEntries(observer, claim.tranUuid(), credit);
        assertThat(balance(observer, debit)).isEqualTo(9_900);
        assertThat(balance(observer, credit)).isEqualTo(600);
        assertThat(accountVersion(observer, debit)).isOne();
        assertThat(accountVersion(observer, credit)).isOne();
        verify(transfers, times(2)).transfer(command);
    }

    /**
     * <p><strong>목적</strong> 잠금 하의 상태·UUID 검증이 중복 실행과 다른 UUID의 실행을 거부하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 같은 진행 건을 둘 이상 실행하거나 다른 지급 시도로 처리하면 중복 송금될 수 있다.</p>
     * <p><strong>사전 조건</strong> 독립 TX1로 선점한 뒤 다른 UUID를 전달하고, 원래 UUID로 정상 실행한다.</p>
     * <p><strong>기대 결과</strong> 최초 실행만 이체한다. 과거 CLAIMED를 재전달한 호출은 ROLLED_BACK이며 이미 커밋한 원장은 유지된다.</p>
     * <p><strong>정합성 위험</strong> 재호출의 롤백을 미지급으로 해석하면 완료된 마스터를 FAILED로 덮어쓰거나 다시 이체할 수 있다.</p>
     */
    @Test
    void rejectsMismatchedUuidAndRepeatedExecutionOfCompletedPayout() {
        // Given. 오케스트레이터 밖에서 최초 선점만 커밋한다.
        var claim = claimOnly(customer);
        UUID differentUuid = UUID.randomUUID();
        var wrong = new PayoutClaimResult(CLAIMED, claim.payoutId(), differentUuid,
                claim.payoutStatus(), claim.tranDate(), claim.payoutAmount());

        // When. 잘못된 UUID를 거절하고 올바른 UUID의 TX2를 먼저 커밋한다.
        assertThatThrownBy(() -> execute(wrong)).isInstanceOf(IllegalStateException.class);
        assertProcessing(observer, claim.payoutId(), claim.tranUuid());
        assertThat(execute(claim).outcome()).isEqualTo(COMPLETED);
        assertCompleted(observer, claim.payoutId(), claim.tranUuid(), credit);
        String completionTime = observer.queryForObject(
                "SELECT CAST(completed_datetime AS CHAR) FROM events_payouts WHERE payout_id = ?",
                String.class, claim.payoutId());

        // When. 다음 호출로 예전 CLAIMED 결과를 재전달하고 종료 후 실행 예외를 분류한다.
        when(payoutClock.instant()).thenReturn(RECEPTION.plusSeconds(10));
        var replay = rejectedExecution(claim);

        // Then. 재호출만 롤백되며 최초 TX2의 커밋 시각·잔액·계좌원장·완료 이력이 유지된다.
        assertThat(replay.getOutcome()).isEqualTo(ROLLED_BACK);
        assertThat(replay.getTranUuid()).isEqualTo(claim.tranUuid());
        assertThat(replay.getPayoutId()).isEqualTo(claim.payoutId());
        assertThat(replay.getCause()).hasMessage("현재 처리 중인 지급 시도와 일치하지 않습니다.");
        assertCompleted(observer, claim.payoutId(), claim.tranUuid(), credit);
        assertThat(observer.queryForObject(
                "SELECT CAST(completed_datetime AS CHAR) FROM events_payouts WHERE payout_id = ?",
                String.class, claim.payoutId())).isEqualTo(completionTime);
        verify(transfers, times(1)).transfer(any());
        verify(payoutRandom, times(1)).nextLong(500L);
    }

    /**
     * <p><strong>목적</strong> 최초 UUID의 시도번호 혼재와 최신 상태 불일치에서 이체를 차단한다.</p>
     * <p><strong>검증 배경</strong> 하나의 UUID는 하나의 시도에 속하고 최초 CLAIMED는 시도번호 1을 가리킨다.</p>
     * <p><strong>사전 조건</strong> 실제 TX1 뒤 같은 UUID에 시도번호 2 또는 FAILED 이력을 넣는다. 시도번호 2 다음에 정상처럼 보이는
     * 순번을 덧붙이는 경우도 구분한다.</p>
     * <p><strong>기대 결과</strong> TX2가 이체 전에 롤백되고 기존 마스터·이력·잔액은 보존되며 계좌원장은 추가되지 않는다.</p>
     * <p><strong>정합성 위험</strong> 모순된 이력에 완료를 붙이면 해당 UUID가 어떤 시도에서 지급됐는지 판별할 수 없다.</p>
     */
    @ParameterizedTest
    @CsvSource({"2, PROCESSING, false", "2, PROCESSING, true", "1, FAILED, false"})
    void rejectsInconsistentHistoryOfInitialAttempt(int attemptNo, String status, boolean addValidLatest) {
        // Given. 이전 TX1은 커밋됐으나 최신 상태 또는 같은 UUID 안의 시도번호가 불일치한다.
        var claim = claimOnly(customer);
        retainInjectedEvidence = true;
        insertHistory(claim.payoutId(), attemptNo, 2, status);
        if (addValidLatest) {
            insertHistory(claim.payoutId(), 1, 3, "PROCESSING");
        }
        var originalHistory = history(observer, claim.payoutId(), claim.tranUuid());

        // When. 최초 선점 결과를 사용해 독립 TX2 실행을 시도한다.
        var rejected = rejectedExecution(claim);

        // Then. 업무 상태를 변경하지 않으며 기존 이력 뒤에 완료나 실패를 쓰지 않는다.
        assertThat(rejected.getOutcome()).isEqualTo(ROLLED_BACK);
        assertThat(masterStatus(observer, claim.payoutId())).isEqualTo("PROCESSING");
        assertThat(observer.queryForObject("SELECT completed_datetime FROM events_payouts WHERE payout_id = ?",
                String.class, claim.payoutId())).isNull();
        assertThat(history(observer, claim.payoutId(), claim.tranUuid())).isEqualTo(originalHistory);
        assertNoEntries(observer, claim.tranUuid());
        assertThat(balance(observer, debit)).isEqualTo(10000);
        assertThat(balance(observer, credit)).isEqualTo(500);
        verify(transfers, never()).transfer(any());
    }

    /**
     * <p><strong>목적</strong> 지급 마스터를 잠근 후 현재 UUID의 최신 이력 다음 순번을 사용하는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 이력 순번을 고정하면 이미 기록된 상태와 충돌해 정상 TX2를 끝낼 수 없다.</p>
     * <p><strong>사전 조건</strong> TX1의 순번 1 이후 같은 UUID의 순번 4 PROCESSING을 시험 데이터로 삽입한다.</p>
     * <p><strong>기대 결과</strong> TX2는 이전 행을 보존하고 동일 시도번호의 COMPLETED 순번 5를 추가한다.</p>
     * <p><strong>정합성 위험</strong> 기존 행 갱신이나 순번 재사용으로 지급 시도 이력이 손상될 수 있다.</p>
     */
    @Test
    void appendsCompletionAfterTheLatestSequenceForTheSameUuid() {
        // Given. 현재 UUID에 최초 이력보다 큰 사전 순번을 만든다.
        var claim = claimOnly(customer);
        insertHistory(claim.payoutId(), 1, 4, "PROCESSING");

        // When. 현재 UUID로 지급을 실행한다.
        assertThat(execute(claim).outcome()).isEqualTo(COMPLETED);

        // Then. 순번 1과 4는 그대로 있고 동일 UUID·시도번호의 5번이 완료다.
        assertThat(observer.queryForList("""
                SELECT tran_seq, tran_status FROM events_payouts_history
                WHERE payout_id = ? AND tran_uuid = UUID_TO_BIN(?) AND attempt_no = 1 ORDER BY tran_seq
                """, claim.payoutId(), claim.tranUuid().toString())).containsExactly(
                Map.of("tran_seq", 1L, "tran_status", "PROCESSING"),
                Map.of("tran_seq", 4L, "tran_status", "PROCESSING"),
                Map.of("tran_seq", 5L, "tran_status", "COMPLETED"));
        assertEntries(observer, claim.tranUuid(), credit);
    }

    /**
     * <p><strong>목적</strong> 기존 선점 응답을 TX2로 연결하지 않는지 확인한다.</p>
     * <p><strong>검증 배경</strong> PROCESSING 마스터가 있다는 사실만으로 이체 권한을 다시 부여할 수 없다.</p>
     * <p><strong>사전 조건</strong> 별도 TX1에서 같은 업무키의 마스터·최초 이력을 커밋한다.</p>
     * <p><strong>기대 결과</strong> 재요청은 EXISTING과 기존 UUID를 반환하며 계좌 잔액·거래내역이 유지된다.</p>
     * <p><strong>정합성 위험</strong> 중복 요청이 독립 TX2를 실행할 수 있다.</p>
     */
    @Test
    void doesNotExecuteTx2ForAnExistingClaim() {
        // Given. 이체를 시작하지 않은 TX1만 커밋한다.
        var existing = claimOnly(customer);

        // When. 같은 고객·상품·기간으로 다시 요청한다.
        var result = service.requestCheckIn(customer);

        // Then. 기존 결과를 반환하고 실제 이체 호출은 0회다.
        assertThat(result.outcome()).isEqualTo(EXISTING);
        assertThat(result.tranUuid()).isEqualTo(existing.tranUuid());
        assertProcessing(observer, existing.payoutId(), existing.tranUuid());
        assertThat(balance(observer, debit)).isEqualTo(10000);
        assertThat(balance(observer, credit)).isEqualTo(500);
        verify(execution, never()).execute(any(), any());
        verify(transfers, never()).transfer(any());
    }

    /**
     * <p><strong>목적</strong> TX1 결과가 보류된 요청을 TX2와 분리한다.</p>
     * <p><strong>검증 배경</strong> 커밋 확인이 되지 않은 선점으로 이체를 시작하면 같은 업무키가 중복 처리될 수 있다.</p>
     * <p><strong>사전 조건</strong> TX1 최초 이력 flush 후 Spring beforeCommit 콜백으로 예외를 주입한다.</p>
     * <p><strong>기대 결과</strong> OUTCOME_PENDING을 반환하고 독립 DB 조회와 Spy 호출에서 지급·이체가 없음을 확인한다.</p>
     * <p><strong>정합성 위험</strong> 불확실한 선점에 TX2가 연결돼 부분 처리나 중복 지급이 생길 수 있다.</p>
     */
    @Test
    void doesNotExecuteTx2ForAnUnknownClaimOutcome() {
        // Given. TX1 커밋 직전 콜백에서 오류가 나도록 한다.
        afterHistoryFlush(entry -> TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                        throw new DataAccessResourceFailureException("injected TX1 beforeCommit failure");
                    }
                }));

        // When. 결과를 확정할 수 없는 TX1을 진입점에서 실행한다.
        var result = service.requestCheckIn(customer);

        // Then. 지급과 계좌 원장에 쓰기가 없고 이체 호출도 없다.
        assertThat(result.outcome()).isEqualTo(OUTCOME_PENDING);
        assertThat(observer.queryForObject("SELECT COUNT(*) FROM events_payouts WHERE customer_no = ?",
                Integer.class, customer)).isZero();
        assertThat(observer.queryForObject("SELECT COUNT(*) FROM events_payouts_history WHERE customer_no = ?",
                Integer.class, customer)).isZero();
        assertNoEntries(observer, result.tranUuid());
        assertThat(balance(observer, debit)).isEqualTo(10000);
        assertThat(balance(observer, credit)).isEqualTo(500);
        verify(execution, never()).execute(any(), any());
        verify(transfers, never()).transfer(any());
    }

    /**
     * <p><strong>목적</strong> TX1 뒤 KST 자정을 지나도 TX2가 최초 업무일과 금액·계좌·UUID를 사용하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 완료 UTC 시각으로 업무일을 다시 계산하면 원장 채번과 기간 키가 어긋날 수 있다.</p>
     * <p><strong>사전 조건</strong> 접수는 11월 24일 KST, 완료는 11월 25일 KST가 되도록 Clock을 제어한다.</p>
     * <p><strong>기대 결과</strong> 완료 일시는 UTC로 기록되고 마스터·계좌원장·이력의 거래일은 11월 24일로 유지된다.</p>
     * <p><strong>정합성 위험</strong> 선점과 이체 원장이 서로 다른 업무일에 반영될 수 있다.</p>
     */
    @Test
    void retainsOriginalBusinessDateAcrossKstMidnight() {
        // Given. 완료 순간만 KST 자정 이후로 이동한다.
        when(payoutClock.instant()).thenReturn(RECEPTION, Instant.parse("2026-11-24T15:01:00Z"));

        // When. 같은 호출에서 선점하고 최초 저장값으로 지급한다.
        var result = service.requestCheckIn(customer);

        // Then. UTC 감사 시각은 완료 순간이며 기간 키와 UUID 및 계좌·금액은 최초 값이다.
        assertThat(result.tranDate()).isEqualTo(BUSINESS_DATE);
        assertCompleted(observer, result.payoutId(), result.tranUuid(), credit);
        assertThat(observer.queryForObject("""
                SELECT CAST(completed_datetime AS CHAR) FROM events_payouts WHERE payout_id = ?
                """, String.class, result.payoutId())).isEqualTo("2026-11-24 15:01:00.000000");
        verify(transfers).transfer(new TransferCommand(debit, credit, AMOUNT, result.tranUuid(), BUSINESS_DATE));
        verify(payoutRandom, times(1)).nextLong(500L);
    }

    /**
     * <p><strong>목적</strong> 잠금 시점의 수취계좌 비활성 또는 출금 잔액 부족을 기존 이체가 차단하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 선점 이후 계좌 상태나 지급 여력이 바뀔 수 있어 저장된 지급 조건만으로 이체를 허용할 수 없다.</p>
     * <p><strong>사전 조건</strong> TX1을 커밋한 뒤 수취계좌를 비활성화하거나 출금 잔액을 100원 미만으로 줄인다.</p>
     * <p><strong>기대 결과</strong> 이체가 예외로 종료되고 계좌·계좌원장·완료 상태가 변경되지 않는다.</p>
     * <p><strong>정합성 위험</strong> 비활성 계좌 이체나 잔액을 초과하는 지급이 확정될 수 있다.</p>
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refusesInactiveAccountOrInsufficientBalanceAfterClaim(boolean inactive) {
        // Given. TX1 이후의 변경만 기존 이체가 검사하도록 한다.
        var claim = claimOnly(customer);
        long expectedDebit = inactive ? 10000 : AMOUNT - 1;
        if (inactive) {
            jdbc.update("UPDATE accounts SET status = 'SUSPENDED', version = version + 1 WHERE account_no = ?", credit);
        } else {
            jdbc.update("UPDATE accounts SET balance = ?, version = version + 1 WHERE account_no = ?", expectedDebit, debit);
        }

        // When. 최초 선점 결과로 TX2를 실행한다.
        assertThatThrownBy(() -> execute(claim)).isInstanceOf(IllegalStateException.class);

        // Then. 예상 잔액과 최초 선점만 보존되며 새로운 계좌를 고르지 않았다.
        assertProcessing(observer, claim.payoutId(), claim.tranUuid());
        assertThat(balance(observer, debit)).isEqualTo(expectedDebit);
        assertThat(balance(observer, credit)).isEqualTo(500);
        verify(transfers).transfer(new TransferCommand(debit, credit, AMOUNT, claim.tranUuid(), BUSINESS_DATE));
    }

    /**
     * <p><strong>목적</strong> 공통 출금계좌에 두 TX2가 경합할 때 잔액과 계좌·일자별 순번이 일치하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 계좌 잠금 전후의 읽기가 일관돼야 잔액 갱신 손실과 순번 중복을 막을 수 있다.</p>
     * <p><strong>사전 조건</strong> 두 수취 고객이 같은 계좌와 업무일로 각각 100원 지급을 요청한다.</p>
     * <p><strong>기대 결과</strong> 양쪽 지급은 완료되고 출금계좌 순번 1, 2와 각 수취계좌 순번 1, 잔액 합계가 일치한다.</p>
     * <p><strong>정합성 위험</strong> 공통 계좌 갱신이 유실되거나 같은 순번이 재사용될 수 있다.</p>
     */
    @Test
    void concurrentPayoutsKeepCommonDebitBalanceAndSequences() throws Exception {
        // Given. 두 TX1 후보가 모두 추첨에 도달하도록 맞춘다.
        var bothReady = new CountDownLatch(2);
        when(payoutRandom.nextLong(500L)).thenAnswer(invocation -> {
            bothReady.countDown();
            await(bothReady);
            return AMOUNT - 1;
        });

        try (var workers = Executors.newFixedThreadPool(2)) {
            // When. 같은 출금계좌를 참조하는 두 고객의 트랜잭션을 병행 실행한다.
            var one = workers.submit(() -> service.requestCheckIn(customer));
            var two = workers.submit(() -> service.requestCheckIn(otherCustomer));
            var first = one.get(15, TimeUnit.SECONDS);
            var second = two.get(15, TimeUnit.SECONDS);

            // Then. 각 UUID의 출금·입금 쌍과 공통계좌 순번 및 잔액을 독립 연결로 확인한다.
            assertThat(first.outcome()).isEqualTo(COMPLETED);
            assertThat(second.outcome()).isEqualTo(COMPLETED);
            assertEntries(observer, first.tranUuid(), credit);
            assertEntries(observer, second.tranUuid(), otherCredit);
            assertThat(masterStatus(observer, first.payoutId())).isEqualTo("COMPLETED");
            assertThat(masterStatus(observer, second.payoutId())).isEqualTo("COMPLETED");
            assertCompletedHistory(observer, first.payoutId(), first.tranUuid());
            assertCompletedHistory(observer, second.payoutId(), second.tranUuid());
        }
        assertThat(balance(observer, debit)).isEqualTo(9800);
        assertThat(balance(observer, credit)).isEqualTo(600);
        assertThat(balance(observer, otherCredit)).isEqualTo(600);
        assertThat(accountVersion(observer, debit)).isEqualTo(2);
        assertThat(accountVersion(observer, credit)).isOne();
        assertThat(accountVersion(observer, otherCredit)).isOne();
        assertThat(observer.queryForList("""
                SELECT tran_seq FROM account_entries WHERE account_no = ? AND tran_date = ? ORDER BY tran_seq
                """, Integer.class, debit, BUSINESS_DATE)).containsExactly(1, 2);
        assertThat(observer.queryForList("""
                SELECT tran_seq FROM account_entries WHERE account_no IN (?, ?) AND tran_date = ?
                """, Integer.class, credit, otherCredit, BUSINESS_DATE)).containsExactly(1, 1);
    }

    /**
     * <p><strong>목적</strong> 실제 MySQL 1205 뒤에도 이전에 flush한 TX2 쓰기가 전체 롤백되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 잠금 대기 초과는 실패한 SQL 문장만 되돌릴 수 있으므로 오류 코드만으로는 부족하다.</p>
     * <p><strong>사전 조건</strong> 다른 연결이 보조 계좌 행을 잠그고 TX2가 완료 flush 뒤 그 행을 기다리게 한다.</p>
     * <p><strong>기대 결과</strong> LOCK_TIMEOUT과 ROLLED_BACK을 보고한다. 완료 변경이 원복된 뒤 TX3는 MYSQL_1205를 기록한다.</p>
     * <p><strong>정합성 위험</strong> 잠금이 실패한 문장만 원복되고 이미 이동한 자금이 남을 수 있다.</p>
     */
    @Test
    void rollsBackEntireTx2AfterActualMysqlLockTimeout() throws Exception {
        // Given. 별도 트랜잭션이 보조 계좌를 잠근 채 명시적 해제까지 대기한다.
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        afterHistoryFlush(entry -> {
            if ("COMPLETED".equals(entry.getTranStatus())) {
                assertCompleted(jdbc, entry.getPayoutId(), entry.getTranUuid(), credit);
                int original = jdbc.queryForObject("SELECT @@session.innodb_lock_wait_timeout", Integer.class);
                jdbc.execute("SET SESSION innodb_lock_wait_timeout = 1");
                try {
                    lockAccount(guard);
                } finally {
                    jdbc.execute("SET SESSION innodb_lock_wait_timeout = " + original);
                }
            }
        });

        try (var worker = Executors.newSingleThreadExecutor()) {
            var blocked = worker.submit(() -> transaction().executeWithoutResult(status -> {
                lockAccount(guard);
                locked.countDown();
                await(release);
            }));
            try {
                // When. 완료 SQL까지 실행한 TX2에서 실제 1205를 일으킨다.
                await(locked);
                var error = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));

                // Then. 외부 경계 전체 롤백과 1205 분류를 각각 확인한다.
                assertFailedAfterRollback(error, LOCK_TIMEOUT, "MYSQL_1205");
                verify(transfers, times(1)).transfer(any());
            } finally {
                release.countDown();
            }
            blocked.get(15, TimeUnit.SECONDS);
        }
    }

    /**
     * <p><strong>목적</strong> 실제 MySQL 1213을 1205와 분리하고 TX2 재호출 여부를 확인한다.</p>
     * <p><strong>검증 배경</strong> 데드락으로 철회된 금융거래는 같은 시도에서 자동 재실행할 수 없다.</p>
     * <p><strong>사전 조건</strong> 시험에서 잠금 순서를 교차시키고 상대 트랜잭션에 더 많은 변경 행을 둔다.</p>
     * <p><strong>기대 결과</strong> DEADLOCK과 ROLLED_BACK을 보고한다. 완료 변경이 원복된 뒤 TX3는 MYSQL_1213을 기록한다.</p>
     * <p><strong>정합성 위험</strong> 데드락이 일반 재시도 대상으로 오인되거나 완료 SQL 일부가 남을 수 있다.</p>
     */
    @Test
    void classifiesActualMysqlDeadlockWithoutReexecutingTransfer() throws Exception {
        // Given. 경쟁 트랜잭션이 보조 계좌와 추가 행을 갱신하고 TX2 완료 flush까지 대기한다.
        for (int i = 0; i < 20; i++) {
            insertAccount(guard + "-" + i, funder, 0);
        }
        var otherLocked = new CountDownLatch(1);
        var tx2Flushed = new CountDownLatch(1);
        afterHistoryFlush(entry -> {
            if ("COMPLETED".equals(entry.getTranStatus())) {
                tx2Flushed.countDown();
                lockAccount(guard);
            }
        });

        try (var worker = Executors.newSingleThreadExecutor()) {
            var competitor = worker.submit(() -> transaction().executeWithoutResult(status -> {
                jdbc.update("UPDATE accounts SET balance = balance + 1, version = version + 1 WHERE account_no LIKE ?", guard + "-%");
                lockAccount(guard);
                otherLocked.countDown();
                await(tx2Flushed);
                lockAccount(debit);
            }));
            try {
                // When. TX2가 보조 행을, 상대가 TX2의 출금 행을 기다리게 한다.
                await(otherLocked);
                var error = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));

                // Then. 희생된 TX2의 원장이 모두 원복됐으며 이체는 정확히 한 번 호출됐다.
                assertFailedAfterRollback(error, DEADLOCK, "MYSQL_1213");
                verify(transfers, times(1)).transfer(any());
            } finally {
                tx2Flushed.countDown();
            }
            competitor.get(15, TimeUnit.SECONDS);
        }
    }

    /**
     * <p><strong>목적</strong> DB 커밋 뒤 응답 경로 예외를 미지급이나 확정 성공으로 반환하지 않는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 커밋 응답을 확신할 수 없을 때 같은 UUID를 실행하면 이중 지급 위험이 생긴다.</p>
     * <p><strong>사전 조건</strong> 실제 TX2 커밋 직후 Spring afterCommit 콜백에서 예외를 주입한다.</p>
     * <p><strong>기대 결과</strong> 호출자는 OUTCOME_UNKNOWN을 받고 같은 업무키 조회는 EXISTING이며 실제 이체는 한 건이다.</p>
     * <p><strong>정합성 위험</strong> 커밋된 지급을 실패로 오인해 재이체할 수 있다. 소켓 장애 검증은 별도다.</p>
     */
    @Test
    void treatsPostCommitCallbackFailureAsUnknownWithoutRetry() {
        // Given. 완료 이력 flush 뒤의 콜백에서 예외를 주입한다.
        afterHistoryFlush(entry -> {
            if ("COMPLETED".equals(entry.getTranStatus())) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        throw new DataAccessResourceFailureException("injected TX2 afterCommit failure");
                    }
                });
            }
        });

        // When. 정상 지급 실행 후 응답 경로에서 예외가 발생한다.
        var error = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));
        assertThat(error.getOutcome()).isEqualTo(OUTCOME_UNKNOWN);
        assertThat(error.getFailureRecordOutcome()).isEqualTo(NOT_ATTEMPTED);

        // Then. 독립 연결은 커밋을 읽지만 최초 응답은 보류이며 후속 조회는 이체를 재호출하지 않는다.
        assertCompleted(observer, error.getPayoutId(), error.getTranUuid(), credit);
        var existing = service.requestCheckIn(customer);
        assertThat(existing.outcome()).isEqualTo(EXISTING);
        assertThat(existing.payoutStatus()).isEqualTo("COMPLETED");
        assertThat(existing.tranUuid()).isEqualTo(error.getTranUuid());
        verify(transfers, times(1)).transfer(any());
        verify(payoutRandom, times(1)).nextLong(500L);
    }

    /**
     * 실제 TX2가 완료 이력까지 flush한 동안 정리는 지급 마스터 잠금을 기다려야 한다.
     * 커밋 뒤 최신 COMPLETED와 원장 쌍을 함께 보고 정리해야 미지급 상태로 잘못 판단하지 않는다.
     */
    @Test
    void cleanupWaitsForTx2AndReadsCommittedPaymentEvidence() throws Exception {
        var claim = claimOnly(customer);
        var flushed = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        afterHistoryFlush(entry -> {
            if ("COMPLETED".equals(entry.getTranStatus())) {
                flushed.countDown();
                await(commit);
            }
        });

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var payout = executor.submit(() -> execute(claim));
            try {
                await(flushed);
                assertProcessing(observer, claim.payoutId(), claim.tranUuid());
                assertNoEntries(observer, claim.tranUuid());
                var cleanup = executor.submit(fixtures::clean);
                testMysql.awaitLockWait("events_payouts", "PRIMARY");
                assertThat(cleanup).isNotDone();
                commit.countDown();
                assertThat(payout.get(15, TimeUnit.SECONDS).outcome()).isEqualTo(COMPLETED);
                cleanup.get(15, TimeUnit.SECONDS);
            } finally {
                commit.countDown();
            }
        }
        assertThat(observer.queryForList("SELECT * FROM events_payouts WHERE payout_id = ?", claim.payoutId()))
                .isEmpty();
        assertThat(history(observer, claim.payoutId(), claim.tranUuid())).isEmpty();
        assertNoEntries(observer, claim.tranUuid());
    }

    /**
     * 정리가 지급 마스터를 먼저 잠그면 TX2는 그 마스터가 삭제될 때까지 실행권을 확인할 수 없다.
     * 대기 뒤 종료된 TX2가 잔액, Version 또는 원장을 남기지 않는지 확인한다.
     */
    @Test
    void cleanupFirstPreventsWaitingTx2FromCreatingLedger() throws Exception {
        var claim = claimOnly(customer);
        var accountLocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = executor.submit(() -> transaction().executeWithoutResult(status -> {
                lockAccount(debit);
                accountLocked.countDown();
                await(release);
            }));
            try {
                await(accountLocked);
                var cleanup = executor.submit(fixtures::clean);
                testMysql.awaitLockWait("accounts", "PRIMARY");
                var payout = executor.submit(() -> execute(claim));
                testMysql.awaitLockWait("events_payouts", "PRIMARY");
                assertThat(payout).isNotDone();
                release.countDown();
                gate.get(15, TimeUnit.SECONDS);
                cleanup.get(15, TimeUnit.SECONDS);
                assertThatThrownBy(() -> payout.get(15, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            } finally {
                release.countDown();
            }
        }
        assertThat(history(observer, claim.payoutId(), claim.tranUuid())).isEmpty();
        assertNoEntries(observer, claim.tranUuid());
        assertThat(observer.queryForList("SELECT * FROM accounts WHERE account_no IN (?, ?)", debit, credit)).isEmpty();
    }

    private PayoutClaimResult claimOnly(String owner) {
        return claims.claim(new PayoutClaimAttempt(owner, productId, RECEPTION));
    }

    private PayoutClaimResult execute(PayoutClaimResult claim) {
        return execution.execute(claim, new PayoutExecutionService.CompletionObservation());
    }

    private PayoutExecutionException rejectedExecution(PayoutClaimResult claim) {
        var observation = new PayoutExecutionService.CompletionObservation();
        var failure = assertThrows(IllegalStateException.class, () -> execution.execute(claim, observation));
        return PayoutExecutionException.from(claim, observation, failure);
    }

    private void insertHistory(long payoutId, int attemptNo, int sequence, String status) {
        jdbc.update("""
                INSERT INTO events_payouts_history (
                    payout_id, tran_date, attempt_no, tran_uuid, tran_seq, tran_status,
                    customer_no, event_product_id, payout_period_key,
                    processed_by_type, processed_by_id, created_datetime, updated_datetime
                )
                SELECT payout_id, tran_date, ?, tran_uuid, ?, ?,
                       customer_no, event_product_id, payout_period_key,
                       'SYSTEM', 'TEST', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
                FROM events_payouts WHERE payout_id = ?
                """, attemptNo, sequence, status, payoutId);
    }

    private void afterHistoryFlush(Consumer<EventPayoutHistory> afterFlush) {
        doAnswer(invocation -> {
            EventPayoutHistory entry = invocation.getArgument(0);
            entityManager.persist(entry);
            entityManager.flush();
            if ("FAILED".equals(entry.getTranStatus())) {
                assertProcessing(observer, entry.getPayoutId(), entry.getTranUuid());
                assertThat(balance(observer, debit)).isEqualTo(10000);
                assertThat(balance(observer, credit)).isEqualTo(500);
            }
            afterFlush.accept(entry);
            return entry;
        }).when(histories).saveAndFlush(any(EventPayoutHistory.class));
    }

    private TransactionTemplate transaction() {
        var template = new TransactionTemplate(transactions);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    private void lockAccount(String account) {
        jdbc.queryForObject("SELECT account_no FROM accounts WHERE account_no = ? FOR UPDATE",
                String.class, account);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private void assertFailedAfterRollback(PayoutExecutionException error, PayoutExecutionException.Reason reason,
                                           String errorCode) {
        assertThat(error.getOutcome()).isEqualTo(ROLLED_BACK);
        assertThat(error.getReason()).isEqualTo(reason);
        assertThat(error.getFailureRecordOutcome()).isEqualTo(RECORDED);
        assertThat(masterStatus(observer, error.getPayoutId())).isEqualTo("FAILED");
        assertThat(history(observer, error.getPayoutId(), error.getTranUuid())).containsExactly(
                Map.of("tran_seq", 1L, "tran_status", "PROCESSING", "attempt_no", 1L,
                        "business_date", BUSINESS_DATE.toString()),
                Map.of("tran_seq", 2L, "tran_status", "FAILED", "attempt_no", 1L,
                        "business_date", BUSINESS_DATE.toString()));
        assertThat(observer.queryForObject("""
                SELECT error_code FROM events_payouts_history WHERE payout_id = ? AND tran_status = 'FAILED'
                """, String.class, error.getPayoutId())).isEqualTo(errorCode);
        assertNoEntries(observer, error.getTranUuid());
        assertThat(balance(observer, debit)).isEqualTo(10000);
        assertThat(balance(observer, credit)).isEqualTo(500);
    }

    void assertCompleted(JdbcTemplate connection, long payoutId, UUID uuid, String recipient) {
        assertThat(connection.queryForMap("""
                SELECT payout_status, HEX(tran_uuid) AS uuid, CAST(tran_date AS CHAR) AS business_date,
                       payout_period_key, payout_amount, completed_datetime, updated_datetime,
                       debit_account_no, credit_account_no
                FROM events_payouts WHERE payout_id = ?
                """, payoutId)).satisfies(row -> {
            assertThat(row).containsEntry("payout_status", "COMPLETED").containsEntry("uuid", uuidHex(uuid))
                    .containsEntry("business_date", BUSINESS_DATE.toString())
                    .containsEntry("payout_period_key", BUSINESS_DATE.toString())
                    .containsEntry("payout_amount", AMOUNT)
                    .containsEntry("debit_account_no", debit).containsEntry("credit_account_no", recipient);
            assertThat(row.get("completed_datetime")).isNotNull().isEqualTo(row.get("updated_datetime"));
        });
        assertCompletedHistory(connection, payoutId, uuid);
        assertEntries(connection, uuid, recipient);
        assertThat(balance(connection, debit)).isEqualTo(9900);
        assertThat(balance(connection, recipient)).isEqualTo(600);
    }

    void assertProcessing(JdbcTemplate connection, long payoutId, UUID uuid) {
        assertThat(masterStatus(connection, payoutId)).isEqualTo("PROCESSING");
        assertThat(connection.queryForObject("SELECT completed_datetime FROM events_payouts WHERE payout_id = ?",
                String.class, payoutId)).isNull();
        assertThat(history(connection, payoutId, uuid)).containsExactly(
                Map.of("tran_seq", 1L, "tran_status", "PROCESSING", "attempt_no", 1L,
                        "business_date", BUSINESS_DATE.toString()));
        assertNoEntries(connection, uuid);
    }

    private void assertCompletedHistory(JdbcTemplate connection, long payoutId, UUID uuid) {
        assertThat(history(connection, payoutId, uuid)).containsExactly(
                Map.of("tran_seq", 1L, "tran_status", "PROCESSING", "attempt_no", 1L,
                        "business_date", BUSINESS_DATE.toString()),
                Map.of("tran_seq", 2L, "tran_status", "COMPLETED", "attempt_no", 1L,
                        "business_date", BUSINESS_DATE.toString()));
    }

    private long accountVersion(JdbcTemplate connection, String accountNo) {
        return connection.queryForObject("SELECT version FROM accounts WHERE account_no = ?", Long.class, accountNo);
    }

    long balance(JdbcTemplate connection, String account) {
        return connection.queryForObject("SELECT balance FROM accounts WHERE account_no = ?", Long.class, account);
    }

    private String masterStatus(JdbcTemplate connection, long payoutId) {
        return connection.queryForObject("SELECT payout_status FROM events_payouts WHERE payout_id = ?",
                String.class, payoutId);
    }

    private List<Map<String, Object>> history(JdbcTemplate connection, long payoutId, UUID uuid) {
        return connection.queryForList("""
                SELECT tran_seq, tran_status, attempt_no, CAST(tran_date AS CHAR) AS business_date
                FROM events_payouts_history
                WHERE payout_id = ? AND tran_uuid = UUID_TO_BIN(?) ORDER BY tran_seq
                """, payoutId, uuid.toString());
    }

    private void assertEntries(JdbcTemplate connection, UUID uuid, String recipient) {
        assertThat(connection.queryForList("""
                SELECT account_no, tran_type, tran_amount, CAST(tran_date AS CHAR) AS business_date
                FROM account_entries WHERE tran_uuid = UUID_TO_BIN(?)
                """, uuid.toString())).containsExactlyInAnyOrder(
                Map.of("account_no", debit, "tran_type", "DEBIT", "tran_amount", -AMOUNT,
                        "business_date", BUSINESS_DATE.toString()),
                Map.of("account_no", recipient, "tran_type", "CREDIT", "tran_amount", AMOUNT,
                        "business_date", BUSINESS_DATE.toString()));
    }

    private void assertNoEntries(JdbcTemplate connection, UUID uuid) {
        assertThat(connection.queryForObject("SELECT COUNT(*) FROM account_entries WHERE tran_uuid = UUID_TO_BIN(?)",
                Integer.class, uuid.toString())).isZero();
    }

    private static String uuidHex(UUID uuid) {
        return uuid.toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
    }

    private void insertCustomer(String customerNo) {
        jdbc.update("""
                INSERT INTO customers (customer_no, join_date, status, created_datetime, updated_datetime)
                VALUES (?, '2026-10-01', 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, customerNo);
    }

    private void insertAccount(String accountNo, String customerNo, long initialBalance) {
        jdbc.update("""
                INSERT INTO accounts (
                    account_no, customer_no, account_open_date, account_type, status, balance,
                    created_datetime, updated_datetime
                ) VALUES (?, ?, '2026-10-01', 'DEPOSIT', 'ACTIVE', ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, accountNo, customerNo, initialBalance);
        fixtures.accountInserted(accountNo);
    }
}
