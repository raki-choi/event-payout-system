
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

    /** JPA가 계좌 원장 행을 복원할 때 사용한다. */
    protected Account() {
    }

    /** 잠금 순서와 거래내역 채번 범위를 정하는 계좌 원장의 기본 키다. */
    public String getAccountNo() {
        return accountNo;
    }

    /** 지급 수취계좌의 소유권을 확인하는 고객 번호다. */
    public String getCustomerNo() {
        return customerNo;
    }

    /** 현재 계좌 잔액이다. 거래에서는 잠금으로 보호된 계좌의 값을 사용한다. */
    public Long getBalance() {
        return balance;
    }

    /** 입출금 허용 여부를 판단하는 계좌 원장의 상태 코드다. */
    public String getStatus() {
        return status;
    }

    /** 활성 계좌만 잔액을 변경할 수 있도록 거래 전에 확인한다. */
    public void validateActive() {

        if (!"ACTIVE".equals(this.status)) {
            throw new IllegalStateException(
                    "거래 불가능한 계좌 상태: " + this.status
            );
        }
    }

    /** 잔액 변경에는 양의 금액만 사용한다. 출금의 음수 부호는 별도 거래내역에 적용한다. */
    private void validatePositiveAmount(long amount) {

        if (amount <= 0) {
            throw new IllegalArgumentException(
                    "거래금액은 0보다 커야 합니다."
            );
        }
    }

    /** 이미 잔액이 음수인 계좌의 입출금을 차단해 원장 이상이 이어지는 일을 막는다. */
    private void validateBalance() {

        if (this.balance < 0) {
            throw new IllegalStateException(
                    "마이너스 잔액 계좌는 거래할 수 없습니다."
            );
        }
    }


    /** 잔액 범위 안에서만 출금하고, 성공한 경우 잔액과 수정 시각을 함께 갱신한다. */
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

    /** 합산 결과가 정수 범위를 넘으면 갱신을 중단해 잘못된 잔액이 기록되는 일을 막는다. */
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
