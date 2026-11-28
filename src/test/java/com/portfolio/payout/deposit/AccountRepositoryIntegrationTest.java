
package com.portfolio.payout.deposit;

import com.portfolio.payout.testsupport.IsolatedMysqlTest;
import com.portfolio.payout.deposit.domain.Account;
import com.portfolio.payout.deposit.repository.AccountRepository;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * JDBC로 작성한 계좌를 PK와 고객번호로 조회해 소유 관계와 잔액 매핑을 확인한다. 테스트 트랜잭션에서 읽은 값으로 검증한다.
 */
@IsolatedMysqlTest
@SpringBootTest
@Transactional
class AccountRepositoryIntegrationTest {

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * <p><strong>목적</strong> 계좌 PK 조회와 고객별 계좌 조회가 동일한 계좌를 가리키는지 검증한다.</p>
     * <p><strong>검증 배경</strong> 지급 수취계좌 선정은 고객과 계좌의 연결을 정확하게 읽어야 한다.</p>
     * <p><strong>사전 조건</strong> 한 고객에게 ACTIVE 계좌 한 개를 잔액 100,000원으로 등록한다.</p>
     * <p><strong>기대 결과</strong> PK 조회의 계좌번호·고객번호·잔액이 일치하고 고객번호 조회는 해당 계좌 한 건을 반환한다.</p>
     * <p><strong>정합성 위험</strong> 고객 관계가 어긋나면 타인 계좌를 지급 후보로 선택하거나 잔액을 잘못 읽을 수 있다.</p>
     */
    @Test
    void findAccountByAccountNoAndCustomerNo() {

        String suffix = UUID.randomUUID()
                .toString()
                .replace("-", "")
                .substring(0, 12);

        String customerNo = "TEST" + suffix;
        String accountNo = "ACCT" + suffix;

        // 1. 고객정보 생성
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

        // 2. 계좌정보 생성
        jdbcTemplate.update("""
            INSERT INTO accounts (
                account_no,
                customer_no,
                account_open_date,
                account_type,
                status,
                balance,
                created_datetime,
                updated_datetime
            )
            VALUES (
                ?,
                ?,
                CURRENT_DATE(),
                'GENERAL',
                'ACTIVE',
                100000,
                UTC_TIMESTAMP(6),
                UTC_TIMESTAMP(6)
            )
            """, accountNo, customerNo);

        // 3. 계좌번호 PK 조회
        Account account = accountRepository
                .findById(accountNo)
                .orElseThrow();

        assertEquals(accountNo, account.getAccountNo());
        assertEquals(customerNo, account.getCustomerNo());
        assertEquals(100000L, account.getBalance());

        // 4. 고객번호 FK 조회
        List<Account> accounts =
                accountRepository.findByCustomerNo(customerNo);

        assertEquals(1, accounts.size());
        assertEquals(accountNo, accounts.get(0).getAccountNo());
    }
}
