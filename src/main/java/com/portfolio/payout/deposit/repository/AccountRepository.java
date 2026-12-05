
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

    /** 수취 후보를 선택할 때 고객 소유 계좌를 조회한다. 거래 가능 상태는 호출자가 확인한다. */
    List<Account> findByCustomerNo(String customerNo);

    /** 조회 조건과 일치한 실제 저장 계좌번호를 반환해 출금계좌 식별에 사용한다. */
    @Query("select a.accountNo from Account a where a.accountNo = :accountNo")
    Optional<String> findStoredAccountNo(@Param("accountNo") String accountNo);

    /** 잔액 변경과 계좌별 채번을 직렬화하도록 호출자의 트랜잭션에서 계좌에 비관적 쓰기 잠금을 건다. */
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
