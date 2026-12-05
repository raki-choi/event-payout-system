package com.portfolio.payout.event.domain;

import jakarta.persistence.*;
import java.time.LocalDateTime;
import java.util.Objects;

@Entity
@Table(name = "event_products")
public class EventProduct {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "event_product_id")
    private Long eventProductId;

    @Column(name = "event_id", nullable = false)
    private Long eventId;

    @Column(name = "product_code", nullable = false, length = 30)
    private String productCode;

    @Column(name = "product_name", nullable = false, length = 100)
    private String productName;

    @Column(name = "product_status", nullable = false, length = 20)
    private String productStatus;

    @Column(name = "payout_cycle", nullable = false, length = 20)
    private String payoutCycle;

    @Column(name = "payout_max_amount", nullable = false)
    private Long payoutMaxAmount;

    @Column(name = "created_datetime", nullable = false, updatable = false)
    private LocalDateTime createdDatetime;

    @Column(name = "updated_datetime", nullable = false)
    private LocalDateTime updatedDatetime;

    /** JPA가 지급 상품 원장 행을 복원할 때 사용한다. */
    protected EventProduct() {
    }

    /** 양의 지급 상한과 필수 속성을 갖춘 이벤트 상품을 등록할 수 있게 구성한다. */
    public EventProduct(
            Long eventId,
            String productCode,
            String productName,
            String productStatus,
            String payoutCycle,
            long payoutMaxAmount,
            LocalDateTime now
    ) {
        if (payoutMaxAmount <= 0) {
            throw new IllegalArgumentException(
                    "지급 상한금액은 0보다 커야 합니다."
            );
        }

        this.eventId = Objects.requireNonNull(eventId);
        this.productCode = Objects.requireNonNull(productCode);
        this.productName = Objects.requireNonNull(productName);
        this.productStatus = Objects.requireNonNull(productStatus);
        this.payoutCycle = Objects.requireNonNull(payoutCycle);
        this.payoutMaxAmount = payoutMaxAmount;
        this.createdDatetime = Objects.requireNonNull(now);
        this.updatedDatetime = now;
    }

    /** 상품 원장의 기본 키이자 지급 업무키의 구성 요소다. */
    public Long getEventProductId() {
        return eventProductId;
    }

    /** 상품이 속한 이벤트의 식별자다. */
    public Long getEventId() {
        return eventId;
    }

    /** 한 이벤트 안에서 상품을 구분하는 업무 코드다. */
    public String getProductCode() {
        return productCode;
    }

    /** 지급 상품을 표시할 때 사용하는 이름이다. */
    public String getProductName() {
        return productName;
    }

    /** 상품을 현재 지급에 사용할 수 있는지 판단하는 상태다. */
    public String getProductStatus() {
        return productStatus;
    }

    /** 같은 고객의 지급이 중복으로 간주되는 기간 단위를 정한다. */
    public String getPayoutCycle() {
        return payoutCycle;
    }

    /** 신규 지급 금액을 추첨할 때 적용하는 상한이다. */
    public Long getPayoutMaxAmount() {
        return payoutMaxAmount;
    }
}