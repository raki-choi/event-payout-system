package com.portfolio.payout.event.repository;

import com.portfolio.payout.event.domain.EventProduct;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface EventProductRepository
        extends JpaRepository<EventProduct, Long> {

    /** 상품 코드의 유일 범위인 이벤트 안에서 지급 상품을 찾는다. */
    Optional<EventProduct> findByEventIdAndProductCode(
            Long eventId,
            String productCode
    );

    /** 이벤트에 속한 지급 상품을 등록 식별자 오름차순으로 조회한다. */
    List<EventProduct> findByEventIdOrderByEventProductIdAsc(
            Long eventId
    );
}