
package com.portfolio.payout.deposit.repository;

import com.portfolio.payout.deposit.domain.Account;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.*;

public interface AccountRepository
        extends JpaRepository<Account, String> {

    List<Account> findByCustomerNo(String customerNo);

    @Query("select a.accountNo from Account a where a.accountNo = :accountNo")
    Optional<String> findStoredAccountNo(@Param("accountNo") String accountNo);

    /* @Lock(LockModeType.PESSIMISTIC_WRITE)
     * JPA가 제공하는 비관적 쓰기 잠금
     * 오라클 SELECT FOR UPDATE에 대응됨 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
    SELECT a
    FROM Account a
    WHERE a.accountNo = :accountNo
    """)
    Optional<Account> findByAccountNoForUpdate(
            @Param("accountNo") String accountNo
    );
}
