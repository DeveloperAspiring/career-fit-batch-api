package kr.dartbatch.common;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.ResourcelessJobRepository;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class ProcessBoundaryTest {
    @Configuration(proxyBeanMethods = false)
    @Import(DiagnosticJob.class)
    static class BrokenStartup {
        @Bean
        DiagnosticJob.Probe probe() {
            throw new IllegalArgumentException("startup-private-marker");
        }
    }

    @Test
    void startupAndStepErrorsDoNotLeakToEitherStream(CapturedOutput output) {
        var log = new ByteArrayOutputStream();
        var sink = new PrintStream(log);
        for (var type : new Class<?>[]{BrokenStartup.class, BootstrapTest.Failing.class}) {
            assertThat(Bootstrap.run(type, Bootstrap.Role.MASTER, new String[0], null, sink)).isOne();
        }
        assertThat(log.toString()).contains("STARTUP_OR_JOB_ERROR", "JOB_FAILED");
        assertThat(output.getAll() + log).doesNotContain(
                "startup-private-marker", "sensitive-marker", "Exception", "at kr.dartbatch");
    }

    @Test
    void singleJobAndNoDataSourceEvenWithTheCodecOnClasspath() {
        try (var context = Bootstrap.start(BootstrapTest.Counting.class)) {
            assertThat(context.getBeansOfType(Job.class)).hasSize(1);
            assertThat(context.getBeansOfType(DataSource.class)).isEmpty();
            assertThat(context.getBean(JobRepository.class)).isInstanceOf(ResourcelessJobRepository.class);
        }
    }
}
