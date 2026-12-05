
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

    /** 계좌의 거래내역을 업무일 양 끝을 포함해 조회한다. 전체 건수 대신 다음 페이지 유무를 제공한다. */
    Slice<AccountEntry> findByAccountNoAndTranDateBetween(
            String accountNo,
            LocalDate startDate,
            LocalDate endDate,
            Pageable pageable
    );

    /** 고객 소유 계좌의 거래내역을 업무일 범위로 조회한다. 전체 건수 대신 다음 페이지 유무를 제공한다. */
    Slice<AccountEntry> findByCustomerNoAndTranDateBetween(
            String customerNo,
            LocalDate startDate,
            LocalDate endDate,
            Pageable pageable
    );

    /** 같은 이체 UUID의 원장 행 전체를 계좌, 업무일, 계좌별 순번 순으로 확인한다. */
    List<AccountEntry>
    findByTranUuidOrderByAccountNoAscTranDateAscTranSeqAsc(
            UUID tranUuid
    );

    /**
     * 해당 계좌와 업무일의 최신 순번을 조회하며 기록이 없으면 0을 반환한다.
     * 다음 순번을 발급하는 호출자는 먼저 해당 계좌를 잠근다.
     */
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

    /** 이전 시도의 예상 밖 자금 이동도 확인할 수 있도록 대상 UUID의 원장 행을 날짜 제한 없이 조회한다. */
    List<AccountEntry> findByTranUuidIn(Collection<UUID> uuids);

    /** 같은 UUID의 원장 행이 하나라도 있는지 확인한다. 입출금 쌍의 완전성은 별도로 검증한다. */
    boolean existsByTranUuid(UUID uuid);
    /** 재거래 전에 어느 이전 시도라도 계좌 원장에 기록이 남아 있는지 확인한다. */
    boolean existsByTranUuidIn(Collection<UUID> uuids);
}
