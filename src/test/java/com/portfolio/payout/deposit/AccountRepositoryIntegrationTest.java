
package com.portfolio.payout.deposit;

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

@SpringBootTest
@Transactional
class AccountRepositoryIntegrationTest {

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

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
