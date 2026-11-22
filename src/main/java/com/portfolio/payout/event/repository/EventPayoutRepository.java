package com.portfolio.payout.event.repository;

import com.portfolio.payout.event.domain.EventPayout;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EventPayoutRepository extends JpaRepository<EventPayout, Long> {

    // 지급업무의 고유키: 고객번호 + 이벤트상품번호 + 지급기간
    Optional<EventPayout> findByCustomerNoAndEventProductIdAndPayoutPeriodKey(
            String customerNo, Long eventProductId, String payoutPeriodKey);

    // TX2/TX3에서 사용 예정: 반드시 호출자의 DB 트랜잭션 내부에서 호출
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from EventPayout p where p.payoutId = :payoutId")
    Optional<EventPayout> findByIdForUpdate(@Param("payoutId") Long payoutId);

    List<EventPayout> findByEventIdAndEventProductIdAndTranDate(
            Long eventId, Long eventProductId, LocalDate tranDate);

    // 대사 후보의 상태/시작시각 검색(실제 대사 기능은 Step 8에서 구현)
    List<EventPayout> findByPayoutStatusAndProcessingStartedDatetimeBefore(
            String payoutStatus, LocalDateTime before);

    List<EventPayout> findByTranUuid(UUID tranUuid);
}
