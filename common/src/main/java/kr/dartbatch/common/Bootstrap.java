package kr.dartbatch.common;

import java.io.PrintStream;
import java.util.UUID;
import javax.sql.DataSource;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

/** Runs a single diagnostic job in an isolated, non-web application context. */
public final class Bootstrap {
    private Bootstrap() {}

    public enum Role { COLLECTOR, MASTER }

    public static int run(Class<?> source, Role role, String[] args) {
        return run(source, role, args, System.getenv("DART_RUN_ID"), System.out);
    }

    static int run(Class<?> source, Role role, String[] args, String configuredId, PrintStream log) {
        if (args.length != 0 || (configuredId != null && !validId(configuredId))) {
            log.println("role=" + role + " code=INVALID_CONFIG");
            return 2;
        }
        String runId = configuredId == null ? UUID.randomUUID().toString() : configuredId;
        String prefix = "role=" + role + " runId=" + runId + " code=";
        String success;
        try (var context = start(source)) {
            var params = new JobParametersBuilder().addString("runId", runId).toJobParameters();
            var job = context.getBean(Job.class);
            success = job.getName().equals("runtimeCheck") ? "CHECK_COMPLETED" : "JOB_COMPLETED";
            var execution = context.getBean(JobOperator.class).start(job, params);
            if (execution.getStatus() != BatchStatus.COMPLETED || execution.getStepExecutions().size() != 1) {
                log.println(prefix + "JOB_FAILED");
                return 1;
            }
        } catch (Exception ex) {
            // Classify at the process boundary. Never emit exception text or runtime configuration.
            log.println(prefix + "STARTUP_OR_JOB_ERROR");
            return 1;
        }
        log.println(prefix + success);
        return 0;
    }

    static ConfigurableApplicationContext start(Class<?> source) {
        var app = new SpringApplication(source);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setBannerMode(Banner.Mode.OFF);
        app.setLogStartupInfo(false);
        app.setAddCommandLineProperties(false);
        var context = app.run();
        if (context.getBeanNamesForType(DataSource.class).length != 0) {
            context.close();
            throw new IllegalStateException("Unexpected data source in diagnostic context");
        }
        return context;
    }

    private static boolean validId(String value) {
        try {
            return value.length() == 36 && UUID.fromString(value).toString().equals(value);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
