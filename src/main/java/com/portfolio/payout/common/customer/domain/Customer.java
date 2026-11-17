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

    protected Customer() {
    }

    public String getCustomerNo() {
        return customerNo;
    }

    public String getStatus() {
        return status;
    }
}
