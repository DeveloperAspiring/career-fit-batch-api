package kr.dartbatch.common;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

class BootstrapTest {
    private static final String ID = "d3ac48f3-6829-4585-afce-daf984958ff0";
    private static final AtomicInteger calls = new AtomicInteger();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    @Configuration(proxyBeanMethods = false)
    @Import(DiagnosticJob.class)
    static class Counting {
        @Bean
        DiagnosticJob.Probe probe() {
            return calls::incrementAndGet;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Import(DiagnosticJob.class)
    static class Failing {
        @Bean
        DiagnosticJob.Probe probe() {
            return () -> { throw new IllegalStateException("sensitive-marker"); };
        }
    }

    private int run(Class<?> type, String id, String... args) {
        return Bootstrap.run(type, Bootstrap.Role.MASTER, args, id, new PrintStream(out));
    }

    @Test
    void exactlyOneStepPerInvocationEvenWithRepeatedRunId() {
        calls.set(0);
        assertThat(run(Counting.class, ID)).isZero();
        assertThat(run(Counting.class, ID)).isZero();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(out.toString()).contains(ID, "CHECK_COMPLETED");
    }

    @Test
    void failedStepHasNonzeroExitAndNoExceptionPayload() {
        assertThat(run(Failing.class, null)).isOne();
        assertThat(out.toString()).contains("JOB_FAILED").doesNotContain("sensitive-marker");
    }

    @Test
    void rejectsInvalidConfigurationBeforeContextStarts() {
        calls.set(0);
        assertThat(run(Counting.class, "sensitive-marker")).isEqualTo(2);
        assertThat(run(Counting.class, ID, "--password=sensitive-marker")).isEqualTo(2);
        assertThat(run(Counting.class, ID.toUpperCase())).isEqualTo(2);
        assertThat(calls.get()).isZero();
        assertThat(out.toString()).contains("INVALID_CONFIG").doesNotContain("sensitive-marker");
    }
}
