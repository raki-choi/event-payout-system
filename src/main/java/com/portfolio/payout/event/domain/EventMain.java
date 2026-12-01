
package com.portfolio.payout.event.domain;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "event_main")
public class EventMain {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "event_id", nullable = false)
    private Long eventId;

    @Column(name = "event_dept_code", length = 30, nullable = false)
    private String eventDeptCode;

    @Column(name = "event_type", length = 20, nullable = false)
    private String eventType;

    @Column(name = "event_year", nullable = false)
    private Integer eventYear;

    @Column(name = "event_name", length = 100, nullable = false)
    private String eventName;

    @Column(name = "event_status", length = 20, nullable = false)
    private String eventStatus;

    @Column(name = "event_start_datetime", nullable = false)
    private LocalDateTime eventStartDatetime;

    @Column(name = "event_end_datetime", nullable = false)
    private LocalDateTime eventEndDatetime;

    @Column(name = "event_account", length = 30, nullable = false)
    private String eventAccount;

    @Column(name = "event_amount", nullable = false)
    private Long eventAmount;

    @Column(name = "created_datetime", nullable = false)
    private LocalDateTime createdDatetime;

    @Column(name = "updated_datetime", nullable = false)
    private LocalDateTime updatedDatetime;

    /** JPA가 이벤트 원장 행을 복원할 때 사용한다. */
    protected EventMain() {
    }

    /** 상품과 지급 마스터가 참조하는 이벤트 식별자다. */
    public Long getEventId() { return eventId; }
    /** 이벤트 운영 주체를 식별하는 부서 코드다. */
    public String getEventDeptCode() { return eventDeptCode; }
    /** 이벤트를 구분하는 업무 유형 코드다. */
    public String getEventType() { return eventType; }
    /** 이벤트를 분류하는 기준 연도다. */
    public Integer getEventYear() { return eventYear; }
    /** 이벤트를 표시할 때 사용하는 이름이다. */
    public String getEventName() { return eventName; }
    /** 지급 자격 확인에 사용하는 이벤트 운영 상태다. */
    public String getEventStatus() { return eventStatus; }
    /** UTC 운영 구간의 포함 경계다. */
    public LocalDateTime getEventStartDatetime() { return eventStartDatetime; }
    /** UTC 운영 구간의 미포함 경계다. */
    public LocalDateTime getEventEndDatetime() { return eventEndDatetime; }
    /** 지급에 필요한 자금을 출금할 이벤트 계좌번호다. */
    public String getEventAccount() { return eventAccount; }
    /** 이벤트의 참고용 예산이다. 실제 지급은 출금계좌 잔액에 반영된다. */
    public Long getEventAmount() { return eventAmount; }
    /** 이벤트 설정이 처음 기록된 시각이다. */
    public LocalDateTime getCreatedDatetime() { return createdDatetime; }
    /** 이벤트 설정의 마지막 수정 시각이다. */
    public LocalDateTime getUpdatedDatetime() { return updatedDatetime; }
}
