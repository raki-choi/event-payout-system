package com.portfolio.payout.common.api;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {

    /** DB 쿼리 없이 응답해 애플리케이션이 HTTP 요청을 처리할 수 있는지 알린다. */
    @GetMapping("/api/v1/health")
    public Map<String, String> health() {

        return Map.of(
                "status", "UP",
                "service", "event-payout-system"
        );
    }
}
