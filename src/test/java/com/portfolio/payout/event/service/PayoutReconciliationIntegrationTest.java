package com.portfolio.payout.event.service;

import com.portfolio.payout.testsupport.CommittedFixtures;
import com.portfolio.payout.testsupport.IsolatedMysqlTest;
import com.portfolio.payout.testsupport.TestMysql;
import com.portfolio.payout.deposit.repository.AccountEntryRepository;
import com.portfolio.payout.event.domain.EventPayoutHistory;
import com.portfolio.payout.event.repository.EventPayoutHistoryRepository;
import com.portfolio.payout.event.repository.EventPayoutRepository;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.mockito.stubbing.Answer;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.portfolio.payout.event.service.PayoutReconciliationResult.Outcome.*;
import static com.portfolio.payout.event.service.PayoutReconciliationResult.Reason.*;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.EXISTING;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.OUTCOME_PENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 실제 MySQL에서 TX4의 상태 전이와 고객 요청 연계, 거래 증거, 마스터 경합 및 실패 원자성을 검증한다.
 * 별도 JDBC 연결로 커밋 결과를 관찰하고 로컬 TCP 프록시로 COMMIT 단절 위치를 제어한다.
 */
@IsolatedMysqlTest
@TestPropertySource(properties = "payout.test.evidence-group=tx4")
@Execution(ExecutionMode.SAME_THREAD)
@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
@Import(PayoutReconciliationIntegrationTest.ProxyConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PayoutReconciliationIntegrationTest {

    private static final Instant STARTED = Instant.parse("2026-11-24T14:55:00.123456Z");
    private static final Instant EXPIRES = STARTED.plusSeconds(600);
    private static final Instant CUSTOMER_START = STARTED.minusSeconds(1800);
    private static final Instant CUSTOMER_EXPIRY = CUSTOMER_START.plusSeconds(600);
    private static final LocalDate BUSINESS_DATE = LocalDate.parse("2026-11-24");

    @TestConfiguration(proxyBeanMethods = false)
    static class ProxyConfiguration {
        @Bean
        MysqlCommitFaultProxy mysqlProxy(TestMysql verifiedMysql) throws IOException {
            return new MysqlCommitFaultProxy(TestMysql.HOST, TestMysql.PORT);
        }

        @Bean
        TestMysql.ProxyPort mysqlProxyPort(MysqlCommitFaultProxy proxy) {
            return new TestMysql.ProxyPort(proxy.port());
        }
    }

    @Autowired MysqlCommitFaultProxy proxy;
    private JdbcTemplate performance;
    @Autowired ApplicationContext context;
    private EventPayoutService customerRequests;
    @Autowired PayoutReconciliationTransaction reconciliationTransaction;
    @Autowired PayoutExecutionService execution;
    @Autowired PayoutFailureService failureRecorder;
    @Autowired PayoutRetryClaimService retryClaims;
    @Autowired JdbcTemplate jdbc;
    @Autowired HikariDataSource dataSource;
    @Autowired PlatformTransactionManager transactions;
    @PersistenceContext EntityManager entityManager;
    @MockitoBean Clock payoutClock;
    @MockitoBean SecureRandom payoutRandom;
    @MockitoSpyBean PayoutReconciliationService reconciliation;
    @MockitoSpyBean EventPayoutHistoryRepository history;
    @MockitoSpyBean EventPayoutRepository payouts;
    @MockitoSpyBean AccountEntryRepository accountEntries;

    private JdbcTemplate observer;
    private String customer;
    private String funder;
    private String debit;
    private String credit;
    private long eventId;
    private long payoutId;
    private UUID uuid;

    @Autowired TestMysql testMysql;
    private CommittedFixtures fixtures;
    private long productId;
    // 지급 마스터/이력의 이상 증거는 행 단위 후처리 대신 검수 DB에 보존한다.

    @BeforeEach
    void setUp() {
        setUp(java.util.concurrent.ThreadLocalRandom.current().nextLong(1L << 40, 1L << 52));
    }

    private void setUp(long fixtureProductId) {
        productId = fixtureProductId;
        observer = testMysql.directJdbc();
        performance = testMysql.performanceJdbc();
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        customer = "TC" + suffix;
        funder = "TF" + suffix;
        debit = "D-" + suffix;
        credit = "C-" + suffix;
        fixtures = new CommittedFixtures(observer);
        fixtures.create(() -> {
            insertAccount(debit, funder, 10_000);
            insertAccount(credit, customer, 500);
            eventId = insertKey("""
                    INSERT INTO event_main (event_dept_code, event_type, event_year, event_name, event_status,
                        event_start_datetime, event_end_datetime, event_account, event_amount,
                        created_datetime, updated_datetime)
                    VALUES ('TEST', 'CASH', 2026, '일일 캐시', 'ACTIVE', '2026-11-01', '2026-12-31', ?, 0,
                        UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """, debit);
            observer.update("""
                    INSERT INTO event_products (event_product_id, event_id, product_code, product_name, product_status,
                        payout_cycle, payout_max_amount, created_datetime, updated_datetime)
                    VALUES (?, ?, 'TX4', '일일 캐시', 'ACTIVE', 'DAILY', 500, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """, productId, eventId);
            uuid = UUID.randomUUID();
            payoutId = insertPayout(BUSINESS_DATE, uuid);
            insertHistory(payoutId, uuid, 1, 1, "PROCESSING", BUSINESS_DATE.toString());
        });
        customerRequests = PayoutFixtureRequests.forProduct(context, productId);
        when(payoutClock.instant()).thenReturn(EXPIRES.plusSeconds(1));
        when(payoutRandom.nextLong(500L)).thenReturn(99L);
    }

    @AfterEach
    void clearProxyFault() {
        proxy.clearFault();
    }

    /**
     * 완료 지급이 있는 상품 700004에 다른 fixture가 충돌하는 경우를 검증한다.
     * 최초 이체가 커밋된 상태에서 동일 상품 ID로 독립 setup을 실행해 이전 지급의 업무키, UUID,
     * 지급 이력, 거래원장과 잔액이 한 필드도 바뀌지 않는지 독립 JDBC로 확인한다.
     */
    @Test
    void fixtureSetupCollisionPreservesExistingCompletedPayout() {
        setUp(700004);
        execution.execute(claim(), new PayoutExecutionService.CompletionObservation());
        assertCompletedPayment();
        assertHistory(uuid, List.of("PROCESSING", "COMPLETED"));
        var before = completedFixtureSnapshot();

        var collidingTest = new PayoutReconciliationIntegrationTest();
        collidingTest.testMysql = testMysql;
        collidingTest.proxy = proxy;
        assertThatThrownBy(() -> collidingTest.setUp(productId))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("700004");

        assertThat(completedFixtureSnapshot()).usingRecursiveComparison().isEqualTo(before);
        assertThat(observer.queryForObject("SELECT COUNT(*) FROM customers WHERE customer_no IN (?, ?)",
                Long.class, collidingTest.customer, collidingTest.funder)).isZero();
        assertThat(observer.queryForObject("SELECT COUNT(*) FROM event_main WHERE event_id = ?",
                Long.class, collidingTest.eventId)).isZero();
    }

    private List<List<Map<String, Object>>> completedFixtureSnapshot() {
        return List.of(
                observer.queryForList("SELECT * FROM event_products WHERE event_product_id = ?", productId),
                observer.queryForList("SELECT * FROM events_payouts WHERE payout_id = ?", payoutId),
                observer.queryForList("SELECT * FROM events_payouts_history WHERE payout_id = ? ORDER BY tran_seq",
                        payoutId),
                observer.queryForList("SELECT * FROM account_entries WHERE tran_uuid = ? ORDER BY entry_id",
                        binary(uuid)),
                observer.queryForList("SELECT * FROM accounts WHERE account_no IN (?, ?) ORDER BY account_no",
                        debit, credit));
    }

    /**
     * 고객 접수시각과 저장된 현재 시도의 시작시각으로 600초 경계를 검증한다.
     * 같은 업무일의 미완료 건은 경계 직전까지 TX4를 호출하지 않으며, 경계부터 같은 UUID를 한 번 종결한다.
     * 시계를 다시 읽어 경계를 판단하면 처음 접수한 고객 요청이 잘못 종결될 수 있다.
     */
    @ParameterizedTest
    @CsvSource({"-1000,false", "0,true", "1000,true"})
    void customerCheckInUsesInclusiveExpiry(long nanos, boolean expired) {
        setProcessingStart(CUSTOMER_START);
        Instant receivedAt = CUSTOMER_EXPIRY.plusNanos(nanos);
        Instant recordedAt = receivedAt.plusSeconds(3);
        when(payoutClock.instant()).thenReturn(receivedAt, recordedAt);

        var response = customerRequests.requestCheckIn(customer);

        assertThat(response.outcome()).isEqualTo(EXISTING);
        assertThat(response.tranUuid()).isEqualTo(uuid);
        assertThat(response.attemptNo()).isNull();
        assertThat(response.payoutStatus()).isEqualTo("PROCESSING");
        assertThat(response.processingStartedDatetime()).isEqualTo(LocalDateTime.ofInstant(CUSTOMER_START, ZoneOffset.UTC));
        verify(payoutClock, times(expired ? 2 : 1)).instant();
        verify(payouts, times(expired ? 1 : 0)).findByIdForUpdateNoWait(payoutId);
        if (expired) {
            assertThat(response.reconciliation().outcome()).isEqualTo(RETRY_ALLOWED);
            assertThat(response.reconciliation().reason()).isEqualTo(PROCESSING_EXPIRED);
            assertThat(response.reconciliation().attemptNo()).isEqualTo(1);
            assertThat(response.reconciliation().payoutStatus()).isEqualTo("FAILED");
            assertMasterUnchangedExceptStatus("FAILED", uuid);
            assertHistory(uuid, List.of("PROCESSING", "FAILED"));
            assertThat(observer.queryForObject("""
                    SELECT created_datetime FROM events_payouts_history WHERE payout_id = ? AND tran_seq = 2
                    """, LocalDateTime.class, payoutId)).isEqualTo(LocalDateTime.ofInstant(recordedAt, ZoneOffset.UTC));
        } else {
            assertThat(response.reconciliation()).isNull();
            assertProcessingWithoutPayment();
        }
        assertNoPayment();
        verify(payoutRandom, never()).nextLong(500L);
    }

    /**
     * 완료·실패 지급은 고객 경로에서 원장 검증 결과를 받고, 기존 검토 상태는 조회 응답으로 유지한다.
     * 종료 이력의 반복 기록이나 이상 지급에 대한 성공 안내를 방지한다.
     */
    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "FAILED", "REVIEW_REQUIRED"})
    void customerCheckInReturnsTerminalStateEvidence(String status) {
        if ("COMPLETED".equals(status)) {
            execution.execute(claim(), new PayoutExecutionService.CompletionObservation());
        } else {
            markTerminal(status);
        }

        when(payoutClock.instant()).thenReturn(CUSTOMER_EXPIRY);
        var response = customerRequests.requestCheckIn(customer);

        assertThat(response.outcome()).isEqualTo(EXISTING);
        assertThat(response.payoutStatus()).isEqualTo(status);
        if ("REVIEW_REQUIRED".equals(status)) {
            assertThat(response.reconciliation()).isNull();
            verify(payouts, never()).findByIdForUpdateNoWait(payoutId);
        } else {
            var decision = response.reconciliation();
            assertThat(decision.outcome()).isEqualTo("COMPLETED".equals(status) ? ALREADY_COMPLETED : RETRY_ALLOWED);
            assertThat(decision.payoutStatus()).isEqualTo(status);
            assertThat(decision.currentUuid()).isEqualTo(uuid);
            assertThat(decision.attemptNo()).isEqualTo(1);
        }
        assertMasterUnchangedExceptStatus(status, uuid);
        assertHistory(uuid, List.of("PROCESSING", status));
        if ("COMPLETED".equals(status)) {
            assertCompletedPayment();
        } else {
            assertNoPayment();
        }
    }

    /**
     * 마감 경계 양쪽에서 동일 업무키의 만료 지급은 대사할 수 있다.
     * 마감부터 신규 선점과 명시적 재거래를 차단해 조회 허용이 자금 이동으로 번지지 않게 한다.
     */
    @ParameterizedTest
    @ValueSource(strings = {"2026-11-24T14:55:59.999999Z", "2026-11-24T14:56:00Z"})
    void customerCheckInCanReconcileAtCutoff(String receivedAt) {
        setProcessingStart(CUSTOMER_START);
        when(payoutClock.instant()).thenReturn(Instant.parse(receivedAt));
        var response = customerRequests.requestCheckIn(customer);
        assertThat(response.reconciliation().outcome()).isEqualTo(RETRY_ALLOWED);
        assertHistory(uuid, List.of("PROCESSING", "FAILED"));
        if (receivedAt.endsWith("14:56:00Z")) {
            assertThatThrownBy(() -> customerRequests.requestCheckIn(funder)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> customerRequests.requestRetry(customer, payoutId, uuid))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(observer.queryForObject("SELECT COUNT(*) FROM events_payouts WHERE event_product_id = ?",
                    Integer.class, productId)).isOne();
        }
        assertNoPayment();
    }

    /**
     * 자정 이후 ID 기반 재확인은 전날 거래를 조회하고, 신규 출석은 새 업무키로 TX2를 한 번 실행한다.
     * 두 거래가 섞이면 이전 UUID가 지급되거나 당일 지급이 잘못 차단될 수 있다.
     */
    @Test
    void nextDayCheckInPaysNewWorkAndRecheckUsesThePreviousId() {
        when(payoutClock.instant()).thenReturn(EXPIRES);
        assertThat(customerRequests.recheckPayout(funder, payoutId, uuid).reason()).isEqualTo(PAYOUT_NOT_FOUND);
        assertThat(customerRequests.recheckPayout(customer, payoutId, uuid).outcome()).isEqualTo(RETRY_ALLOWED);
        var fresh = customerRequests.requestCheckIn(customer);

        assertThat(fresh.outcome()).isEqualTo(PayoutClaimResult.Outcome.COMPLETED);
        assertThat(fresh.reconciliation()).isNull();
        assertThat(fresh.payoutId()).isNotEqualTo(payoutId);
        assertThat(fresh.tranDate()).isEqualTo(BUSINESS_DATE.plusDays(1));
        assertMasterUnchangedExceptStatus("FAILED", uuid);
        assertHistory(uuid, List.of("PROCESSING", "FAILED"));
        assertThat(observer.queryForList("""
                SELECT payout_period_key FROM events_payouts WHERE customer_no = ? ORDER BY payout_period_key
                """, String.class, customer)).containsExactly("2026-11-24", "2026-11-25");
        assertThat(observer.queryForList("""
                SELECT tran_amount FROM account_entries WHERE tran_uuid = ? ORDER BY tran_amount
                """, Long.class, binary(fresh.tranUuid()))).containsExactly(-100L, 100L);
        assertThat(observer.queryForObject("SELECT COUNT(*) FROM account_entries WHERE tran_uuid = ?", Integer.class,
                binary(uuid))).isZero();
        verify(payouts, never()).findByIdForUpdateNoWait(fresh.payoutId());
        verify(payoutRandom, times(1)).nextLong(500L);
    }

    /**
     * 전일 업무키를 유지한 재거래는 새 시도 시작시각이 600초를 채운 시점부터 종결한다.
     * 최초 지급일로 만료를 계산하면 새 시도의 실행 권한을 너무 이르게 종료하게 된다.
     */
    @Test
    void recheckUsesRetryStartAndPreservesTheFirstBusinessDate() {
        markTerminal("FAILED");
        Instant retryStart = Instant.parse("2026-11-25T03:00:00Z");
        var retry = retryClaims.claim(customer, payoutId, uuid, retryStart, new PayoutClaimWrite());
        when(payoutClock.instant()).thenReturn(retryStart.plusSeconds(600).minusNanos(1000));
        assertThat(customerRequests.recheckPayout(customer, payoutId, retry.tranUuid()).outcome())
                .isEqualTo(STILL_PROCESSING);
        assertHistory(retry.tranUuid(), List.of("PROCESSING"));

        when(payoutClock.instant()).thenReturn(retryStart.plusSeconds(600));
        var decision = customerRequests.recheckPayout(customer, payoutId, retry.tranUuid());
        assertThat(decision.reason()).isEqualTo(PROCESSING_EXPIRED);
        assertThat(decision.attemptNo()).isEqualTo(2);
        assertMasterUnchangedExceptStatus("FAILED", retry.tranUuid());
        assertHistory(retry.tranUuid(), List.of("PROCESSING", "FAILED"));
        assertNoPayment();
    }

    /**
     * 한 고객 TX4가 미커밋 상태로 잠금을 유지할 때 같은 지급의 후속 요청 아홉 건을 실행한다.
     * 다른 지급은 독립적으로 처리하고 순차 재요청은 실패 이력을 추가하지 않아야 한다.
     */
    @Test
    void tenCustomerRequestsRecordOneFailureWithIndependentPayoutProgress() throws Exception {
        setProcessingStart(CUSTOMER_START);
        when(payoutClock.instant()).thenReturn(CUSTOMER_EXPIRY);
        var otherUuid = UUID.randomUUID();
        var otherDate = BUSINESS_DATE.minusDays(1);
        long otherId = insertPayout(otherDate, otherUuid);
        insertHistory(otherId, otherUuid, 1, 1, "PROCESSING", otherDate.toString());
        var flushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            EventPayoutHistory row = invocation.getArgument(0);
            entityManager.persist(row);
            entityManager.flush();
            if (row.getPayoutId().equals(payoutId)) {
                flushed.countDown();
                await(release);
            }
            return row;
        }).when(history).save(any(EventPayoutHistory.class));

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> customerRequests.requestCheckIn(customer));
            try {
                await(flushed);
                var peers = new ArrayList<Future<PayoutClaimResult>>();
                for (int i = 0; i < 9; i++) {
                    peers.add(threads.submit(() -> customerRequests.requestCheckIn(customer)));
                }
                for (var peer : peers) {
                    assertBusy(peer.get(5, TimeUnit.SECONDS).reconciliation(), payoutId, uuid);
                }
                assertThat(first).isNotDone();
                assertThat(performance.queryForObject("""
                        SELECT COUNT(*) FROM performance_schema.events_statements_history
                        WHERE MYSQL_ERRNO = 3572 AND LOWER(SQL_TEXT) = ?
                        """, Integer.class,
                        "select * from events_payouts where payout_id = " + payoutId + " for update nowait")).isPositive();
                var independent = threads.submit(() -> customerRequests.recheckPayout(customer, otherId, otherUuid));
                assertThat(independent.get(5, TimeUnit.SECONDS).outcome()).isEqualTo(STILL_PROCESSING);
                assertProcessingWithoutPayment();
            } finally {
                release.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS).reconciliation().reason()).isEqualTo(PROCESSING_EXPIRED);
        }

        for (int i = 0; i < 2; i++) {
            assertThat(customerRequests.requestCheckIn(customer).reconciliation().reason()).isEqualTo(VERIFIED_FAILED_UNPAID);
        }
        assertMasterUnchangedExceptStatus("FAILED", uuid);
        assertHistory(uuid, List.of("PROCESSING", "FAILED"));
        assertNoPayment();
    }

    /**
     * 재거래 안내를 여러 번 받은 두 요청자가 같은 FAILED UUID로 동시에 명시적 재거래를 신청한다.
     * 정상 이체와 TX2 전체 롤백 각각에서 같은 실패 UUID로 두 번째 새 시도를 시작하면 안 된다.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retryAllowedDoesNotGrantMoreThanOneExplicitRetry(boolean succeed) throws Exception {
        markTerminal("FAILED");
        when(payoutClock.instant()).thenReturn(CUSTOMER_EXPIRY);
        for (int i = 0; i < 2; i++) {
            assertThat(customerRequests.requestCheckIn(customer).reconciliation().outcome()).isEqualTo(RETRY_ALLOWED);
        }
        assertNoPayment();
        if (!succeed) {
            doAnswer(invocation -> {
                EventPayoutHistory row = invocation.getArgument(0);
                if ("COMPLETED".equals(row.getTranStatus())) {
                    throw new DataAccessResourceFailureException("injected before retry TX2 commit");
                }
                entityManager.persist(row);
                entityManager.flush();
                return row;
            }).when(history).saveAndFlush(any(EventPayoutHistory.class));
        }

        var barrier = new CyclicBarrier(2);
        var completed = new ArrayList<PayoutClaimResult>();
        var rejected = new ArrayList<Throwable>();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var retries = new ArrayList<Future<PayoutClaimResult>>();
            for (int i = 0; i < 2; i++) {
                retries.add(threads.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return customerRequests.requestRetry(customer, payoutId, uuid);
                }));
            }
            for (var retry : retries) {
                try {
                    completed.add(retry.get(10, TimeUnit.SECONDS));
                } catch (ExecutionException failure) {
                    rejected.add(failure.getCause());
                }
            }
        }
        var retryUuid = UUID.fromString(observer.queryForObject(
                "SELECT BIN_TO_UUID(tran_uuid) FROM events_payouts WHERE payout_id = ?", String.class, payoutId));
        assertThat(retryUuid).isNotEqualTo(uuid);
        assertThat(rejected).filteredOn(error -> error.getClass() == IllegalStateException.class).hasSize(1);
        assertThat(observer.queryForList("""
                SELECT DISTINCT attempt_no FROM events_payouts_history WHERE payout_id = ? ORDER BY attempt_no
                """, Integer.class, payoutId)).containsExactly(1, 2);
        assertHistory(uuid, List.of("PROCESSING", "FAILED"));
        assertHistory(retryUuid, List.of("PROCESSING", succeed ? "COMPLETED" : "FAILED"));
        if (succeed) {
            assertThat(completed).singleElement().satisfies(result -> {
                assertThat(result.tranUuid()).isEqualTo(retryUuid);
                assertThat(result.attemptNo()).isEqualTo(2);
            });
            assertThat(rejected).hasSize(1);
            assertCompletedPayment(retryUuid);
        } else {
            assertThat(completed).isEmpty();
            assertThat(rejected).hasSize(2).anySatisfy(error -> assertThat(error)
                    .isInstanceOfSatisfying(PayoutExecutionException.class, executionFailure -> {
                        assertThat(executionFailure.getOutcome()).isEqualTo(PayoutExecutionException.Outcome.ROLLED_BACK);
                        assertThat(executionFailure.getFailureRecordOutcome())
                                .isEqualTo(PayoutExecutionException.FailureRecordOutcome.RECORDED);
                    }));
            assertNoPayment();
        }
        assertThatThrownBy(() -> customerRequests.requestRetry(customer, payoutId, uuid))
                .isInstanceOf(IllegalStateException.class);
        verify(payoutRandom, never()).nextLong(500L);
    }

    /**
     * 일반 EXISTING 조회와 TX4 잠금 사이에 명시적 재선점이 커밋되는 순서를 만든다.
     * 새 UUID를 현재 응답에 전달하되 같은 요청에서 대사 대상을 바꾸면 안 된다.
     */
    @Test
    void customerCheckInDoesNotRetargetAnAttemptChangedAfterLookup() {
        markTerminal("FAILED");
        when(payoutClock.instant()).thenReturn(CUSTOMER_EXPIRY);
        doAnswer(invocation -> {
            retryClaims.claim(customer, payoutId, uuid, CUSTOMER_EXPIRY, new PayoutClaimWrite());
            return invocation.callRealMethod();
        }).when(reconciliation).reconcile(customer, payoutId, uuid, CUSTOMER_EXPIRY, null);

        var response = customerRequests.requestCheckIn(customer);

        assertThat(response.tranUuid()).isEqualTo(uuid);
        var decision = response.reconciliation();
        assertThat(decision.outcome()).isEqualTo(ATTEMPT_CHANGED);
        assertThat(decision.targetUuid()).isEqualTo(uuid);
        assertThat(decision.currentUuid()).isNotNull().isNotEqualTo(uuid);
        assertThat(decision.payoutStatus()).isEqualTo("PROCESSING");
        verify(payouts, times(1)).findByIdForUpdateNoWait(payoutId);
        assertMasterUnchangedExceptStatus("PROCESSING", decision.currentUuid());
        assertHistory(uuid, List.of("PROCESSING", "FAILED"));
        assertHistory(decision.currentUuid(), List.of("PROCESSING"));
        assertNoPayment();
    }

    /**
     * 타 마스터 UUID 연결이나 부분 원장이 있는 FAILED를 TX4가 운영 검토 대상으로 판정한다.
     * 별도 재거래도 잠금 아래 같은 위험을 차단해야 기존 FAILED 상태를 우회할 수 없다.
     */
    @ParameterizedTest
    @ValueSource(strings = {"CURRENT_UUID", "PREVIOUS_UUID", "DEBIT", "SAME_ACCOUNT"})
    void inconsistentFailedPayoutCannotBypassReviewThroughExplicitRetry(String defect) {
        markTerminal("FAILED");
        when(payoutClock.instant()).thenReturn(CUSTOMER_EXPIRY);
        UUID failedUuid = uuid;
        switch (defect) {
            case "CURRENT_UUID" -> insertPayout(BUSINESS_DATE.minusDays(1), uuid);
            case "PREVIOUS_UUID" -> {
                var retry = retryClaims.claim(customer, payoutId, uuid, CUSTOMER_EXPIRY, new PayoutClaimWrite());
                failedUuid = retry.tranUuid();
                observer.update("UPDATE events_payouts SET payout_status = 'FAILED' WHERE payout_id = ?", payoutId);
                insertHistory(payoutId, failedUuid, 2, 2, "FAILED", BUSINESS_DATE.toString());
                insertPayout(BUSINESS_DATE.minusDays(1), uuid);
            }
            case "DEBIT" -> insertEntry(uuid, debit, funder, "DEBIT", -100L, BUSINESS_DATE, 1);
            case "SAME_ACCOUNT" -> {
                observer.update("UPDATE accounts SET customer_no = ?, version = version + 1 WHERE account_no = ?", customer, debit);
                observer.update("""
                        UPDATE events_payouts SET credit_account_no = debit_account_no WHERE payout_id = ?
                        """, payoutId);
            }
        }
        var masterQuery = """
                SELECT payout_status, HEX(tran_uuid) AS uuid_hex, credit_account_no, processing_started_datetime,
                    updated_datetime, completed_datetime FROM events_payouts WHERE payout_id = ?
                """;
        var master = observer.queryForMap(masterQuery, payoutId);
        var oldHistory = historyStatuses(failedUuid);
        var decision = customerRequests.requestCheckIn(customer).reconciliation();
        assertThat(decision.outcome()).isEqualTo(REVIEW_REQUIRED);
        assertThat(decision.payoutStatus()).isEqualTo("FAILED");
        UUID target = failedUuid;
        assertThatThrownBy(() -> customerRequests.requestRetry(customer, payoutId, target))
                .isInstanceOfAny(IllegalStateException.class, IllegalArgumentException.class);
        assertThat(observer.queryForMap(masterQuery, payoutId)).isEqualTo(master);
        assertHistory(target, oldHistory);
        assertHistory(uuid, List.of("PROCESSING", "FAILED"));
        if ("DEBIT".equals(defect)) {
            assertThat(observer.queryForList("""
                    SELECT tran_amount FROM account_entries WHERE tran_uuid = ? ORDER BY tran_amount
                    """, Long.class, binary(uuid))).containsExactly(-100L);
        } else {
            assertNoPayment();
        }
    }

    /**
     * 잠금 이후 계좌원장 조회가 실패하는 고객 대사에서 판정 불가를 반환한다.
     * 장애를 원장 부재나 경합으로 오분류하면 기존 시도를 잘못 종결할 수 있다.
     */
    @Test
    void customerCheckInDoesNotRetryWhenLedgerLookupFails() {
        setProcessingStart(CUSTOMER_START);
        when(payoutClock.instant()).thenReturn(CUSTOMER_EXPIRY);
        doThrow(new DataAccessResourceFailureException("injected ledger read failure"))
                .when(accountEntries).findByTranUuidIn(any());
        var response = customerRequests.requestCheckIn(customer);
        assertThat(response.reconciliation().outcome()).isEqualTo(OUTCOME_UNKNOWN);
        assertThat(response.reconciliation().reason()).isEqualTo(DATABASE_OR_COMMIT_UNCONFIRMED);
        verify(payouts, times(1)).findByIdForUpdateNoWait(payoutId);
        assertProcessingWithoutPayment();
    }

    /**
     * 신규 TX1의 실제 COMMIT 요청 또는 성공 응답을 끊은 뒤 같은 고객 호출의 복구 결과를 검증한다.
     * 재조회에서 확인된 최초 이력은 대사나 이체를 자동으로 시작하는 권한이 될 수 없다.
     */
    @ParameterizedTest
    @EnumSource(value = MysqlCommitFaultProxy.Mode.class, names = {"BEFORE_COMMIT", "DROP_COMMIT_RESPONSE"})
    void customerFirstClaimCommitUncertaintyDoesNotStartTx2OrTx4(MysqlCommitFaultProxy.Mode mode) throws Exception {
        when(payoutClock.instant()).thenReturn(EXPIRES);
        var fault = new AtomicReference<CompletableFuture<Boolean>>();
        doAnswer(invocation -> {
            EventPayoutHistory row = invocation.getArgument(0);
            entityManager.persist(row);
            entityManager.flush();
            armCommitFault(mode, fault);
            return row;
        }).when(history).saveAndFlush(any(EventPayoutHistory.class));

        var response = customerRequests.requestCheckIn(customer);
        boolean committed = mode == MysqlCommitFaultProxy.Mode.DROP_COMMIT_RESPONSE;
        assertThat(fault.get().get(5, TimeUnit.SECONDS)).isEqualTo(committed);
        assertThat(response.outcome()).isEqualTo(committed ? EXISTING : OUTCOME_PENDING);
        assertThat(response.reconciliation()).isNull();
        verify(payouts, never()).findByIdForUpdateNoWait(any());
        verify(payoutRandom, times(1)).nextLong(500L);
        assertThat(observer.queryForObject("""
                SELECT COUNT(*) FROM events_payouts WHERE customer_no = ? AND payout_period_key = '2026-11-25'
                """, Integer.class, customer)).isEqualTo(committed ? 1 : 0);
        assertThat(observer.queryForList("""
                SELECT tran_status FROM events_payouts_history WHERE tran_uuid = ? ORDER BY tran_seq
                """, String.class, binary(response.tranUuid())))
                .containsExactlyElementsOf(committed ? List.of("PROCESSING") : List.of());
        assertNoPayment();
    }

    /**
     * TX2의 COMMIT이 서버에 도달하기 전에 연결을 끊는다.
     * 지급 호출은 결과를 보류하고, 만료 후에만 TX4가 미지급으로 재요청을 허용한다.
     */
    @Test
    void tx2DisconnectBeforeCommitLeavesPayoutUnpaidUntilReconciliation() throws Exception {
        var failure = requestPayoutWithCommitFault(MysqlCommitFaultProxy.Mode.BEFORE_COMMIT, null);

        assertThat(failure.getOutcome()).isEqualTo(PayoutExecutionException.Outcome.OUTCOME_UNKNOWN);
        assertThat(failure.getFailureRecordOutcome())
                .isEqualTo(PayoutExecutionException.FailureRecordOutcome.NOT_ATTEMPTED);
        assertFaultedPayoutStatus(failure, "PROCESSING");
        assertThat(faultedPayoutHistory(failure)).containsExactly("PROCESSING");
        assertFaultedPayoutUnpaid(failure);

        when(payoutClock.instant()).thenReturn(EXPIRES.plusSeconds(601));
        var result = customerRequests.recheckPayout(customer, failure.getPayoutId(), failure.getTranUuid());
        assertThat(result.outcome()).isEqualTo(RETRY_ALLOWED);
        assertThat(result.reason()).isEqualTo(PROCESSING_EXPIRED);
        assertThat(result.currentUuid()).isEqualTo(failure.getTranUuid());
        assertFaultedPayoutStatus(failure, "FAILED");
        assertThat(faultedPayoutHistory(failure)).containsExactly("PROCESSING", "FAILED");
        assertFaultedPayoutUnpaid(failure);
    }

    /**
     * MySQL이 TX2를 커밋한 뒤 성공 응답만 유실시킨다.
     * TX4는 같은 UUID의 완료를 확인하고 잔액, 버전, 원장에 추가 변경을 만들지 않는다.
     */
    @Test
    void tx2CommitResponseLossIsReconciledWithoutAnotherTransfer() throws Exception {
        var failure = requestPayoutWithCommitFault(MysqlCommitFaultProxy.Mode.DROP_COMMIT_RESPONSE, null);

        assertThat(failure.getOutcome()).isEqualTo(PayoutExecutionException.Outcome.OUTCOME_UNKNOWN);
        assertThat(failure.getFailureRecordOutcome())
                .isEqualTo(PayoutExecutionException.FailureRecordOutcome.NOT_ATTEMPTED);
        assertFaultedPayoutStatus(failure, "COMPLETED");
        assertThat(faultedPayoutHistory(failure)).containsExactly("PROCESSING", "COMPLETED");
        assertCompletedPayment(failure.getTranUuid());

        var result = customerRequests.recheckPayout(customer, failure.getPayoutId(), failure.getTranUuid());
        assertThat(result.outcome()).isEqualTo(ALREADY_COMPLETED);
        assertThat(result.currentUuid()).isEqualTo(failure.getTranUuid());
        assertCompletedPayment(failure.getTranUuid());
        assertThat(faultedPayoutHistory(failure)).containsExactly("PROCESSING", "COMPLETED");
        assertThat(observer.queryForList("SELECT version FROM accounts WHERE account_no IN (?, ?)",
                Long.class, debit, credit)).containsExactly(1L, 1L);
    }

    /**
     * 완료 이력 flush 뒤 TX2를 롤백시킨 후, TX3의 COMMIT 요청 또는 성공 응답을 실제 소켓에서 잃는다.
     * TX2 오류가 보존돼야 하고 TX4는 실제 DB 상태에 따라 실패 확정 유무를 구별해야 한다.
     */
    @ParameterizedTest
    @EnumSource(value = MysqlCommitFaultProxy.Mode.class, names = {"BEFORE_COMMIT", "DROP_COMMIT_RESPONSE"})
    void tx3CommitFaultPreservesTx2ErrorAndReconcilesUnpaidPayout(MysqlCommitFaultProxy.Mode mode)
            throws Exception {
        var original = new IllegalStateException("injected TX2 failure after completion flush");
        var failure = requestPayoutWithCommitFault(mode, original);
        boolean failureRecorded = mode == MysqlCommitFaultProxy.Mode.DROP_COMMIT_RESPONSE;

        assertThat(failure.getOutcome()).isEqualTo(PayoutExecutionException.Outcome.ROLLED_BACK);
        assertThat(failure.getFailureRecordOutcome())
                .isEqualTo(PayoutExecutionException.FailureRecordOutcome.OUTCOME_UNKNOWN);
        assertThat(failure.getCause()).isSameAs(original);
        assertThat(failure.getSuppressed()).hasSize(1);
        assertFaultedPayoutStatus(failure, failureRecorded ? "FAILED" : "PROCESSING");
        assertThat(faultedPayoutHistory(failure)).containsExactlyElementsOf(
                failureRecorded ? List.of("PROCESSING", "FAILED") : List.of("PROCESSING"));
        assertFaultedPayoutUnpaid(failure);
        var recordedError = failureRecorded ? faultedPayoutError(failure) : null;

        // 이미 FAILED인 지급은 만료 전에 판정한다. PROCESSING은 만료 이후에 새 실패 이력이 필요하다.
        when(payoutClock.instant()).thenReturn(failureRecorded ? EXPIRES : EXPIRES.plusSeconds(601));
        var result = customerRequests.recheckPayout(customer, failure.getPayoutId(), failure.getTranUuid());
        assertThat(result.outcome()).isEqualTo(RETRY_ALLOWED);
        assertThat(result.reason()).isEqualTo(failureRecorded ? VERIFIED_FAILED_UNPAID : PROCESSING_EXPIRED);
        assertThat(result.currentUuid()).isEqualTo(failure.getTranUuid());
        assertFaultedPayoutStatus(failure, "FAILED");
        assertThat(faultedPayoutHistory(failure)).containsExactly("PROCESSING", "FAILED");
        var reconciledError = faultedPayoutError(failure);
        if (failureRecorded) {
            assertThat(reconciledError).isEqualTo(recordedError).containsEntry("error_code", "TX2_ROLLED_BACK");
        } else {
            assertThat(reconciledError).containsEntry("error_code", "PAYOUT_PROCESSING_EXPIRED");
        }
        assertFaultedPayoutUnpaid(failure);
    }

    private PayoutExecutionException requestPayoutWithCommitFault(MysqlCommitFaultProxy.Mode mode,
                                                                 IllegalStateException tx2Failure) throws Exception {
        // 다음 KST 업무일의 신규 TX1은 먼저 커밋된다. 프록시는 지정한 후속 트랜잭션의 세션에만 동작한다.
        when(payoutClock.instant()).thenReturn(EXPIRES);
        String targetStatus = tx2Failure == null ? "COMPLETED" : "FAILED";
        var fault = new AtomicReference<CompletableFuture<Boolean>>();
        var targetConnection = new AtomicReference<Long>();
        doAnswer(invocation -> {
            EventPayoutHistory row = invocation.getArgument(0);
            entityManager.persist(row);
            entityManager.flush();
            if ("COMPLETED".equals(row.getTranStatus())) {
                assertThat(jdbc.queryForList("""
                        SELECT tran_amount FROM account_entries WHERE tran_uuid = ? ORDER BY tran_amount
                        """, Long.class, binary(row.getTranUuid()))).containsExactly(-100L, 100L);
                if (tx2Failure != null) {
                    throw tx2Failure;
                }
            }
            if (targetStatus.equals(row.getTranStatus())) {
                assertThat(jdbc.queryForObject("SELECT payout_status FROM events_payouts WHERE payout_id = ?",
                        String.class, row.getPayoutId())).isEqualTo(targetStatus);
                targetConnection.set(armCommitFault(mode, fault));
            }
            return row;
        }).when(history).saveAndFlush(any(EventPayoutHistory.class));

        var failure = assertThrows(PayoutExecutionException.class, () -> customerRequests.requestCheckIn(customer));
        assertThat(fault.get()).as("대상 세션의 COMMIT 장애 등록").isNotNull();
        assertThat(fault.get().get(5, TimeUnit.SECONDS)).isEqualTo(mode == MysqlCommitFaultProxy.Mode.DROP_COMMIT_RESPONSE);
        // 연결 단절로 MySQL 세션의 롤백과 행 잠금 해제가 끝난 뒤 고객 대사를 한 번만 호출한다.
        Awaitility.await("장애 대상 MySQL 세션 종료").atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(performance.queryForObject("""
                        SELECT COUNT(*) FROM performance_schema.threads WHERE PROCESSLIST_ID = ?
                        """, Long.class, targetConnection.get())).isZero());
        verify(history, times(tx2Failure == null ? 2 : 3)).saveAndFlush(any(EventPayoutHistory.class));
        return failure;
    }

    private void assertFaultedPayoutStatus(PayoutExecutionException failure, String expectedStatus) {
        assertThat(observer.queryForObject("""
                SELECT payout_status FROM events_payouts WHERE payout_id = ? AND tran_uuid = ?
                """, String.class, failure.getPayoutId(), binary(failure.getTranUuid()))).isEqualTo(expectedStatus);
    }

    private List<String> faultedPayoutHistory(PayoutExecutionException failure) {
        return observer.queryForList("""
                SELECT tran_status FROM events_payouts_history
                WHERE payout_id = ? AND tran_uuid = ? ORDER BY tran_seq
                """, String.class, failure.getPayoutId(), binary(failure.getTranUuid()));
    }

    private Map<String, Object> faultedPayoutError(PayoutExecutionException failure) {
        return observer.queryForMap("""
                SELECT payout_history_id, error_code, error_message, created_datetime, updated_datetime
                FROM events_payouts_history WHERE payout_id = ? AND tran_uuid = ? AND tran_seq = 2
                """, failure.getPayoutId(), binary(failure.getTranUuid()));
    }

    private void assertFaultedPayoutUnpaid(PayoutExecutionException failure) {
        assertNoPayment();
        assertThat(observer.queryForObject("SELECT COUNT(*) FROM account_entries WHERE tran_uuid = ?",
                Long.class, binary(failure.getTranUuid()))).isZero();
        assertThat(observer.queryForList("SELECT version FROM accounts WHERE account_no IN (?, ?)",
                Long.class, debit, credit)).containsExactly(0L, 0L);
    }

    /**
     * TX1 커밋 후 응답 예외와 결과 확인 사이에 독립 트랜잭션으로 같은 시도의 실패 기록을 준비한다.
     * 현재 호출의 복구 조회가 FAILED를 보아도 TX4 호출 권한은 다음 별도 고객 요청에만 있다.
     */
    @Test
    void terminalStateSeenDuringClaimRecoveryIsReconciledOnlyOnNextRequest() {
        when(payoutClock.instant()).thenReturn(EXPIRES);
        doAnswer(invocation -> {
            EventPayoutHistory row = invocation.getArgument(0);
            entityManager.persist(row);
            entityManager.flush();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    observerTransaction().executeWithoutResult(status -> {
                        observer.update("UPDATE events_payouts SET payout_status = 'FAILED' WHERE payout_id = ?",
                                row.getPayoutId());
                        insertHistory(row.getPayoutId(), row.getTranUuid(), 1, 2, "FAILED", row.getPayoutPeriodKey());
                    });
                    throw new DataAccessResourceFailureException("injected after initial claim commit");
                }
            });
            return row;
        }).when(history).saveAndFlush(any(EventPayoutHistory.class));

        var recovered = customerRequests.requestCheckIn(customer);
        assertThat(recovered.outcome()).isEqualTo(EXISTING);
        assertThat(recovered.payoutStatus()).isEqualTo("FAILED");
        assertThat(recovered.reconciliation()).isNull();
        verify(payouts, never()).findByIdForUpdateNoWait(recovered.payoutId());

        var followUp = customerRequests.requestCheckIn(customer);
        assertThat(followUp.tranUuid()).isEqualTo(recovered.tranUuid());
        assertThat(followUp.reconciliation().reason()).isEqualTo(VERIFIED_FAILED_UNPAID);
        verify(payouts, times(1)).findByIdForUpdateNoWait(recovered.payoutId());
        verify(payoutRandom, times(1)).nextLong(500L);
        assertNoPayment();
    }

    /**
     * 고객 TX4의 COMMIT 요청 또는 성공 응답을 끊고 독립 연결에서 실제 지급 상태를 관찰한다.
     * 커밋 확인 불가를 받은 같은 요청에서는 대사 반복, 선점 또는 이체를 실행하면 안 된다.
     */
    @ParameterizedTest
    @EnumSource(value = MysqlCommitFaultProxy.Mode.class, names = {"BEFORE_COMMIT", "DROP_COMMIT_RESPONSE"})
    void customerCheckInPreservesTx4CommitUncertainty(MysqlCommitFaultProxy.Mode mode) throws Exception {
        setProcessingStart(CUSTOMER_START);
        when(payoutClock.instant()).thenReturn(CUSTOMER_EXPIRY);
        var fault = new AtomicReference<CompletableFuture<Boolean>>();
        doAnswer(invocation -> {
            EventPayoutHistory row = invocation.getArgument(0);
            entityManager.persist(row);
            armCommitFault(mode, fault);
            return row;
        }).when(history).save(any(EventPayoutHistory.class));

        var response = customerRequests.requestCheckIn(customer);
        boolean committed = mode == MysqlCommitFaultProxy.Mode.DROP_COMMIT_RESPONSE;
        assertThat(fault.get().get(5, TimeUnit.SECONDS)).isEqualTo(committed);
        assertThat(response.reconciliation().outcome()).isEqualTo(OUTCOME_UNKNOWN);
        assertThat(response.reconciliation().payoutStatus()).isNull();
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertMasterUnchangedExceptStatus(committed ? "FAILED" : "PROCESSING", uuid);
            assertHistory(uuid, committed ? List.of("PROCESSING", "FAILED") : List.of("PROCESSING"));
        });
        verify(payouts, times(1)).findByIdForUpdateNoWait(payoutId);
        assertNoPayment();
    }

    /**
     * KST 자정을 넘은 요청에서도 UTC 시작 시각과 접수 시각 차이로 만료를 계산한다.
     * 경계 직전에는 상태를 보존하고, 경계부터 실패 이력을 추가해 기존 업무일과 금액을 보호한다.
     */
    @ParameterizedTest
    @CsvSource({"-1000,false", "0,true", "1000,true"})
    void usesInclusiveExpiryAtMicrosecondPrecision(long nanos, boolean expired) {
        var result = reconcile(EXPIRES.plusNanos(nanos));
        assertThat(result.outcome()).isEqualTo(expired ? RETRY_ALLOWED : STILL_PROCESSING);
        assertThat(result.payoutStatus()).isEqualTo(expired ? "FAILED" : "PROCESSING");
        assertThat(result.targetUuid()).isEqualTo(uuid);
        assertMasterUnchangedExceptStatus(expired ? "FAILED" : "PROCESSING", uuid);
        assertHistory(uuid, expired ? List.of("PROCESSING", "FAILED") : List.of("PROCESSING"));
        if (expired) {
            assertThat(result.attemptNo()).isEqualTo(1);
            assertThat(result.reason()).isEqualTo(PROCESSING_EXPIRED);
            assertThat(observer.queryForMap("""
                    SELECT error_code, error_message, processed_by_type, processed_by_id,
                        DATE_FORMAT(created_datetime, '%Y-%m-%d %H:%i:%s.%f') AS created_at
                    FROM events_payouts_history WHERE payout_id = ? AND tran_seq = 2
                    """, payoutId))
                    .containsEntry("error_code", "PAYOUT_PROCESSING_EXPIRED")
                    .containsEntry("error_message", "장기 미완료 지급 시도의 실행 권한이 종료되었습니다.")
                    .containsEntry("processed_by_type", "SYSTEM")
                    .containsEntry("processed_by_id", "PAYOUT_RECONCILIATION")
                    .containsEntry("created_at", "2026-11-24 15:05:01.123456");
        }
        assertNoPayment();
    }

    /**
     * 하루 전 거래일을 보존한 고객 재거래에 현재 UUID의 시작 시각을 적용한다.
     * 처음 TX4가 정리한 FAILED 이력을 실제 재거래가 수용하며, 이전 시작일로 새 시도를 만료시키지 않는다.
     */
    @Test
    void expiresCurrentRetryFromItsOwnStartAndRemainsEligibleForExplicitRetry() {
        insertHistory(payoutId, uuid, 1, 4, "PROCESSING", BUSINESS_DATE.toString());
        assertThat(reconcile(EXPIRES).outcome()).isEqualTo(RETRY_ALLOWED);
        assertThat(observer.queryForList("""
                SELECT tran_seq FROM events_payouts_history WHERE payout_id = ? ORDER BY tran_seq
                """, Integer.class, payoutId)).containsExactly(1, 4, 5);

        var retryStart = Instant.parse("2026-11-25T03:00:00Z");
        var retry = retryClaims.claim(customer, payoutId, uuid, retryStart, new PayoutClaimWrite());
        assertThat(retry.tranUuid()).isNotEqualTo(uuid);
        assertThat(retry.attemptNo()).isEqualTo(2);
        assertThat(retry.tranDate()).isEqualTo(BUSINESS_DATE);
        assertThat(reconcile(retryStart.plusSeconds(600).minusNanos(1000), retry.tranUuid(), 2).outcome())
                .isEqualTo(STILL_PROCESSING);
        var retryExpiry = retryStart.plusSeconds(600);
        when(payoutClock.instant()).thenReturn(retryExpiry.plusSeconds(1));
        var result = reconcile(retryExpiry, retry.tranUuid(), 2);
        assertThat(result.outcome()).isEqualTo(RETRY_ALLOWED);
        assertThat(result.attemptNo()).isEqualTo(2);
        assertMasterUnchangedExceptStatus("FAILED", retry.tranUuid());
        assertHistory(uuid, List.of("PROCESSING", "PROCESSING", "FAILED"));
        assertHistory(retry.tranUuid(), List.of("PROCESSING", "FAILED"));
        assertNoPayment();
    }

    /**
     * 정상 TX2 완료와 원장 쌍, 미지급으로 확인된 FAILED를 각각 읽는다.
     * 대사가 최종 상태를 반복 갱신하거나 상태 이력을 중복 추가하면 기존 감사 기록이 손상된다.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void verifiesTerminalStatesWithoutWriting(boolean paid) {
        if (paid) {
            execution.execute(claim(), new PayoutExecutionService.CompletionObservation());
        } else {
            markTerminal("FAILED");
        }
        var result = reconcile(EXPIRES);
        assertThat(result.outcome()).isEqualTo(paid ? ALREADY_COMPLETED : RETRY_ALLOWED);
        assertThat(result.reason()).isEqualTo(paid ? VERIFIED_PAYMENT : VERIFIED_FAILED_UNPAID);
        assertMasterUnchangedExceptStatus(paid ? "COMPLETED" : "FAILED", uuid);
        assertHistory(uuid, List.of("PROCESSING", paid ? "COMPLETED" : "FAILED"));
    }

    /**
     * 같은 UUID에 입출금 근거가 있으면 PROCESSING을 검토 대상으로 격리한다.
     * 정상 원장 쌍, 부분 지급, 추가 또는 변조된 원장, 이전 시도의 원장이 있어도 자동 재거래로 이어지지 않는다.
     */
    @ParameterizedTest
    @ValueSource(strings = {"pair", "onlyDebit", "onlyCredit", "extra", "previous"})
    void quarantinesProcessingWithAnyPaymentEvidence(String defect) {
        if ("previous".equals(defect)) {
            markTerminal("FAILED");
            var retry = retryClaims.claim(customer, payoutId, uuid, STARTED.plusSeconds(1), new PayoutClaimWrite());
            insertEntry(uuid, debit, funder, "DEBIT", -100, BUSINESS_DATE, 1);
            var result = reconcile(EXPIRES.plusSeconds(1), retry.tranUuid(), 2);
            assertReviewRecorded(result, retry.tranUuid());
            assertHistory(uuid, List.of("PROCESSING", "FAILED"));
            return;
        }

        if (!"onlyCredit".equals(defect)) {
            insertEntry(uuid, debit, funder, "DEBIT", -100, BUSINESS_DATE, 1);
        }
        if (!"onlyDebit".equals(defect)) {
            insertEntry(uuid, credit, customer, "CREDIT", 100, BUSINESS_DATE, 1);
        }
        if ("extra".equals(defect)) {
            // 별도 종류의 세 번째 행은 복합 UNIQUE를 통과하므로 대사 검증 대상이다.
            insertEntry(uuid, debit, funder, "FEE", -100, BUSINESS_DATE.plusDays(1), 1);
        }
        assertReviewRecorded(reconcile(EXPIRES), uuid);
        assertThat(reconcile(EXPIRES).reason()).isEqualTo(ALREADY_UNDER_REVIEW);
        assertThatThrownBy(() -> retryClaims.claim(customer, payoutId, uuid, EXPIRES, new PayoutClaimWrite()))
                .isInstanceOf(IllegalStateException.class);
        assertHistory(uuid, List.of("PROCESSING", "REVIEW_REQUIRED"));
    }

    /**
     * COMPLETED여도 UUID의 전체 원장 중 잘못된 계좌, 금액, 부호, 소유자 또는 날짜는 오류다.
     * 계좌나 거래일자로 조회를 좁히면 근거를 잃고 정상거래를 잘못 보고할 수 있다.
     */
    @ParameterizedTest
    @ValueSource(strings = {"account", "amount", "sign", "customer", "date", "extra", "debitCustomer"})
    void flagsCorruptCompletedEvidenceWithoutChangingTerminalStatus(String defect) {
        markTerminal("COMPLETED");
        insertEntry(uuid, debit, "debitCustomer".equals(defect) ? customer : funder, "DEBIT", -100,
                BUSINESS_DATE, 1);
        insertEntry(uuid, "account".equals(defect) ? debit : credit, "customer".equals(defect) ? funder : customer,
                "CREDIT", "amount".equals(defect) ? 101 : "sign".equals(defect) ? -100 : 100,
                "date".equals(defect) ? BUSINESS_DATE.plusDays(1) : BUSINESS_DATE, 2);
        if ("extra".equals(defect)) {
            // 별도 종류의 세 번째 행은 복합 UNIQUE를 통과하므로 대사 검증 대상이다.
            insertEntry(uuid, debit, funder, "FEE", -100, BUSINESS_DATE.plusDays(1), 1);
        }
        var result = reconcile(EXPIRES);
        assertThat(result.outcome()).isEqualTo(REVIEW_REQUIRED);
        assertThat(result.payoutStatus()).isEqualTo("COMPLETED");
        assertMasterUnchangedExceptStatus("COMPLETED", uuid);
        assertHistory(uuid, List.of("PROCESSING", "COMPLETED"));
    }

    /** COMPLETED의 무원장·단건은 정상 지급이나 재시도 근거가 아니며 완료 상태와 증거를 보존한다. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void incompleteCompletedLedgerRequiresReviewWithoutRepayment(boolean singleEntry) {
        markTerminal("COMPLETED");
        if (singleEntry) {
            insertEntry(uuid, debit, funder, "DEBIT", -100, BUSINESS_DATE, 1);
        }
        var before = completedFixtureSnapshot();

        var result = reconcile(EXPIRES);
        assertThat(result.outcome()).isEqualTo(REVIEW_REQUIRED);
        assertThat(result.reason()).isEqualTo(PayoutReconciliationResult.Reason.INCONSISTENT_LEDGER);
        assertMasterUnchangedExceptStatus("COMPLETED", uuid);
        assertHistory(uuid, List.of("PROCESSING", "COMPLETED"));
        assertThatThrownBy(() -> retryClaims.claim(customer, payoutId, uuid, EXPIRES, new PayoutClaimWrite()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(completedFixtureSnapshot()).usingRecursiveComparison().isEqualTo(before);
    }

    /**
     * FAILED에 자금 이동 증거가 있으면 재거래를 허용하지 않는다.
     * 기존 최종 상태는 보존하되 운영 검토 판정을 돌려준다.
     */
    @Test
    void verifiesFailedMustHaveNoEntries() {
        markTerminal("FAILED");
        insertEntry(uuid, credit, customer, "CREDIT", 100, BUSINESS_DATE, 1);
        var result = reconcile(EXPIRES);
        assertThat(result.outcome()).isEqualTo(REVIEW_REQUIRED);
        assertThat(result.payoutStatus()).isEqualTo("FAILED");
        assertMasterUnchangedExceptStatus("FAILED", uuid);
        assertHistory(uuid, List.of("PROCESSING", "FAILED"));
    }

    /**
     * 시도번호 혼입, 최초 이력 누락, 종료 상태 충돌 및 타 지급 UUID 연결을 확인한다.
     * 현재 시도를 안전하게 기록할 수 없으면 PROCESSING과 기존 이력을 보존한다.
     */
    @ParameterizedTest
    @ValueSource(strings = {"mixedAttempt", "duplicateAttempt", "missingFirst", "conflictingTerminal",
            "wrongBusinessKey", "foreignHistory", "foreignMaster", "sequenceLimit"})
    void refusesToAppendWhenCurrentHistoryIsUnsafe(String defect) {
        switch (defect) {
            case "mixedAttempt" -> insertHistory(payoutId, uuid, 2, 4, "PROCESSING", BUSINESS_DATE.toString());
            case "duplicateAttempt" ->
                    insertHistory(payoutId, UUID.randomUUID(), 1, 1, "PROCESSING", BUSINESS_DATE.toString());
            case "missingFirst" -> {
                observer.update("DELETE FROM events_payouts_history WHERE payout_id = ?", payoutId);
                insertHistory(payoutId, uuid, 1, 2, "PROCESSING", BUSINESS_DATE.toString());
            }
            case "conflictingTerminal" -> {
                insertHistory(payoutId, uuid, 1, 2, "FAILED", BUSINESS_DATE.toString());
                insertHistory(payoutId, uuid, 1, 3, "COMPLETED", BUSINESS_DATE.toString());
            }
            case "wrongBusinessKey" -> insertHistory(payoutId, uuid, 1, 4, "PROCESSING", "2026-11-25");
            case "foreignHistory" -> {
                long foreignPayout = insertPayout(BUSINESS_DATE.plusDays(1), UUID.randomUUID());
                insertHistory(foreignPayout, uuid, 1, 4, "PROCESSING", "2026-11-25");
            }
            case "foreignMaster" -> insertPayout(BUSINESS_DATE.plusDays(1), uuid);
            case "sequenceLimit" ->
                    insertHistory(payoutId, uuid, 1, Integer.MAX_VALUE, "PROCESSING", BUSINESS_DATE.toString());
            default -> throw new IllegalArgumentException(defect);
        }
        var before = historyStatuses(uuid);
        var result = reconcile(EXPIRES);
        assertThat(result.outcome()).isEqualTo(REVIEW_REQUIRED);
        assertThat(result.payoutStatus()).isEqualTo("PROCESSING");
        assertMasterUnchangedExceptStatus("PROCESSING", uuid);
        assertHistory(uuid, before);
        assertNoPayment();
    }

    /**
     * 이전 시도의 종료 상태만 불일치하면 식별이 가능한 현재 시도를 운영 검토로 묶는다.
     * 이전 기록을 고치거나 현재 시도에 잘못된 번호를 추가할 경우 감사 이력의 연결을 잃는다.
     */
    @Test
    void recordsReviewWhenOnlyPreviousHistoryIsInconsistent() {
        markTerminal("FAILED");
        var retry = retryClaims.claim(customer, payoutId, uuid, STARTED.plusSeconds(1), new PayoutClaimWrite());
        insertHistory(payoutId, uuid, 1, 3, "COMPLETED", BUSINESS_DATE.toString());
        var result = reconcile(EXPIRES.plusSeconds(1), retry.tranUuid(), 2);
        assertThat(result.reason()).isEqualTo(INCONSISTENT_LEDGER);
        assertReviewRecorded(result, retry.tranUuid());
        assertHistory(uuid, List.of("PROCESSING", "FAILED", "COMPLETED"));
        assertNoPayment();
    }

    /**
     * 소유권과 최초 조회의 예상 식별자를 잠금 아래 확인한다.
     * 다른 고객에게 지급 정보를 공개하거나 오래된 요청이 현재 시도를 변경하면 안 된다.
     */
    @Test
    void checksOwnershipAndExpectedAttempt() {
        var foreign = reconciliation.reconcile(funder, payoutId, uuid, EXPIRES, null);
        assertThat(foreign.reason()).isEqualTo(PAYOUT_NOT_FOUND);
        assertThat(foreign.currentUuid()).isNull();
        assertThat(foreign.payoutStatus()).isNull();

        var stale = reconcile(EXPIRES, uuid, 2);
        assertThat(stale.outcome()).isEqualTo(ATTEMPT_CHANGED);
        assertThat(stale.reason()).isEqualTo(ATTEMPT_NUMBER_CHANGED);
        assertThat(stale.attemptNo()).isEqualTo(1);
        assertMasterUnchangedExceptStatus("PROCESSING", uuid);
        assertHistory(uuid, List.of("PROCESSING"));
    }

    /**
     * TX2의 마스터 잠금을 유지한 상태에서 TX4가 경합을 반환하는지 확인한다.
     * 잠금 해제 후 별도 요청은 TX2 커밋이면 완료를, 롤백이면 만료 미지급을 검증한다.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void returnsBusyWhileTx2OwnsMasterAndReconcilesItsOutcomeAfterRelease(boolean commit) throws Exception {
        var flushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            EventPayoutHistory row = invocation.getArgument(0);
            entityManager.persist(row);
            entityManager.flush();
            flushed.countDown();
            await(release);
            if (!commit) {
                throw new IllegalStateException("테스트 TX2 롤백");
            }
            return row;
        }).when(history).saveAndFlush(any(EventPayoutHistory.class));

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var tx2 = threads.submit(() -> {
                if (commit) {
                    execution.execute(claim(), new PayoutExecutionService.CompletionObservation());
                } else {
                    assertThatThrownBy(() -> execution.execute(claim(), new PayoutExecutionService.CompletionObservation()))
                            .isInstanceOf(IllegalStateException.class).hasMessage("테스트 TX2 롤백");
                }
            });
            try {
                await(flushed);
                var tx4 = threads.submit(() -> reconcile(EXPIRES));
                assertBusy(tx4.get(5, TimeUnit.SECONDS), payoutId, uuid);
                assertThat(tx2).isNotDone();
                assertProcessingWithoutPayment();
                release.countDown();
                tx2.get(10, TimeUnit.SECONDS);

                var result = reconcile(EXPIRES);
                assertThat(result.outcome()).isEqualTo(commit ? ALREADY_COMPLETED : RETRY_ALLOWED);
                assertHistory(uuid, List.of("PROCESSING", commit ? "COMPLETED" : "FAILED"));
                if (commit) {
                    assertCompletedPayment();
                } else {
                    assertNoPayment();
                }
            } finally {
                release.countDown();
            }
        }
    }

    /**
     * 선행 TX4가 잠금을 유지하는 동안 동일 지급의 후속 9건이 모두 경합으로 종료되는지 확인한다.
     * 같은 잠금을 실제로 기다린 TX2·TX3는 커밋 이후 이체와 중복 상태 기록을 차단해야 한다.
     */
    @Test
    void firstTx4ReturnsBusyToNinePeersAndFencesWaitingTx2AndTx3() throws Exception {
        var flushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var rollback = rollbackEvidence();
        doAnswer(invocation -> {
            EventPayoutHistory row = invocation.getArgument(0);
            entityManager.persist(row);
            entityManager.flush();
            flushed.countDown();
            await(release);
            return row;
        }).when(history).save(any(EventPayoutHistory.class));

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> reconcile(EXPIRES));
            try {
                await(flushed);
                var peers = new ArrayList<Future<PayoutReconciliationResult>>();
                for (int index = 0; index < 9; index++) {
                    peers.add(threads.submit(() -> reconcile(EXPIRES)));
                }
                for (var peer : peers) {
                    assertBusy(peer.get(5, TimeUnit.SECONDS), payoutId, uuid);
                }
                assertThat(first).isNotDone();
                verify(history, times(1)).findByPayoutIdOrderByPayoutHistoryIdAsc(payoutId);
                verify(history, times(1)).save(any(EventPayoutHistory.class));
                assertProcessingWithoutPayment();

                var tx2 = threads.submit(() -> assertThatThrownBy(
                        () -> execution.execute(claim(), new PayoutExecutionService.CompletionObservation()))
                        .isInstanceOf(IllegalStateException.class));
                var tx3 = threads.submit(() -> failureRecorder.recordFailure(rollback,
                        new PayoutFailureService.CompletionObservation()));
                awaitMasterLockWait(2);
                assertMasterUnchangedExceptStatus("PROCESSING", uuid);
                release.countDown();

                assertThat(first.get(10, TimeUnit.SECONDS).reason()).isEqualTo(PROCESSING_EXPIRED);
                tx2.get(10, TimeUnit.SECONDS);
                assertThat(tx3.get(10, TimeUnit.SECONDS))
                        .isEqualTo(PayoutExecutionException.FailureRecordOutcome.REJECTED);
                assertThat(reconcile(EXPIRES).reason()).isEqualTo(VERIFIED_FAILED_UNPAID);
                assertMasterUnchangedExceptStatus("FAILED", uuid);
                assertHistory(uuid, List.of("PROCESSING", "FAILED"));
                assertNoPayment();
            } finally {
                release.countDown();
            }
        }
    }

    /**
     * 재선점이 잠금을 점유한 동안 TX4의 경합 응답과 재선점의 정상 커밋을 확인한다.
     * 이후 이전 UUID 요청도 새 시도의 이체 권한과 최초 이력을 건드리지 않아야 한다.
     */
    @Test
    void staleTx4DoesNotTouchRetryThatClaimedTheMaster() throws Exception {
        markTerminal("FAILED");
        var flushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        holdHistoryFlush(flushed, release);

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var retry = threads.submit(() -> retryClaims.claim(customer, payoutId, uuid, EXPIRES,
                    new PayoutClaimWrite()));
            try {
                await(flushed);
                var delayed = threads.submit(() -> reconcile(EXPIRES));
                assertBusy(delayed.get(5, TimeUnit.SECONDS), payoutId, uuid);
                assertThat(retry).isNotDone();
                assertMasterUnchangedExceptStatus("FAILED", uuid);
                assertHistory(uuid, List.of("PROCESSING", "FAILED"));
                assertNoPayment();
                release.countDown();

                var current = retry.get(10, TimeUnit.SECONDS);
                var result = reconcile(EXPIRES);
                assertThat(result.outcome()).isEqualTo(ATTEMPT_CHANGED);
                assertThat(result.targetUuid()).isEqualTo(uuid);
                assertThat(result.currentUuid()).isEqualTo(current.tranUuid());
                assertMasterUnchangedExceptStatus("PROCESSING", current.tranUuid());
                assertHistory(uuid, List.of("PROCESSING", "FAILED"));
                assertHistory(current.tranUuid(), List.of("PROCESSING"));
                assertNoPayment();
            } finally {
                release.countDown();
            }
        }
    }

    /**
     * JDBC로 마스터를 점유한 동안 TX4의 실제 실행 SQL과 MySQL·Hibernate·Spring 예외를 확인한다.
     * 롤백 후 경합 결과를 반환하고 커넥션을 돌려줘야 하며 지급 원장은 그대로 유지한다.
     */
    @Test
    void reportsRealNowaitSql3572ExceptionChainAndReleasesConnection() {
        var before = dataSource.getHikariPoolMXBean().getActiveConnections();
        observerTransaction().executeWithoutResult(status -> {
            lockMaster(payoutId);
            var observation = new PayoutReconciliationTransaction.LockObservation();
            var error = assertThrows(DataAccessException.class, () -> reconciliationTransaction.reconcile(
                    customer, payoutId, uuid, EXPIRES, null, observation));
            var path = new ArrayList<String>();
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                path.add(cause.getClass().getName());
            }
            assertThat(path).containsExactly("org.springframework.dao.CannotAcquireLockException",
                    "org.hibernate.exception.LockAcquisitionException", "java.sql.SQLException");
            var sql = (SQLException) error.getMostSpecificCause();
            assertThat(sql.getErrorCode()).isEqualTo(3572);
            assertThat(sql.getSQLState()).isEqualTo("HY000");
            assertThat(sql.getMessage()).isNotBlank();
            assertThat(observation.rolledBackLookupFailure(error)).isTrue();

            verifyRealNowaitSql(path, sql.getMessage());
            assertBusy(reconcile(EXPIRES), payoutId, uuid);
            assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
            assertProcessingWithoutPayment();
        });
        assertThat(reconcile(EXPIRES).outcome()).isEqualTo(RETRY_ALLOWED);
    }

    /**
     * 실제 NOWAIT 오류 다음에 같은 연결의 ROLLBACK 전송을 차단한다.
     * 롤백 확인에 통신 장애가 겹치면 경합으로 확정하지 않고 원장도 변경하지 않아야 한다.
     */
    @Test
    void returnsUnknownWhenRollbackConnectionBreaksAfterRealNowait(CapturedOutput output) {
        observerTransaction().executeWithoutResult(status -> {
            lockMaster(payoutId);
            var disconnected = proxy.armRollbackAfterNowait(payoutId);
            var result = reconcile(EXPIRES);
            assertThat(disconnected).succeedsWithin(Duration.ofSeconds(5));
            assertThat(output).contains("ErrorCode: 3572", "SQLSTATE(08007)",
                    "Application exception overridden by rollback exception");
            assertThat(result.outcome()).isEqualTo(OUTCOME_UNKNOWN);
            assertThat(result.customerMessage()).isNull();
            assertProcessingWithoutPayment();
        });
        assertThat(reconcile(EXPIRES).outcome()).isEqualTo(RETRY_ALLOWED);
    }

    /**
     * TX3가 실패 이력을 기록한 뒤 마스터 잠금을 유지할 때 후속 TX4를 실행한다.
     * TX4가 먼저 경합으로 종료되고 TX3의 실패 기록이 정상 커밋되어야 한다.
     */
    @Test
    void returnsBusyWhileTx3RecordsVerifiedRollback() throws Exception {
        var rollback = rollbackEvidence();
        var flushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        holdHistoryFlush(flushed, release);

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var tx3 = threads.submit(() -> failureRecorder.recordFailure(rollback,
                    new PayoutFailureService.CompletionObservation()));
            try {
                await(flushed);
                var tx4 = threads.submit(() -> reconcile(EXPIRES));
                assertBusy(tx4.get(5, TimeUnit.SECONDS), payoutId, uuid);
                assertThat(tx3).isNotDone();
                assertProcessingWithoutPayment();
            } finally {
                release.countDown();
            }
            assertThat(tx3.get(10, TimeUnit.SECONDS))
                    .isEqualTo(PayoutExecutionException.FailureRecordOutcome.RECORDED);
        }
        assertThat(reconcile(EXPIRES).reason()).isEqualTo(VERIFIED_FAILED_UNPAID);
        assertHistory(uuid, List.of("PROCESSING", "FAILED"));
        assertNoPayment();
    }

    /**
     * 한 지급의 배타 잠금을 유지한 채 같은 계좌를 쓰는 다른 지급 ID의 대사를 실행한다.
     * NOWAIT 범위가 대상 마스터의 PK보다 넓으면 독립된 지급의 진행까지 막는다.
     */
    @Test
    void reconcilesAnotherPayoutWhileFirstMasterIsLocked() throws Exception {
        // Given. 계좌는 공유하지만 별도 지급 ID와 UUID를 가진 두 시도다.
        var otherUuid = UUID.randomUUID();
        var otherDate = BUSINESS_DATE.plusDays(1);
        var otherId = insertPayout(otherDate, otherUuid);
        insertHistory(otherId, otherUuid, 1, 1, "PROCESSING", otherDate.toString());
        var firstFlushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            EventPayoutHistory row = invocation.getArgument(0);
            entityManager.persist(row);
            entityManager.flush();
            if (row.getPayoutId().equals(payoutId)) {
                firstFlushed.countDown();
                await(release);
            }
            return row;
        }).when(history).save(any(EventPayoutHistory.class));

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> reconcile(EXPIRES));
            try {
                // When. 첫 TX4가 마스터 잠금을 유지하는 동안 두 번째 TX4를 실행한다.
                await(firstFlushed);
                var other = threads.submit(() -> reconciliation.reconcile(customer, otherId, otherUuid, EXPIRES, 1));
                assertThat(other.get(5, TimeUnit.SECONDS).outcome()).isEqualTo(RETRY_ALLOWED);

                // Then. 두 번째 TX4만 커밋됐으며, 원장은 첫 TX4의 미커밋 변경과 분리된다.
                assertThat(first).isNotDone();
                assertThat(observer.queryForObject("SELECT payout_status FROM events_payouts WHERE payout_id = ?",
                        String.class, otherId)).isEqualTo("FAILED");
                assertThat(observer.queryForList("""
                        SELECT tran_status FROM events_payouts_history WHERE payout_id = ? ORDER BY tran_seq
                        """, String.class, otherId)).containsExactly("PROCESSING", "FAILED");
                assertProcessingWithoutPayment();
            } finally {
                release.countDown();
            }
            assertThat(first.get(10, TimeUnit.SECONDS).reason()).isEqualTo(PROCESSING_EXPIRED);
        }
    }

    /**
     * 최초 NOWAIT가 성공한 뒤 필수 이력 조회 지점에서 실제 MySQL 잠금 오류를 발생시킨다.
     * 1205와 후속 조회의 3572는 모두 판정 불가이며 원장과 잔액을 보존해야 한다.
     */
    @ParameterizedTest
    @ValueSource(ints = {1205, 3572})
    void doesNotClassifyLaterMysqlLockErrorsAsPayoutBusy(int expectedCode) {
        var errorCode = new AtomicReference<Integer>();
        var clause = expectedCode == 3572 ? "FOR UPDATE NOWAIT" : "FOR UPDATE";
        doAnswer(invocation -> {
            lockAccountInTx4(clause, errorCode);
            throw new AssertionError("경쟁 계좌의 MySQL 잠금 오류가 필요합니다.");
        }).when(history).findByPayoutIdOrderByPayoutHistoryIdAsc(payoutId);

        var result = observerTransaction().execute(status -> {
            observer.queryForObject("SELECT account_no FROM accounts WHERE account_no = ? FOR UPDATE",
                    String.class, debit);
            return reconcile(EXPIRES);
        });
        assertThat(errorCode.get()).isEqualTo(expectedCode);
        assertThat(result.outcome()).isEqualTo(OUTCOME_UNKNOWN);
        assertProcessingWithoutPayment();
    }

    /**
     * 최초 조회의 오류 변환 경계에 JDBC 원인과 연결 예외를 주입한다.
     * 동일한 오류 문구나 HY000만으로 경합을 반환하거나, 연결 예외의 별도 장애를 놓치면 안 된다.
     */
    @ParameterizedTest
    @CsvSource({"1205,HY000,,false", "1213,40001,,false", "0,HY000,3572,true",
            "3572,HY000,1205,false", "3572,HY000,0,false"})
    void classifiesOnlyUnambiguous3572AtInitialLookup(
            int firstCode, String sqlState, Integer nextCode, boolean busy) {
        var jdbcFailure = new SQLException("Do not wait for lock.", sqlState, firstCode);
        if (nextCode != null) {
            String nextState = nextCode == 0 ? "08006" : "HY000";
            jdbcFailure.setNextException(new SQLException("테스트 연결 예외", nextState, nextCode));
        }
        doThrow(new UncategorizedSQLException("테스트 최초 마스터 조회", null, jdbcFailure))
                .when(payouts).findByIdForUpdateNoWait(payoutId);

        var result = reconcile(EXPIRES);
        if (busy) {
            assertBusy(result, payoutId, uuid);
        } else {
            assertThat(result.outcome()).isEqualTo(OUTCOME_UNKNOWN);
        }
        assertProcessingWithoutPayment();
    }

    /**
     * 최초 NOWAIT 성공 후 보조 계좌 잠금과 지급 마스터 잠금의 순서를 역전해 실제 데드락을 만든다.
     * MySQL 1213으로 롤백된 TX4는 경합 허용이나 지급 실패 확정을 반환하지 않아야 한다.
     */
    @Test
    void doesNotClassifyActualMysqlDeadlockAsPayoutBusy() throws Exception {
        // Given. 테스트 이력 조회에서 지급 마스터 뒤에 보조 계좌 잠금을 요청하도록 한다.
        var accountLocked = new CountDownLatch(1);
        var tx4OwnsMaster = new CountDownLatch(1);
        var errorCode = new AtomicReference<Integer>();
        doAnswer(invocation -> {
            tx4OwnsMaster.countDown();
            lockAccountInTx4("FOR UPDATE", errorCode);
            throw new AssertionError("MySQL 데드락의 희생 트랜잭션은 TX4여야 합니다.");
        }).when(history).findByPayoutIdOrderByPayoutHistoryIdAsc(payoutId);

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = threads.submit(() -> observerTransaction().executeWithoutResult(status -> {
                observer.update("UPDATE accounts SET balance = balance + 1, version = version + 1 WHERE account_no IN (?, ?)", debit, credit);
                accountLocked.countDown();
                await(tx4OwnsMaster);
                lockMaster(payoutId);
                status.setRollbackOnly();
            }));
            // When. 보조 계좌를 먼저 수정한 트랜잭션이 반대 순서로 마스터를 요청한다.
            await(accountLocked);
            var result = reconcile(EXPIRES);
            holder.get(10, TimeUnit.SECONDS);

            // Then. 실제 희생 트랜잭션의 오류번호와 대사 결과를 함께 확인한다.
            assertThat(errorCode.get()).isEqualTo(1213);
            assertThat(result.outcome()).isEqualTo(OUTCOME_UNKNOWN);
        }
        assertProcessingWithoutPayment();
    }

    /**
     * 필수 원장의 조회 지점에서 실제 MySQL 1054를 발생시킨다.
     * 조회 오류를 0건으로 해석하면 이미 지급된 건의 실행 권한을 잘못 종료할 수 있다.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lookupFailureCannotBeInterpretedAsNoLedger(boolean paymentLookup) {
        String unavailableProjection = paymentLookup
                ? "SELECT missing_column_for_test FROM account_entries"
                : "SELECT missing_column_for_test FROM events_payouts_history";
        Answer<Object> rejectRead = invocation -> {
            try {
                jdbc.queryForList(unavailableProjection);
            } catch (DataAccessException failure) {
                assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class,
                        sql -> assertThat(sql.getErrorCode()).isEqualTo(1054));
                throw failure;
            }
            throw new AssertionError("MySQL 1054가 발생해야 합니다.");
        };
        if (paymentLookup) {
            doAnswer(rejectRead).when(accountEntries).findByTranUuidIn(any());
        } else {
            doAnswer(rejectRead).when(history).findByPayoutIdOrderByPayoutHistoryIdAsc(payoutId);
        }
        var result = reconcile(EXPIRES);
        assertThat(result.outcome()).isEqualTo(OUTCOME_UNKNOWN);
        assertThat(result.payoutStatus()).isNull();
        assertMasterUnchangedExceptStatus("PROCESSING", uuid);
        assertHistory(uuid, List.of("PROCESSING"));
        assertNoPayment();
    }

    /**
     * 마스터 UPDATE가 실행된 같은 JDBC 연결에서 중복 이력 INSERT를 수행해 MySQL 1062를 발생시킨다.
     * HISTORY INSERT가 실패하면 앞서 실행한 마스터 UPDATE도 함께 롤백되어야 한다.
     */
    @Test
    void rollsBackFlushedMasterWhenActualHistoryInsertFails() {
        var firstInsert = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (!firstInsert.getAndSet(false)) {
                EventPayoutHistory row = invocation.getArgument(0);
                entityManager.persist(row);
                return row;
            }
            assertThat(jdbc.queryForObject("SELECT payout_status FROM events_payouts WHERE payout_id = ?",
                    String.class, payoutId)).isEqualTo("FAILED");
            assertMasterUnchangedExceptStatus("PROCESSING", uuid);
            jdbc.update("""
                    INSERT INTO events_payouts_history
                        (tran_date, payout_id, attempt_no, tran_uuid, tran_seq, tran_status,
                         customer_no, event_product_id, payout_period_key, processed_by_type, processed_by_id,
                         created_datetime, updated_datetime)
                    SELECT tran_date, payout_id, attempt_no, tran_uuid, tran_seq, tran_status,
                        customer_no, event_product_id, payout_period_key, processed_by_type, processed_by_id,
                        created_datetime, updated_datetime
                    FROM events_payouts_history WHERE payout_id = ? AND tran_seq = 1
                    """, payoutId);
            throw new AssertionError("MySQL 1062가 발생해야 합니다.");
        }).when(history).save(any(EventPayoutHistory.class));
        assertThat(reconcile(EXPIRES).outcome()).isEqualTo(OUTCOME_UNKNOWN);
        assertProcessingWithoutPayment();
        assertThat(reconcile(EXPIRES).reason()).isEqualTo(PROCESSING_EXPIRED);
        assertMasterUnchangedExceptStatus("FAILED", uuid);
        assertHistory(uuid, List.of("PROCESSING", "FAILED"));
        assertNoPayment();
    }

    /**
     * 실제 TCP에서 COMMIT 요청 전달 전이나 서버 OK 전달 전에 연결을 끊거나 응답을 보류한다.
     * 연결을 끊지 않는 경우 해당 테스트 세션에서 소켓 읽기 제한을 줄여 실제 시간 초과를 발생시킨다.
     * 모든 호출은 판정 불가를 반환하며 별도 연결은 미반영과 커밋 완료를 각각 관찰해야 한다.
     */
    @ParameterizedTest
    @EnumSource(MysqlCommitFaultProxy.Mode.class)
    void commitNetworkFailureReturnsUnknownWithoutRetry(MysqlCommitFaultProxy.Mode mode, CapturedOutput output)
            throws Exception {
        boolean committed = mode != MysqlCommitFaultProxy.Mode.BEFORE_COMMIT;
        var fault = new AtomicReference<CompletableFuture<Boolean>>();
        doAnswer(invocation -> {
            EventPayoutHistory row = invocation.getArgument(0);
            entityManager.persist(row);
            armCommitFault(mode, fault);
            return row;
        }).when(history).save(any(EventPayoutHistory.class));

        var result = reconcile(EXPIRES);
        assertThat(result.outcome()).isEqualTo(OUTCOME_UNKNOWN);
        assertThat(result.payoutStatus()).isNull();
        assertThat(fault.get().get(5, TimeUnit.SECONDS)).isEqualTo(committed);
        assertThat(output).contains("08S01");
        if (mode == MysqlCommitFaultProxy.Mode.WITHHOLD_COMMIT_RESPONSE) {
            assertThat(output).contains("SocketTimeoutException: Read timed out");
        }
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertMasterUnchangedExceptStatus(committed ? "FAILED" : "PROCESSING", uuid);
            assertHistory(uuid, committed ? List.of("PROCESSING", "FAILED") : List.of("PROCESSING"));
        });
        verify(payouts, times(1)).findByIdForUpdateNoWait(payoutId);
        verify(history, times(1)).save(any(EventPayoutHistory.class));
        if (committed) {
            assertThat(reconcile(EXPIRES).reason()).isEqualTo(VERIFIED_FAILED_UNPAID);
            verify(history, times(1)).save(any(EventPayoutHistory.class));
        }
        assertNoPayment();
    }

    /**
     * 여덟 지급 트랜잭션의 설정과 실제 TX4의 JDBC 기한·격리수준·소켓 제한값을 확인한다.
     * DB 잠금 제한 및 네트워크 장애와 서로 독립된 설정을 구별해 제한값 오적용을 막는다.
     */
    @Test
    void appliesTransactionDeadlinesAndConnectorSocketTimeout() throws Exception {
        var transactionMethods = List.of(
                PayoutClaimService.class.getMethod("claim", PayoutClaimAttempt.class),
                PayoutClaimService.class.getMethod("findRecordedClaim", PayoutClaimAttempt.class, boolean.class),
                PayoutRetryClaimService.class.getMethod("claim", String.class, long.class, UUID.class,
                        Instant.class, PayoutClaimWrite.class),
                PayoutRetryClaimService.class.getMethod("findRecordedClaim", String.class, long.class,
                        PayoutClaimWrite.class),
                PayoutExecutionService.class.getMethod("execute", PayoutClaimResult.class,
                        PayoutExecutionService.CompletionObservation.class),
                PayoutFailureService.class.getMethod("hasPaymentEvidence", UUID.class),
                PayoutFailureService.class.getMethod("recordFailure", PayoutExecutionException.class,
                        PayoutFailureService.CompletionObservation.class),
                PayoutReconciliationTransaction.class.getMethod("reconcile", String.class, long.class, UUID.class,
                        Instant.class, Integer.class, PayoutReconciliationTransaction.LockObservation.class));
        assertThat(transactionMethods).allSatisfy(method -> {
            var attributes = method.getAnnotation(Transactional.class);
            assertThat(attributes.timeout()).isEqualTo(60);
            assertThat(attributes.propagation()).isEqualTo(Propagation.REQUIRES_NEW);
            assertThat(attributes.isolation()).isEqualTo(Isolation.READ_COMMITTED);
            assertThat(attributes.readOnly()).isEqualTo(method.getName().equals("findRecordedClaim")
                    || method.getName().equals("hasPaymentEvidence"));
        });
        assertThat(dataSource.getConnectionTimeout()).isEqualTo(30_000);
        assertThat(dataSource.getDataSourceProperties()).containsEntry("socketTimeout", "180000");
        assertThat(jdbc.execute((ConnectionCallback<Integer>) connection -> connection.getNetworkTimeout()))
                .isEqualTo(180_000);
        doAnswer(invocation -> {
            var holder = (ConnectionHolder) TransactionSynchronizationManager.getResource(dataSource);
            assertThat(holder).isNotNull();
            assertThat(holder.hasTimeout()).isTrue();
            assertThat(holder.getTimeToLiveInMillis()).isBetween(1L, 60_000L);
            assertThat(jdbc.queryForObject("SELECT @@session.transaction_isolation", String.class))
                    .isEqualTo("READ-COMMITTED");
            assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("+00:00");
            EventPayoutHistory row = invocation.getArgument(0);
            entityManager.persist(row);
            return row;
        }).when(history).save(any(EventPayoutHistory.class));
        assertThat(reconcile(EXPIRES).outcome()).isEqualTo(RETRY_ALLOWED);
        verify(history).save(any(EventPayoutHistory.class));
    }

    private PayoutReconciliationResult reconcile(Instant receivedAt) {
        return reconcile(receivedAt, uuid, null);
    }

    private long armCommitFault(MysqlCommitFaultProxy.Mode mode, AtomicReference<CompletableFuture<Boolean>> fault) {
        long connectionId = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                if (mode == MysqlCommitFaultProxy.Mode.WITHHOLD_COMMIT_RESPONSE) {
                    jdbc.execute((ConnectionCallback<Void>) connection -> {
                        connection.setNetworkTimeout(Runnable::run, 1000);
                        return null;
                    });
                }
                fault.set(proxy.arm(connectionId, mode));
            }
        });
        return connectionId;
    }

    private void setProcessingStart(Instant startedAt) {
        observer.update("UPDATE events_payouts SET processing_started_datetime = ? WHERE payout_id = ?",
                LocalDateTime.ofInstant(startedAt, ZoneOffset.UTC), payoutId);
    }

    private PayoutReconciliationResult reconcile(Instant receivedAt, UUID targetUuid, Integer attemptNo) {
        return reconciliation.reconcile(customer, payoutId, targetUuid, receivedAt, attemptNo);
    }

    private PayoutClaimResult claim() {
        return new PayoutClaimResult(PayoutClaimResult.Outcome.CLAIMED, payoutId, uuid,
                "PROCESSING", BUSINESS_DATE, 100L, 1);
    }

    private PayoutExecutionException rollbackEvidence() {
        var observation = new PayoutExecutionService.CompletionObservation();
        var transaction = new TransactionTemplate(transactions);
        transaction.executeWithoutResult(status -> {
            TransactionSynchronizationManager.registerSynchronization(observation);
            status.setRollbackOnly();
        });
        return PayoutExecutionException.from(claim(), observation, new IllegalStateException("테스트 TX2 롤백"));
    }

    private void awaitMasterLockWait(int count) {
        Awaitility.await("대기형 FOR UPDATE의 실제 InnoDB 잠금 대기")
                .pollInterval(Duration.ofMillis(25)).atMost(Duration.ofSeconds(5)).until(() ->
                        performance.queryForObject("""
                                SELECT COUNT(DISTINCT waits.REQUESTING_THREAD_ID)
                                FROM performance_schema.data_lock_waits waits
                                JOIN performance_schema.data_locks locks
                                    ON locks.ENGINE = waits.ENGINE
                                    AND locks.ENGINE_LOCK_ID = waits.REQUESTING_ENGINE_LOCK_ID
                                JOIN performance_schema.threads threads
                                    ON threads.THREAD_ID = waits.REQUESTING_THREAD_ID
                                WHERE locks.OBJECT_SCHEMA = ? AND locks.OBJECT_NAME = 'events_payouts'
                                    AND locks.INDEX_NAME = 'PRIMARY' AND locks.LOCK_DATA = ?
                                    AND LOWER(threads.PROCESSLIST_INFO) LIKE '%for update%'
                                    AND LOWER(threads.PROCESSLIST_INFO) NOT LIKE '%nowait%'
                                """, Integer.class, testMysql.schema(), Long.toString(payoutId)) >= count);
    }

    private TransactionTemplate observerTransaction() {
        return new TransactionTemplate(new JdbcTransactionManager(Objects.requireNonNull(observer.getDataSource())));
    }

    private void lockMaster(long id) {
        observer.queryForObject("SELECT payout_id FROM events_payouts WHERE payout_id = ? FOR UPDATE",
                Long.class, id);
    }

    private void lockAccountInTx4(String clause, AtomicReference<Integer> errorCode) {
        try {
            jdbc.queryForObject("SELECT account_no FROM accounts WHERE account_no = ? " + clause, String.class, debit);
        } catch (DataAccessException failure) {
            assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class,
                    sql -> errorCode.set(sql.getErrorCode()));
            throw failure;
        }
    }

    private void holdHistoryFlush(CountDownLatch flushed, CountDownLatch release) {
        doAnswer(invocation -> {
            EventPayoutHistory row = invocation.getArgument(0);
            entityManager.persist(row);
            entityManager.flush();
            flushed.countDown();
            await(release);
            return row;
        }).when(history).saveAndFlush(any(EventPayoutHistory.class));
    }

    private void verifyRealNowaitSql(List<String> exceptionPath, String jdbcMessage) {
        String expectedSql = "select * from events_payouts where payout_id = " + payoutId + " for update nowait";
        var statement = performance.queryForMap("""
                SELECT THREAD_ID, EVENT_ID, SQL_TEXT, MYSQL_ERRNO, RETURNED_SQLSTATE, MESSAGE_TEXT
                FROM performance_schema.events_statements_history
                WHERE MYSQL_ERRNO = 3572 AND LOWER(SQL_TEXT) = ?
                ORDER BY EVENT_ID DESC LIMIT 1
                """, expectedSql);
        assertThat(statement.get("RETURNED_SQLSTATE")).isEqualTo("HY000");
        assertThat(statement.get("MESSAGE_TEXT")).isEqualTo(jdbcMessage);
        var definition = performance.queryForMap("""
                SELECT ERROR_NAME, SQL_STATE FROM performance_schema.events_errors_summary_global_by_error
                WHERE ERROR_NUMBER = 3572
                """);
        assertThat(definition).containsEntry("ERROR_NAME", "ER_LOCK_NOWAIT").containsEntry("SQL_STATE", "HY000");
        assertThat(performance.queryForObject("""
                SELECT COUNT(*) FROM performance_schema.events_statements_history
                WHERE THREAD_ID = ? AND EVENT_ID > ? AND LOWER(SQL_TEXT) = 'rollback' AND MYSQL_ERRNO = 0
                """, Integer.class, statement.get("THREAD_ID"), statement.get("EVENT_ID"))).isPositive();
        System.out.println("TX4 MySQL 증거 " + statement + " / 오류 정의 " + definition
                + " / 외부에서 확인한 예외 체인 " + exceptionPath);
    }

    private void assertProcessingWithoutPayment() {
        assertMasterUnchangedExceptStatus("PROCESSING", uuid);
        assertHistory(uuid, List.of("PROCESSING"));
        assertNoPayment();
    }

    private void assertBusy(PayoutReconciliationResult result, long expectedPayoutId, UUID expectedUuid) {
        assertThat(result.outcome()).isEqualTo(PAYOUT_BUSY);
        assertThat(result.reason()).isEqualTo(MASTER_LOCK_CONTENDED);
        assertThat(result.customerMessage()).isEqualTo("지급 처리 중입니다. 잠시 후 다시 시도해 주세요.");
        assertThat(result.payoutId()).isEqualTo(expectedPayoutId);
        assertThat(result.targetUuid()).isEqualTo(expectedUuid);
        assertThat(result.currentUuid()).isNull();
        assertThat(result.attemptNo()).isNull();
        assertThat(result.payoutStatus()).isNull();
    }

    private void assertCompletedPayment() {
        assertCompletedPayment(uuid);
    }

    private void assertCompletedPayment(UUID paidUuid) {
        assertThat(observer.queryForList("""
                SELECT tran_amount FROM account_entries WHERE tran_uuid = ? ORDER BY tran_amount
                """, Long.class, binary(paidUuid))).containsExactly(-100L, 100L);
        assertThat(observer.queryForObject("SELECT balance FROM accounts WHERE account_no = ?", Long.class, debit))
                .isEqualTo(9_900L);
        assertThat(observer.queryForObject("SELECT balance FROM accounts WHERE account_no = ?", Long.class, credit))
                .isEqualTo(600L);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private void assertReviewRecorded(PayoutReconciliationResult result, UUID currentUuid) {
        assertThat(result.outcome()).isEqualTo(REVIEW_REQUIRED);
        assertThat(result.payoutStatus()).isEqualTo("REVIEW_REQUIRED");
        assertMasterUnchangedExceptStatus("REVIEW_REQUIRED", currentUuid);
        assertHistory(currentUuid, List.of("PROCESSING", "REVIEW_REQUIRED"));
        assertThat(observer.queryForObject("""
                SELECT error_code FROM events_payouts_history WHERE tran_uuid = ? AND tran_seq = 2
                """, String.class, binary(currentUuid))).isEqualTo("PAYOUT_LEDGER_INCONSISTENT");
    }

    private void assertMasterUnchangedExceptStatus(String state, UUID currentUuid) {
        assertThat(observer.queryForMap("""
                SELECT payout_status, payout_period_key, DATE_FORMAT(tran_date, '%Y-%m-%d') AS business_date,
                    debit_account_no, credit_account_no, payout_amount, HEX(tran_uuid) AS uuid_hex
                FROM events_payouts WHERE payout_id = ?
                """, payoutId)).containsEntry("payout_status", state)
                .containsEntry("payout_period_key", BUSINESS_DATE.toString())
                .containsEntry("business_date", BUSINESS_DATE.toString())
                .containsEntry("debit_account_no", debit)
                .containsEntry("credit_account_no", credit)
                .containsEntry("payout_amount", 100L)
                .containsEntry("uuid_hex", currentUuid.toString().replace("-", "").toUpperCase(Locale.ROOT));
    }

    private List<String> historyStatuses(UUID attemptUuid) {
        return observer.queryForList("""
                SELECT tran_status FROM events_payouts_history
                WHERE payout_id = ? AND tran_uuid = ? ORDER BY tran_seq
                """, String.class, payoutId, binary(attemptUuid));
    }

    private void assertHistory(UUID attemptUuid, List<String> statuses) {
        assertThat(historyStatuses(attemptUuid)).containsExactlyElementsOf(statuses);
    }

    private void assertNoPayment() {
        assertThat(observer.queryForObject("SELECT COUNT(*) FROM account_entries WHERE account_no IN (?, ?)",
                Long.class, debit, credit)).isZero();
        assertThat(observer.queryForObject("SELECT balance FROM accounts WHERE account_no = ?", Long.class, debit))
                .isEqualTo(10_000L);
        assertThat(observer.queryForObject("SELECT balance FROM accounts WHERE account_no = ?", Long.class, credit))
                .isEqualTo(500L);
    }

    private void markTerminal(String state) {
        observer.update("""
                UPDATE events_payouts SET payout_status = ?,
                    completed_datetime = CASE WHEN ? = 'COMPLETED' THEN processing_started_datetime END
                WHERE payout_id = ?
                """, state, state, payoutId);
        insertHistory(payoutId, uuid, 1, 2, state, BUSINESS_DATE.toString());
    }

    private long insertPayout(LocalDate date, UUID attemptUuid) {
        return insertKey("""
                INSERT INTO events_payouts (event_id, event_product_id, customer_no, payout_period_key,
                    debit_account_no, credit_account_no, tran_uuid, tran_date, payout_amount, payout_status,
                    processing_started_datetime, created_datetime, updated_datetime)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 100, 'PROCESSING',
                    '2026-11-24 14:55:00.123456', '2026-11-24 14:55:00.123456', '2026-11-24 14:55:00.123456')
                """, eventId, productId, customer, date.toString(), debit, credit, binary(attemptUuid), date);
    }

    private void insertHistory(long id, UUID attemptUuid, int attemptNo, int sequence, String state, String period) {
        observer.update("""
                INSERT INTO events_payouts_history
                    (tran_date, payout_id, attempt_no, tran_uuid, tran_seq, tran_status, customer_no,
                     event_product_id, payout_period_key, processed_by_type, processed_by_id,
                     created_datetime, updated_datetime)
                SELECT tran_date, payout_id, ?, ?, ?, ?, customer_no, event_product_id, ?, 'SYSTEM', 'TEST',
                    UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
                FROM events_payouts WHERE payout_id = ?
                """, attemptNo, binary(attemptUuid), sequence, state, period, id);
    }

    private void insertEntry(UUID attemptUuid, String accountNo, String owner, String type, long amount,
                             LocalDate date, int sequence) {
        fixtures.insertSyntheticEntry(accountNo, date, sequence, type, amount, owner, attemptUuid);
    }

    private void insertAccount(String account, String owner, long balance) {
        observer.update("""
                INSERT INTO customers (customer_no, join_date, status, created_datetime, updated_datetime)
                VALUES (?, '2026-11-01', 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, owner);
        observer.update("""
                INSERT INTO accounts (account_no, customer_no, account_open_date, account_type, status, balance,
                    created_datetime, updated_datetime)
                VALUES (?, ?, '2026-11-01', 'DEMAND', 'ACTIVE', ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, account, owner, balance);
    }

    private long insertKey(String sql, Object... parameters) {
        var key = new GeneratedKeyHolder();
        observer.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            return statement;
        }, key);
        return Objects.requireNonNull(key.getKey()).longValue();
    }

    private byte[] binary(UUID value) {
        return ByteBuffer.allocate(16).putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits())
                .array();
    }
}
