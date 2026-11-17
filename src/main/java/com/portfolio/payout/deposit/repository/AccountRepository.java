
package com.portfolio.payout.deposit.repository;

import com.portfolio.payout.deposit.domain.Account;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AccountRepository
        extends JpaRepository<Account, String> {

    List<Account> findByCustomerNo(String customerNo);
}
