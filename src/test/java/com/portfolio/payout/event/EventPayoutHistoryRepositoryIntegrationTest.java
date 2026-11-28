package com.portfolio.payout.event;

import com.portfolio.payout.testsupport.IsolatedMysqlTest;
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

/**
 * MySQL 8.4의 Flyway V1~V7 환경에서 지급 이력의 매핑, 조회, 제약과 인덱스를 검사한다. 테스트 트랜잭션 안의 이력 읽기와 SQL 오류를
 * 관찰하며 지급 서비스의 상태 전이는 별도 범위다.
 */
@IsolatedMysqlTest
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

    /**
     * <p><strong>목적</strong> 최초 PROCESSING 이력이 지급 마스터의 스냅샷을 보존하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> UUID와 업무키가 정확해야 장애 시 해당 시도를 추적할 수 있다.</p>
     * <p><strong>사전 조건</strong> 지급 마스터를 준비하고 시도번호 1·순번 1의 이력을 저장하고 flush한다.</p>
     * <p><strong>기대 결과</strong> 재조회에서 마스터 ID·UUID·고객·상품·기간키·순번·상태가 일치하고 오류 필드는 비며 생성·수정 시각이 같다.</p>
     * <p><strong>정합성 위험</strong> 처리 이력을 다른 건에 귀속하거나 정상 선점을 실패로 오인할 수 있다.</p>
     */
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

    /**
     * <p><strong>목적</strong> UUID·순번 UNIQUE가 상태가 다른 두 번째 이력도 거부하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 동일 시도의 같은 순번에는 상충하는 금융 상태가 함께 존재할 수 없다.</p>
     * <p><strong>사전 조건</strong> 같은 UUID의 순번 1에 PROCESSING을 먼저 flush하고 순번 1의 COMPLETED를 추가한다.</p>
     * <p><strong>기대 결과</strong> 두 번째 저장에서 무결성 예외가 발생한다.</p>
     * <p><strong>정합성 위험</strong> 같은 순번이 서로 다른 상태를 나타내면 대사 시 최신 상태를 신뢰할 수 없다.</p>
     */
    @Test
    void rejectDuplicateUuidAndTranSeqEvenIfStatusDiffers() {
        historyRepository.saveAndFlush(history(1, 1, "PROCESSING"));

        assertThrows(DataIntegrityViolationException.class,
                () -> historyRepository.saveAndFlush(history(1, 1, "COMPLETED")));
    }

    /**
     * <p><strong>목적</strong> 한 UUID의 후속 상태가 별도 순번으로 조회되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 최초 상태를 보존하면서 마지막 이력을 확인할 수 있어야 한다.</p>
     * <p><strong>사전 조건</strong> 같은 시도 UUID에 PROCESSING 순번 1과 COMPLETED 순번 2를 저장한다.</p>
     * <p><strong>기대 결과</strong> 두 이력이 순번 1, 2로 조회되고 최댓값의 상태는 COMPLETED다.</p>
     * <p><strong>정합성 위험</strong> 후속 처리가 최초 기록에 가려질 수 있다. 실제 잔액 이체나 상태 전이 API는 호출하지 않는다.</p>
     */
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

    /**
     * <p><strong>목적</strong> 한 지급 시도의 이력과 날짜·상태 조회가 각각 필요한 행을 찾는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 실패 이력을 추적하려면 시도별 조회와 운영 상태 조회가 모두 필요하다.</p>
     * <p><strong>사전 조건</strong> 동일 마스터·시도번호에 PROCESSING 순번 1과 FAILED 순번 2를 저장한다.</p>
     * <p><strong>기대 결과</strong> 시도 조회는 두 건이고 두 번째는 FAILED다. 거래일·PROCESSING 조회에는 대상 지급 ID가 포함된다.</p>
     * <p><strong>정합성 위험</strong> 최초 상태나 실패 원인을 찾지 못해 후속 조치에 필요한 근거가 사라질 수 있다.</p>
     */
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

    /**
     * <p><strong>목적</strong> 서로 다른 시도가 각 UUID에서 순번 1을 사용할 수 있는지 DB 구조를 확인한다.</p>
     * <p><strong>검증 배경</strong> 시도번호는 마스터 단위이고 상태 순번은 UUID 단위이므로 두 기준을 혼동하면 안 된다.</p>
     * <p><strong>사전 조건</strong> 같은 마스터에 서로 다른 UUID의 시도 1과 2를 SQL로 각각 삽입한다.</p>
     * <p><strong>기대 결과</strong> 두 행의 UUID가 다르고 attempt_no는 1과 2이며 각 tran_seq는 1이다.</p>
     * <p><strong>정합성 위험</strong> UUID별 이력 시작을 금지하거나 다른 시도를 섞을 수 있다. 재거래 실행과 마스터 잠금은 검증 범위 밖이다.</p>
     */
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

    /**
     * <p><strong>목적</strong> 부모 지급 ID가 없는 이력 행의 SQL 삽입을 거부하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 이력이 가리키는 지급 마스터가 존재해야 감사·대사가 가능하다.</p>
     * <p><strong>사전 조건</strong> 존재하지 않는 지급 ID 0을 참조해 정상 형식의 최초 이력을 삽입한다.</p>
     * <p><strong>기대 결과</strong> MySQL FK 오류 1452가 발생한다.</p>
     * <p><strong>정합성 위험</strong> 부모 없는 이력은 실제 지급의 증거로 사용할 수 없다.</p>
     */
    @Test
    void rejectMissingPayoutForeignKey() {
        DataAccessException exception = assertThrows(DataAccessException.class,
                () -> insertRaw(0L, 1, 1, "PROCESSING", "SYSTEM"));
        assertMySqlErrorCode(exception, 1452);
    }

    /**
     * <p><strong>목적</strong> SQL로 UNKNOWN 이력을 작성해도 DB가 거부하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 도메인 생성자를 거치지 않는 쓰기에도 상태 제약이 필요하다.</p>
     * <p><strong>사전 조건</strong> 유효한 마스터와 번호를 사용하고 상태만 UNKNOWN으로 직접 INSERT한다.</p>
     * <p><strong>기대 결과</strong> MySQL CHECK 오류 3819를 관찰한다.</p>
     * <p><strong>정합성 위험</strong> 운영 도구가 해석하지 못하는 상태 이력이 저장될 수 있다.</p>
     */
    @Test
    void rejectInvalidStatusByCheckConstraint() {
        DataAccessException exception = assertThrows(DataAccessException.class,
                () -> insertRaw(payout.getPayoutId(), 1, 1, "UNKNOWN", "SYSTEM"));
        assertMySqlErrorCode(exception, 3819);
    }

    /**
     * <p><strong>목적</strong> 허용되지 않은 처리자 유형을 DB CHECK가 거부하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 장애 처리의 책임 주체를 정해진 유형으로 식별할 수 있어야 한다.</p>
     * <p><strong>사전 조건</strong> 유효한 마스터의 PROCESSING 이력에 ROBOT 유형을 넣어 SQL로 삽입한다.</p>
     * <p><strong>기대 결과</strong> MySQL CHECK 오류 3819가 발생한다.</p>
     * <p><strong>정합성 위험</strong> 등록되지 않은 유형이 감사 내역에 남아 수행 주체를 분류하기 어려울 수 있다.</p>
     */
    @Test
    void rejectInvalidProcessorTypeByCheckConstraint() {
        DataAccessException exception = assertThrows(DataAccessException.class,
                () -> insertRaw(payout.getPayoutId(), 1, 1, "PROCESSING", "ROBOT"));
        assertMySqlErrorCode(exception, 3819);
    }

    /**
     * <p><strong>목적</strong> 상태 순번 0이 DB에서 거절되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> UUID의 첫 상태는 순번 1부터 조회하므로 순번 0은 최초 기록 규칙을 깨뜨린다.</p>
     * <p><strong>사전 조건</strong> 시도번호 1과 유효한 상태에 tran_seq 0만 넣어 SQL로 삽입한다.</p>
     * <p><strong>기대 결과</strong> MySQL CHECK 오류 3819가 발생한다.</p>
     * <p><strong>정합성 위험</strong> 대사가 최초 이력을 찾지 못하거나 상태 정렬의 의미가 달라질 수 있다.</p>
     */
    @Test
    void rejectNonPositiveSequenceByCheckConstraint() {
        DataAccessException exception = assertThrows(DataAccessException.class,
                () -> insertRaw(payout.getPayoutId(), 1, 0, "PROCESSING", "SYSTEM"));
        assertMySqlErrorCode(exception, 3819);
    }

    /**
     * <p><strong>목적</strong> 지급 시도번호 0이 DB에서 거절되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 최초 시도와 이후 시도를 구분하려면 시도번호가 1 이상이어야 한다.</p>
     * <p><strong>사전 조건</strong> 상태 순번 1과 유효한 상태를 두고 attempt_no 0을 SQL로 삽입한다.</p>
     * <p><strong>기대 결과</strong> MySQL CHECK 오류 3819가 발생한다.</p>
     * <p><strong>정합성 위험</strong> 최초 시도와 재거래의 감사 기록이 일관되게 분류되지 않을 수 있다.</p>
     */
    @Test
    void rejectNonPositiveAttemptByCheckConstraint() {
        DataAccessException exception = assertThrows(DataAccessException.class,
                () -> insertRaw(payout.getPayoutId(), 0, 1, "PROCESSING", "SYSTEM"));
        assertMySqlErrorCode(exception, 3819);
    }

    /**
     * <p><strong>목적</strong> MySQL 메타데이터에서 이력 인덱스의 컬럼과 순서를 검증한다.</p>
     * <p><strong>검증 배경</strong> UUID 순번 보호와 날짜·상태 및 시도별 조회는 각 인덱스의 선두 컬럼에 의존한다.</p>
     * <p><strong>사전 조건</strong> Flyway 적용 DB의 information_schema에서 이름별 컬럼을 인덱스 내 순서로 읽는다.</p>
     * <p><strong>기대 결과</strong> UUID·순번, 거래일·상태, 마스터 ID·시도번호의 세 컬럼 조합이 지정 순서와 일치한다.</p>
     * <p><strong>정합성 위험</strong> 인덱스 변경을 놓치면 중복 보호 또는 운영 조회 경로에 문제가 생길 수 있다. 실행 계획은 단언하지 않는다.</p>
     */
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
