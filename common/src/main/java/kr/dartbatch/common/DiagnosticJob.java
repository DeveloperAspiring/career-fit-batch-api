package kr.dartbatch.common;

import java.sql.Driver;
import java.util.ServiceLoader;
import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableBatchProcessing
public class DiagnosticJob {
    @FunctionalInterface
    public interface Probe {
        void check() throws Exception;
    }

    public static void checkMysqlDriver() {
        // Inspect JDBC providers without creating a driver or opening a connection.
        if (ServiceLoader.load(Driver.class).stream()
                .noneMatch(provider -> provider.type().getName().equals("com.mysql.cj.jdbc.Driver"))) {
            throw new IllegalStateException("Missing MySQL driver");
        }
    }

    @Bean
    Job diagnostic(JobRepository repository, Probe probe) {
        var step = new StepBuilder("checkRuntime", repository)
                .tasklet((contribution, context) -> {
                    probe.check();
                    return RepeatStatus.FINISHED;
                }).build();
        return new JobBuilder("runtimeCheck", repository).start(step).build();
    }
}
