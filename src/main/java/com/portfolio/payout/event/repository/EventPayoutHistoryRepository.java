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

    /** 지급 마스터의 한 시도에 속한 상태 이벤트를 순번대로 조회한다. */
    List<EventPayoutHistory> findByPayoutIdAndAttemptNoOrderByTranSeqAsc(
            Long payoutId, Integer attemptNo);

    /** 현재 시도의 상태 전이와 최신 순번을 검증할 수 있도록 UUID의 이력을 순서대로 조회한다. */
    List<EventPayoutHistory> findByTranUuidOrderByTranSeqAsc(UUID tranUuid);
    /** 선점이 저장됐는지 확인할 때 필요한 최초 PROCESSING 이력 등 지정 순번의 이벤트를 찾는다. */
    Optional<EventPayoutHistory> findByTranUuidAndTranSeq(UUID tranUuid, Integer tranSeq);
    /** UUID에 가장 최근에 기록한 상태 이벤트를 찾는다. */
    Optional<EventPayoutHistory> findTopByTranUuidOrderByTranSeqDesc(UUID tranUuid);
    /** 같은 UUID가 다른 시도번호에도 연결되어 있는지 확인한다. */
    boolean existsByTranUuidAndAttemptNoNot(UUID tranUuid, Integer attemptNo);
    /** 대상 UUID 중 다른 지급 마스터의 이력에도 연결된 값이 있는지 확인한다. */
    boolean existsByTranUuidInAndPayoutIdNot(Collection<UUID> uuids, Long payoutId);

    /** 대사와 재거래 검증에 필요한 모든 시도의 이력을 원장 행 ID 순으로 읽는다. */
    List<EventPayoutHistory> findByPayoutIdOrderByPayoutHistoryIdAsc(Long payoutId);

    /** 업무일과 기록 상태가 일치하는 지급 이력을 운영 조회에 제공한다. */
    List<EventPayoutHistory> findByTranDateAndTranStatus(
            LocalDate tranDate, String tranStatus);
}
