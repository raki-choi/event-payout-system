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

    /** JPA가 지급 마스터 행을 복원할 때 사용한다. */
    protected EventPayout() {
    }

    /** 최초 TX1에 사용할 PROCESSING 마스터를 만든다. 재시도에서도 쓰는 업무키, 계좌, 업무일, 확정 금액을 정한다. */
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

    /** 지급 업무키와 계좌 식별자에 비거나 공백뿐인 값이 들어가는 것을 막는다. */
    private static String requireText(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " 필수");
        }
        return value;
    }

    /** 지연된 호출이 새 시도나 종료된 시도를 변경하지 않도록 현재 PROCESSING 상태와 UUID를 함께 확인한다. */
    public void requireProcessingAttempt(UUID expectedUuid) {
        if (!"PROCESSING".equals(payoutStatus) || !tranUuid.equals(expectedUuid)) {
            throw new IllegalStateException("현재 처리 중인 지급 시도와 일치하지 않습니다.");
        }
    }

    /** 이체와 같은 TX2에서 현재 시도를 완료 처리하고 완료 시각을 남긴다. */
    public void complete(UUID expectedUuid, LocalDateTime completedAt) {
        requireProcessingAttempt(expectedUuid);
        this.completedDatetime = Objects.requireNonNull(completedAt, "완료일시 필수");
        this.updatedDatetime = completedAt;
        this.payoutStatus = "COMPLETED";
    }

    /** 완료 시각이 없는 현재 시도를 FAILED로 전환한다. 호출자는 잠금 아래 미지급을 먼저 확인한다. */
    public void fail(UUID expectedUuid, LocalDateTime failedAt) {
        requireProcessingAttempt(expectedUuid);
        if (completedDatetime != null) {
            throw new IllegalStateException("완료일시가 있는 지급은 실패로 확정할 수 없습니다.");
        }
        this.updatedDatetime = Objects.requireNonNull(failedAt, "실패확정일시 필수");
        this.payoutStatus = "FAILED";
    }

    /** 현재 시도에 원장 확인이 필요한 경우 운영 검토 상태로 전환한다. */
    public void requireReview(UUID expectedUuid, LocalDateTime reviewedAt) {
        requireProcessingAttempt(expectedUuid);
        this.updatedDatetime = Objects.requireNonNull(reviewedAt, "검토격리일시 필수");
        this.payoutStatus = "REVIEW_REQUIRED";
    }

    /**
     * 현재 실패 UUID를 새 UUID로 교체하고 접수 시각을 갱신해 같은 마스터에서 재거래를 시작한다.
     * 호출자는 전환 전에 잠금 아래 이전 시도의 미지급을 확인한다.
     */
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

    /** 여러 지급 시도가 공유하고 이력에서 참조하는 마스터 식별자다. */
    public Long getPayoutId() { return payoutId; }
    /** 지급 자격과 출금계좌를 결정한 이벤트의 식별자다. */
    public Long getEventId() { return eventId; }
    /** 업무 멱등키에 포함되는 지급 상품 식별자다. */
    public Long getEventProductId() { return eventProductId; }
    /** 업무 멱등키와 지급 소유권 판단에 사용하는 고객 번호다. */
    public String getCustomerNo() { return customerNo; }
    /** 같은 고객·상품의 중복 지급을 막는 기간 단위이며 일일 지급에는 최초 KST 업무일을 사용한다. */
    public String getPayoutPeriodKey() { return payoutPeriodKey; }
    /** 최초 선점에서 확정한 출금계좌 번호다. */
    public String getDebitAccountNo() { return debitAccountNo; }
    /** 최초 선점에서 확정한 고객 수취계좌 번호다. */
    public String getCreditAccountNo() { return creditAccountNo; }
    /** 현재 시도의 지급 이력과 계좌 원장을 연결하는 UUID다. 재거래를 선점하면 새 값이 발급된다. */
    public UUID getTranUuid() { return tranUuid; }
    /** 최초 요청의 KST 업무일이다. 이후 재거래도 이 날짜로 원장을 기록한다. */
    public LocalDate getTranDate() { return tranDate; }
    /** 상품 상한 안에서 최초 선점 시 확정된 실제 지급 금액이다. */
    public Long getPayoutAmount() { return payoutAmount; }
    /** 현재 시도의 처리 상태다. 상태 변경 전에는 잠금 아래 이 값과 UUID를 다시 확인한다. */
    public String getPayoutStatus() { return payoutStatus; }
    /** 현재 시도의 UTC 시작 시각이며 TX4의 만료 판단에 사용한다. */
    public LocalDateTime getProcessingStartedDatetime() { return processingStartedDatetime; }
    /** 지급을 완료한 UTC 시각이다. 완료 기록이 없으면 null이다. */
    public LocalDateTime getCompletedDatetime() { return completedDatetime; }
    /** 최초 지급 마스터의 UTC 생성 시각이다. */
    public LocalDateTime getCreatedDatetime() { return createdDatetime; }
    /** 마스터의 마지막 상태 변경을 기록한 UTC 시각이다. */
    public LocalDateTime getUpdatedDatetime() { return updatedDatetime; }
}
