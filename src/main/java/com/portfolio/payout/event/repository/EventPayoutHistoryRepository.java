package com.portfolio.payout.event.repository;

import com.portfolio.payout.event.domain.EventPayoutHistory;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EventPayoutHistoryRepository
        extends JpaRepository<EventPayoutHistory, Long> {

    // 개별 지급 시도의 상태 전이 순서 (attempt_no와 tran_seq는 다른 개념)
    List<EventPayoutHistory> findByPayoutIdAndAttemptNoOrderByTranSeqAsc(
            Long payoutId, Integer attemptNo);

    // UUID별 상태 이력 및 가장 최근 상태 이벤트
    List<EventPayoutHistory> findByTranUuidOrderByTranSeqAsc(UUID tranUuid);
    Optional<EventPayoutHistory> findByTranUuidAndTranSeq(UUID tranUuid, Integer tranSeq);
    Optional<EventPayoutHistory> findTopByTranUuidOrderByTranSeqDesc(UUID tranUuid);
    boolean existsByTranUuidAndAttemptNoNot(UUID tranUuid, Integer attemptNo);
    boolean existsByTranUuidInAndPayoutIdNot(Collection<UUID> uuids, Long payoutId);

    // 마스터 ID를 통한 전체 이력 조회
    List<EventPayoutHistory> findByPayoutIdOrderByPayoutHistoryIdAsc(Long payoutId);

    // 업무일자·상태 기반 운영 조회 (idx_events_payouts_history_01)
    List<EventPayoutHistory> findByTranDateAndTranStatus(
            LocalDate tranDate, String tranStatus);
}
