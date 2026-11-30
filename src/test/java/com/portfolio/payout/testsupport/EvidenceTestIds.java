package com.portfolio.payout.testsupport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/** Records method and invocation IDs that Gradle's XML display names can otherwise conflate. */
public final class EvidenceTestIds implements TestExecutionListener {

    private final String output = System.getenv("PAYOUT_TEST_EVIDENCE_OUTPUT");
    private final ConcurrentLinkedQueue<String> cases = new ConcurrentLinkedQueue<>();

    @Override
    public void executionFinished(TestIdentifier test, TestExecutionResult result) {
        record(test);
    }

    @Override
    public void executionSkipped(TestIdentifier test, String reason) {
        record(test);
    }

    private void record(TestIdentifier test) {
        if (output == null || !test.isTest() || !(test.getSource().orElse(null) instanceof MethodSource method)) {
            return;
        }
        var segment = UniqueId.parse(test.getUniqueId()).getLastSegment();
        var invocation = segment.getType().equals("test-template-invocation")
                ? "[" + segment.getValue().substring(1) + "]" : "";
        cases.add(method.getClassName() + "#" + method.getMethodName() + invocation);
    }

    @Override
    public void testPlanExecutionFinished(TestPlan testPlan) {
        if (output == null || cases.isEmpty()) {
            return;
        }
        try {
            Files.write(Path.of(output, "case-ids.txt"), cases,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } finally {
            cases.clear();
        }
    }
}
