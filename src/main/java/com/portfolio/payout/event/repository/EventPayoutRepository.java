package com.portfolio.payout.event.repository;

import com.portfolio.payout.event.domain.EventPayout;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EventPayoutRepository extends JpaRepository<EventPayout, Long> {

    // 지급업무의 고유키: 고객번호 + 이벤트상품번호 + 지급기간
    Optional<EventPayout> findByCustomerNoAndEventProductIdAndPayoutPeriodKey(
            String customerNo, Long eventProductId, String payoutPeriodKey);

    // 호출자의 DB 트랜잭션에서 지급 마스터를 잠근다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from EventPayout p where p.payoutId = :payoutId")
    Optional<EventPayout> findByIdForUpdate(@Param("payoutId") Long payoutId);

    // TX4의 최초 마스터 조회는 MySQL 행 잠금 경합 시 즉시 종료한다.
    @Query(value = "select * from events_payouts where payout_id = :payoutId for update nowait", nativeQuery = true)
    Optional<EventPayout> findByIdForUpdateNoWait(@Param("payoutId") Long payoutId);

    List<EventPayout> findByEventIdAndEventProductIdAndTranDate(
            Long eventId, Long eventProductId, LocalDate tranDate);

    // 대사 후보의 상태/시작시각 검색(실제 대사 기능은 Step 8에서 구현)
    List<EventPayout> findByPayoutStatusAndProcessingStartedDatetimeBefore(
            String payoutStatus, LocalDateTime before);

    List<EventPayout> findByTranUuid(UUID tranUuid);

    boolean existsByTranUuidInAndPayoutIdNot(Collection<UUID> uuids, Long payoutId);
}
