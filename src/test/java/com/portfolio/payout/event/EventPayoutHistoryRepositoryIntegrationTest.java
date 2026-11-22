package com.portfolio.payout.event;

import com.portfolio.payout.event.domain.EventPayout;
import com.portfolio.payout.event.domain.EventPayoutHistory;
import com.portfolio.payout.event.domain.EventProduct;
import com.portfolio.payout.event.repository.EventPayoutHistoryRepository;
import com.portfolio.payout.event.repository.EventPayoutRepository;
import com.portfolio.payout.event.repository.EventProductRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 실제 Docker MySQL 8.4 및 Flyway V1~V7 적용 환경에서 실행하는 통합 테스트. */
@SpringBootTest
@Transactional
class EventPayoutHistoryRepositoryIntegrationTest {

    @Autowired private EventPayoutHistoryRepository historyRepository;
    @Autowired private EventPayoutRepository payoutRepository;
    @Autowired private EventProductRepository productRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String fundingCustomerNo;
    private String payoutCustomerNo;
    private String fundingAccountNo;
    private String payoutAccountNo;
    private EventPayout payout;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        fundingCustomerNo = "F" + suffix;
        payoutCustomerNo = "C" + suffix;
        fundingAccountNo = "FUND" + suffix;
        payoutAccountNo = "RECV" + suffix;

        insertCustomer(fundingCustomerNo);
        insertCustomer(payoutCustomerNo);
        insertAccount(fundingAccountNo, fundingCustomerNo);
        insertAccount(payoutAccountNo, payoutCustomerNo);
        Long eventId = insertEvent();

        Long productId = productRepository.saveAndFlush(new EventProduct(
                eventId, "ITEM01", "지급 상품", "ACTIVE", "ONCE", 100_000L,
                LocalDateTime.now(Clock.systemUTC())
        )).getEventProductId();

        payout = payoutRepository.saveAndFlush(new EventPayout(
                eventId, productId, payoutCustomerNo, "ONCE",
                fundingAccountNo, payoutAccountNo, UUID.randomUUID(),
                LocalDate.now(Clock.systemUTC()), 50_000L,
                LocalDateTime.now(Clock.systemUTC())
        ));
    }

    private void insertCustomer(String customerNo) {
        jdbcTemplate.update("""
                INSERT INTO customers (
                    customer_no, join_date, status, created_datetime, updated_datetime
                ) VALUES (?, CURRENT_DATE(), 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, customerNo);
    }

    private void insertAccount(String accountNo, String customerNo) {
        jdbcTemplate.update("""
                INSERT INTO accounts (
                    account_no, customer_no, account_open_date, account_type,
                    status, balance, created_datetime, updated_datetime
                ) VALUES (?, ?, CURRENT_DATE(), 'GENERAL', 'ACTIVE', 1000000,
                          UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, accountNo, customerNo);
    }

    private Long insertEvent() {
        KeyHolder holder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            var ps = connection.prepareStatement("""
                    INSERT INTO event_main (
                        event_dept_code, event_type, event_year, event_name, event_status,
                        event_start_datetime, event_end_datetime, event_account, event_amount,
                        created_datetime, updated_datetime
                    ) VALUES ('DEPT01', 'REWARD', 2026, '지급 이력 테스트', 'ACTIVE',
                              UTC_TIMESTAMP(6), DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 DAY),
                              ?, 5000000, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, fundingAccountNo);
            return ps;
        }, holder);
        return Objects.requireNonNull(holder.getKey()).longValue();
    }

    private EventPayoutHistory history(int attempt, int sequence, String status) {
        return EventPayoutHistory.fromPayout(
                payout, attempt, sequence, status, null, null,
                "CUSTOMER", payoutCustomerNo, LocalDateTime.now(Clock.systemUTC()));
    }

    /** DB 제약조건만 직접 테스트한다. 실제 TX2/TX3 상태 전이 정책을 의미하지 않는다. */
    private void insertRaw(
            long payoutId, int attemptNo, int tranSeq,
            String tranStatus, String processedByType
    ) {
        jdbcTemplate.update("""
                INSERT INTO events_payouts_history (
                    tran_date, payout_id, attempt_no, tran_uuid, tran_seq,
                    tran_status, error_code, error_message, customer_no,
                    event_product_id, payout_period_key,
                    processed_by_type, processed_by_id,
                    created_datetime, updated_datetime
                ) VALUES (
                    ?, ?, ?, UNHEX(REPLACE(UUID(), '-', '')), ?,
                    ?, NULL, NULL, ?, ?, 'ONCE',
                    ?, 'TEST', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
                )
                """, payout.getTranDate(), payoutId, attemptNo, tranSeq,
                tranStatus, payoutCustomerNo, payout.getEventProductId(), processedByType);
    }

    @Test
    void saveAndFindProcessingHistory() {
        EventPayoutHistory saved = historyRepository.saveAndFlush(history(1, 1, "PROCESSING"));

        EventPayoutHistory found = historyRepository.findById(saved.getPayoutHistoryId())
                .orElseThrow();
        assertEquals(payout.getPayoutId(), found.getPayoutId());
        assertEquals(payout.getTranUuid(), found.getTranUuid());
        assertEquals(payout.getCustomerNo(), found.getCustomerNo());
        assertEquals(payout.getEventProductId(), found.getEventProductId());
        assertEquals(payout.getPayoutPeriodKey(), found.getPayoutPeriodKey());
        assertEquals(1, found.getAttemptNo());
        assertEquals(1, found.getTranSeq());
        assertEquals("PROCESSING", found.getTranStatus());
        assertNull(found.getErrorCode());
        assertNull(found.getErrorMessage());
        assertEquals(found.getCreatedDatetime(), found.getUpdatedDatetime());
    }

    @Test
    void rejectDuplicateUuidAndTranSeqEvenIfStatusDiffers() {
        historyRepository.saveAndFlush(history(1, 1, "PROCESSING"));

        assertThrows(DataIntegrityViolationException.class,
                () -> historyRepository.saveAndFlush(history(1, 1, "COMPLETED")));
    }

    @Test
    void allowNewStatusSequenceForSameUuid() {
        historyRepository.saveAndFlush(history(1, 1, "PROCESSING"));
        historyRepository.saveAndFlush(history(1, 2, "COMPLETED"));

        List<EventPayoutHistory> histories = historyRepository
                .findByTranUuidOrderByTranSeqAsc(payout.getTranUuid());
        assertEquals(2, histories.size());
        assertEquals(List.of(1, 2), histories.stream().map(EventPayoutHistory::getTranSeq).toList());
        assertEquals("COMPLETED", historyRepository
                .findTopByTranUuidOrderByTranSeqDesc(payout.getTranUuid())
                .orElseThrow().getTranStatus());
    }

    @Test
    void findHistoriesByPayoutAndAttempt() {
        historyRepository.saveAndFlush(history(1, 1, "PROCESSING"));
        historyRepository.saveAndFlush(history(1, 2, "FAILED"));

        List<EventPayoutHistory> found = historyRepository
                .findByPayoutIdAndAttemptNoOrderByTranSeqAsc(payout.getPayoutId(), 1);
        assertEquals(2, found.size());
        assertEquals("FAILED", found.get(1).getTranStatus());

        List<EventPayoutHistory> byDate = historyRepository
                .findByTranDateAndTranStatus(payout.getTranDate(), "PROCESSING");
        assertTrue(byDate.stream().anyMatch(h ->
                h.getPayoutId().equals(payout.getPayoutId())));
    }

    @Test
    void allowTwoAttemptsUsingDifferentUuidsAndSameSequence() {
        // DDL 무결성만 검증. 실제 재시도는 Step 7에서 마스터 상태·UUID를 변경해야 한다.
        insertRaw(payout.getPayoutId(), 1, 1, "PROCESSING", "SYSTEM");
        insertRaw(payout.getPayoutId(), 2, 1, "PROCESSING", "CUSTOMER");

        List<EventPayoutHistory> all = historyRepository
                .findByPayoutIdOrderByPayoutHistoryIdAsc(payout.getPayoutId());
        assertEquals(2, all.size());
        assertNotEquals(all.get(0).getTranUuid(), all.get(1).getTranUuid());
        assertEquals(1, all.get(0).getTranSeq());
        assertEquals(1, all.get(1).getTranSeq());
        assertEquals(List.of(1, 2), all.stream()
                .map(EventPayoutHistory::getAttemptNo).toList());
    }

    @Test
    void rejectMissingPayoutForeignKey() {
        DataAccessException exception = assertThrows(DataAccessException.class,
                () -> insertRaw(0L, 1, 1, "PROCESSING", "SYSTEM"));
        assertMySqlErrorCode(exception, 1452);
    }

    @Test
    void rejectInvalidStatusByCheckConstraint() {
        DataAccessException exception = assertThrows(DataAccessException.class,
                () -> insertRaw(payout.getPayoutId(), 1, 1, "UNKNOWN", "SYSTEM"));
        assertMySqlErrorCode(exception, 3819);
    }

    @Test
    void rejectInvalidProcessorTypeByCheckConstraint() {
        DataAccessException exception = assertThrows(DataAccessException.class,
                () -> insertRaw(payout.getPayoutId(), 1, 1, "PROCESSING", "ROBOT"));
        assertMySqlErrorCode(exception, 3819);
    }

    @Test
    void rejectNonPositiveSequenceByCheckConstraint() {
        DataAccessException exception = assertThrows(DataAccessException.class,
                () -> insertRaw(payout.getPayoutId(), 1, 0, "PROCESSING", "SYSTEM"));
        assertMySqlErrorCode(exception, 3819);
    }

    @Test
    void rejectNonPositiveAttemptByCheckConstraint() {
        DataAccessException exception = assertThrows(DataAccessException.class,
                () -> insertRaw(payout.getPayoutId(), 0, 1, "PROCESSING", "SYSTEM"));
        assertMySqlErrorCode(exception, 3819);
    }

    @Test
    void checkIndexesMatchDesign() {
        assertEquals(List.of("tran_uuid", "tran_seq"), indexColumns(
                "uk_events_payouts_history_01"));
        assertEquals(List.of("tran_date", "tran_status"), indexColumns(
                "idx_events_payouts_history_01"));
        assertEquals(List.of("payout_id", "attempt_no"), indexColumns(
                "idx_events_payouts_history_02"));
    }

    private List<String> indexColumns(String indexName) {
        return jdbcTemplate.queryForList("""
                SELECT COLUMN_NAME
                FROM information_schema.statistics
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'events_payouts_history'
                  AND INDEX_NAME = ?
                ORDER BY SEQ_IN_INDEX
                """, String.class, indexName);
    }

    private void assertMySqlErrorCode(DataAccessException exception, int errorCode) {
        SQLException sql = assertInstanceOf(
                SQLException.class, exception.getMostSpecificCause());
        assertEquals(errorCode, sql.getErrorCode());
    }
}
