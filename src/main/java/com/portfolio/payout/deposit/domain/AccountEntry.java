
package com.portfolio.payout.deposit.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "account_entries")
public class AccountEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "entry_id")
    private Long entryId;

    @Column(name = "account_no", nullable = false, length = 30)
    private String accountNo;

    @Column(name = "tran_date", nullable = false)
    private LocalDate tranDate;

    @Column(name = "tran_seq", nullable = false)
    private Integer tranSeq;

    @Column(name = "tran_type", nullable = false, length = 10)
    private String tranType;

    @Column(name = "tran_amount", nullable = false)
    private Long tranAmount;

    @Column(name = "customer_no", nullable = false, length = 20)
    private String customerNo;

    @JdbcTypeCode(SqlTypes.BINARY)
    @Column(
            name = "tran_uuid",
            nullable = false,
            columnDefinition = "BINARY(16)"
    )
    private UUID tranUuid;

    @Column(name = "created_datetime", nullable = false, updatable = false)
    private LocalDateTime createdDatetime;

    @Column(name = "updated_datetime", nullable = false)
    private LocalDateTime updatedDatetime;

    // ① JPA 전용 기본 생성자
    protected AccountEntry() {
    }

    //생성자
    public AccountEntry(
            String accountNo,
            LocalDate tranDate,
            Integer tranSeq,
            String tranType,
            Long tranAmount,
            String customerNo,
            UUID tranUuid,
            LocalDateTime now
    ) {
        this.accountNo = accountNo;
        this.tranDate = tranDate;
        this.tranSeq = tranSeq;
        this.tranType = tranType;
        this.tranAmount = tranAmount;
        this.customerNo = customerNo;
        this.tranUuid = tranUuid;
        this.createdDatetime = now;
        this.updatedDatetime = now;
    }

    //GET
    public Long getEntryId() {
        return entryId;
    }

    public String getAccountNo() {
        return accountNo;
    }

    public LocalDate getTranDate() {
        return tranDate;
    }

    public Integer getTranSeq() {
        return tranSeq;
    }

    public String getTranType() {
        return tranType;
    }

    public Long getTranAmount() {
        return tranAmount;
    }

    public String getCustomerNo() {
        return customerNo;
    }

    public UUID getTranUuid() {
        return tranUuid;
    }

    public LocalDateTime getCreatedDatetime() {
        return createdDatetime;
    }

    public LocalDateTime getUpdatedDatetime() {
        return updatedDatetime;
    }
}
