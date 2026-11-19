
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

    protected EventMain() {
        // JPA 기본 생성자
    }

    public Long getEventId() { return eventId; }
    public String getEventDeptCode() { return eventDeptCode; }
    public String getEventType() { return eventType; }
    public Integer getEventYear() { return eventYear; }
    public String getEventName() { return eventName; }
    public String getEventStatus() { return eventStatus; }
    public LocalDateTime getEventStartDatetime() { return eventStartDatetime; }
    public LocalDateTime getEventEndDatetime() { return eventEndDatetime; }
    public String getEventAccount() { return eventAccount; }
    public Long getEventAmount() { return eventAmount; }
    public LocalDateTime getCreatedDatetime() { return createdDatetime; }
    public LocalDateTime getUpdatedDatetime() { return updatedDatetime; }
}
