package com.portfolio.payout.testsupport;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 실행 도구가 시험 결과와 환경 보존을 독립적으로 처리하는지 확인한다. */
class EvidenceRunnerIntegrationTest {

    /** 결과를 하나씩 주입해 보고 상태·외부 증거·삭제 없는 SQL 수명 주기를 확인한다. */
    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "error", "skipped", "interrupted",
            "storage", "missing-xml", "missing-case"})
    void retainsRunResourcesAndReportsActualResult(String scenario) throws Exception {
        var process = new ProcessBuilder("python3", "-B", "docker/test-mysql/tests/test_evidence_runner.py", scenario)
                .redirectErrorStream(true).start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.exitValue()).as(output).isZero();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
