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

    /** DB 업무 UNIQUE와 같은 고객·상품·기간 조합으로 기존 지급 마스터를 찾는다. */
    Optional<EventPayout> findByCustomerNoAndEventProductIdAndPayoutPeriodKey(
            String customerNo, Long eventProductId, String payoutPeriodKey);

    /** 시도 변경과 이력 채번을 직렬화하도록 호출자의 트랜잭션에서 지급 마스터를 잠근다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from EventPayout p where p.payoutId = :payoutId")
    Optional<EventPayout> findByIdForUpdate(@Param("payoutId") Long payoutId);

    /** TX4 최초 조회에서 지급 마스터의 잠금을 즉시 얻거나 MySQL NOWAIT 경합 오류를 받는다. */
    @Query(value = "select * from events_payouts where payout_id = :payoutId for update nowait", nativeQuery = true)
    Optional<EventPayout> findByIdForUpdateNoWait(@Param("payoutId") Long payoutId);

    /** 이벤트와 상품의 특정 업무일 지급 마스터를 조회한다. */
    List<EventPayout> findByEventIdAndEventProductIdAndTranDate(
            Long eventId, Long eventProductId, LocalDate tranDate);

    /** 지정 상태에서 기준 시각보다 먼저 시작한 시도를 조회한다. 실제 대사에서는 잠금 아래 현재 상태를 재검증한다. */
    List<EventPayout> findByPayoutStatusAndProcessingStartedDatetimeBefore(
            String payoutStatus, LocalDateTime before);

    /** 지정 UUID를 현재 시도로 가리키는 지급 마스터를 찾는다. */
    List<EventPayout> findByTranUuid(UUID tranUuid);

    /** 대상 UUID 중 다른 지급 마스터가 현재 시도로 사용하는 값이 있는지 확인한다. */
    boolean existsByTranUuidInAndPayoutIdNot(Collection<UUID> uuids, Long payoutId);
}
