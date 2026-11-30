package com.portfolio.payout.event.service;

import com.portfolio.payout.testsupport.CommittedFixtures;
import com.portfolio.payout.testsupport.IsolatedMysqlTest;
import com.portfolio.payout.testsupport.TestMysql;
import com.portfolio.payout.deposit.repository.AccountEntryRepository;
import com.portfolio.payout.deposit.service.DepositTransferService;
import com.portfolio.payout.event.domain.EventPayout;
import com.portfolio.payout.event.domain.EventPayoutHistory;
import com.portfolio.payout.event.repository.EventPayoutHistoryRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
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
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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
@IsolatedMysqlTest
@TestPropertySource(properties = "payout.test.evidence-group=tx3")
@Execution(ExecutionMode.SAME_THREAD)
@SpringBootTest
class PayoutFailureIntegrationTest {

    private static final Instant RECEPTION = Instant.parse("2026-11-24T14:55:00Z");
    private static final Instant FAILURE_TIME = Instant.parse("2026-11-24T15:01:00.123456Z");
    private static final String FAILURE_UTC = "2026-11-24 15:01:00.123456";

    @Autowired ApplicationContext context;
    private EventPayoutService service;
    @Autowired PayoutClaimService claims;
    @Autowired PayoutRetryClaimService retryClaims;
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

    JdbcTemplate observer;
    String customer;
    String funder;
    String debit;
    String credit;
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
        funder = "TF" + suffix;
        debit = "D-" + suffix;
        credit = "C-" + suffix;
        fixtures = new CommittedFixtures(jdbc);
        fixtures.create(() -> {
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
                    """, productId, eventId);
            return new CommittedFixtures.Owner(List.of(customer, funder), eventId, productId);
        });
        service = PayoutFixtureRequests.forProduct(context, productId);
        when(payoutClock.instant()).thenReturn(RECEPTION);
        when(payoutRandom.nextLong(500L)).thenReturn(99L);
    }

    @AfterEach
    void cleanTestFixtures() {
        if (fixtures != null && !retainInjectedEvidence) {
            fixtures.cleanAfterSyntheticEntries();
        }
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
        retainInjectedEvidence = true;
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
        retainInjectedEvidence = true;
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
        retainInjectedEvidence = true;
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

    /** 최초 지급과 동일한 MySQL 원장을 이용해 명시적인 고객 재거래를 검증한다. */
    @Nested
    class ExplicitRetries {

        /**
         * <p><strong>목적</strong> 이전 실패 시도의 순번이 1, 4, 5여도 고객 재거래가 성공하는지 검증한다.</p>
         * <p><strong>검증 배경</strong> TRAN_SEQ는 UUID별 이력 순서를 나타내며 중간 누락은 허용한다.</p>
         * <p><strong>사전 조건</strong> 최초 TX1 뒤 PROCESSING 순번 4를 준비하고 TX3가 같은 UUID에 실패 순번 5를 기록한다.</p>
         * <p><strong>기대 결과</strong> 고객 요청은 새 UUID와 시도번호 2로 선점하고 기존 금액·계좌·업무일로 한 번 지급한다.</p>
         * <p><strong>정합성 위험</strong> 순번 누락으로 유효한 재거래가 차단되거나 기존 이력 및 지급 조건이 바뀔 수 있다.</p>
         */
        @Test
        void acceptsGapsInFailedAttemptHistory() {
            // Given. TX3가 기존 순번을 보존하고 최신 번호 4에 이어 5를 커밋한다.
            var original = claimOnly();
            long payoutId = original.payoutId();
            appendHistory(payoutId, 4, 1, "PROCESSING", original.tranDate().toString());
            assertThat(record(rollbackEvidence(original))).isEqualTo(RECORDED);
            var originalHistory = history(observer, payoutId);
            assertThat(originalHistory).extracting(row -> row.get("tran_seq")).containsExactly(1L, 4L, 5L);
            assertThat(originalHistory).extracting(row -> row.get("tran_status"))
                    .containsExactly("PROCESSING", "PROCESSING", "FAILED");
            assertThat(master(observer, payoutId)).containsEntry("payout_status", "FAILED");
            assertNoTransfer(observer);

            // When. KST 자정 이후 고객이 같은 지급 ID와 이전 실패 UUID로 명시적으로 재거래한다.
            when(payoutClock.instant()).thenReturn(FAILURE_TIME);
            var retry = service.requestRetry(customer, payoutId, original.tranUuid());

            // Then. 새 UUID의 최초 이력은 1에서 시작하고 이전 3행과 원래 지급 조건은 그대로다.
            assertThat(retry.outcome()).isEqualTo(COMPLETED);
            assertThat(retry.payoutId()).isEqualTo(payoutId);
            assertThat(retry.tranUuid()).isNotEqualTo(original.tranUuid());
            assertThat(retry.attemptNo()).isEqualTo(2);
            assertThat(retry.payoutAmount()).isEqualTo(original.payoutAmount());
            assertThat(retry.tranDate()).isEqualTo(original.tranDate());
            assertThat(history(observer, payoutId)).hasSize(5)
                    .startsWith(originalHistory.get(0), originalHistory.get(1), originalHistory.get(2));
            assertThat(master(observer, payoutId)).containsEntry("payout_period_key", original.tranDate().toString())
                    .containsEntry("debit_account_no", debit).containsEntry("credit_account_no", credit);
            assertAttempt(payoutId, retry.tranUuid(), 2, "PROCESSING", "COMPLETED");
            assertThat(entryTypes(observer, original.tranUuid())).isEmpty();
            assertPaid(retry);
            verify(transfers).transfer(any());
        }

        /**
         * <p><strong>목적</strong> 순번이 비어 있어도 최초 이력, 종료 상태, 시도 식별자, 미지급 검증을 유지하는지 확인한다.</p>
         * <p><strong>검증 배경</strong> 순번 누락을 허용하더라도 지급 자격의 다른 증거는 필요하다.</p>
         * <p><strong>사전 조건</strong> FAILED 마스터에 각 결함이 있는 비연속 이력 또는 계좌원장 한 건을 구성한다.</p>
         * <p><strong>기대 결과</strong> 재거래가 거부되고 독립 연결에서 마스터·이력·계좌원장이 그대로 조회된다.</p>
         * <p><strong>정합성 위험</strong> 선점 근거가 없거나 이미 자금 이동이 발생한 지급이 재실행될 수 있다.</p>
         */
        @ParameterizedTest
        @ValueSource(strings = {"MISSING_INITIAL", "COMPLETED", "REVIEW_REQUIRED", "UUID", "ATTEMPT", "DEBIT", "CREDIT"})
        void rejectsGappedHistoryWithInvalidRetryEvidence(String defect) {
            retainInjectedEvidence = switch (defect) {
                case "DEBIT", "CREDIT" -> false;
                default -> true;
            };
            // Given. 테스트용 마스터와 상태 이력을 삽입해 결함을 한 가지씩 만든다.
            var original = failedMasterWithoutHistory();
            long payoutId = original.payoutId();
            String period = original.tranDate().toString();
            if (!"MISSING_INITIAL".equals(defect)) {
                appendHistory(payoutId, 1, 1, "PROCESSING", period);
            }
            switch (defect) {
                case "COMPLETED", "REVIEW_REQUIRED" -> appendHistory(payoutId, 3, 1, defect, period);
                case "UUID" -> appendHistory(payoutId, 4, 1, "PROCESSING", period, UUID.randomUUID());
                case "ATTEMPT" -> appendHistory(payoutId, 4, 2, "PROCESSING", period);
                default -> appendHistory(payoutId, 4, 1, "PROCESSING", period);
            }
            appendHistory(payoutId, 5, 1, "FAILED", period);
            if ("DEBIT".equals(defect)) {
                insertEntry(original, debit, funder, "DEBIT", -100);
            } else if ("CREDIT".equals(defect)) {
                insertEntry(original, credit, customer, "CREDIT", 100);
            }
            var originalMaster = master(observer, payoutId);
            var originalHistory = history(observer, payoutId);
            var originalEntries = entryTypes(observer, original.tranUuid());

            // When. 기존 실패 UUID로 재거래를 요청한다.
            var error = assertThrows(IllegalStateException.class,
                    () -> service.requestRetry(customer, payoutId, original.tranUuid()));

            // Then. 원래 거부 사유가 유지되고 재선점이나 이체는 일어나지 않는다.
            assertThat(error).hasMessage(originalEntries.isEmpty()
                    ? "재거래에 필요한 기존 지급 이력이 일치하지 않습니다." : "기존 지급 시도에 계좌 원장이 존재합니다.");
            assertThat(master(observer, payoutId)).isEqualTo(originalMaster);
            assertThat(history(observer, payoutId)).isEqualTo(originalHistory);
            assertThat(entryTypes(observer, original.tranUuid())).isEqualTo(originalEntries);
            assertThat(observer.queryForObject("SELECT COUNT(*) FROM account_entries WHERE account_no IN (?, ?)",
                    Integer.class, debit, credit)).isEqualTo(originalEntries.size());
            assertThat(balance(observer, debit)).isEqualTo(10000);
            assertThat(balance(observer, credit)).isEqualTo(500);
            verify(transfers, never()).transfer(any());
        }

        private PayoutClaimResult failedMasterWithoutHistory() {
            var uuid = UUID.randomUUID();
            var businessDate = LocalDate.of(2026, 11, 24);
            var startedAt = LocalDateTime.ofInstant(RECEPTION, ZoneOffset.UTC);
            return new TransactionTemplate(transactions).execute(status -> {
                var payout = new EventPayout(eventId, productId, customer, businessDate.toString(), debit, credit, uuid,
                        businessDate, 100, startedAt);
                payout.fail(uuid, startedAt);
                entityManager.persist(payout);
                return PayoutClaimResult.from(EXISTING, payout, 1);
            });
        }

        /**
         * <p><strong>목적</strong> 이전 업무일의 FAILED 지급을 명시적으로 재선점하고 저장된 조건으로 한 번 지급한다.</p>
         * <p><strong>검증 배경</strong> 날짜가 바뀌거나 더 앞선 계좌가 생겨도 최초 지급 조건은 계약으로 남는다.</p>
         * <p><strong>사전 조건</strong> 실제 TX1·TX2 롤백·TX3 커밋 뒤 새 활성 계좌를 추가하고 KST 자정을 지난다.</p>
         * <p><strong>기대 결과</strong> 고객 명시 요청만 attempt 2를 선점하며 새 UUID 원장 두 행과 완료 이력을 남긴다.</p>
         * <p><strong>정합성 위험</strong> 재추첨, 계좌 재선정 또는 오늘 업무키 INSERT는 기존 지급의 정체성을 바꾼다.</p>
         */
        @Test
        void completesExplicitRetryWithFrozenPayoutAndEarlierBusinessDate() {
            // Given. 정상 오케스트레이터에서 최초 지급의 DB 롤백과 FAILED 커밋을 발생시킨다.
            var originalCause = forceTx2Rollback();
            var failure = assertThrows(PayoutExecutionException.class, () -> service.requestCheckIn(customer));
            assertThat(failure.getCause()).isSameAs(originalCause);
            assertThat(failure.getFailureRecordOutcome()).isEqualTo(RECORDED);
            long payoutId = failure.getPayoutId();
            assertFailed(observer, payoutId, failure.getTranUuid(), FAILURE_UTC);
            var originalHistory = history(observer, payoutId);
            addAccount("A-" + credit, customer);
            when(payoutClock.instant()).thenReturn(RECEPTION);
            assertThat(service.requestCheckIn(customer).outcome()).isEqualTo(EXISTING);
            assertNoTransfer(observer);
            onHistoryFlushed(entry -> {
                if (entry.getAttemptNo() == 2 && "PROCESSING".equals(entry.getTranStatus())) {
                    assertThat(jdbc.queryForObject("SELECT @@session.transaction_isolation", String.class))
                            .isEqualTo("READ-COMMITTED");
                    assertThat(master(jdbc, payoutId)).containsEntry("payout_status", "PROCESSING");
                    assertThat(master(observer, payoutId)).containsEntry("payout_status", "FAILED");
                    assertThat(history(observer, payoutId)).isEqualTo(originalHistory);
                }
            });

            // When. KST 다음 업무일에 지급 ID와 이전 UUID를 명시해 재선점한다.
            when(payoutClock.instant()).thenReturn(FAILURE_TIME);
            var result = service.requestRetry(customer, payoutId, failure.getTranUuid());

            // Then. 같은 지급 ID의 후속 시도만 이체되고 이전 업무일과 경제적 입력을 유지한다.
            assertThat(result.outcome()).isEqualTo(COMPLETED);
            assertThat(result.payoutId()).isEqualTo(payoutId);
            assertThat(result.attemptNo()).isEqualTo(2);
            assertThat(result.tranUuid()).isNotEqualTo(failure.getTranUuid());
            assertThat(result.payoutAmount()).isEqualTo(100L);
            assertThat(master(observer, payoutId)).containsEntry("payout_period_key", "2026-11-24")
                    .containsEntry("business_date", "2026-11-24").containsEntry("debit_account_no", debit)
                    .containsEntry("credit_account_no", credit).containsEntry("created_at", "2026-11-24 14:55:00.000000")
                    .containsEntry("started_at", FAILURE_UTC).containsEntry("updated_at", FAILURE_UTC);
            assertThat(history(observer, payoutId)).hasSize(4).startsWith(originalHistory.getFirst(), originalHistory.getLast());
            assertAttempt(payoutId, result.tranUuid(), 2, "PROCESSING", "COMPLETED");
            assertThat(entryTypes(observer, failure.getTranUuid())).isEmpty();
            assertPaid(result);
            assertThat(balance(observer, "A-" + credit)).isZero();
            assertThat(observer.queryForObject("SELECT COUNT(*) FROM events_payouts WHERE customer_no = ?",
                    Integer.class, customer)).isEqualTo(1);
            assertThrows(IllegalStateException.class, () -> service.requestRetry(customer, payoutId, result.tranUuid()));
            verify(transfers, times(2)).transfer(any());
            verify(payoutRandom, times(1)).nextLong(500L);
        }

        /**
         * <p><strong>목적</strong> 상태·요청자·UUID·이력·자격·지급 흔적 중 하나라도 부적격하면 재선점하지 않는다.</p>
         * <p><strong>검증 배경</strong> 각각의 결함은 고객 요청 또는 이전 지급이 검증되지 않았다는 독립 증거다.</p>
         * <p><strong>사전 조건</strong> FAILED 지급에서 한 조건씩 바꾼 DB 테스트 fixture를 사용한다.</p>
         * <p><strong>기대 결과</strong> 기존 마스터, HISTORY, 계좌원장과 잔액이 그대로다.</p>
         * <p><strong>정합성 위험</strong> 완료·부분 이체·타인 지급을 재선점하면 중복 지급 또는 권한 위반이 발생한다.</p>
         */
        @ParameterizedTest
        @ValueSource(strings = {"COMPLETED", "PROCESSING", "REVIEW_REQUIRED", "CUSTOMER", "UUID", "HISTORY_STATUS",
                "HISTORY_ATTEMPT", "DEBIT", "CREDIT", "INACTIVE_CUSTOMER", "INACTIVE_PRODUCT", "PAUSED_EVENT",
                "CREDIT_ACCOUNT", "EVENT_ACCOUNT"})
        void rejectsIneligibleRetryWithoutChangingAnyLedger(String defect) {
            retainInjectedEvidence = switch (defect) {
                case "COMPLETED", "PROCESSING", "REVIEW_REQUIRED", "HISTORY_STATUS", "HISTORY_ATTEMPT",
                     "EVENT_ACCOUNT" -> true;
                default -> false;
            };
            // Given. 출력 전 원장 스냅샷을 비교할 수 있도록 결함을 한 가지씩 주입한다.
            var claim = failedClaim();
            long payoutId = claim.payoutId();
            String requester = customer;
            UUID failedUuid = claim.tranUuid();
            switch (defect) {
                case "COMPLETED", "PROCESSING", "REVIEW_REQUIRED" -> jdbc.update(
                        "UPDATE events_payouts SET payout_status = ? WHERE payout_id = ?", defect, payoutId);
                case "CUSTOMER" -> requester = funder;
                case "UUID" -> failedUuid = UUID.randomUUID();
                case "HISTORY_STATUS" -> jdbc.update("""
                        UPDATE events_payouts_history SET tran_status = 'PROCESSING' WHERE payout_id = ? AND tran_seq = 2
                        """, payoutId);
                case "HISTORY_ATTEMPT" -> jdbc.update("""
                        UPDATE events_payouts_history SET attempt_no = 2 WHERE payout_id = ? AND tran_seq = 2
                        """, payoutId);
                case "DEBIT" -> insertEntry(claim, debit, funder, "DEBIT", -100);
                case "CREDIT" -> insertEntry(claim, credit, customer, "CREDIT", 100);
                case "INACTIVE_CUSTOMER" -> jdbc.update(
                        "UPDATE customers SET status = 'SUSPENDED' WHERE customer_no = ?", customer);
                case "INACTIVE_PRODUCT" -> jdbc.update(
                        "UPDATE event_products SET product_status = 'INACTIVE' WHERE event_product_id = ?", productId);
                case "PAUSED_EVENT" -> jdbc.update(
                        "UPDATE event_main SET event_status = 'PAUSED' WHERE event_id = ?", eventId);
                case "CREDIT_ACCOUNT" -> jdbc.update(
                        "UPDATE accounts SET status = 'INACTIVE', version = version + 1 WHERE account_no = ?", credit);
                case "EVENT_ACCOUNT" -> jdbc.update(
                        "UPDATE event_main SET event_account = ? WHERE event_id = ?", credit, eventId);
                default -> throw new AssertionError(defect);
            }
            var before = master(observer, payoutId);
            var beforeHistory = history(observer, payoutId);
            var beforeEntries = entryTypes(observer, claim.tranUuid());
            String requestedBy = requester;
            UUID expectedUuid = failedUuid;

            // When. 잘못된 요청 또는 잘못된 이전 지급을 명시적 재거래 진입점에 전달한다.
            var expectedError = switch (defect) {
                case "CUSTOMER", "INACTIVE_CUSTOMER", "INACTIVE_PRODUCT", "PAUSED_EVENT", "CREDIT_ACCOUNT", "EVENT_ACCOUNT"
                        -> IllegalArgumentException.class;
                default -> IllegalStateException.class;
            };
            assertThrows(expectedError, () -> service.requestRetry(requestedBy, payoutId, expectedUuid));

            // Then. 신규 UUID 없이 모든 사전 원장을 보존하고 TX2를 부르지 않는다.
            assertThat(master(observer, payoutId)).isEqualTo(before);
            assertThat(history(observer, payoutId)).isEqualTo(beforeHistory);
            assertThat(entryTypes(observer, claim.tranUuid())).isEqualTo(beforeEntries);
            assertThat(balance(observer, debit)).isEqualTo(10000);
            assertThat(balance(observer, credit)).isEqualTo(500);
            verify(transfers, never()).transfer(any());
        }

        /**
         * <p><strong>목적</strong> 재거래 접수의 KST 마감 및 자정 경계를 확인한다.</p>
         * <p><strong>검증 배경</strong> 접수 시각은 새 거래의 허용 여부에만 영향을 준다.</p>
         * <p><strong>사전 조건</strong> 하나의 FAILED 지급에 마감 직전·정각 및 자정을 서버 시각으로 제공한다.</p>
         * <p><strong>기대 결과</strong> 허용 구간만 지급하며 자정 이후에도 기존 KST 거래일을 유지한다.</p>
         * <p><strong>정합성 위험</strong> UTC를 접수 업무일로 사용하면 마감 또는 거래일 원장이 바뀔 수 있다.</p>
         */
        @ParameterizedTest
        @CsvSource({"14:55:59.999999Z,true", "14:56:00Z,false", "14:59:59.999999Z,false", "15:00:00Z,true"})
        void enforcesKstRetryWindowWithoutMovingBusinessDate(String time, boolean allowed) {
            // Given. 동일 FAILED 지급을 확보하고 서버 접수 시각을 변경한다.
            var claim = failedClaim();
            when(payoutClock.instant()).thenReturn(Instant.parse("2026-11-24T" + time));

            // When. 실제 KST 경계값으로 재거래를 접수한다.
            if (allowed) {
                var retry = service.requestRetry(customer, claim.payoutId(), claim.tranUuid());
                assertThat(retry.tranDate()).isEqualTo(claim.tranDate());
                assertPaid(retry);
            } else {
                assertThrows(IllegalArgumentException.class,
                        () -> service.requestRetry(customer, claim.payoutId(), claim.tranUuid()));
                assertAttempt(claim.payoutId(), claim.tranUuid(), 1, "PROCESSING", "FAILED");
                assertNoTransfer(observer);
            }

            // Then. 접수가 허용된 호출만 금융 이체에 도달한다.
            verify(transfers, times(allowed ? 1 : 0)).transfer(any());
        }

        /**
         * <p><strong>목적</strong> 재선점의 SQL 실행 이후 본문 오류가 나면 FAILED 마스터와 이전 이력을 보존한다.</p>
         * <p><strong>검증 배경</strong> SQL flush를 COMMIT으로 오인하면 유효한 선점 없이 재거래 TX2를 시작할 수 있다.</p>
         * <p><strong>사전 조건</strong> 재선점 PROCESSING 마스터와 이력을 실제 flush한 후 테스트 예외를 던진다.</p>
         * <p><strong>기대 결과</strong> SQL은 전체 롤백되고 원래 오류가 전파되며 TX2 호출은 0회다.</p>
         * <p><strong>정합성 위험</strong> 새 UUID만 남거나 최초 재거래 이력이 홀로 커밋될 수 있다.</p>
         */
        @Test
        void rollsBackRetryClaimWhenSqlWasFlushedButBodyFails() {
            // Given. 실제 FAILED 원장에 재선점 직후 장애를 주입한다.
            var claim = failedClaim();
            var before = master(observer, claim.payoutId());
            var cause = new DataAccessResourceFailureException("retry claim body failure");
            onHistoryFlushed(entry -> {
                assertThat(master(jdbc, claim.payoutId())).containsEntry("payout_status", "PROCESSING");
                assertThat(history(jdbc, claim.payoutId())).hasSize(3);
                throw cause;
            });

            // When. 재거래 선점 호출을 실패시킨다.
            var error = assertThrows(RuntimeException.class,
                    () -> service.requestRetry(customer, claim.payoutId(), claim.tranUuid()));

            // Then. 독립 DB에는 FAILED와 이전 이력 두 행만 보인다.
            assertThat(error).isSameAs(cause);
            assertThat(master(observer, claim.payoutId())).isEqualTo(before);
            assertThat(history(observer, claim.payoutId())).hasSize(2);
            assertNoTransfer(observer);
            verify(transfers, never()).transfer(any());
        }

        /**
         * <p><strong>목적</strong> 재선점 커밋 단계의 장애를 조회 전용으로 처리한다.</p>
         * <p><strong>검증 배경</strong> 같은 오류라도 서버 커밋 전후에 기존 UUID 또는 새 UUID가 남을 수 있다.</p>
         * <p><strong>사전 조건</strong> 독립 MySQL 커밋 전후 Spring 콜백에서 각각 예외를 유도한다.</p>
         * <p><strong>기대 결과</strong> 기존 커밋 확인이면 EXISTING, 증거가 없으면 OUTCOME_PENDING이며 TX2는 0회다.</p>
         * <p><strong>정합성 위험</strong> 선점 확인을 새 금융 실행 허가로 취급하면 지급이 중복된다.</p>
         */
        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void retryClaimCommitUncertaintyNeverEntersTx2(boolean committed) {
            // Given. 재선점 PROCESSING flush 뒤 커밋 경로를 가로챈다.
            var claim = failedClaim();
            onHistoryFlushed(entry -> failCommitCallback(committed));

            // When. 서버 커밋 전 또는 뒤의 응답 오류가 발생한다.
            var retry = service.requestRetry(customer, claim.payoutId(), claim.tranUuid());

            // Then. 어느 경우든 서비스 내부 재실행 없이 독립 연결에서 실제 상태를 확인한다.
            assertThat(retry.outcome()).isEqualTo(committed ? EXISTING : PayoutClaimResult.Outcome.OUTCOME_PENDING);
            assertThat(retry.attemptNo()).isEqualTo(2);
            if (committed) {
                assertAttempt(claim.payoutId(), retry.tranUuid(), 2, "PROCESSING");
                assertThrows(IllegalStateException.class,
                        () -> service.requestRetry(customer, claim.payoutId(), claim.tranUuid()));
            } else {
                assertThat(master(observer, claim.payoutId())).containsEntry("uuid", claim.tranUuid().toString())
                        .containsEntry("payout_status", "FAILED");
                assertThat(history(observer, claim.payoutId())).hasSize(2);
            }
            assertNoTransfer(observer);
            verify(transfers, never()).transfer(any());
        }

        /**
         * <p><strong>목적</strong> 재거래 TX2의 전체 롤백이 확인되면 해당 시도만 FAILED가 되는지 확인한다.</p>
         * <p><strong>검증 배경</strong> 이전 UUID 오류가 새 시도의 실패 이력을 대신하거나 같은 시도가 자동 재실행되면 안 된다.</p>
         * <p><strong>사전 조건</strong> 첫 FAILED 지급을 재선점하고 재거래 TX2 완료 SQL까지 flush한 뒤 오류를 주입한다.</p>
         * <p><strong>기대 결과</strong> attempt 2의 FAILED를 별도 커밋하며, 명시적인 다음 요청이 attempt 3을 선점한다.</p>
         * <p><strong>정합성 위험</strong> 시도번호 중복, 삭제된 과거 이력 또는 부분 잔액 변경이 생길 수 있다.</p>
         */
        @Test
        void retryTx2RollbackRecordsItsFailureAndNextExplicitRequestUsesAttemptThree() {
            // Given. 완료 직전 예외로 재거래 TX2의 모든 변경을 되돌린다.
            var claim = failedClaim();
            onHistoryFlushed(entry -> {
                if (entry.getAttemptNo() == 2 && "COMPLETED".equals(entry.getTranStatus())) {
                    throw new IllegalStateException("retry TX2 failure");
                }
            });

            // When. 같은 업무 마스터의 두 번째 시도를 실행한다.
            var error = assertThrows(PayoutExecutionException.class,
                    () -> service.requestRetry(customer, claim.payoutId(), claim.tranUuid()));
            assertThat(error.getOutcome()).isEqualTo(ROLLED_BACK);
            assertThat(error.getAttemptNo()).isEqualTo(2);
            assertThat(error.getFailureRecordOutcome()).isEqualTo(RECORDED);
            assertAttempt(claim.payoutId(), claim.tranUuid(), 1, "PROCESSING", "FAILED");
            assertAttempt(claim.payoutId(), error.getTranUuid(), 2, "PROCESSING", "FAILED");
            assertNoTransfer(observer);
            verify(transfers).transfer(any());

            // Then. 새 고객 요청만 attempt 3을 시작하고 두 실패 시도는 금융 원장을 남기지 않는다.
            var third = service.requestRetry(customer, claim.payoutId(), error.getTranUuid());
            assertThat(third.attemptNo()).isEqualTo(3);
            assertAttempt(claim.payoutId(), third.tranUuid(), 3, "PROCESSING", "COMPLETED");
            assertThat(entryTypes(observer, claim.tranUuid())).isEmpty();
            assertThat(entryTypes(observer, error.getTranUuid())).isEmpty();
            assertPaid(third);
            verify(transfers, times(2)).transfer(any());
        }

        /**
         * <p><strong>목적</strong> 현재 UUID가 같아도 요청의 시도번호 또는 HISTORY 시도번호가 섞이면 TX2·TX3를 거부한다.</p>
         * <p><strong>검증 배경</strong> UUID와 시도번호가 모두 선점 결과를 식별해야 오래된 오류가 현재 건을 변경하지 못한다.</p>
         * <p><strong>사전 조건</strong> 실제 attempt 2를 커밋한 후 전달 시도번호 또는 같은 UUID의 추가 행을 훼손한다.</p>
         * <p><strong>기대 결과</strong> 두 종료 경로에서 새 이력이나 계좌원장 없이 기존 PROCESSING을 보존한다.</p>
         * <p><strong>정합성 위험</strong> 시도번호 오류가 상태 전이를 허용하면 이체와 이력의 감사 관계가 깨진다.</p>
         */
        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void tx2AndTx3RejectMismatchedRetryAttemptNo(boolean mixedHistory) {
            // Given. 새 UUID에 실제 재거래 시작을 기록하고 이력 또는 전달 계약을 바꾼다.
            var old = failedClaim();
            var retry = retryClaims.claim(customer, old.payoutId(), old.tranUuid(), FAILURE_TIME, new PayoutClaimWrite());
            if (mixedHistory) {
                retainInjectedEvidence = true;
                appendHistory(retry.payoutId(), 2, 1, "PROCESSING", "2026-11-24");
            }
            var claim = mixedHistory ? retry : new PayoutClaimResult(retry.outcome(), retry.payoutId(), retry.tranUuid(),
                    retry.payoutStatus(), retry.tranDate(), retry.payoutAmount(), 3);
            var before = master(observer, claim.payoutId());
            var beforeHistory = history(observer, claim.payoutId());

            // When. 오염된 시도를 완료 경로와 실패 경로에 전달한다.
            assertThrows(IllegalStateException.class, () -> execute(claim));
            assertThat(record(rollbackEvidence(claim))).isEqualTo(REJECTED);

            // Then. 현재 UUID와 상태를 보존하고 금융 이체는 시작하지 않는다.
            assertThat(master(observer, claim.payoutId())).isEqualTo(before);
            assertThat(history(observer, claim.payoutId())).isEqualTo(beforeHistory);
            assertNoTransfer(observer);
            verify(transfers, never()).transfer(any());
        }

        /**
         * <p><strong>목적</strong> 재거래 TX2 또는 TX3 커밋 후 응답 오류가 자동 재실행으로 이어지지 않게 한다.</p>
         * <p><strong>검증 배경</strong> 원장 커밋과 호출자의 오류 관측은 동시에 성립할 수 있다.</p>
         * <p><strong>사전 조건</strong> TX2 완료 이력 또는 TX3 실패 이력 저장 후 afterCommit 오류를 주입한다.</p>
         * <p><strong>기대 결과</strong> 결과를 UNKNOWN으로 구분하며 재거래 TX2를 한 번 실행한다.</p>
         * <p><strong>정합성 위험</strong> 성공 원장을 FAILED로 덮거나 미확정 실패에 자동으로 다음 UUID를 부여할 수 있다.</p>
         */
        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void uncertainRetryTx2OrTx3CommitDoesNotStartAnotherAttempt(boolean failTx2Body) {
            // Given. 시험의 COMMIT 오류 위치를 선택한다.
            var claim = failedClaim();
            onHistoryFlushed(entry -> {
                if ("COMPLETED".equals(entry.getTranStatus())) {
                    if (failTx2Body) {
                        throw new IllegalStateException("retry TX2 failure");
                    }
                    failCommitCallback(true);
                } else if ("FAILED".equals(entry.getTranStatus())) {
                    failCommitCallback(true);
                }
            });

            // When. 재거래 응답에 커밋 단계 오류를 반환한다.
            var error = assertThrows(PayoutExecutionException.class,
                    () -> service.requestRetry(customer, claim.payoutId(), claim.tranUuid()));

            // Then. 기존 UUID 재요청은 거부되며 각 물리 트랜잭션 원장은 관측한 상태대로 남는다.
            assertThat(error.getAttemptNo()).isEqualTo(2);
            if (failTx2Body) {
                assertThat(error.getOutcome()).isEqualTo(ROLLED_BACK);
                assertThat(error.getFailureRecordOutcome()).isEqualTo(OUTCOME_UNKNOWN);
                assertAttempt(claim.payoutId(), error.getTranUuid(), 2, "PROCESSING", "FAILED");
                assertNoTransfer(observer);
            } else {
                assertThat(error.getOutcome()).isEqualTo(PayoutExecutionException.Outcome.OUTCOME_UNKNOWN);
                assertThat(error.getFailureRecordOutcome()).isEqualTo(PayoutExecutionException.FailureRecordOutcome.NOT_ATTEMPTED);
                assertAttempt(claim.payoutId(), error.getTranUuid(), 2, "PROCESSING", "COMPLETED");
                assertThat(entryTypes(observer, error.getTranUuid())).containsExactlyInAnyOrder("DEBIT", "CREDIT");
                assertThat(balance(observer, debit)).isEqualTo(9900);
                assertThat(balance(observer, credit)).isEqualTo(600);
            }
            assertThrows(IllegalStateException.class,
                    () -> service.requestRetry(customer, claim.payoutId(), claim.tranUuid()));
            verify(transfers).transfer(any());
            assertThat(history(observer, claim.payoutId())).hasSize(4);
        }

        /**
         * <p><strong>목적</strong> 첫 재선점 도중 동일 고객 요청 또는 오래된 TX2가 실제 마스터 잠금을 기다리는지 확인한다.</p>
         * <p><strong>검증 배경</strong> 같은 FAILED를 본 두 요청이 서로 다른 UUID와 중복 시도번호를 만들면 안 된다.</p>
         * <p><strong>사전 조건</strong> 재선점 flush 후 첫 호출을 대기시키고 경쟁 SQL이 MySQL에 도달하도록 실행한다.</p>
         * <p><strong>기대 결과</strong> 경쟁 호출은 해제 뒤 현재 UUID를 확인하고 거부되며 선점은 한 건이다.</p>
         * <p><strong>정합성 위험</strong> 잠금 밖에서 검증하면 시도번호 중복 및 과거 지급 재실행이 발생할 수 있다.</p>
         */
        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void retryClaimSerializesWithDuplicateCustomerRequestOrStaleTx2(boolean staleTx2) throws Exception {
            // Given. 최초 재선점이 SQL을 완료한 뒤 커밋 전까지 마스터 행을 잠그게 한다.
            var claim = failedClaim();
            var flushed = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            holdAfterFlush("PROCESSING", flushed, release);
            PayoutClaimResult winner;

            // When. 두 번째 요청의 실제 InnoDB 행 잠금 대기를 확인한 후 먼저 잡은 쪽을 해제한다.
            try (var workers = Executors.newFixedThreadPool(2)) {
                var first = workers.submit(() -> service.requestRetry(customer, claim.payoutId(), claim.tranUuid()));
                try {
                    await(flushed);
                    assertMasterLocked(claim.payoutId());
                    var second = workers.submit(() -> assertThrows(IllegalStateException.class, () -> {
                        if (staleTx2) {
                            execute(claim);
                        } else {
                            service.requestRetry(customer, claim.payoutId(), claim.tranUuid());
                        }
                    }));
                    awaitMasterLockWait(claim.payoutId());
                    assertThat(second.isDone()).isFalse();
                    release.countDown();
                    winner = first.get(15, TimeUnit.SECONDS);
                    second.get(15, TimeUnit.SECONDS);
                } finally {
                    release.countDown();
                }
            }

            // Then. 기존 UUID 외에 한 UUID만 생기며 계좌에 실제로 한 번 반영한다.
            assertThat(winner.attemptNo()).isEqualTo(2);
            assertAttempt(claim.payoutId(), winner.tranUuid(), 2, "PROCESSING", "COMPLETED");
            assertThat(history(observer, claim.payoutId())).hasSize(4);
            assertPaid(winner);
            verify(transfers).transfer(any());
        }

        /**
         * <p><strong>목적</strong> 재거래 TX2와 TX3가 같은 마스터를 잠그고 현재 시도에만 종료 상태를 기록한다.</p>
         * <p><strong>검증 배경</strong> 지급 마스터를 재사용하므로 이전 시도의 지연된 TX3와 현재 종료 경로를 구분해야 한다.</p>
         * <p><strong>사전 조건</strong> attempt 2를 독립 커밋하고 TX2 또는 TX3를 실제 SQL flush 뒤 대기시킨다.</p>
         * <p><strong>기대 결과</strong> 다른 요청이 실제 DB에서 대기하며 선행 트랜잭션의 상태만 남는다.</p>
         * <p><strong>정합성 위험</strong> 새 UUID를 오래된 오류가 종료하거나 완료 거래에 FAILED가 기록될 수 있다.</p>
         */
        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void retryTx2AndTx3SerializeAndLateOldTx3CannotChangeNewAttempt(boolean tx2First) throws Exception {
            // Given. 첫 실패 UUID와 새 선점 UUID의 TX3 증거를 구분한다.
            var old = failedClaim();
            var claim = retryClaims.claim(customer, old.payoutId(), old.tranUuid(), FAILURE_TIME, new PayoutClaimWrite());
            assertThat(record(rollbackEvidence(old))).isEqualTo(REJECTED);
            when(payoutClock.instant()).thenReturn(FAILURE_TIME.plusSeconds(1));
            var rollback = rollbackEvidence(claim);
            var flushed = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            holdAfterFlush(tx2First ? "COMPLETED" : "FAILED", flushed, release);

            // When. 경쟁 요청이 같은 PK 잠금을 얻기 위해 기다릴 때까지 선행 트랜잭션을 유지한다.
            try (var workers = Executors.newFixedThreadPool(2)) {
                var first = workers.submit(() -> {
                    if (tx2First) {
                        assertThat(execute(claim).outcome()).isEqualTo(COMPLETED);
                    } else {
                        assertThat(record(rollback)).isEqualTo(RECORDED);
                    }
                });
                try {
                    await(flushed);
                    var second = workers.submit(() -> {
                        if (tx2First) {
                            assertThat(record(rollback)).isEqualTo(REJECTED);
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

            // Then. 기존 이력과 현재 시도의 단일 결과만 남고 완료된 경우에만 정확히 한 번 지급한다.
            assertAttempt(old.payoutId(), old.tranUuid(), 1, "PROCESSING", "FAILED");
            assertAttempt(old.payoutId(), claim.tranUuid(), 2, "PROCESSING", tx2First ? "COMPLETED" : "FAILED");
            if (tx2First) {
                assertPaid(claim);
            } else {
                assertNoTransfer(observer);
            }
            verify(transfers, times(tx2First ? 1 : 0)).transfer(any());
        }

        /**
         * <p><strong>목적</strong> 재거래 TX2에서 실제 MySQL 1213·1205가 발생해도 재이체하지 않는다.</p>
         * <p><strong>검증 배경</strong> 재선점과 TX2가 서로 다른 물리 트랜잭션이어도 롤백 및 실패 확정 기준은 같다.</p>
         * <p><strong>사전 조건</strong> 보조 계좌를 독립 트랜잭션에서 잠그고 완료 SQL 이후 잠금 대기 또는 교차 잠금을 만든다.</p>
         * <p><strong>기대 결과</strong> 해당 오류 코드로 현재 시도만 FAILED가 되고 부분 이체가 남지 않는다.</p>
         * <p><strong>정합성 위험</strong> 문장만 롤백한 상태로 실패를 기록하거나 같은 UUID로 이체를 자동 반복할 수 있다.</p>
         */
        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void retryTx2DoesNotAutomaticallyRepeatAfterMysqlDeadlockOrLockTimeout(boolean deadlock) throws Exception {
            // Given. 상대 트랜잭션은 보조 계좌를 잠근다. 데드락에서는 더 많은 변경 행으로 희생자를 고정한다.
            var claim = failedClaim();
            String guard = debit + "-G";
            addAccount(guard, funder);
            if (deadlock) {
                for (int index = 0; index < 20; index++) {
                    addAccount(guard + "-" + index, funder);
                }
            }
            var locked = new CountDownLatch(1);
            var tx2Flushed = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            onHistoryFlushed(entry -> {
                if ("COMPLETED".equals(entry.getTranStatus())) {
                    tx2Flushed.countDown();
                    var timeout = jdbc.queryForObject("SELECT @@session.innodb_lock_wait_timeout", Integer.class);
                    jdbc.execute("SET SESSION innodb_lock_wait_timeout = 2");
                    try {
                        lockAccount(guard);
                    } finally {
                        jdbc.execute("SET SESSION innodb_lock_wait_timeout = " + timeout);
                    }
                }
            });

            // When. 완료 SQL 뒤 잠금 충돌을 발생시킨다.
            try (var worker = Executors.newSingleThreadExecutor()) {
                var competitor = worker.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    if (deadlock) {
                        jdbc.update("UPDATE accounts SET balance = balance + 1, version = version + 1 WHERE account_no LIKE ?", guard + "-%");
                    }
                    lockAccount(guard);
                    locked.countDown();
                    if (deadlock) {
                        await(tx2Flushed);
                        lockAccount(debit);
                    } else {
                        await(release);
                    }
                }));
                try {
                    await(locked);
                    var error = assertThrows(PayoutExecutionException.class,
                            () -> service.requestRetry(customer, claim.payoutId(), claim.tranUuid()));

                    // Then. 오류에 대응하는 FAILED만 커밋되고 완료·금융 원장과 잔액은 원복된다.
                    assertThat(error.getOutcome()).isEqualTo(ROLLED_BACK);
                    assertThat(error.getReason()).isEqualTo(deadlock ? PayoutExecutionException.Reason.DEADLOCK
                            : PayoutExecutionException.Reason.LOCK_TIMEOUT);
                    assertThat(error.getFailureRecordOutcome()).isEqualTo(RECORDED);
                    assertAttempt(claim.payoutId(), error.getTranUuid(), 2, "PROCESSING", "FAILED");
                    assertThat(history(observer, claim.payoutId()).getLast()).containsEntry("error_code",
                            deadlock ? "MYSQL_1213" : "MYSQL_1205");
                    assertNoTransfer(observer);
                    verify(transfers).transfer(any());
                } finally {
                    tx2Flushed.countDown();
                    release.countDown();
                }
                competitor.get(15, TimeUnit.SECONDS);
            }
        }
    }

    PayoutClaimResult failedClaim() {
        var claim = claimOnly();
        assertThat(record(rollbackEvidence(claim))).isEqualTo(RECORDED);
        return claim;
    }

    void assertAttempt(long payoutId, UUID uuid, int attemptNo, String... statuses) {
        var attemptRows = history(observer, payoutId).stream()
                .filter(row -> uuid.toString().equals(row.get("uuid"))).toList();
        assertThat(attemptRows).extracting(row -> row.get("tran_status")).containsExactly((Object[]) statuses);
        for (int index = 0; index < attemptRows.size(); index++) {
            assertThat(attemptRows.get(index)).containsEntry("attempt_no", (long) attemptNo)
                    .containsEntry("tran_seq", (long) index + 1);
        }
    }

    private void assertPaid(PayoutClaimResult claim) {
        assertThat(master(observer, claim.payoutId())).containsEntry("payout_status", "COMPLETED");
        assertThat(entryTypes(observer, claim.tranUuid())).containsExactlyInAnyOrder("DEBIT", "CREDIT");
        assertThat(observer.queryForList("SELECT CAST(tran_date AS CHAR) FROM account_entries WHERE tran_uuid = UUID_TO_BIN(?)",
                String.class, claim.tranUuid().toString())).containsExactly(claim.tranDate().toString(), claim.tranDate().toString());
        assertThat(balance(observer, debit)).isEqualTo(9900);
        assertThat(balance(observer, credit)).isEqualTo(600);
    }

    private void failCommitCallback(boolean afterCommit) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                if (!afterCommit) {
                    throw new DataAccessResourceFailureException("injected beforeCommit failure");
                }
            }

            @Override
            public void afterCommit() {
                if (afterCommit) {
                    throw new DataAccessResourceFailureException("injected afterCommit failure");
                }
            }
        });
    }

    private void addAccount(String account, String owner) {
        jdbc.update("""
                INSERT INTO accounts (
                    account_no, customer_no, account_open_date, account_type, status, balance,
                    created_datetime, updated_datetime
                ) VALUES (?, ?, '2026-10-01', 'DEPOSIT', 'ACTIVE', 0, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, account, owner);
        fixtures.accountInserted(account);
    }

    private void lockAccount(String account) {
        jdbc.queryForObject("SELECT account_no FROM accounts WHERE account_no = ? FOR UPDATE", String.class, account);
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
        return claims.claim(new PayoutClaimAttempt(customer, productId, RECEPTION));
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
                        .containsEntry("customer_no", customer).containsEntry("event_product_id", productId)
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
                FROM events_payouts_history WHERE payout_id = ? ORDER BY attempt_no, tran_seq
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
        fixtures.accountInserted(accountNo);
    }

    private void appendHistory(long payoutId, int sequence, int attempt, String status, String period) {
        appendHistory(payoutId, sequence, attempt, status, period, null);
    }

    private void appendHistory(long payoutId, int sequence, int attempt, String status, String period, UUID uuid) {
        jdbc.update("""
                INSERT INTO events_payouts_history (
                    payout_id, tran_date, attempt_no, tran_uuid, tran_seq, tran_status,
                    customer_no, event_product_id, payout_period_key,
                    processed_by_type, processed_by_id, created_datetime, updated_datetime
                )
                SELECT payout_id, tran_date, ?, COALESCE(UUID_TO_BIN(?), tran_uuid), ?, ?, customer_no, event_product_id, ?,
                       'SYSTEM', 'TEST', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
                FROM events_payouts WHERE payout_id = ?
                """, attempt, uuid == null ? null : uuid.toString(), sequence, status, period, payoutId);
    }

    private void insertEntry(PayoutClaimResult claim, String account, String owner, String type, long amount) {
        fixtures.insertSyntheticEntry(claim.payoutId(), account, claim.tranDate(), 1, type, amount, owner, claim.tranUuid());
    }
}
