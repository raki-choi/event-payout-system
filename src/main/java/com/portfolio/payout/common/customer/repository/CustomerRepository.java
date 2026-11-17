package com.portfolio.payout.common.customer.repository;

import com.portfolio.payout.common.customer.domain.Customer;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CustomerRepository
        extends JpaRepository<Customer, String> {
}
