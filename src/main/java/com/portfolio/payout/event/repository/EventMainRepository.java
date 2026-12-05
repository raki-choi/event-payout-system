
package com.portfolio.payout.event.repository;

import com.portfolio.payout.event.domain.EventMain;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface EventMainRepository extends JpaRepository<EventMain, Long> {

    /** 운영 부서, 유형, 기준 연도, 상태가 모두 일치하는 이벤트를 찾는다. */
    List<EventMain> findByEventDeptCodeAndEventTypeAndEventYearAndEventStatus(
            String eventDeptCode, String eventType, Integer eventYear, String eventStatus
    );

    /** 같은 출금계좌에 연결된 이벤트를 조회한다. */
    List<EventMain> findByEventAccount(String eventAccount);
}
