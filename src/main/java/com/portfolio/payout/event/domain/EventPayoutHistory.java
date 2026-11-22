package com.portfolio.payout.event.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 지급 상태 이벤트를 한 번 기록하는 INSERT 전용 Entity.
 * @Immutable은 Hibernate의 수정 SQL 생성을 제한하는 장치이고,
 * 직접 실행한 SQL UPDATE까지 DB 차원에서 금지하는 것은 아니다.
 */
@Entity
@Immutable
@Table(name = "events_payouts_history")
public class EventPayoutHistory {

    private static final Set<String> STATUSES = Set.of(
            "PROCESSING", "COMPLETED", "FAILED", "REVIEW_REQUIRED");
    private static final Set<String> PROCESSOR_TYPES = Set.of(
            "CUSTOMER", "SYSTEM", "OPERATOR");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "payout_history_id", nullable = false)
    private Long payoutHistoryId;

    @Column(name = "tran_date", nullable = false, updatable = false)
    private LocalDate tranDate;

    @Column(name = "payout_id", nullable = false, updatable = false)
    private Long payoutId;

    @Column(name = "attempt_no", nullable = false, updatable = false)
    private Integer attemptNo;

    @JdbcTypeCode(SqlTypes.BINARY)
    @Column(name = "tran_uuid", nullable = false, updatable = false,
            columnDefinition = "BINARY(16)")
    private UUID tranUuid;

    @Column(name = "tran_seq", nullable = false, updatable = false)
    private Integer tranSeq;

    @Column(name = "tran_status", nullable = false, updatable = false, length = 20)
    private String tranStatus;

    @Column(name = "error_code", updatable = false, length = 30)
    private String errorCode;

    @Column(name = "error_message", updatable = false, length = 255)
    private String errorMessage;

    @Column(name = "customer_no", nullable = false, updatable = false, length = 20)
    private String customerNo;

    @Column(name = "event_product_id", nullable = false, updatable = false)
    private Long eventProductId;

    @Column(name = "payout_period_key", nullable = false, updatable = false, length = 10)
    private String payoutPeriodKey;

    @Column(name = "processed_by_type", nullable = false, updatable = false, length = 20)
    private String processedByType;

    @Column(name = "processed_by_id", nullable = false, updatable = false, length = 64)
    private String processedById;

    @Column(name = "created_datetime", nullable = false, updatable = false)
    private LocalDateTime createdDatetime;

    @Column(name = "updated_datetime", nullable = false, updatable = false)
    private LocalDateTime updatedDatetime;

    protected EventPayoutHistory() {
        // JPA 기본 생성자
    }

    /**
     * 현재 마스터의 지급 시도 값(UUID/거래일/업무키)을 불변 스냅샷으로 복사한다.
     * TX1에서 먼저 마스터를 saveAndFlush한 후 호출해야 한다.
     * TX2 및 TX3의 상태 이벤트는 이 팩토리를 이용하되, 호출자가
     * 마스터 배타적 잠금·상태 전이·순번 발급을 별도로 관리해야 한다.
     */
    public static EventPayoutHistory fromPayout(
            EventPayout payout,
            int attemptNo,
            int tranSeq,
            String tranStatus,
            String errorCode,
            String errorMessage,
            String processedByType,
            String processedById,
            LocalDateTime now
    ) {
        Objects.requireNonNull(payout, "payout 필수");
        if (payout.getPayoutId() == null) {
            throw new IllegalArgumentException("지급 마스터가 먼저 저장되어야 합니다.");
        }
        if (attemptNo <= 0 || tranSeq <= 0) {
            throw new IllegalArgumentException("attemptNo와 tranSeq는 1 이상이어야 합니다.");
        }
        if (tranStatus == null || !STATUSES.contains(tranStatus)) {
            throw new IllegalArgumentException("허용되지 않는 지급이력 상태: " + tranStatus);
        }
        if (processedByType == null || !PROCESSOR_TYPES.contains(processedByType)) {
            throw new IllegalArgumentException("허용되지 않는 처리 주체: " + processedByType);
        }

        EventPayoutHistory history = new EventPayoutHistory();
        history.payoutId = payout.getPayoutId();
        history.tranDate = Objects.requireNonNull(payout.getTranDate(), "tranDate 필수");
        history.attemptNo = attemptNo;
        history.tranUuid = Objects.requireNonNull(payout.getTranUuid(), "tranUuid 필수");
        history.tranSeq = tranSeq;
        history.tranStatus = tranStatus;
        history.errorCode = validateLength(errorCode, 30, "errorCode");
        history.errorMessage = validateLength(errorMessage, 255, "errorMessage");
        history.customerNo = Objects.requireNonNull(payout.getCustomerNo(), "customerNo 필수");
        history.eventProductId = Objects.requireNonNull(payout.getEventProductId(),
                "eventProductId 필수");
        history.payoutPeriodKey = Objects.requireNonNull(payout.getPayoutPeriodKey(),
                "payoutPeriodKey 필수");
        history.processedByType = processedByType;
        history.processedById = requireText(processedById, "processedById", 64);
        history.createdDatetime = Objects.requireNonNull(now, "now 필수");
        history.updatedDatetime = now;
        return history;
    }

    private static String validateLength(String value, int maxLength, String name) {
        if (value != null && value.length() > maxLength) {
            throw new IllegalArgumentException(name + " 길이가 " + maxLength + "자를 초과합니다.");
        }
        return value;
    }

    private static String requireText(String value, String name, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException(name + "는 1~" + maxLength + "자의 필수값입니다.");
        }
        return value;
    }

    public Long getPayoutHistoryId() { return payoutHistoryId; }
    public LocalDate getTranDate() { return tranDate; }
    public Long getPayoutId() { return payoutId; }
    public Integer getAttemptNo() { return attemptNo; }
    public UUID getTranUuid() { return tranUuid; }
    public Integer getTranSeq() { return tranSeq; }
    public String getTranStatus() { return tranStatus; }
    public String getErrorCode() { return errorCode; }
    public String getErrorMessage() { return errorMessage; }
    public String getCustomerNo() { return customerNo; }
    public Long getEventProductId() { return eventProductId; }
    public String getPayoutPeriodKey() { return payoutPeriodKey; }
    public String getProcessedByType() { return processedByType; }
    public String getProcessedById() { return processedById; }
    public LocalDateTime getCreatedDatetime() { return createdDatetime; }
    public LocalDateTime getUpdatedDatetime() { return updatedDatetime; }
}
