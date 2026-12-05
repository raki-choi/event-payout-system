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

    /** JPA가 저장된 지급 상태 이력을 복원할 때 사용한다. */
    protected EventPayoutHistory() {
    }

    /**
     * 저장된 마스터의 현재 UUID, 업무일, 업무키를 새 상태 이력에 복사한다.
     * 최초 이력을 만들기 전에 마스터 ID가 생성되어야 한다. 후속 이력은 마스터 잠금 아래 채번한다.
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

    /** 선택적인 오류 정보가 원장 컬럼 길이 한도를 넘지 않는지 확인한다. */
    private static String validateLength(String value, int maxLength, String name) {
        if (value != null && value.length() > maxLength) {
            throw new IllegalArgumentException(name + " 길이가 " + maxLength + "자를 초과합니다.");
        }
        return value;
    }

    /** 필수 처리 주체 식별자가 비어 있거나 저장 한도를 넘으면 이력 생성을 중단한다. */
    private static String requireText(String value, String name, int maxLength) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException(name + "는 1~" + maxLength + "자의 필수값입니다.");
        }
        return value;
    }

    /** 개별 상태 이벤트의 원장 행 ID다. */
    public Long getPayoutHistoryId() { return payoutHistoryId; }
    /** 재거래에서도 유지하는 최초 지급 업무일이다. */
    public LocalDate getTranDate() { return tranDate; }
    /** 이 이벤트가 속한 지급 마스터의 식별자다. */
    public Long getPayoutId() { return payoutId; }
    /** 같은 지급 마스터에서 실제 시도를 구분하는 번호다. 재거래마다 증가한다. */
    public Integer getAttemptNo() { return attemptNo; }
    /** 이 상태 이벤트가 속한 지급 시도를 계좌 원장과 연결하는 식별자다. */
    public UUID getTranUuid() { return tranUuid; }
    /** 같은 UUID 안에서 발생한 상태 이벤트의 순번이다. */
    public Integer getTranSeq() { return tranSeq; }
    /** 이 이벤트를 추가했을 때 기록한 지급 상태다. */
    public String getTranStatus() { return tranStatus; }
    /** 실패나 검토 격리의 저장된 오류 코드다. 사유가 없는 이력에서는 null이다. */
    public String getErrorCode() { return errorCode; }
    /** 실패 또는 운영 검토의 사유를 설명하는 메시지다. 사유가 없는 이력에서는 null이다. */
    public String getErrorMessage() { return errorMessage; }
    /** 업무키 대사를 위해 마스터에서 복사한 고객 번호다. */
    public String getCustomerNo() { return customerNo; }
    /** 업무키 대사를 위해 마스터에서 복사한 상품 식별자다. */
    public Long getEventProductId() { return eventProductId; }
    /** 업무키 대사를 위해 마스터에서 복사한 지급 기간키다. */
    public String getPayoutPeriodKey() { return payoutPeriodKey; }
    /** 이 상태 이벤트를 발생시킨 주체의 유형이다. */
    public String getProcessedByType() { return processedByType; }
    /** 같은 처리 주체 유형 안에서 고객이나 처리 경로를 식별하는 값이다. */
    public String getProcessedById() { return processedById; }
    /** 이 상태 이벤트를 기록한 UTC 시각이다. */
    public LocalDateTime getCreatedDatetime() { return createdDatetime; }
    /** 추가 전용 이력의 수정 시각 필드다. 생성 시각과 같은 값으로 초기화한다. */
    public LocalDateTime getUpdatedDatetime() { return updatedDatetime; }
}
