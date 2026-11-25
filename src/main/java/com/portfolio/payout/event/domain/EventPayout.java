package com.portfolio.payout.event.domain;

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
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "events_payouts")
public class EventPayout {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "payout_id", nullable = false)
    private Long payoutId;

    @Column(name = "event_id", nullable = false, updatable = false)
    private Long eventId;

    @Column(name = "event_product_id", nullable = false, updatable = false)
    private Long eventProductId;

    @Column(name = "customer_no", nullable = false, length = 20, updatable = false)
    private String customerNo;

    @Column(name = "payout_period_key", nullable = false, length = 10, updatable = false)
    private String payoutPeriodKey;

    @Column(name = "debit_account_no", nullable = false, length = 30, updatable = false)
    private String debitAccountNo;

    @Column(name = "credit_account_no", nullable = false, length = 30, updatable = false)
    private String creditAccountNo;

    @JdbcTypeCode(SqlTypes.BINARY)
    @Column(name = "tran_uuid", nullable = false, columnDefinition = "BINARY(16)")
    private UUID tranUuid;

    @Column(name = "tran_date", nullable = false, updatable = false)
    private LocalDate tranDate;

    @Column(name = "payout_amount", nullable = false, updatable = false)
    private Long payoutAmount;

    @Column(name = "payout_status", nullable = false, length = 20)
    private String payoutStatus;

    @Column(name = "processing_started_datetime", nullable = false)
    private LocalDateTime processingStartedDatetime;

    @Column(name = "completed_datetime")
    private LocalDateTime completedDatetime;

    @Column(name = "created_datetime", nullable = false, updatable = false)
    private LocalDateTime createdDatetime;

    @Column(name = "updated_datetime", nullable = false)
    private LocalDateTime updatedDatetime;

    protected EventPayout() {
        // JPA 기본 생성자
    }

    /** 최초 TX1에서 업무키에 대한 마스터를 생성한다. */
    public EventPayout(
            Long eventId,
            Long eventProductId,
            String customerNo,
            String payoutPeriodKey,
            String debitAccountNo,
            String creditAccountNo,
            UUID tranUuid,
            LocalDate tranDate,
            long payoutAmount,
            LocalDateTime now
    ) {
        if (payoutAmount <= 0) {
            throw new IllegalArgumentException("지급금액은 0보다 커야 합니다.");
        }

        this.eventId = Objects.requireNonNull(eventId, "eventId 필수");
        this.eventProductId = Objects.requireNonNull(eventProductId, "eventProductId 필수");
        this.customerNo = requireText(customerNo, "customerNo");
        this.payoutPeriodKey = requireText(payoutPeriodKey, "payoutPeriodKey");
        this.debitAccountNo = requireText(debitAccountNo, "debitAccountNo");
        this.creditAccountNo = requireText(creditAccountNo, "creditAccountNo");
        if (this.debitAccountNo.equals(this.creditAccountNo)) {
            throw new IllegalArgumentException("출금계좌와 입금계좌는 달라야 합니다.");
        }
        this.tranUuid = Objects.requireNonNull(tranUuid, "tranUuid 필수");
        this.tranDate = Objects.requireNonNull(tranDate, "tranDate 필수");
        this.payoutAmount = payoutAmount;
        this.payoutStatus = "PROCESSING";
        this.processingStartedDatetime = Objects.requireNonNull(now, "now 필수");
        this.createdDatetime = now;
        this.updatedDatetime = now;
    }

    private static String requireText(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " 필수");
        }
        return value;
    }

    public void requireProcessingAttempt(UUID expectedUuid) {
        if (!"PROCESSING".equals(payoutStatus) || !tranUuid.equals(expectedUuid)) {
            throw new IllegalStateException("현재 처리 중인 지급 시도와 일치하지 않습니다.");
        }
    }

    public void complete(UUID expectedUuid, LocalDateTime completedAt) {
        requireProcessingAttempt(expectedUuid);
        this.completedDatetime = Objects.requireNonNull(completedAt, "완료일시 필수");
        this.updatedDatetime = completedAt;
        this.payoutStatus = "COMPLETED";
    }

    public void fail(UUID expectedUuid, LocalDateTime failedAt) {
        requireProcessingAttempt(expectedUuid);
        if (completedDatetime != null) {
            throw new IllegalStateException("완료일시가 있는 지급은 실패로 확정할 수 없습니다.");
        }
        this.updatedDatetime = Objects.requireNonNull(failedAt, "실패확정일시 필수");
        this.payoutStatus = "FAILED";
    }

    public void requireReview(UUID expectedUuid, LocalDateTime reviewedAt) {
        requireProcessingAttempt(expectedUuid);
        this.updatedDatetime = Objects.requireNonNull(reviewedAt, "검토격리일시 필수");
        this.payoutStatus = "REVIEW_REQUIRED";
    }

    public void startRetry(UUID failedUuid, UUID newUuid, LocalDateTime startedAt) {
        if (!"FAILED".equals(payoutStatus) || completedDatetime != null || !tranUuid.equals(failedUuid)
                || tranUuid.equals(newUuid)) {
            throw new IllegalStateException("재거래 가능한 실패 시도와 일치하지 않습니다.");
        }
        Objects.requireNonNull(newUuid, "새 시도 UUID 필수");
        Objects.requireNonNull(startedAt, "새 시도 시작일시 필수");
        this.tranUuid = newUuid;
        this.processingStartedDatetime = startedAt;
        this.updatedDatetime = startedAt;
        this.payoutStatus = "PROCESSING";
    }

    public Long getPayoutId() { return payoutId; }
    public Long getEventId() { return eventId; }
    public Long getEventProductId() { return eventProductId; }
    public String getCustomerNo() { return customerNo; }
    public String getPayoutPeriodKey() { return payoutPeriodKey; }
    public String getDebitAccountNo() { return debitAccountNo; }
    public String getCreditAccountNo() { return creditAccountNo; }
    public UUID getTranUuid() { return tranUuid; }
    public LocalDate getTranDate() { return tranDate; }
    public Long getPayoutAmount() { return payoutAmount; }
    public String getPayoutStatus() { return payoutStatus; }
    public LocalDateTime getProcessingStartedDatetime() { return processingStartedDatetime; }
    public LocalDateTime getCompletedDatetime() { return completedDatetime; }
    public LocalDateTime getCreatedDatetime() { return createdDatetime; }
    public LocalDateTime getUpdatedDatetime() { return updatedDatetime; }
}
