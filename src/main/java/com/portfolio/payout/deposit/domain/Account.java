
package com.portfolio.payout.deposit.domain;

import jakarta.persistence.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;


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

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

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

    // 1. 계좌 상태 검증
    public void validateActive() {

        if (!"ACTIVE".equals(this.status)) {
            throw new IllegalStateException(
                    "거래 불가능한 계좌 상태: " + this.status
            );
        }
    }

    // 2. 거래금액 검증
    private void validatePositiveAmount(long amount) {

        if (amount <= 0) {
            throw new IllegalArgumentException(
                    "거래금액은 0보다 커야 합니다."
            );
        }
    }

    // 3. 현재 잔액 검증
    private void validateBalance() {

        if (this.balance < 0) {
            throw new IllegalStateException(
                    "마이너스 잔액 계좌는 거래할 수 없습니다."
            );
        }
    }


    // 출금 처리
    public void withdraw(
            long amount,
            LocalDateTime processedAt
    ) {
        validateActive();
        validatePositiveAmount(amount);
        validateBalance();

        Objects.requireNonNull(
                processedAt, "처리일시 필수"
        );

        // 출금 가능 잔액 검증
        if (this.balance < amount) {
            throw new IllegalStateException(
                    "출금 가능 잔액 부족"
            );
        }

        long newBalance = Math.subtractExact(
                this.balance,
                amount
        );

        this.balance = newBalance;
        this.updatedDatetime = processedAt;
    }

    // 입금 처리
    public void deposit(
            long amount,
            LocalDateTime processedAt
    ) {
        validateActive();
        validatePositiveAmount(amount);
        validateBalance();

        Objects.requireNonNull(
                processedAt, "처리일시 필수"
        );

        long newBalance = Math.addExact(
                this.balance,
                amount
        );

        this.balance = newBalance;
        this.updatedDatetime = processedAt;
    }

}
