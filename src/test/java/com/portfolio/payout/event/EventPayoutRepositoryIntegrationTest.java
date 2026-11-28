package com.portfolio.payout.event;

import com.portfolio.payout.testsupport.IsolatedMysqlTest;
import com.portfolio.payout.event.domain.EventPayout;
import com.portfolio.payout.event.domain.EventProduct;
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
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MySQL 지급 마스터의 업무키·UUID 매핑, DB 무결성 제약, 트랜잭션 안의 비관적 조회를 검증한다. 실제 지급 실행은 다루지 않는다.
 */
@IsolatedMysqlTest
@SpringBootTest
@Transactional
class EventPayoutRepositoryIntegrationTest {

    @Autowired private EventPayoutRepository repository;
    @Autowired private EventProductRepository productRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String fundingCustomerNo;
    private String payoutCustomerNo;
    private String fundingAccountNo;
    private String payoutAccountNo;
    private Long eventId;
    private Long productId;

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
        eventId = insertEvent();

        productId = productRepository.saveAndFlush(new EventProduct(
                eventId, "ITEM01", "지급 상품", "ACTIVE", "ONCE", 100_000L,
                LocalDateTime.now(Clock.systemUTC())
        )).getEventProductId();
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
                    ) VALUES ('DEPT01', 'REWARD', 2026, '지급 테스트', 'ACTIVE',
                              UTC_TIMESTAMP(6), DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 DAY),
                              ?, 5000000, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, fundingAccountNo);
            return ps;
        }, holder);
        return Objects.requireNonNull(holder.getKey()).longValue();
    }

    private EventPayout newPayout(Long parentEventId, String customer, UUID uuid) {
        return newPayout(parentEventId, customer, payoutAccountNo, uuid);
    }

    private EventPayout newPayout(
            Long parentEventId, String customer, String creditAccountNo, UUID uuid) {
        return new EventPayout(
                parentEventId, productId, customer, "ONCE",
                fundingAccountNo, creditAccountNo, uuid,
                LocalDate.now(Clock.systemUTC()), 50_000L,
                LocalDateTime.now(Clock.systemUTC())
        );
    }

    /**
     * <p><strong>목적</strong> 고객·상품·기간 업무키로 저장한 PROCESSING 마스터를 조회하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 업무 중복 판정과 장애 확인에는 동일 마스터의 상태·UUID·금액을 읽어야 한다.</p>
     * <p><strong>사전 조건</strong> ONCE 업무키와 새 UUID로 마스터를 저장하고 테스트 트랜잭션에서 flush한다.</p>
     * <p><strong>기대 결과</strong> 같은 지급 ID·PROCESSING·50,000원·UUID, 비어 있는 완료 시각과 일치하는 DB UUID HEX를
     * 확인한다.</p>
     * <p><strong>정합성 위험</strong> 정상 선점 건을 다른 지급으로 오인하거나 재조회에서 누락할 수 있다.</p>
     */
    @Test
    void saveAndFindByBusinessKey() {
        UUID uuid = UUID.randomUUID();
        EventPayout saved = repository.saveAndFlush(newPayout(eventId, payoutCustomerNo, uuid));

        EventPayout found = repository
                .findByCustomerNoAndEventProductIdAndPayoutPeriodKey(
                        payoutCustomerNo, productId, "ONCE")
                .orElseThrow();

        assertEquals(saved.getPayoutId(), found.getPayoutId());
        assertEquals("PROCESSING", found.getPayoutStatus());
        assertEquals(50_000L, found.getPayoutAmount());
        assertEquals(uuid, found.getTranUuid());
        assertNull(found.getCompletedDatetime());

        // MySQL BINARY(16) <-> java.util.UUID 호환 확인
        String storedHex = jdbcTemplate.queryForObject(
                "SELECT HEX(tran_uuid) FROM events_payouts WHERE payout_id = ?",
                String.class, saved.getPayoutId());
        assertEquals(uuid.toString().replace("-", "").toUpperCase(Locale.ROOT), storedHex);
    }

    /**
     * <p><strong>목적</strong> MySQL이 시도 UUID와 별개로 업무키 중복을 차단하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 재요청마다 UUID가 달라도 고객·상품·기간별 마스터는 하나여야 한다.</p>
     * <p><strong>사전 조건</strong> 같은 업무키에 서로 다른 UUID를 넣어 두 마스터를 순서대로 flush한다.</p>
     * <p><strong>기대 결과</strong> 두 번째 저장에서 무결성 예외가 발생한다.</p>
     * <p><strong>정합성 위험</strong> 동일 기간 지급 후보가 두 개 생겨 이중 지급의 근거가 될 수 있다. 동시 선점 결과는 TX1 서비스 테스트
     * 범위다.</p>
     */
    @Test
    void rejectDuplicateBusinessKeyEvenWithDifferentUuid() {
        repository.saveAndFlush(newPayout(eventId, payoutCustomerNo, UUID.randomUUID()));

        assertThrows(DataIntegrityViolationException.class,
                () -> repository.saveAndFlush(
                        newPayout(eventId, payoutCustomerNo, UUID.randomUUID())));
    }

    /**
     * <p><strong>목적</strong> 업무키의 고객 차원 때문에 다른 고객의 정상 지급은 각각 등록 가능한지 확인한다.</p>
     * <p><strong>검증 배경</strong> 상품·기간만 유일하게 강제하면 한 고객의 선점이 다른 고객의 지급을 막을 수 있다.</p>
     * <p><strong>사전 조건</strong> 동일 상품·ONCE 기간에 서로 다른 고객과 수취계좌의 마스터를 저장한다.</p>
     * <p><strong>기대 결과</strong> 각 고객의 업무키 조회에서 해당 마스터가 존재한다.</p>
     * <p><strong>정합성 위험</strong> 정상 고객이 다른 고객의 지급과 충돌해 선점하지 못할 수 있다.</p>
     */
    @Test
    void allowDifferentCustomerForSameProductAndPeriod() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String otherCustomerNo = "C" + suffix;
        String otherCreditAccountNo = "RECV" + suffix;
        insertCustomer(otherCustomerNo);
        insertAccount(otherCreditAccountNo, otherCustomerNo);

        repository.saveAndFlush(newPayout(eventId, payoutCustomerNo, UUID.randomUUID()));
        repository.saveAndFlush(newPayout(
                eventId, otherCustomerNo, otherCreditAccountNo, UUID.randomUUID()));

        assertTrue(repository.findByCustomerNoAndEventProductIdAndPayoutPeriodKey(
                payoutCustomerNo, productId, "ONCE").isPresent());
        assertTrue(repository.findByCustomerNoAndEventProductIdAndPayoutPeriodKey(
                otherCustomerNo, productId, "ONCE").isPresent());
    }

    /**
     * <p><strong>목적</strong> 마스터의 이벤트와 상품 조합이 복합 외래 키로 검증되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 상품 ID와 이벤트 ID가 각각 존재해도 다른 이벤트의 상품을 지급에 사용하면 안 된다.</p>
     * <p><strong>사전 조건</strong> 별도 이벤트를 생성하고 기존 이벤트에 속한 상품과 조합해 마스터를 flush한다.</p>
     * <p><strong>기대 결과</strong> 잘못된 조합은 무결성 예외로 거절된다.</p>
     * <p><strong>정합성 위험</strong> 이벤트별 자격이나 지급 자금 출처가 혼재할 수 있다.</p>
     */
    @Test
    void rejectMismatchedEventAndProductCompositeForeignKey() {
        Long otherEventId = insertEvent();
        assertThrows(DataIntegrityViolationException.class,
                () -> repository.saveAndFlush(
                        newPayout(otherEventId, payoutCustomerNo, UUID.randomUUID())));
    }

    /**
     * <p><strong>목적</strong> 도메인 생성자를 통하지 않는 마스터 INSERT에도 DB 상태 제약이 적용되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 원장이 알 수 없는 상태를 저장하면 후속 상태 판단이 불가능해진다.</p>
     * <p><strong>사전 조건</strong> 유효한 고객·상품·계좌 조건에 payout_status UNKNOWN을 넣어 직접 SQL을 실행한다.</p>
     * <p><strong>기대 결과</strong> MySQL CHECK 오류 3819가 발생한다.</p>
     * <p><strong>정합성 위험</strong> 완료·실패·보류 판단에서 해석할 수 없는 행이 남을 수 있다.</p>
     */
    @Test
    void rejectInvalidPayoutStatusByDatabaseCheck() {
        DataAccessException error = assertThrows(DataAccessException.class,
                () -> jdbcTemplate.update("""
                        INSERT INTO events_payouts (
                            event_id, event_product_id, customer_no, payout_period_key,
                            debit_account_no, credit_account_no, tran_uuid, tran_date,
                            payout_amount, payout_status, processing_started_datetime,
                            created_datetime, updated_datetime
                        ) VALUES (?, ?, ?, 'ONCE', ?, ?, UNHEX(REPLACE(UUID(), '-', '')),
                                  CURRENT_DATE(), 50000, 'UNKNOWN', UTC_TIMESTAMP(6),
                                  UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                        """, eventId, productId, payoutCustomerNo,
                        fundingAccountNo, payoutAccountNo));

        SQLException sql = assertInstanceOf(
                SQLException.class, error.getMostSpecificCause());
        assertEquals(3819, sql.getErrorCode());
    }

    /**
     * <p><strong>목적</strong> 트랜잭션 안에서 지급 ID에 대한 비관적 잠금 조회가 실행되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 기존 지급의 상태 전이 전에 같은 마스터 행을 기준으로 처리할 수 있어야 한다.</p>
     * <p><strong>사전 조건</strong> 현재 테스트 트랜잭션에서 저장한 마스터 ID를 FOR UPDATE 메서드에 전달한다.</p>
     * <p><strong>기대 결과</strong> 대상 지급 행을 조회할 수 있다.</p>
     * <p><strong>정합성 위험</strong> 대상 행을 찾지 못하면 상태 검증과 이력 채번이 중단될 수 있다. 이 사례는 경쟁 트랜잭션을 구동하지 않는다.</p>
     */
    @Test
    void findByIdForUpdateInsideTransaction() {
        EventPayout saved = repository.saveAndFlush(
                newPayout(eventId, payoutCustomerNo, UUID.randomUUID()));
        assertTrue(repository.findByIdForUpdate(saved.getPayoutId()).isPresent());
    }
}
