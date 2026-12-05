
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

    /** JPA가 수신 거래내역을 복원할 때 사용한다. */
    protected AccountEntry() {
    }

    /** 한쪽 계좌의 입출금 내역을 만든다. 같은 이체의 두 내역이 UUID를 공유하고 각 계좌에서 별도로 채번된다. */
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

    /** 한쪽 계좌 거래내역을 식별하는 원장 행 ID다. */
    public Long getEntryId() {
        return entryId;
    }

    /** 이 입출금 내역이 반영된 계좌의 번호다. */
    public String getAccountNo() {
        return accountNo;
    }

    /** 계좌별 순번과 기간 조회의 기준이 되는 거래 업무일이다. */
    public LocalDate getTranDate() {
        return tranDate;
    }

    /** 같은 계좌와 업무일 내에서 이 거래를 구분하는 순번이다. */
    public Integer getTranSeq() {
        return tranSeq;
    }

    /** 같은 UUID 안에서 출금과 입금 내역을 구분하는 유형이다. */
    public String getTranType() {
        return tranType;
    }

    /** 출금은 음수, 입금은 양수로 기록한 잔액 변동액이다. */
    public Long getTranAmount() {
        return tranAmount;
    }

    /** 이 내역에 기록된 계좌 소유 고객 번호다. */
    public String getCustomerNo() {
        return customerNo;
    }

    /** 이체의 출금과 입금 내역을 연결하고 대사에 사용하는 식별자다. */
    public UUID getTranUuid() {
        return tranUuid;
    }

    /** 업무일과 별도로 저장한 거래내역 생성 시각이다. */
    public LocalDateTime getCreatedDatetime() {
        return createdDatetime;
    }

    /** 거래내역에 저장된 수정 시각이다. 생성 시각과 같은 값으로 초기화한다. */
    public LocalDateTime getUpdatedDatetime() {
        return updatedDatetime;
    }
}
