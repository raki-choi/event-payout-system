
package com.portfolio.payout.deposit.repository;

import com.portfolio.payout.deposit.domain.AccountEntry;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.*;

public interface AccountEntryRepository
        extends JpaRepository<AccountEntry, Long> {

    // 1. 계좌별 거래기간 조회
    Slice<AccountEntry> findByAccountNoAndTranDateBetween(
            String accountNo,
            LocalDate startDate,
            LocalDate endDate,
            Pageable pageable
    );

    // 2. 고객별 거래기간 조회
    Slice<AccountEntry> findByCustomerNoAndTranDateBetween(
            String customerNo,
            LocalDate startDate,
            LocalDate endDate,
            Pageable pageable
    );

    // 3. 금융거래 UUID 기준 조회
    List<AccountEntry>
    findByTranUuidOrderByAccountNoAscTranDateAscTranSeqAsc(
            UUID tranUuid
    );

    @Query("""
    SELECT COALESCE(MAX(e.tranSeq), 0)
    FROM AccountEntry e
    WHERE e.accountNo = :accountNo
      AND e.tranDate = :tranDate
    """)
    Integer findMaxTranSeq(
            @Param("accountNo") String accountNo,
            @Param("tranDate") LocalDate tranDate
    );

    List<AccountEntry> findByTranUuidIn(Collection<UUID> uuids);

    boolean existsByTranUuid(UUID uuid);
    boolean existsByTranUuidIn(Collection<UUID> uuids);
}
