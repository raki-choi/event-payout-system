package com.portfolio.payout.event.repository;

import com.portfolio.payout.event.domain.EventProduct;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface EventProductRepository
        extends JpaRepository<EventProduct, Long> {

    Optional<EventProduct> findByEventIdAndProductCode(
            Long eventId,
            String productCode
    );

    List<EventProduct> findByEventIdOrderByEventProductIdAsc(
            Long eventId
    );
}