
package com.portfolio.payout.event;

import com.portfolio.payout.testsupport.IsolatedMysqlTest;
import com.portfolio.payout.event.domain.EventMain;
import com.portfolio.payout.event.repository.EventMainRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 이벤트 마스터의 PK, 운영 조건, 지급계좌 조회 경로를 실제 MySQL 테스트 트랜잭션에서 확인한다.
 */
@IsolatedMysqlTest
@SpringBootTest
@Transactional
class EventMainRepositoryIntegrationTest {

    @Autowired
    private EventMainRepository eventMainRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long eventId;
    private String accountNo;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String customerNo = "TEST" + suffix;
        accountNo = "ACCT" + suffix;

        jdbcTemplate.update("""
            INSERT INTO customers (
                customer_no, join_date, status, created_datetime, updated_datetime
            ) VALUES (?, CURRENT_DATE(), 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
            """, customerNo);

        jdbcTemplate.update("""
            INSERT INTO accounts (
                account_no, customer_no, account_open_date, account_type,
                status, balance, created_datetime, updated_datetime
            ) VALUES (?, ?, CURRENT_DATE(), 'GENERAL', 'ACTIVE', 1000000,
                      UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
            """, accountNo, customerNo);

        jdbcTemplate.update("""
            INSERT INTO event_main (
                event_dept_code, event_type, event_year, event_name, event_status,
                event_start_datetime, event_end_datetime, event_account, event_amount,
                created_datetime, updated_datetime
            ) VALUES (
                'MKT001', 'REWARD', 2026, '이벤트 지급 테스트', 'ACTIVE',
                '2026-11-01 00:00:00', '2026-12-31 23:59:59', ?, 500000,
                UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
            )
            """, accountNo);

        eventId = jdbcTemplate.queryForObject(
                "SELECT event_id FROM event_main WHERE event_account = ?", Long.class, accountNo);
    }

    /**
     * <p><strong>목적</strong> 이벤트 PK 조회에서 운영에 필요한 필드가 올바르게 매핑되는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 지급 서비스는 이벤트 상태와 출금계좌를 이벤트 원장에서 읽는다.</p>
     * <p><strong>사전 조건</strong> 부서 MKT001, 유형 REWARD, 연도 2026인 ACTIVE 이벤트를 준비한다.</p>
     * <p><strong>기대 결과</strong> 조회 ID, 부서, 연도, 유형, 상태, 출금계좌, 예산 500,000원이 fixture와 일치한다.</p>
     * <p><strong>정합성 위험</strong> 다른 이벤트의 운영 상태나 지급계좌를 적용할 수 있다.</p>
     */
    @Test
    void findById() {
        EventMain event = eventMainRepository.findById(eventId).orElseThrow();

        assertEquals(eventId, event.getEventId());
        assertEquals("MKT001", event.getEventDeptCode());
        assertEquals(2026, event.getEventYear());
        assertEquals("REWARD", event.getEventType());
        assertEquals("ACTIVE", event.getEventStatus());
        assertEquals(accountNo, event.getEventAccount());
        assertEquals(500000L, event.getEventAmount());
    }

    /**
     * <p><strong>목적</strong> 이벤트 운영용 복합 조건으로 준비한 행을 찾을 수 있는지 확인한다.</p>
     * <p><strong>검증 배경</strong> 부서·유형·연도·상태로 대상을 조회하지 못하면 유효한 지급 이벤트가 목록에서 빠질 수 있다.</p>
     * <p><strong>사전 조건</strong> MKT001, REWARD, 2026, ACTIVE 조건에 맞는 이벤트가 있다.</p>
     * <p><strong>기대 결과</strong> 복합 조건 조회 결과에 준비한 이벤트 ID가 포함된다.</p>
     * <p><strong>정합성 위험</strong> 정상 이벤트가 누락되어 관리 대상에서 제외될 수 있다. 이 사례의 단언 범위는 일치 행의 포함 여부다.</p>
     */
    @Test
    void findByCompositeConditions() {
        List<EventMain> events = eventMainRepository
                .findByEventDeptCodeAndEventTypeAndEventYearAndEventStatus(
                        "MKT001", "REWARD", 2026, "ACTIVE");

        assertTrue(events.stream().anyMatch(event -> eventId.equals(event.getEventId())));
    }

    /**
     * <p><strong>목적</strong> 지정된 출금계좌로 이벤트를 역조회할 수 있는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 공통 지급계좌에 연결된 이벤트를 파악할 때 정확한 계좌 조건이 필요하다.</p>
     * <p><strong>사전 조건</strong> 준비한 이벤트가 고유한 테스트 출금계좌를 참조한다.</p>
     * <p><strong>기대 결과</strong> 출금계좌 조회가 대상 이벤트 한 건을 반환한다.</p>
     * <p><strong>정합성 위험</strong> 잘못 연결된 이벤트를 운영 점검 또는 대사 대상으로 삼을 수 있다.</p>
     */
    @Test
    void findByEventAccount() {
        List<EventMain> events = eventMainRepository.findByEventAccount(accountNo);

        assertEquals(1, events.size());
        assertEquals(eventId, events.get(0).getEventId());
    }

}
