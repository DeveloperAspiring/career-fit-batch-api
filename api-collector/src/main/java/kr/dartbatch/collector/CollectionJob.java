package kr.dartbatch.collector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import kr.dartbatch.collector.CollectionHistory.*;
import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.context.annotation.Bean;
import tools.jackson.core.type.TypeReference;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static kr.dartbatch.collector.DartFailure.require;

@SpringBootConfiguration
@EnableBatchProcessing
public class CollectionJob {
    @Bean
    Job collectDisclosures(JobRepository repository) {
        var step = new StepBuilder("collectScope", repository)
                .tasklet((contribution, context) -> {
                    String runId = (String) context.getStepContext().getJobParameters().get("runId");
                    try {
                        var result = execute(System.getenv(), UUID.fromString(runId));
                        System.out.printf("role=COLLECTOR runId=%s state=%s items=%d%n",
                                runId, result.state, result.items.size());
                        if (result.state != State.COMPLETE) throw new DartFailure(result.failureCode);
                    } catch (DartFailure failure) {
                        System.out.printf("role=COLLECTOR runId=%s failure=%s%n", runId, failure.code);
                        throw failure;
                    }
                    return RepeatStatus.FINISHED;
                }).build();
        return new JobBuilder("collectDisclosures", repository).start(step).build();
    }

    static Batch execute(Map<String, String> env, UUID runId) {
        String mode = value(env, "DART_COLLECTION_MODE");
        boolean fixture = "fixture".equals(mode);
        require(fixture || "opendart".equals(mode), "INVALID_MODE");
        var scope = new OpenDartClient.Scope(value(env, "DART_CORP_CODE"),
                LocalDate.parse(value(env, "DART_FROM")), LocalDate.parse(value(env, "DART_TO")),
                env.getOrDefault("DART_TYPE", ""));
        int budget = Integer.parseInt(env.getOrDefault("DART_CALL_BUDGET", "1000"));
        require(budget > 0, "INVALID_BUDGET");
        var root = Path.of(value(env, "DART_STORAGE")).toAbsolutePath().normalize().resolve(mode);
        var request = new Request(scope, mode, links(env));
        var transport = fixture ? fixtures(Path.of(value(env, "DART_FIXTURES")))
                : DartTransport.https(env.get("DART_API_KEY"));
        var api = new OpenDartClient(transport, fixture ? ignored -> {} : CollectionJob::throttle, budget);
        return new CollectionRun(api, new LocalCollectionStore(root), Clock.systemUTC()).run(runId, request);
    }

    private static String value(Map<String, String> env, String key) {
        String value = env.get(key);
        require(value != null && !value.isBlank(), "MISSING_CONFIG");
        return value;
    }

    private static Map<String, Evidence> links(Map<String, String> env) {
        if (!env.containsKey("DART_VERIFIED_LINKS")) return Map.of();
        try {
            Path path = Path.of(value(env, "DART_VERIFIED_LINKS"));
            return OpenDartClient.JSON.readValue(read(path, 1024 * 1024),
                    new TypeReference<Map<String, Evidence>>() {});
        } catch (IOException | tools.jackson.core.JacksonException ex) {
            throw new DartFailure("INVALID_EVIDENCE");
        }
    }

    private static DartTransport fixtures(Path base) {
        return (endpoint, query) -> {
            String file = switch (endpoint) {
                case CORPORATIONS -> "corpCode.zip";
                case LIST -> "page-" + query.get("page_no") + ".json";
                case DOCUMENT -> query.get("rcept_no") + ".zip";
            };
            return read(base.resolve(file), endpoint.maximum);
        };
    }

    private static byte[] read(Path path, int limit) throws IOException {
        require(Files.isRegularFile(path, NOFOLLOW_LINKS), "MISSING_FILE");
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(limit + 1);
            require(data.length <= limit, "RESPONSE_LIMIT");
            return data;
        }
    }

    private static void throttle(int attempt) {
        try {
            Thread.sleep(400L + 1000L * (attempt - 1));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DartFailure("INTERRUPTED");
        }
    }
}
