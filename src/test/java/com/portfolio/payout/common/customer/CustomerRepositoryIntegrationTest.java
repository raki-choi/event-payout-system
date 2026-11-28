
package com.portfolio.payout.common.customer;

import com.portfolio.payout.testsupport.IsolatedMysqlTest;
import com.portfolio.payout.common.customer.domain.Customer;
import com.portfolio.payout.common.customer.repository.CustomerRepository;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 테스트 트랜잭션에서 JDBC로 작성한 고객 원장을 JPA로 조회해 고객 식별자와 상태 매핑을 확인한다.
 */
@IsolatedMysqlTest
@SpringBootTest
@Transactional
class CustomerRepositoryIntegrationTest {

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * <p><strong>목적</strong> 고객번호 PK로 등록 고객과 상태를 읽는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 지급 자격 판단은 고객번호와 원장 상태의 정확한 매핑에 의존한다.</p>
     * <p><strong>사전 조건</strong> 무작위 고객번호의 ACTIVE 고객을 JDBC로 삽입한다.</p>
     * <p><strong>기대 결과</strong> JPA로 얻은 고객번호가 입력과 같고 상태는 ACTIVE다.</p>
     * <p><strong>정합성 위험</strong> 고객을 잘못 식별하거나 상태를 오인하면 지급 자격을 잘못 판단할 수 있다.</p>
     */
    @Test
    void findCustomerByCustomerNo() {

        // 1. 테스트용 고객번호 생성
        String customerNo = "TEST"
                + UUID.randomUUID()
                .toString()
                .replace("-", "")
                .substring(0, 12);

        // 2. 테스트 데이터 INSERT
        jdbcTemplate.update("""
            INSERT INTO customers (
                customer_no,
                join_date,
                status,
                created_datetime,
                updated_datetime
            )
            VALUES (
                ?,
                CURRENT_DATE(),
                'ACTIVE',
                UTC_TIMESTAMP(6),
                UTC_TIMESTAMP(6)
            )
            """, customerNo);

        // 3. JPA Repository를 이용한 조회
        Customer customer = customerRepository
                .findById(customerNo)
                .orElseThrow();

        // 4. 조회 결과 검증
        assertEquals(
                customerNo,
                customer.getCustomerNo()
        );

        assertEquals(
                "ACTIVE",
                customer.getStatus()
        );
    }
}
