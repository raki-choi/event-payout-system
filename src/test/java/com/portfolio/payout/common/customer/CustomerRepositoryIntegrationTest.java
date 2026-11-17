
package com.portfolio.payout.common.customer;

import com.portfolio.payout.common.customer.domain.Customer;
import com.portfolio.payout.common.customer.repository.CustomerRepository;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Transactional
class CustomerRepositoryIntegrationTest {

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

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
