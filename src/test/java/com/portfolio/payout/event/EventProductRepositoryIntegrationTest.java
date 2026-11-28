package com.portfolio.payout.event;

import com.portfolio.payout.testsupport.IsolatedMysqlTest;
import com.portfolio.payout.event.domain.EventProduct;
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
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 이벤트별 상품 식별, 지급 상한 매핑과 MySQL 제약을 검증한다. 상품 상한은 지급액 자체를 뜻하지 않는다.
 */
@IsolatedMysqlTest
@SpringBootTest
@Transactional
class EventProductRepositoryIntegrationTest {

    @Autowired
    private EventProductRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long eventId;
    private String accountNo;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString()
                .replace("-", "")
                .substring(0, 12);

        String customerNo = "CUS" + suffix;
        accountNo = "ACC" + suffix;

        jdbcTemplate.update("""
                INSERT INTO customers (
                    customer_no, join_date, status,
                    created_datetime, updated_datetime
                )
                VALUES (?, CURRENT_DATE(), 'ACTIVE',
                        UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, customerNo);

        jdbcTemplate.update("""
                INSERT INTO accounts (
                    account_no, customer_no, account_open_date,
                    account_type, status, balance,
                    created_datetime, updated_datetime
                )
                VALUES (?, ?, CURRENT_DATE(),
                        'GENERAL', 'ACTIVE', 100000,
                        UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, accountNo, customerNo);

        eventId = insertEvent();
    }

    private Long insertEvent() {
        KeyHolder keyHolder = new GeneratedKeyHolder();

        jdbcTemplate.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO event_main (
                        event_dept_code, event_type, event_year,
                        event_name, event_status,
                        event_start_datetime, event_end_datetime,
                        event_account, event_amount,
                        created_datetime, updated_datetime
                    )
                    VALUES (
                        'DEPT01', 'REWARD', 2026,
                        '테스트 이벤트', 'ACTIVE',
                        UTC_TIMESTAMP(6),
                        DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 1 DAY),
                        ?, 1000000,
                        UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
                    )
                    """, Statement.RETURN_GENERATED_KEYS);

            statement.setString(1, accountNo);
            return statement;
        }, keyHolder);

        return Objects.requireNonNull(keyHolder.getKey()).longValue();
    }

    private EventProduct product(Long parentEventId, String code) {
        return new EventProduct(
                parentEventId,
                code,
                "테스트 상품",
                "ACTIVE",
                "ONCE",
                50_000L,
                LocalDateTime.now(Clock.systemUTC())
        );
    }

    /**
     * <p><strong>목적</strong> 이벤트와 상품 코드로 상품을 조회할 때 지급 상한과 주기가 보존되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 상품별 한도와 기간 규칙이 어긋나면 선점 기준이 달라질 수 있다.</p>
     * <p><strong>사전 조건</strong> ONCE 주기와 상한 50,000원의 P001 상품을 저장하고 flush한다.</p>
     * <p><strong>기대 결과</strong> 조회 ID가 저장 ID와 같고 상한과 지급 주기가 일치한다.</p>
     * <p><strong>정합성 위험</strong> 상한을 잘못 읽거나 업무키가 잘못 구성될 수 있다.</p>
     */
    @Test
    void saveAndFindProduct() {
        EventProduct saved = repository.saveAndFlush(
                product(eventId, "P001")
        );

        EventProduct found = repository
                .findByEventIdAndProductCode(eventId, "P001")
                .orElseThrow();

        assertEquals(saved.getEventProductId(), found.getEventProductId());
        assertEquals(50_000L, found.getPayoutMaxAmount());
        assertEquals("ONCE", found.getPayoutCycle());
    }

    /**
     * <p><strong>목적</strong> 같은 이벤트에 동일 상품 코드가 중복 저장되지 않는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 이벤트·코드 조회로 하나의 상품을 결정할 수 있어야 한다.</p>
     * <p><strong>사전 조건</strong> 한 이벤트에 P001 상품을 두 번 flush한다.</p>
     * <p><strong>기대 결과</strong> 두 번째 등록은 무결성 예외로 거절된다.</p>
     * <p><strong>정합성 위험</strong> 같은 상품 코드로 서로 다른 지급 조건을 읽을 수 있다.</p>
     */
    @Test
    void rejectDuplicateProductCodeInSameEvent() {
        repository.saveAndFlush(product(eventId, "P001"));

        assertThrows(DataIntegrityViolationException.class, () ->
                repository.saveAndFlush(product(eventId, "P001"))
        );
    }

    /**
     * <p><strong>목적</strong> 이벤트가 다르면 같은 상품 코드를 별도로 조회할 수 있는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 상품 코드의 유일성 범위는 각 이벤트다.</p>
     * <p><strong>사전 조건</strong> 서로 다른 두 이벤트에 각각 P001을 저장한다.</p>
     * <p><strong>기대 결과</strong> 두 이벤트에서 자기 이벤트와 상품 코드로 상품을 조회할 수 있다.</p>
     * <p><strong>정합성 위험</strong> 한 이벤트가 다른 이벤트의 코드 때문에 등록을 거절당하거나 잘못된 상품이 선택될 수 있다.</p>
     */
    @Test
    void allowSameProductCodeInDifferentEvents() {
        Long otherEventId = insertEvent();

        repository.saveAndFlush(product(eventId, "P001"));
        repository.saveAndFlush(product(otherEventId, "P001"));

        assertTrue(repository
                .findByEventIdAndProductCode(eventId, "P001")
                .isPresent());

        assertTrue(repository
                .findByEventIdAndProductCode(otherEventId, "P001")
                .isPresent());
    }

    /**
     * <p><strong>목적</strong> 상한 0을 생성자와 DB CHECK가 각각 거절하는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 양수 지급액을 정하려면 상품의 상한도 양수여야 한다.</p>
     * <p><strong>사전 조건</strong> 상한 0을 받는 객체 생성과 상한 0의 직접 SQL INSERT를 각각 실행한다.</p>
     * <p><strong>기대 결과</strong> 생성자는 IllegalArgumentException을, DB는 MySQL 3819 및 SQLSTATE HY000을
     * 반환한다.</p>
     * <p><strong>정합성 위험</strong> 유효 지급액을 만들 수 없는 상품이 운영에 노출될 수 있다.</p>
     */
    @Test
    void rejectZeroPayoutMaxAmount() {
        assertThrows(IllegalArgumentException.class, () ->
                new EventProduct(
                        eventId, "P001", "테스트 상품",
                        "ACTIVE", "ONCE", 0L,
                        LocalDateTime.now(Clock.systemUTC())
                )
        );

        //테이블 제약조건으로 인한 테스트 오류
        //CHECK (payout_max_amount > 0)
//        assertThrows(DataIntegrityViolationException.class, () ->
//                jdbcTemplate.update("""
//                        INSERT INTO event_products (
//                            event_id, product_code, product_name,
//                            product_status, payout_cycle,
//                            payout_max_amount,
//                            created_datetime, updated_datetime
//                        )
//                        VALUES (?, 'ZERO', '상한액 오류 상품',
//                                'ACTIVE', 'ONCE', 0,
//                                UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
//                        """, eventId)
//        );

        DataAccessException exception = assertThrows(
                DataAccessException.class,
                () -> jdbcTemplate.update("""
                INSERT INTO event_products (
                    event_id, product_code, product_name,
                    product_status, payout_cycle,
                    payout_max_amount,
                    created_datetime, updated_datetime
                )
                VALUES (?, 'ZERO', '상한액 오류 상품',
                        'ACTIVE', 'ONCE', 0,
                        UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, eventId)
        );

        SQLException sqlException = assertInstanceOf(
                SQLException.class,
                exception.getMostSpecificCause()
        );

        assertEquals(3819, sqlException.getErrorCode());
        assertEquals("HY000", sqlException.getSQLState());
    }
}