package com.portfolio.payout.event.service;

import com.portfolio.payout.deposit.repository.AccountEntryRepository;
import com.portfolio.payout.deposit.service.DepositTransferService;
import com.portfolio.payout.event.domain.EventPayoutHistory;
import com.portfolio.payout.event.repository.EventPayoutHistoryRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.COMPLETED;
import static com.portfolio.payout.event.service.PayoutClaimResult.Outcome.EXISTING;
import static com.portfolio.payout.event.service.PayoutExecutionException.FailureRecordOutcome.OUTCOME_UNKNOWN;
import static com.portfolio.payout.event.service.PayoutExecutionException.FailureRecordOutcome.RECORDED;
import static com.portfolio.payout.event.service.PayoutExecutionException.FailureRecordOutcome.REJECTED;
import static com.portfolio.payout.event.service.PayoutExecutionException.FailureRecordOutcome.UNAVAILABLE;
import static com.portfolio.payout.event.service.PayoutExecutionException.Outcome.ROLLED_BACK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 실제 MySQL의 TX3 잠금과 독립 커밋을 확인한다. 장애 위치는 Spy 및 Spring 콜백으로
 * 제어하고, 확정된 원장 상태는 애플리케이션 트랜잭션과 다른 JDBC 연결로 읽는다.
 */
@SpringBootTest(properties = "event-payout.daily-product-id=700003")
class PayoutFailureIntegrationTest {

    private static final long PRODUCT_ID = 700003;
    private static final Instant RECEPTION = Instant.parse("2026-11-24T14:55:00Z");
    private static final Instant FAILURE_TIME = Instant.parse("2026-11-24T15:01:00.123456Z");
    private static final String FAILURE_UTC = "2026-11-24 15:01:00.123456";

    @Autowired EventPayoutService service;
    @Autowired PayoutClaimService claims;
    @Autowired PayoutExecutionService execution;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @PersistenceContext EntityManager entityManager;
    @MockitoBean Clock payoutClock;
    @MockitoBean SecureRandom payoutRandom;
    @MockitoSpyBean DepositTransferService transfers;
    @MockitoSpyBean PayoutFailureService failures;
    @MockitoSpyBean AccountEntryRepository entries;
    @MockitoSpyBean EventPayoutHistoryRepository histories;
    @Value("${spring.datasource.url}") String jdbcUrl;
    @Value("${spring.datasource.username}") String username;
    @Value("${spring.datasource.password}") String password;

    JdbcTemplate observer;
    String customer;
    String funder;
    String debit;
    String credit;
    long eventId;

    @BeforeEach
    void setUp() {
        observer = new JdbcTemplate(new DriverManagerDataSource(jdbcUrl, username, password));
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        customer = "TC" + suffix;
        funder = "TF" + suffix;
        debit = "D-" + suffix;
        credit = "C-" + suffix;
        insertAccount(debit, funder, 10000);
        insertAccount(credit, customer, 500);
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
                ) VALUES (?, ?, 'TX3', '일일캐시', 'ACTIVE', 'DAILY', 500, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, PRODUCT_ID, eventId);
        when(payoutClock.instant()).thenReturn(RECEPTION);
        when(payoutRandom.nextLong(500L)).thenReturn(99L);
    }

    @AfterEach
    void cleanTestFixtures() {
        jdbc.update("DELETE FROM account_entries WHERE customer_no IN (?, ?)", customer, funder);
        jdbc.update("DELETE FROM events_payouts_history WHERE event_product_id = ? AND customer_no = ?",
                PRODUCT_ID, customer);
        jdbc.update("DELETE FROM events_payouts WHERE event_product_id = ? AND customer_no = ?", PRODUCT_ID, customer);
        jdbc.update("DELETE FROM event_products WHERE event_product_id = ? AND event_id = ?", PRODUCT_ID, eventId);
        jdbc.update("DELETE FROM event_main WHERE event_id = ?", eventId);
        jdbc.update("DELETE FROM accounts WHERE customer_no IN (?, ?)", customer, funder);
        jdbc.update("DELETE FROM customers WHERE customer_no IN (?, ?)", customer, funder);
    }

    /**
     * <p><strong>목적</strong> TX2 전체 롤백 뒤 미지급을 검증한 TX3만 독립 커밋한다.</p>
     * <p><strong>검증 배경</strong> 실패 상태를 금융 SQL과 섞으면 미지급 확인과 실패 감사 이력의 증거를 잃을 수 있다.</p>
     * <p><strong>사전 조건</strong> TX1을 커밋하고, 양쪽 계좌 SQL이 보이는 TX2에서 예외를 발생시킨다.</p>
     * <p><strong>기대 결과</strong> TX3 flush까지 독립 연결에는 TX1만 보이고 커밋 뒤 실패 이력과 마스터가 함께 보인다.</p>
     * <p><strong>정합성 위험</strong> 일부 원장만 반영되거나 오류 원문과 뒤바뀐 업무일이 감사 자료에 남을 수 있다.</p>
     */
    @Test
    void commitsFailedMasterAndHistoryAfterASeparateVerifiedRollback() {
        // Given. TX2에서 이체 SQL을 확인한 뒤 롤백하고 TX3는 KST 자정 이후를 기록한다.
        var cause = forceTx2Rollback();
        onHistoryFlushed(entry -> {
            if ("FAILED".equals(entry.getTranStatus())) {
                assertThat(jdbc.queryForObject("SELECT @@session.transaction_isolation", String.class))
                        .isEqualTo("READ-COMMITTED");
                assertThat(master(jdbc, entry.getPayoutId()).get("payout_status")).isEqualTo("FAILED");
                assertThat(history(jdbc, entry.getPayoutId())).hasSize(2);
                assertProcessing(observer, entry.getPayoutId());
            }
        });

        // When. 정상 오케스트레이터를 호출해 TX1, TX2, TX3 경계를 모두 거친다.
        var error = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));

        // Then. 최초 업무 입력과 UTC 기록을 확인하고 원래 TX2 예외가 보존됐는지 확인한다.
        assertThat(error.getOutcome()).isEqualTo(ROLLED_BACK);
        assertThat(error.getFailureRecordOutcome()).isEqualTo(RECORDED);
        assertThat(error.getCause()).isSameAs(cause);
        assertFailed(observer, error.getPayoutId(), error.getTranUuid(), FAILURE_UTC);
        verify(transfers, times(1)).transfer(any());
    }

    /**
     * <p><strong>목적</strong> 이미 완료한 지급을 오래된 호출의 전체 롤백으로 FAILED 처리하지 않는다.</p>
     * <p><strong>검증 배경</strong> ROLLED_BACK은 현재 호출의 결과이며 과거 커밋의 반대 증거가 아니다.</p>
     * <p><strong>사전 조건</strong> 같은 CLAIMED로 최초 TX2를 완료한 뒤 다시 실행한다.</p>
     * <p><strong>기대 결과</strong> 현재 호출은 롤백되고 TX3는 거부한다. 완료 상태·이력·계좌가 보존된다.</p>
     * <p><strong>정합성 위험</strong> 완료된 지급을 실패로 표시하면 재거래에서 이중 지급될 수 있다.</p>
     */
    @Test
    void refusesFailedTransitionForAnAlreadyCompletedPayout() {
        // Given. 실제 TX2 커밋 후 마스터와 이력을 다른 연결에서 기록한다.
        var claim = claimOnly();
        assertThat(execute(claim).outcome()).isEqualTo(COMPLETED);
        var original = master(observer, claim.payoutId());
        var originalHistory = history(observer, claim.payoutId());

        // When. 실제 재실행 오류를 ROLLED_BACK으로 관측한 후 TX3를 직접 요청한다.
        var observation = new PayoutExecutionService.CompletionObservation();
        var cause = assertThrows(IllegalStateException.class, () -> execution.execute(claim, observation));
        var failure = PayoutExecutionException.from(claim, observation, cause);
        assertThat(failure.getOutcome()).isEqualTo(ROLLED_BACK);
        assertThat(record(failure)).isEqualTo(REJECTED);

        // Then. 최초 완료 후 지급 흔적이 유지되고 두 번째 이체는 실행되지 않았다.
        assertThat(master(observer, claim.payoutId())).isEqualTo(original);
        assertThat(history(observer, claim.payoutId())).isEqualTo(originalHistory);
        assertThat(entryTypes(observer, claim.tranUuid())).containsExactlyInAnyOrder("DEBIT", "CREDIT");
        assertThat(balance(observer, debit)).isEqualTo(9900);
        assertThat(balance(observer, credit)).isEqualTo(600);
        verify(transfers, times(1)).transfer(any());
    }

    /**
     * <p><strong>목적</strong> UUID·시도 이력·업무키가 불일치하면 미지급 기록을 거부한다.</p>
     * <p><strong>검증 배경</strong> 이전 시도나 손상된 이력을 기준으로 현재 지급을 종료하면 안 된다.</p>
     * <p><strong>사전 조건</strong> 실제 TX1 후 UUID, attempt_no, 최신 상태 또는 기간키를 시험 데이터로 불일치시킨다.</p>
     * <p><strong>기대 결과</strong> 기존 마스터·이력·잔액이 유지되고 실패 이력이 추가되지 않는다.</p>
     * <p><strong>정합성 위험</strong> 잘못 선택된 시도를 실패로 확정해 원장 대사와 재거래 대상이 어긋날 수 있다.</p>
     */
    @ParameterizedTest
    @ValueSource(strings = {"UUID", "ATTEMPT", "STATUS", "PERIOD"})
    void rejectsStaleUuidOrInconsistentHistory(String defect) {
        // Given. 진입 자격 검증에 사용할 롤백 증거를 시험 트랜잭션에서 생성하고 데이터를 불일치시킨다.
        var claim = claimOnly();
        var failure = rollbackEvidence(claim);
        switch (defect) {
            case "UUID" -> jdbc.update("UPDATE events_payouts SET tran_uuid = UUID_TO_BIN(?) WHERE payout_id = ?",
                    UUID.randomUUID().toString(), claim.payoutId());
            case "ATTEMPT" -> appendHistory(claim.payoutId(), 2, 2, "PROCESSING", "2026-11-24");
            case "STATUS" -> appendHistory(claim.payoutId(), 2, 1, "FAILED", "2026-11-24");
            case "PERIOD" -> appendHistory(claim.payoutId(), 2, 1, "PROCESSING", "2026-11-23");
            default -> throw new AssertionError(defect);
        }
        var original = master(observer, claim.payoutId());
        var originalHistory = history(observer, claim.payoutId());

        // When. 현재 시도 검증을 포함하는 실제 TX3를 호출한다.
        assertThat(record(failure)).isEqualTo(REJECTED);

        // Then. 미지급 흔적이 없어도 상태·식별자가 불일치하면 기존 원장을 보존한다.
        assertThat(master(observer, claim.payoutId())).isEqualTo(original);
        assertThat(history(observer, claim.payoutId())).isEqualTo(originalHistory);
        assertNoTransfer(observer);
    }

    /**
     * <p><strong>목적</strong> 현재 UUID에 올바른 최초 PROCESSING 이력이 없으면 실패 확정을 거부한다.</p>
     * <p><strong>검증 배경</strong> 최신 PROCESSING만으로 최초 선점과 이후 상태 이력의 연결을 확인할 수 없다.</p>
     * <p><strong>사전 조건</strong> 최초 행의 순번, 시도번호 또는 상태를 훼손하고 정상 PROCESSING을 가장 뒤에 둔다.</p>
     * <p><strong>기대 결과</strong> TX3가 REJECTED를 반환하며 독립 연결의 마스터, 이력 및 계좌 원장이 그대로다.</p>
     * <p><strong>정합성 위험</strong> 최초 선점 근거가 손상된 지급에 FAILED를 추가하면 잘못된 재거래가 허용될 수 있다.</p>
     */
    @ParameterizedTest
    @ValueSource(strings = {"SEQUENCE", "ATTEMPT", "STATUS"})
    void rejectsMissingOrInvalidInitialHistory(String defect) {
        // Given. 실제 TX1 이력에 테스트 전용 SQL로 불일치를 만들고 최신 행은 정상으로 유지한다.
        var claim = claimOnly();
        long payoutId = claim.payoutId();
        switch (defect) {
            case "SEQUENCE" -> jdbc.update(
                    "UPDATE events_payouts_history SET tran_seq = 2 WHERE payout_id = ? AND tran_seq = 1", payoutId);
            case "ATTEMPT" -> jdbc.update(
                    "UPDATE events_payouts_history SET attempt_no = 2 WHERE payout_id = ? AND tran_seq = 1", payoutId);
            case "STATUS" -> jdbc.update(
                    "UPDATE events_payouts_history SET tran_status = 'COMPLETED' WHERE payout_id = ? AND tran_seq = 1",
                    payoutId);
            default -> throw new AssertionError(defect);
        }
        appendHistory(payoutId, 3, 1, "PROCESSING", "2026-11-24");
        var original = master(observer, payoutId);
        var originalHistory = history(observer, payoutId);

        // When. 정상 최신 행과 전체 롤백 증거가 있는 지급의 TX3를 실행한다.
        assertThat(record(rollbackEvidence(claim))).isEqualTo(REJECTED);

        // Then. 최초 이력을 새로 쓰거나 지급 마스터를 변경하지 않는다.
        assertThat(master(observer, payoutId)).isEqualTo(original);
        assertThat(history(observer, payoutId)).isEqualTo(originalHistory);
        assertNoTransfer(observer);
    }

    /**
     * <p><strong>목적</strong> 정상 최초·최신 PROCESSING 사이에 같은 UUID의 종료 이력이 있으면 거부한다.</p>
     * <p><strong>검증 배경</strong> 뒤늦게 추가된 PROCESSING이 앞서 기록한 지급 결과나 보류 결정을 지워서는 안 된다.</p>
     * <p><strong>사전 조건</strong> 실제 TX1 후 COMPLETED, FAILED 또는 REVIEW_REQUIRED 다음에 PROCESSING을 삽입한다.</p>
     * <p><strong>기대 결과</strong> REJECTED를 반환하고 독립 연결에서 마스터·이력 전체의 보존과 계좌 무변경을 확인한다.</p>
     * <p><strong>정합성 위험</strong> 종료 흔적을 건너뛰면 완료나 보류 지급을 FAILED로 판단할 수 있다.</p>
     */
    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "FAILED", "REVIEW_REQUIRED"})
    void rejectsPriorTerminalHistoryWithValidLatestProcessing(String terminalStatus) {
        // Given. 동일 UUID와 attempt_no=1에서 종료 이력 뒤에 PROCESSING이 붙은 원장을 준비한다.
        var claim = claimOnly();
        long payoutId = claim.payoutId();
        appendHistory(payoutId, 2, 1, terminalStatus, "2026-11-24");
        appendHistory(payoutId, 3, 1, "PROCESSING", "2026-11-24");
        var original = master(observer, payoutId);
        var originalHistory = history(observer, payoutId);

        // When. 지급 흔적이 없는 상황에서 롤백 증거를 전달해 TX3를 실행한다.
        assertThat(record(rollbackEvidence(claim))).isEqualTo(REJECTED);

        // Then. 마스터와 세 이력 모두 유지하고 추가 FAILED나 계좌원장을 생성하지 않는다.
        assertThat(master(observer, payoutId)).isEqualTo(original);
        assertThat(history(observer, payoutId)).isEqualTo(originalHistory);
        assertNoTransfer(observer);
    }

    /**
     * <p><strong>목적</strong> 정상 PROCESSING 이력이 여러 개여도 이전 행을 보존하고 다음 순번에 실패를 기록한다.</p>
     * <p><strong>검증 배경</strong> 전체 이력 검증은 합법적인 PROCESSING 상태 이벤트를 잘못 거부하면 안 된다.</p>
     * <p><strong>사전 조건</strong> 동일 UUID에 순번 1, 2의 PROCESSING이 있고 계좌 원장 흔적은 없다.</p>
     * <p><strong>기대 결과</strong> 마스터와 FAILED 순번 3이 커밋되고 앞선 두 행 및 계좌 원장은 유지된다.</p>
     * <p><strong>정합성 위험</strong> 기존 순번 재사용이나 상태 덮어쓰기는 실패 확정의 감사 근거를 훼손한다.</p>
     */
    @Test
    void preservesProcessingHistoryWhenAppendingFailure() {
        // Given. 실제 TX1 이력에 같은 시도의 정상 PROCESSING 이벤트를 추가한다.
        var claim = claimOnly();
        long payoutId = claim.payoutId();
        appendHistory(payoutId, 2, 1, "PROCESSING", "2026-11-24");
        var originalHistory = history(observer, payoutId);

        // When. 잠금 아래 최초 및 최신 PROCESSING을 확인한 TX3가 실패를 커밋한다.
        assertThat(record(rollbackEvidence(claim))).isEqualTo(RECORDED);

        // Then. 두 기존 행이 그대로이고 동일 시도의 다음 순번에만 FAILED가 추가된다.
        var recordedHistory = history(observer, payoutId);
        assertThat(recordedHistory).hasSize(3).startsWith(originalHistory.getFirst(), originalHistory.getLast());
        assertThat(recordedHistory.getLast()).containsEntry("tran_status", "FAILED").containsEntry("tran_seq", 3L)
                .containsEntry("uuid", claim.tranUuid().toString()).containsEntry("attempt_no", 1L);
        assertThat(master(observer, payoutId).get("payout_status")).isEqualTo("FAILED");
        assertNoTransfer(observer);
    }

    /**
     * <p><strong>목적</strong> DEBIT 또는 CREDIT 한 행 및 정상 쌍까지 모두 지급 흔적으로 취급한다.</p>
     * <p><strong>검증 배경</strong> 미지급은 같은 UUID의 계좌원장이 0건일 때만 확정할 여지가 있다.</p>
     * <p><strong>사전 조건</strong> TX1의 UUID에 계좌원장 한 행 또는 두 행을 실제로 삽입한다.</p>
     * <p><strong>기대 결과</strong> 사전 조회와 잠금 재검증이 흔적을 발견하며 TX3는 실패 기록을 남기지 않는다.</p>
     * <p><strong>정합성 위험</strong> 부분 원장을 미지급으로 해석하면 중복 출금이나 지급 누락이 발생할 수 있다.</p>
     */
    @ParameterizedTest
    @ValueSource(strings = {"DEBIT", "CREDIT", "PAIR"})
    void refusesFailureWhenAnyEntryExistsForTheUuid(String evidence) {
        // Given. 마스터는 PROCESSING이지만 하나 이상의 계좌원장 행이 존재하는 사례를 만든다.
        var claim = claimOnly();
        if (!"CREDIT".equals(evidence)) {
            insertEntry(claim, debit, funder, "DEBIT", -100);
        }
        if (!"DEBIT".equals(evidence)) {
            insertEntry(claim, credit, customer, "CREDIT", 100);
        }
        var original = entryTypes(observer, claim.tranUuid());

        // When. 사전 조회를 확인하고 TX3에서 잠금 이후 판단도 직접 확인한다.
        assertThat(failures.hasPaymentEvidence(claim.tranUuid())).isTrue();
        assertThat(record(rollbackEvidence(claim))).isEqualTo(REJECTED);

        // Then. 기존 원장 행과 최초 PROCESSING 이력이 유지된다.
        assertThat(entryTypes(observer, claim.tranUuid())).isEqualTo(original);
        assertThat(master(observer, claim.payoutId()).get("payout_status")).isEqualTo("PROCESSING");
        assertThat(history(observer, claim.payoutId())).hasSize(1);
        assertThat(balance(observer, debit)).isEqualTo(10000);
        assertThat(balance(observer, credit)).isEqualTo(500);
    }

    /**
     * <p><strong>목적</strong> 사전 조회 또는 TX3 잠금 내부 조회 실패를 검증 불일치와 구분한다.</p>
     * <p><strong>검증 배경</strong> DB를 조회할 수 없으면 원장 부재를 확정할 수 없다.</p>
     * <p><strong>사전 조건</strong> 실제 TX2는 롤백되고 사전 확인 또는 잠금 뒤 계좌원장 조회가 실패한다.</p>
     * <p><strong>기대 결과</strong> UNAVAILABLE을 보고하고 원래 TX2 원인과 조회 예외를 함께 보존한다.</p>
     * <p><strong>정합성 위험</strong> 장애를 데이터 불일치나 미지급 확정으로 오분류할 수 있다.</p>
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void leavesProcessingWhenVerificationCannotReadTheDatabase(boolean preflight) {
        // Given. 조회 실패는 Spy로 주입하고 나머지 원장 저장과 TX2 롤백은 MySQL에서 실행한다.
        var cause = forceTx2Rollback();
        var unavailable = new DataAccessResourceFailureException("injected verification error");
        if (preflight) {
            doThrow(unavailable).when(failures).hasPaymentEvidence(any());
        } else {
            // 계좌원장 조회 중 TX2의 중복 확인과 TX3 사전 확인을 통과하고, 잠금 내부 재검증만 실패한다.
            doReturn(false, false).doThrow(unavailable).when(entries).existsByTranUuid(any());
        }

        // When. 검증 DB 장애를 오케스트레이터의 TX3 처리까지 전파한다.
        var error = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));

        // Then. FAILED를 기록하지 않고 TX2 원인과 구분된 장애 결과를 남긴다.
        assertThat(error.getOutcome()).isEqualTo(ROLLED_BACK);
        assertThat(error.getFailureRecordOutcome()).isEqualTo(UNAVAILABLE);
        assertThat(error.getCause()).isSameAs(cause);
        if (preflight) {
            verify(failures, never()).recordFailure(any(), any());
        } else {
            verify(failures).recordFailure(any(), any());
        }
        assertThat(error.getSuppressed()).contains(unavailable);
        assertProcessing(observer, error.getPayoutId());
    }

    /**
     * <p><strong>목적</strong> TX3에서 실패 이력을 flush한 뒤 예외가 나면 마스터도 롤백한다.</p>
     * <p><strong>검증 배경</strong> 실패 마스터와 이력은 이후 고객 재거래 자격의 단일 근거다.</p>
     * <p><strong>사전 조건</strong> 실제 TX2 롤백 뒤 TX3의 FAILED SQL을 flush하고 오류를 주입한다.</p>
     * <p><strong>기대 결과</strong> 실제 DB에는 TX1만 남고 TX2 원인과 TX3 오류가 구분된다.</p>
     * <p><strong>정합성 위험</strong> 이력이 없는 실패 확정 상태를 읽고 재거래가 잘못 허용될 수 있다.</p>
     */
    @Test
    void rollsBackMasterAndHistoryWhenTx3FailsAfterFlush() {
        // Given. 두 실패는 서로 다른 트랜잭션과 예외를 사용한다.
        var cause = forceTx2Rollback();
        var storageFailure = new DataAccessResourceFailureException("injected TX3 flush failure");
        onHistoryFlushed(entry -> {
            if ("FAILED".equals(entry.getTranStatus())) {
                assertThat(master(jdbc, entry.getPayoutId()).get("payout_status")).isEqualTo("FAILED");
                assertThat(history(jdbc, entry.getPayoutId())).hasSize(2);
                throw storageFailure;
            }
        });

        // When. TX3 본문에서 실제 SQL flush 뒤의 장애를 발생시킨다.
        var error = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));

        // Then. 실패 기록은 모두 되돌리고 기존 TX2 원인을 유지한다.
        assertThat(error.getOutcome()).isEqualTo(ROLLED_BACK);
        assertThat(error.getCause()).isSameAs(cause);
        assertThat(error.getFailureRecordOutcome()).isEqualTo(UNAVAILABLE);
        assertThat(error.getSuppressed()).containsExactly(storageFailure);
        assertProcessing(observer, error.getPayoutId());
    }

    /**
     * <p><strong>목적</strong> TX3 커밋 단계의 불명확 응답에서 재기록하지 않는다.</p>
     * <p><strong>검증 배경</strong> 예외는 커밋 전과 후에 모두 발생할 수 있어 원장 상태를 대체하지 않는다.</p>
     * <p><strong>사전 조건</strong> FAILED SQL flush 뒤 beforeCommit 또는 실제 커밋 뒤 afterCommit 예외를 주입한다.</p>
     * <p><strong>기대 결과</strong> 동일한 OUTCOME_UNKNOWN을 보고하고 독립 조회는 실제 커밋 여부에 따라 달라진다.</p>
     * <p><strong>정합성 위험</strong> 예외 직후 실패를 다시 쓰거나 이미 실패한 지급을 이체할 수 있다.</p>
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void leavesUnknownTx3OutcomeForReconciliationWithoutRetry(boolean afterCommit) {
        // Given. 콜백 예외는 시험용이며 DB 커밋 여부는 다른 연결에서 관찰한다.
        var cause = forceTx2Rollback();
        var callbackFailure = new DataAccessResourceFailureException("injected TX3 callback failure");
        onHistoryFlushed(entry -> {
            if ("FAILED".equals(entry.getTranStatus())) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                        if (!afterCommit) {
                            throw callbackFailure;
                        }
                    }

                    @Override
                    public void afterCommit() {
                        if (afterCommit) {
                            throw callbackFailure;
                        }
                    }
                });
            }
        });

        // When. TX3 응답이 불명확해진 뒤 같은 업무키를 다시 조회한다.
        var error = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));
        when(payoutClock.instant()).thenReturn(RECEPTION);
        var existing = service.requestCheckIn(customer);

        // Then. 저장 여부와 관계없이 TX2나 TX3를 재호출하지 않는다.
        assertThat(error.getOutcome()).isEqualTo(ROLLED_BACK);
        assertThat(error.getCause()).isSameAs(cause);
        assertThat(error.getFailureRecordOutcome()).isEqualTo(OUTCOME_UNKNOWN);
        assertThat(error.getSuppressed()).containsExactly(callbackFailure);
        assertThat(existing.outcome()).isEqualTo(EXISTING);
        assertThat(existing.tranUuid()).isEqualTo(error.getTranUuid());
        if (afterCommit) {
            assertFailed(observer, error.getPayoutId(), error.getTranUuid(), FAILURE_UTC);
        } else {
            assertProcessing(observer, error.getPayoutId());
        }
        verify(failures, times(1)).recordFailure(any(), any());
        verify(transfers, times(1)).transfer(any());
    }

    /**
     * <p><strong>목적</strong> 같은 실패 요청의 TX3 경합에서도 실패 이력을 한 건만 쓰는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 같은 UUID의 실패 상태 순번은 부모 마스터 잠금으로 직렬화해야 한다.</p>
     * <p><strong>사전 조건</strong> 최초 TX3를 FAILED SQL flush 상태로 대기시키고 두 번째 요청을 시작한다.</p>
     * <p><strong>기대 결과</strong> MySQL에서 두 번째 요청의 잠금 대기를 확인한다. 최초만 RECORDED이며 두 번째는 REJECTED다.</p>
     * <p><strong>정합성 위험</strong> 중복 쓰기가 상태를 덮어쓰거나 이력 순번 충돌을 일으킬 수 있다.</p>
     */
    @Test
    void concurrentTx3RequestsAppendOnlyOneFailure() throws Exception {
        // Given. 하나의 최초 지급 시도와 동일한 테스트용 롤백 증거를 공유한다.
        var claim = claimOnly();
        var failure = rollbackEvidence(claim);
        var flushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        holdAfterFlush("FAILED", flushed, release);

        try (var workers = Executors.newFixedThreadPool(2)) {
            // When. 첫 TX3가 잠금을 보유한 상태에서 같은 마스터로 두 번째 TX3를 제출한다.
            var first = workers.submit(() -> record(failure));
            try {
                await(flushed);
                assertMasterLocked(claim.payoutId());
                var second = workers.submit(() -> record(failure));
                awaitMasterLockWait(claim.payoutId());
                assertThat(second.isDone()).isFalse();
                release.countDown();

                // Then. 첫 커밋 이후 두 번째는 더 이상 변경 가능한 상태를 보지 않는다.
                assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(RECORDED);
                assertThat(second.get(15, TimeUnit.SECONDS)).isEqualTo(REJECTED);
            } finally {
                release.countDown();
            }
        }
        assertFailed(observer, claim.payoutId(), claim.tranUuid(), "2026-11-24 14:55:00.000000");
    }

    /**
     * <p><strong>목적</strong> 동일 마스터의 TX2와 TX3가 완료와 실패를 동시에 기록할 수 없는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 미지급 판정 동안에는 같은 지급을 실행하는 TX2도 해당 잠금을 기다려야 한다.</p>
     * <p><strong>사전 조건</strong> 완료 또는 실패 중 먼저 시작한 트랜잭션을 SQL flush 뒤 대기시킨다.</p>
     * <p><strong>기대 결과</strong> 독립 조회로 잠금과 경쟁 세션의 대기를 확인하며 먼저 커밋한 쪽의 상태·이력과 원장만 남는다.</p>
     * <p><strong>정합성 위험</strong> 자금 이동과 FAILED가 모두 기록돼 재거래에서 중복 지급할 수 있다.</p>
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void tx2AndTx3UseTheSameMasterLock(boolean tx2First) throws Exception {
        // Given. 테스트용 롤백 증거와 아직 PROCESSING인 동일 마스터를 공유한다.
        var claim = claimOnly();
        var failure = rollbackEvidence(claim);
        var flushed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        holdAfterFlush(tx2First ? "COMPLETED" : "FAILED", flushed, release);

        try (var workers = Executors.newFixedThreadPool(2)) {
            // When. 먼저 잠근 쪽이 SQL을 보낸 다음 상대를 제출한다.
            var first = workers.submit(() -> {
                if (tx2First) {
                    assertThat(execute(claim).outcome()).isEqualTo(COMPLETED);
                } else {
                    assertThat(record(failure)).isEqualTo(RECORDED);
                }
            });
            try {
                await(flushed);
                assertMasterLocked(claim.payoutId());
                var second = workers.submit(() -> {
                    if (tx2First) {
                        assertThat(record(failure)).isEqualTo(REJECTED);
                    } else {
                        assertThrows(IllegalStateException.class, () -> execute(claim));
                    }
                });
                awaitMasterLockWait(claim.payoutId());
                assertThat(second.isDone()).isFalse();
                release.countDown();
                first.get(15, TimeUnit.SECONDS);
                second.get(15, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }

        // Then. 커밋한 트랜잭션 한 건의 종료 상태와 금융 원장만 남는다.
        if (tx2First) {
            assertThat(master(observer, claim.payoutId()).get("payout_status")).isEqualTo("COMPLETED");
            assertThat(history(observer, claim.payoutId())).extracting(row -> row.get("tran_status"))
                    .containsExactly("PROCESSING", "COMPLETED");
            assertThat(entryTypes(observer, claim.tranUuid())).containsExactlyInAnyOrder("DEBIT", "CREDIT");
            assertThat(balance(observer, debit)).isEqualTo(9900);
            assertThat(balance(observer, credit)).isEqualTo(600);
        } else {
            assertFailed(observer, claim.payoutId(), claim.tranUuid(), "2026-11-24 14:55:00.000000");
            verify(transfers, never()).transfer(any());
        }
    }

    RuntimeException forceTx2Rollback() {
        var cause = new IllegalStateException("test-only internal error after transfer");
        when(payoutClock.instant()).thenReturn(RECEPTION).thenAnswer(invocation -> {
            assertThat(balance(jdbc, debit)).isEqualTo(9900);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_entries WHERE account_no IN (?, ?)",
                    Integer.class, debit, credit)).isEqualTo(2);
            throw cause;
        }).thenReturn(FAILURE_TIME);
        return cause;
    }

    private PayoutClaimResult claimOnly() {
        return claims.claim(new PayoutClaimAttempt(customer, PRODUCT_ID, RECEPTION));
    }

    private PayoutClaimResult execute(PayoutClaimResult claim) {
        return execution.execute(claim, new PayoutExecutionService.CompletionObservation());
    }

    private PayoutExecutionException rollbackEvidence(PayoutClaimResult claim) {
        var observation = new PayoutExecutionService.CompletionObservation();
        var cause = assertThrows(IllegalStateException.class,
                () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    TransactionSynchronizationManager.registerSynchronization(observation);
                    throw new IllegalStateException("test-only rolled-back transaction");
                }));
        var failure = PayoutExecutionException.from(claim, observation, cause);
        assertThat(failure.getOutcome()).isEqualTo(ROLLED_BACK);
        return failure;
    }

    private PayoutExecutionException.FailureRecordOutcome record(PayoutExecutionException failure) {
        return failures.recordFailure(failure, new PayoutFailureService.CompletionObservation());
    }

    private void onHistoryFlushed(Consumer<EventPayoutHistory> afterFlush) {
        doAnswer(invocation -> {
            EventPayoutHistory entry = invocation.getArgument(0);
            entityManager.persist(entry);
            entityManager.flush();
            afterFlush.accept(entry);
            return entry;
        }).when(histories).saveAndFlush(any(EventPayoutHistory.class));
    }

    private void holdAfterFlush(String status, CountDownLatch flushed, CountDownLatch release) {
        onHistoryFlushed(entry -> {
            if (status.equals(entry.getTranStatus())) {
                flushed.countDown();
                await(release);
            }
        });
    }

    private void assertMasterLocked(long payoutId) {
        var observerTransaction = new TransactionTemplate(
                new JdbcTransactionManager(Objects.requireNonNull(observer.getDataSource())));
        var error = assertThrows(DataAccessException.class,
                () -> observerTransaction.executeWithoutResult(status -> observer.queryForObject("""
                        SELECT payout_id FROM events_payouts WHERE payout_id = ? FOR UPDATE NOWAIT
                        """, Long.class, payoutId)));
        assertThat(error.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class,
                sql -> assertThat(sql.getErrorCode()).isEqualTo(3572));
    }

    private void awaitMasterLockWait(long payoutId) {
        var selectForUpdate = Pattern.compile(
                "(?is)\\bfrom\\s+events_payouts\\s+\\w+\\s+where\\s+\\w+\\.payout_id\\s*=\\s*"
                        + payoutId + "\\s+for\\s+update\\b");
        // 같은 DB 사용자로 연결한 별도 세션에서 경쟁 SQL과 InnoDB의 현재 행 잠금 대기를 함께 확인한다.
        Awaitility.await("InnoDB payout master lock wait for payout " + payoutId)
                .pollInterval(Duration.ofMillis(25)).atMost(Duration.ofSeconds(5)).until(() ->
                        observer.queryForList("SHOW FULL PROCESSLIST").stream()
                                .anyMatch(row -> row.get("Info") instanceof String sql
                                        && selectForUpdate.matcher(sql).find())
                                && Integer.parseInt((String) observer.queryForMap(
                                        "SHOW GLOBAL STATUS LIKE 'Innodb_row_lock_current_waits'").get("Value")) > 0);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    void assertProcessing(JdbcTemplate connection, long payoutId) {
        assertThat(master(connection, payoutId).get("payout_status")).isEqualTo("PROCESSING");
        assertThat(history(connection, payoutId)).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("tran_status", "PROCESSING"));
        assertNoTransfer(connection);
    }

    void assertFailed(JdbcTemplate connection, long payoutId, UUID uuid, String failedAt) {
        assertThat(master(connection, payoutId)).containsEntry("payout_status", "FAILED")
                .containsEntry("uuid", uuid.toString()).containsEntry("payout_period_key", "2026-11-24")
                .containsEntry("business_date", "2026-11-24").containsEntry("payout_amount", 100L)
                .containsEntry("debit_account_no", debit).containsEntry("credit_account_no", credit)
                .containsEntry("created_at", "2026-11-24 14:55:00.000000")
                .containsEntry("started_at", "2026-11-24 14:55:00.000000")
                .containsEntry("updated_at", failedAt).containsEntry("completed_datetime", null);
        assertThat(history(connection, payoutId)).satisfiesExactly(
                first -> assertThat(first).containsEntry("tran_status", "PROCESSING")
                        .containsEntry("attempt_no", 1L).containsEntry("tran_seq", 1L)
                        .containsEntry("uuid", uuid.toString()),
                last -> assertThat(last).containsEntry("tran_status", "FAILED").containsEntry("attempt_no", 1L)
                        .containsEntry("tran_seq", 2L).containsEntry("uuid", uuid.toString())
                        .containsEntry("business_date", "2026-11-24").containsEntry("payout_period_key", "2026-11-24")
                        .containsEntry("customer_no", customer).containsEntry("event_product_id", PRODUCT_ID)
                        .containsEntry("processed_by_type", "SYSTEM").containsEntry("error_code", "TX2_ROLLED_BACK")
                        .containsEntry("error_message", "지급 실행 중 오류로 TX2를 롤백했습니다.")
                        .containsEntry("created_at", failedAt).containsEntry("updated_at", failedAt));
        assertNoTransfer(connection);
    }

    private Map<String, Object> master(JdbcTemplate connection, long payoutId) {
        return connection.queryForMap("""
                SELECT payout_id, event_id, event_product_id, customer_no,
                       payout_status, BIN_TO_UUID(tran_uuid) AS uuid, payout_period_key,
                       CAST(tran_date AS CHAR) AS business_date, payout_amount, debit_account_no, credit_account_no,
                       CAST(created_datetime AS CHAR) AS created_at,
                       CAST(processing_started_datetime AS CHAR) AS started_at,
                       CAST(updated_datetime AS CHAR) AS updated_at, completed_datetime
                FROM events_payouts WHERE payout_id = ?
                """, payoutId);
    }

    private List<Map<String, Object>> history(JdbcTemplate connection, long payoutId) {
        return connection.queryForList("""
                SELECT payout_history_id, payout_id, attempt_no, tran_seq, tran_status, BIN_TO_UUID(tran_uuid) AS uuid,
                       CAST(tran_date AS CHAR) AS business_date, payout_period_key, customer_no, event_product_id,
                       processed_by_type, processed_by_id, error_code, error_message,
                       CAST(created_datetime AS CHAR) AS created_at,
                       CAST(updated_datetime AS CHAR) AS updated_at
                FROM events_payouts_history WHERE payout_id = ? ORDER BY tran_seq
                """, payoutId);
    }

    private List<String> entryTypes(JdbcTemplate connection, UUID uuid) {
        return connection.queryForList("SELECT tran_type FROM account_entries WHERE tran_uuid = UUID_TO_BIN(?)",
                String.class, uuid.toString());
    }

    private long balance(JdbcTemplate connection, String account) {
        return connection.queryForObject("SELECT balance FROM accounts WHERE account_no = ?", Long.class, account);
    }

    private void assertNoTransfer(JdbcTemplate connection) {
        assertThat(connection.queryForObject("SELECT COUNT(*) FROM account_entries WHERE account_no IN (?, ?)",
                Integer.class, debit, credit)).isZero();
        assertThat(balance(connection, debit)).isEqualTo(10000);
        assertThat(balance(connection, credit)).isEqualTo(500);
    }

    private void insertAccount(String accountNo, String owner, long balance) {
        jdbc.update("""
                INSERT INTO customers (customer_no, join_date, status, created_datetime, updated_datetime)
                VALUES (?, '2026-10-01', 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, owner);
        jdbc.update("""
                INSERT INTO accounts (
                    account_no, customer_no, account_open_date, account_type, status, balance,
                    created_datetime, updated_datetime
                ) VALUES (?, ?, '2026-10-01', 'DEPOSIT', 'ACTIVE', ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, accountNo, owner, balance);
    }

    private void appendHistory(long payoutId, int sequence, int attempt, String status, String period) {
        jdbc.update("""
                INSERT INTO events_payouts_history (
                    payout_id, tran_date, attempt_no, tran_uuid, tran_seq, tran_status,
                    customer_no, event_product_id, payout_period_key,
                    processed_by_type, processed_by_id, created_datetime, updated_datetime
                )
                SELECT payout_id, tran_date, ?, tran_uuid, ?, ?, customer_no, event_product_id, ?,
                       'SYSTEM', 'TEST', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
                FROM events_payouts WHERE payout_id = ?
                """, attempt, sequence, status, period, payoutId);
    }

    private void insertEntry(PayoutClaimResult claim, String account, String owner, String type, long amount) {
        jdbc.update("""
                INSERT INTO account_entries (
                    account_no, tran_date, tran_seq, tran_type, tran_amount, customer_no, tran_uuid,
                    created_datetime, updated_datetime
                ) VALUES (?, ?, 1, ?, ?, ?, UUID_TO_BIN(?), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, account, claim.tranDate(), type, amount, owner, claim.tranUuid().toString());
    }
}
