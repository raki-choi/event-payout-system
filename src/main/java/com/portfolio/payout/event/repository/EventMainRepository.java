
package com.portfolio.payout.event.repository;

import com.portfolio.payout.event.domain.EventMain;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface EventMainRepository extends JpaRepository<EventMain, Long> {

    // INDEX01: 부서 + 이벤트 유형 + 연도 + 상태 조회
    List<EventMain> findByEventDeptCodeAndEventTypeAndEventYearAndEventStatus(
            String eventDeptCode, String eventType, Integer eventYear, String eventStatus
    );

    // INDEX02: 이벤트 지급계좌별 조회
    List<EventMain> findByEventAccount(String eventAccount);
}
