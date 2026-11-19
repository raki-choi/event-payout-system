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

    protected EventProduct() {
    }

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

    public Long getEventProductId() {
        return eventProductId;
    }

    public Long getEventId() {
        return eventId;
    }

    public String getProductCode() {
        return productCode;
    }

    public String getProductName() {
        return productName;
    }

    public String getProductStatus() {
        return productStatus;
    }

    public String getPayoutCycle() {
        return payoutCycle;
    }

    public Long getPayoutMaxAmount() {
        return payoutMaxAmount;
    }
}