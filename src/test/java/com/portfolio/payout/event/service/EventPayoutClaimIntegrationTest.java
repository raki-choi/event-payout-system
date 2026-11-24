package com.portfolio.payout.event.service;

import com.portfolio.payout.event.domain.EventPayoutHistory;
import com.portfolio.payout.event.repository.EventPayoutHistoryRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.CLAIMED;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.EXISTING;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.OUTCOME_PENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = "event-payout.daily-product-id=700001")
class EventPayoutClaimIntegrationTest {

    private static final long PRODUCT_ID = 700001;
    private static final long MAX_AMOUNT = 500;
    private static final String RECEPTION = "2026-11-24T03:00:00Z";

    @Autowired EventPayoutService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @PersistenceContext EntityManager entityManager;

    @MockitoBean Clock payoutClock;
    @MockitoBean SecureRandom payoutRandom;
    @MockitoSpyBean EventPayoutHistoryRepository histories;

    @Value("${spring.datasource.url}") String jdbcUrl;
    @Value("${spring.datasource.username}") String username;
    @Value("${spring.datasource.password}") String password;

    JdbcTemplate observer;
    String customer;
    String funder;
    String debit;
    String first;
    String second;
    String inactive;
    long eventId;

    @BeforeEach
    void setUp() {
        observer = new JdbcTemplate(new DriverManagerDataSource(jdbcUrl, username, password));
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        customer = "TC" + suffix;
        funder = "TF" + suffix;
        debit = "D-" + suffix;
        first = "A10-" + suffix;
        second = "A2-" + suffix;
        inactive = "A00-" + suffix;
        insertCustomer(customer);
        insertCustomer(funder);
        insertAccount(debit, funder, "ACTIVE", 10000);
        insertAccount(second, customer, "ACTIVE", 500);
        insertAccount(inactive, customer, "INACTIVE", 500);
        insertAccount(first, customer, "ACTIVE", 500);
        insertAccount("A0-" + suffix, funder, "ACTIVE", 500);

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
                ) VALUES (?, ?, 'TX1', '일일캐시', 'ACTIVE', 'DAILY', ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, PRODUCT_ID, eventId, MAX_AMOUNT);
        receiveAt(RECEPTION);
    }

    @AfterEach
    void cleanTestFixtures() {
        jdbc.update("DELETE FROM events_payouts_history WHERE customer_no = ? AND event_product_id = ?",
                customer, PRODUCT_ID);
        jdbc.update("DELETE FROM events_payouts WHERE customer_no = ? AND event_product_id = ?", customer, PRODUCT_ID);
        jdbc.update("DELETE FROM event_products WHERE event_product_id = ? AND event_id = ?", PRODUCT_ID, eventId);
        jdbc.update("DELETE FROM event_main WHERE event_id = ?", eventId);
        jdbc.update("DELETE FROM accounts WHERE customer_no IN (?, ?)", customer, funder);
        jdbc.update("DELETE FROM customers WHERE customer_no IN (?, ?)", customer, funder);
    }

    @Test
    void serverAndJdbcSessionAreUtc() {
        Map<String, Object> observation = jdbc.queryForMap("""
                SELECT @@system_time_zone AS system_zone, @@global.time_zone AS global_zone,
                       @@session.time_zone AS session_zone, CAST(NOW(6) AS CHAR) AS db_now,
                       CAST(UTC_TIMESTAMP(6) AS CHAR) AS utc_now
                """);
        assertThat(observation.get("system_zone")).isEqualTo("UTC");
        assertThat(observation.get("global_zone")).isEqualTo("+00:00");
        assertThat(observation.get("session_zone")).isIn("+00:00", "UTC");
        assertThat(observation.get("db_now")).isEqualTo(observation.get("utc_now"));
        assertThat(ZoneId.systemDefault().normalized()).isEqualTo(ZoneOffset.UTC);
        System.out.println("UTC verification via configured JDBC: " + observation);
    }

    @Test
    void commitsMasterAndFirstHistoryAndReturnsExistingWithoutRedrawing() {
        receiveAt("2026-11-23T15:00:00.123456Z");
        when(payoutRandom.nextLong(MAX_AMOUNT)).thenReturn(74L);

        var result = service.requestCheckIn(customer);
        assertClaim(result, "2026-11-24", 75);
        Map<String, Object> payout = observer.queryForMap("""
                SELECT debit_account_no, credit_account_no, CAST(created_datetime AS CHAR) AS created,
                       CAST(processing_started_datetime AS CHAR) AS started
                FROM events_payouts WHERE payout_id = ?
                """, result.payoutId());
        assertThat(payout).containsEntry("debit_account_no", debit).containsEntry("credit_account_no", first);
        assertThat(payout.get("created")).isEqualTo("2026-11-23 15:00:00.123456");
        assertThat(payout.get("started")).isEqualTo(payout.get("created"));
        assertThat(observer.queryForObject("""
                SELECT CAST(created_datetime AS CHAR) FROM events_payouts_history WHERE payout_id = ?
                """, String.class, result.payoutId())).isEqualTo(payout.get("created"));
        verify(payoutClock, times(1)).instant();

        receiveAt("2026-11-24T14:56:00Z");
        assertThat(service.requestCheckIn(customer))
                .isEqualTo(new PayoutClaimResult(EXISTING, result.payoutId(), result.tranUuid(),
                        "PROCESSING", result.tranDate(), 75L));
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
        assertNoTransfer();
    }

    @ParameterizedTest
    @CsvSource({
            "2026-11-23T15:00:00Z,2026-11-24,true",
            "2026-11-24T14:55:59.999999Z,2026-11-24,true",
            "2026-11-24T14:56:00Z,2026-11-24,false",
            "2026-11-24T14:59:59.999999Z,2026-11-24,false",
            "2026-11-24T15:00:00Z,2026-11-25,true",
            "2026-11-01T00:00:00Z,2026-11-01,true",
            "2026-10-31T23:59:59.999999Z,2026-11-01,false",
            "2026-12-31T14:59:00Z,2026-12-31,false"
    })
    void enforcesKstReceptionWindowAndEventStart(String instant, String businessDate, boolean accepted) {
        receiveAt(instant);
        if (accepted) {
            assertClaim(service.requestCheckIn(customer), businessDate, 1);
        } else {
            assertRejectedWithoutWrites();
        }
        assertNoTransfer();
    }

    @Test
    void eventEndIsExclusiveEvenWhenDailyWindowIsStillOpen() {
        jdbc.update("UPDATE event_main SET event_end_datetime = '2026-11-25 01:00:00' WHERE event_id = ?", eventId);
        receiveAt("2026-11-25T01:00:00Z");
        assertRejectedWithoutWrites();
        receiveAt("2026-11-25T00:59:59.999999Z");
        assertClaim(service.requestCheckIn(customer), "2026-11-25", 1);
        assertNoTransfer();
    }

    @ParameterizedTest
    @ValueSource(strings = {"INACTIVE_CUSTOMER", "NO_ACTIVE_ACCOUNT",
            "PAUSED_EVENT", "INACTIVE_PRODUCT", "MONTHLY_PRODUCT"})
    void rejectsIneligibleRequests(String kind) {
        switch (kind) {
            case "INACTIVE_CUSTOMER" ->
                    jdbc.update("UPDATE customers SET status = 'SUSPENDED' WHERE customer_no = ?", customer);
            case "NO_ACTIVE_ACCOUNT" ->
                    jdbc.update("UPDATE accounts SET status = 'INACTIVE' WHERE customer_no = ?", customer);
            case "PAUSED_EVENT" ->
                    jdbc.update("UPDATE event_main SET event_status = 'PAUSED' WHERE event_id = ?", eventId);
            case "INACTIVE_PRODUCT" ->
                    jdbc.update("UPDATE event_products SET product_status = 'INACTIVE' WHERE event_product_id = ?", PRODUCT_ID);
            case "MONTHLY_PRODUCT" ->
                    jdbc.update("UPDATE event_products SET payout_cycle = 'MONTHLY' WHERE event_product_id = ?", PRODUCT_ID);
            default -> throw new AssertionError(kind);
        }
        assertRejectedWithoutWrites();
        assertNoTransfer();
    }

    @ParameterizedTest
    @ValueSource(strings = {"A", "a", "Á"})
    void rejectsDebitAccountThatResolvesToTheSelectedCreditAccount(String prefix) {
        String configuredDebit = prefix + first.substring(1);
        jdbc.update("UPDATE event_main SET event_account = ? WHERE event_id = ?", configuredDebit, eventId);
        assertThat(observer.queryForObject("SELECT event_account FROM event_main WHERE event_id = ?",
                String.class, eventId)).isEqualTo(configuredDebit);

        assertThatThrownBy(() -> service.requestCheckIn(customer))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("출금계좌와 수취계좌는 달라야 합니다.");
        verifyNoInteractions(payoutRandom);
        assertNoPayout();
        assertNoTransfer();
    }

    @Test
    void storesActualDebitAccountPrimaryKeyWhenAccountsAreDistinct() {
        String configuredDebit = "d" + debit.substring(1);
        jdbc.update("UPDATE event_main SET event_account = ? WHERE event_id = ?", configuredDebit, eventId);

        var result = service.requestCheckIn(customer);

        assertClaim(result, "2026-11-24", 1);
        assertThat(observer.queryForMap("""
                SELECT debit_account_no, credit_account_no FROM events_payouts WHERE payout_id = ?
                """, result.payoutId())).containsEntry("debit_account_no", debit)
                .containsEntry("credit_account_no", first);
        assertNoTransfer();
    }

    @ParameterizedTest
    @CsvSource({"1,0,1", "500,0,1", "500,499,500",
            "9223372036854775807,9223372036854775806,9223372036854775807"})
    void storesBoundedDrawWithoutOverflow(long maximum, long draw, long amount) {
        jdbc.update("UPDATE event_products SET payout_max_amount = ? WHERE event_product_id = ?", maximum, PRODUCT_ID);
        when(payoutRandom.nextLong(maximum)).thenReturn(draw);
        assertClaim(service.requestCheckIn(customer), "2026-11-24", amount);
        verify(payoutRandom, times(1)).nextLong(maximum);
        assertNoTransfer();
    }

    @Test
    void neverRejectsAnAmbientTransactionBeforeDrawing() {
        var transaction = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> transaction.execute(status -> service.requestCheckIn(customer)))
                .isInstanceOf(IllegalTransactionStateException.class);
        verifyNoInteractions(payoutRandom);
        assertNoPayout();
        assertNoTransfer();
    }

    @Test
    void firstHistoryInsertFailureRollsBackMasterAndIsNotABusinessKeyCollision() {
        var historyConstraint = new ConstraintViolationException("history unique failure",
                new SQLException("duplicate history", "23000", 1062), "uk_events_payouts_history_01");
        doThrow(new DataIntegrityViolationException("history constraint", historyConstraint))
                .when(histories).saveAndFlush(any(EventPayoutHistory.class));

        assertThatThrownBy(() -> service.requestCheckIn(customer)).isInstanceOf(DataIntegrityViolationException.class);
        assertNoPayout();
        assertNoTransfer();
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
    }

    @Test
    void actualMysqlHistoryCheckFailureRollsBackMaster() {
        doAnswer(invocation -> {
            EventPayoutHistory firstHistory = invocation.getArgument(0);
            jdbc.update("""
                    INSERT INTO events_payouts_history (
                        payout_id, tran_date, attempt_no, tran_uuid, tran_seq, tran_status,
                        customer_no, event_product_id, payout_period_key, processed_by_type, processed_by_id,
                        created_datetime, updated_datetime
                    )
                    SELECT payout_id, tran_date, 1, tran_uuid, 1, 'INVALID', customer_no,
                           event_product_id, payout_period_key, 'CUSTOMER', customer_no,
                           created_datetime, updated_datetime
                    FROM events_payouts WHERE payout_id = ?
                    """, firstHistory.getPayoutId());
            return firstHistory;
        }).when(histories).saveAndFlush(any(EventPayoutHistory.class));

        assertThatThrownBy(() -> service.requestCheckIn(customer))
                .isInstanceOf(DataAccessException.class)
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo(3819));
        assertNoPayout();
        assertNoTransfer();
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
    }

    @Test
    void actualMysqlForeignKeyErrorIsNotTreatedAsDuplicate() {
        when(payoutRandom.nextLong(MAX_AMOUNT)).thenAnswer(invocation -> {
            jdbc.update("DELETE FROM accounts WHERE account_no = ?", first);
            return 0L;
        });

        assertThatThrownBy(() -> service.requestCheckIn(customer))
                .isInstanceOf(DataIntegrityViolationException.class)
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo(1452));
        assertNoPayout();
        assertNoTransfer();
    }

    @Test
    void simultaneousCandidatesCommitOnlyOneAmountAndOneInitialHistory() throws Exception {
        var sameDrawStage = new CyclicBarrier(2);
        var sequence = new AtomicLong();
        when(payoutRandom.nextLong(MAX_AMOUNT)).thenAnswer(invocation -> {
            assertThat(jdbc.queryForObject("SELECT @@session.transaction_isolation", String.class))
                    .isEqualTo("READ-COMMITTED");
            sameDrawStage.await(10, TimeUnit.SECONDS);
            return sequence.getAndIncrement();
        });
        try (var workers = Executors.newFixedThreadPool(2)) {
            var one = workers.submit(() -> service.requestCheckIn(customer));
            var two = workers.submit(() -> service.requestCheckIn(customer));
            var results = Stream.of(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS)).toList();
            assertThat(results).extracting(PayoutClaimResult::outcome).containsExactlyInAnyOrder(CLAIMED, EXISTING);
            assertThat(results).extracting(PayoutClaimResult::tranUuid).containsOnly(results.getFirst().tranUuid());
            assertThat(results).extracting(PayoutClaimResult::payoutAmount).containsOnly(results.getFirst().payoutAmount());
            assertClaim(results.stream().filter(result -> result.outcome() == CLAIMED).findFirst().orElseThrow(),
                    "2026-11-24", results.getFirst().payoutAmount());
        }
        verify(payoutRandom, times(2)).nextLong(MAX_AMOUNT);
        assertNoTransfer();
    }

    @Test
    void anotherCandidateCanClaimAfterTheFirstInsertRollsBack() throws Exception {
        var firstMasterWritten = new CountDownLatch(1);
        var otherReachedDraw = new CountDownLatch(1);
        var firstFailure = new DataIntegrityViolationException("injected before first history insert");
        doAnswer(invocation -> {
            if (Thread.currentThread().getName().equals("payout-first-candidate")) {
                firstMasterWritten.countDown();
                assertThat(otherReachedDraw.await(10, TimeUnit.SECONDS)).isTrue();
                throw firstFailure;
            }
            return persistHistory(invocation.getArgument(0));
        }).when(histories).saveAndFlush(any(EventPayoutHistory.class));
        when(payoutRandom.nextLong(MAX_AMOUNT)).thenAnswer(invocation -> {
            if (Thread.currentThread().getName().equals("payout-first-candidate")) {
                return 100L;
            }
            otherReachedDraw.countDown();
            return 199L;
        });

        try (var firstWorker = Executors.newSingleThreadExecutor(task -> new Thread(task, "payout-first-candidate"));
             var otherWorker = Executors.newSingleThreadExecutor()) {
            var firstResult = firstWorker.submit(() -> {
                assertThatThrownBy(() -> service.requestCheckIn(customer)).isSameAs(firstFailure);
            });
            assertThat(firstMasterWritten.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(observer.queryForObject("SELECT COUNT(*) FROM events_payouts WHERE customer_no = ?",
                    Integer.class, customer)).isZero();
            var otherResult = otherWorker.submit(() -> service.requestCheckIn(customer));
            firstResult.get(15, TimeUnit.SECONDS);
            assertClaim(otherResult.get(15, TimeUnit.SECONDS), "2026-11-24", 200);
        }
        verify(payoutRandom, times(2)).nextLong(MAX_AMOUNT);
        assertNoTransfer();
    }

    @Test
    void exceptionAfterFlushButBeforeCommitReturnsPendingWithoutReinsert() {
        injectCompletionFailure(false);
        var result = service.requestCheckIn(customer);
        assertThat(result.outcome()).isEqualTo(OUTCOME_PENDING);
        assertThat(result.tranUuid()).isNotNull();
        assertThat(result.payoutId()).isNull();
        assertNoPayout();
        assertNoTransfer();
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
    }

    @Test
    void exceptionAfterActualCommitReturnsExistingWithoutReinsert() {
        injectCompletionFailure(true);
        var result = service.requestCheckIn(customer);
        assertThat(result.outcome()).isEqualTo(EXISTING);
        assertCommittedClaim(result, "2026-11-24", 1);
        assertNoTransfer();
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
    }

    @Test
    void failedVerificationOfAnUncertainCommitReturnsPending() {
        injectCompletionFailure(true);
        doThrow(new DataAccessResourceFailureException("injected verification failure"))
                .when(histories).findByTranUuidAndTranSeq(any(UUID.class), eq(1));
        var result = service.requestCheckIn(customer);
        assertThat(result.outcome()).isEqualTo(OUTCOME_PENDING);
        assertThat(result.payoutId()).isNull();
        assertThat(result.payoutAmount()).isNull();
        assertThat(observer.queryForObject("""
                SELECT COUNT(*) FROM events_payouts_history WHERE tran_uuid = UNHEX(?) AND tran_seq = 1
                """, Integer.class, uuidHex(result.tranUuid()))).isOne();
        verify(payoutRandom, times(1)).nextLong(MAX_AMOUNT);
        assertNoTransfer();
    }

    private void injectCompletionFailure(boolean afterCommit) {
        doAnswer(invocation -> {
            var written = persistHistory(invocation.getArgument(0));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    if (!afterCommit) {
                        throw new DataAccessResourceFailureException("injected before commit");
                    }
                }

                @Override
                public void afterCommit() {
                    if (afterCommit) {
                        throw new DataAccessResourceFailureException("injected after commit");
                    }
                }
            });
            return written;
        }).when(histories).saveAndFlush(any(EventPayoutHistory.class));
    }

    private EventPayoutHistory persistHistory(EventPayoutHistory history) {
        entityManager.persist(history);
        entityManager.flush();
        return history;
    }

    private void receiveAt(String instant) {
        when(payoutClock.instant()).thenReturn(Clock.fixed(Instant.parse(instant), ZoneOffset.UTC).instant());
    }

    private void assertRejectedWithoutWrites() {
        assertThatThrownBy(() -> service.requestCheckIn(customer)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(payoutRandom);
        assertNoPayout();
    }

    private void assertClaim(PayoutClaimResult result, String date, long amount) {
        assertThat(result.outcome()).isEqualTo(CLAIMED);
        assertCommittedClaim(result, date, amount);
    }

    private void assertCommittedClaim(PayoutClaimResult result, String date, long amount) {
        assertThat(result.tranDate()).isEqualTo(LocalDate.parse(date));
        assertThat(result.payoutAmount()).isEqualTo(amount);
        assertThat(result.payoutStatus()).isEqualTo("PROCESSING");
        assertThat(observer.queryForList("""
                SELECT payout_period_key, HEX(tran_uuid) AS uuid, CAST(tran_date AS CHAR) AS business_date,
                       payout_amount, payout_status
                FROM events_payouts WHERE customer_no = ? AND event_product_id = ?
                """, customer, PRODUCT_ID)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("payout_period_key", date).containsEntry("business_date", date)
                .containsEntry("payout_amount", amount).containsEntry("payout_status", "PROCESSING")
                .containsEntry("uuid", uuidHex(result.tranUuid())));
        assertThat(observer.queryForList("""
                SELECT attempt_no, tran_seq, tran_status, HEX(tran_uuid) AS uuid,
                       CAST(tran_date AS CHAR) AS business_date, payout_id
                FROM events_payouts_history WHERE customer_no = ? AND event_product_id = ?
                """, customer, PRODUCT_ID)).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("attempt_no", 1L).containsEntry("tran_seq", 1L)
                .containsEntry("tran_status", "PROCESSING").containsEntry("business_date", date)
                .containsEntry("payout_id", result.payoutId()).containsEntry("uuid", uuidHex(result.tranUuid())));
    }

    private static String uuidHex(UUID uuid) {
        return uuid.toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
    }

    private void assertNoPayout() {
        for (String table : new String[] {"events_payouts", "events_payouts_history"}) {
            assertThat(observer.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE customer_no = ?",
                    Integer.class, customer)).isZero();
        }
    }

    private void assertNoTransfer() {
        assertThat(observer.queryForObject("SELECT COUNT(*) FROM account_entries WHERE customer_no IN (?, ?)",
                Integer.class, customer, funder)).isZero();
        assertThat(observer.queryForObject("SELECT balance FROM accounts WHERE account_no = ?", Long.class, debit))
                .isEqualTo(10000);
        assertThat(observer.queryForList("SELECT balance FROM accounts WHERE customer_no = ?", Long.class, customer))
                .containsExactlyInAnyOrder(500L, 500L, 500L);
    }

    private void insertCustomer(String customerNo) {
        jdbc.update("""
                INSERT INTO customers (customer_no, join_date, status, created_datetime, updated_datetime)
                VALUES (?, '2026-10-01', 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, customerNo);
    }

    private void insertAccount(String accountNo, String customerNo, String status, long balance) {
        jdbc.update("""
                INSERT INTO accounts (
                    account_no, customer_no, account_open_date, account_type, status, balance,
                    created_datetime, updated_datetime
                ) VALUES (?, ?, '2026-10-01', 'DEPOSIT', ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, accountNo, customerNo, status, balance);
    }
}
