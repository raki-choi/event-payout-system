
package com.portfolio.payout.deposit.domain;

import jakarta.persistence.*;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Entity
@Table(name = "accounts")
public class Account {

    @Id
    @Column(name = "account_no", length = 30, nullable = false)
    private String accountNo;

    @Column(name = "customer_no", length = 20, nullable = false)
    private String customerNo;

    @Column(name = "account_open_date", nullable = false)
    private LocalDate accountOpenDate;

    @Column(name = "account_type", length = 20, nullable = false)
    private String accountType;

    @Column(name = "status", length = 20, nullable = false)
    private String status;

    @Column(name = "balance", nullable = false)
    private Long balance;

    @Column(name = "created_datetime", nullable = false)
    private LocalDateTime createdDatetime;

    @Column(name = "updated_datetime", nullable = false)
    private LocalDateTime updatedDatetime;

    protected Account() {
        // JPA 기본 생성자
    }

    public String getAccountNo() {
        return accountNo;
    }

    public String getCustomerNo() {
        return customerNo;
    }

    public Long getBalance() {
        return balance;
    }

    public String getStatus() {
        return status;
    }
}
