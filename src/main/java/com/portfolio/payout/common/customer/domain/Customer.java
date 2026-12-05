package com.portfolio.payout.common.customer.domain;

import jakarta.persistence.*;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Entity
@Table(name = "customers")
public class Customer {
    @Id
    @Column(name = "customer_no", length = 20, nullable = false)
    private String customerNo;  //고객번호

    @Column(name = "join_date", nullable = false)
    private LocalDate joinDate; //가입일

    @Column(name = "status", length = 20, nullable = false)
    private String status;      //상태

    @Column(name = "created_datetime", nullable = false)
    private LocalDateTime createdDatetime;  //생성날짜

    @Column(name = "updated_datetime", nullable = false)
    private LocalDateTime updatedDatetime;  //수정날짜

    /** JPA가 고객 원장 행을 복원할 때 사용한다. */
    protected Customer() {
    }

    /** 계좌 소유권과 지급 업무키에 쓰는 고객 번호다. */
    public String getCustomerNo() {
        return customerNo;
    }

    /** 지급 자격을 판단할 때 사용하는 고객 원장의 상태 코드다. */
    public String getStatus() {
        return status;
    }
}
