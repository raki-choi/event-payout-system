package com.portfolio.payout.event.service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

final class PayoutClaimAttempt {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Seoul");

    private final String customerNo;
    private final long productId;
    private final LocalDateTime businessTime;
    private final LocalDateTime receivedAtUtc;
    private final PayoutClaimWrite write = new PayoutClaimWrite();

    PayoutClaimAttempt(String customerNo, long productId, Instant receivedAt) {
        this.customerNo = customerNo;
        this.productId = productId;
        this.businessTime = LocalDateTime.ofInstant(receivedAt, BUSINESS_ZONE);
        this.receivedAtUtc = LocalDateTime.ofInstant(
                receivedAt.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    void observeFirstWrite(UUID uuid) {
        write.observeFirstWrite(uuid, 1);
    }

    void markWritesFlushed() {
        write.markWritesFlushed();
    }

    boolean rolledBackBeforeCommit() {
        return write.rolledBackBeforeCommit();
    }

    String customerNo() { return customerNo; }
    long productId() { return productId; }
    LocalDateTime businessTime() { return businessTime; }
    LocalDateTime receivedAtUtc() { return receivedAtUtc; }
    String periodKey() { return businessTime.toLocalDate().toString(); }
    UUID candidateUuid() { return write.candidateUuid(); }
}
