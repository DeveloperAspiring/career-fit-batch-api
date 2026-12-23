package kr.dartbatch.collector;

import java.nio.file.*;
import java.sql.DriverManager;
import java.time.*;
import java.util.*;
import kr.dartbatch.common.Bootstrap;
import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import static kr.dartbatch.collector.DartFailure.require;
import static kr.dartbatch.collector.CollectionHistory.*;

/** Fixed delay after a completed Spring Batch execution, one writer per issuer. */
@SpringBootConfiguration
@EnableBatchProcessing
public class WatchJob {
    record Config(String corp, Path storage, LocalDate start, int seconds, int budget, String url,
                  String user, String password, String key, String approval, Instant until, int daily) {
        @Override public String toString() { return "WatchJob[" + corp + "]"; }

        static Config parse(Map<String,String> env) {
            require("opendart".equals(env.get("DART_COLLECTION_MODE")) && !env.containsKey("DART_RUN_ID")
                    && !env.containsKey("DART_VERIFIED_LINKS") && "A".equals(env.getOrDefault("DART_TYPE","A"))
                    && !env.containsKey("DART_FROM") && !env.containsKey("DART_TO"), "WATCH_MODE");
            String mode = env.getOrDefault("DART_UNIVERSE","SINGLE");
            require(mode.equals("SINGLE") || mode.equals("LISTED") && !env.containsKey("DART_CORP_CODE"),"WATCH_MODE");
            String corp = mode.equals("LISTED") ? "LISTED" : env.getOrDefault("DART_CORP_CODE","");
            require(mode.equals("LISTED") || corp.matches("[0-9]{8}"),"WATCH_CONFIG");
            int daily = Integer.parseInt(env.getOrDefault("DART_DAILY_BUDGET","10000"));
            String db = env.getOrDefault("DART_DB_NAME","");
            int port = Integer.parseInt(env.getOrDefault("DART_DB_PORT","3306"));
            int seconds = Integer.parseInt(env.getOrDefault("DART_POLL_SECONDS","1800"));
            int budget = Integer.parseInt(env.getOrDefault("DART_CALL_BUDGET","100"));
            require(daily>0 && daily<=20000 && db.matches("[A-Za-z0-9_]{1,64}") && port > 0 && port <= 65535
                    && seconds >= 60 && seconds <= 86400 && budget >= 4 && budget <= 1000, "WATCH_CONFIG");
            for (String k : List.of("DART_STORAGE","DART_DB_USER","DART_DB_PASSWORD"))
                require(!env.getOrDefault(k,"").isBlank(), "MISSING_CONFIG");
            DartTransport.https(env.get("DART_API_KEY"));
            String approval = env.get("DART_RIGHTS_REF");
            Instant until = env.containsKey("DART_RIGHTS_UNTIL") ? Instant.parse(env.get("DART_RIGHTS_UNTIL")) : null;
            require(approval == null ? until == null : approval.matches("[A-Za-z0-9._-]{1,128}") && until != null,
                    "RIGHTS_CONFIG");
            return new Config(corp, Path.of(env.get("DART_STORAGE")).toAbsolutePath().normalize(),
                    env.containsKey("DART_WATCH_FROM") ? LocalDate.parse(env.get("DART_WATCH_FROM")) : null,
                    seconds, budget, "jdbc:mysql://127.0.0.1:" + port + "/" + db +
                    "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000&socketTimeout=30000",
                    env.get("DART_DB_USER"), env.get("DART_DB_PASSWORD"), env.get("DART_API_KEY"), approval, until, daily);
        }
    }

    static int serve() {
        Config config;
        try { config = Config.parse(System.getenv()); }
        catch (RuntimeException invalid) { System.err.println("WATCH_INVALID_CONFIG"); return 2; }
        System.out.printf("WATCH START corp=%s delay=%d%n", config.corp(), config.seconds());
        int delay = config.seconds();
        while (!Thread.currentThread().isInterrupted()) {
            int code = Bootstrap.run(WatchJob.class, Bootstrap.Role.COLLECTOR, new String[0]);
            delay = code == 0 ? config.seconds() : Math.min(Math.min(86400, config.seconds()*4), Math.max(120, delay * 2));
            System.out.println("WATCH WAIT seconds=" + delay);
            try { Thread.sleep(delay * 1000L); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        return 0;
    }

    @Bean Job watchDisclosures(JobRepository repository) {
        var step = new StepBuilder("collectAndRegister", repository).tasklet((contribution, context) -> {
            try {
                var cfg = Config.parse(System.getenv());
                var run = UUID.fromString((String) context.getStepContext().getJobParameters().get("runId"));
                var api = new OpenDartClient(DartTransport.https(cfg.key()), CollectionJob::throttle, cfg.budget());
                if (cfg.corp().equals("LISTED")) ListedFeed.cycle(cfg,api,Clock.systemUTC());
                else cycle(cfg, run, api, Clock.systemUTC());
            } catch (Exception error) {
                String code = error instanceof DartFailure f ? f.code : error.getClass().getSimpleName();
                System.err.println("WATCH RETRY " + code);
                throw new DartFailure("WATCH_FAILED");
            }
            return RepeatStatus.FINISHED;
        }).build();
        return new JobBuilder("watchDisclosures", repository).start(step).build();
    }

    static OpenDartClient.Scope window(Config cfg, LocalDate today, LocalDate last) {
        LocalDate start = last == null ? (cfg.start() == null ? today.minusDays(1) : cfg.start()) : last.minusDays(1);
        if (cfg.start() != null && start.isBefore(cfg.start())) start = cfg.start();
        require(!start.isAfter(today), "FUTURE_SCOPE");
        return new OpenDartClient.Scope(cfg.corp(), start, start.plusDays(29).isBefore(today)
                ? start.plusDays(29) : today, "A");
    }

    static void cycle(Config cfg, UUID run, OpenDartClient api, Clock clock) throws Exception {
        Path dir = cfg.storage().resolve("watch").resolve(cfg.corp());
        Files.createDirectories(dir);
        var store = new LocalCollectionStore(dir);
        try (var channel = java.nio.channels.FileChannel.open(dir.resolve(".watch.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = channel.tryLock();
             var connection = DriverManager.getConnection(cfg.url(), cfg.user(), cfg.password())) {
            require(lock != null, "BUSY");
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            String name = "dart.watch." + cfg.corp();
            require(Integer.valueOf(1).equals(jdbc.queryForObject("SELECT GET_LOCK(?,0)", Integer.class, name)), "BUSY");
            var catalog = new WatchCatalog(jdbc, cfg);
            var pending = store.locked(h -> {
                require(h.batches.size() <= 1, "JOURNAL_CONFLICT");
                return h.batches.entrySet().stream().findFirst().orElse(null);
            });
            var today = LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul")));
            var request = new Request(window(cfg, today, catalog.lastDate()), "opendart", Map.of());
            Batch batch;
            if (pending != null) {
                run = UUID.fromString(pending.getKey());
                batch = pending.getValue();
                require(batch.request.scope().corp().equals(cfg.corp()) && "opendart".equals(batch.request.source())
                        && batch.request.links().isEmpty(), "JOURNAL_CONFLICT");
                if (batch.state == State.RUNNING) batch = new CollectionRun(api,store,clock).run(run,batch.request);
            } else batch = new CollectionRun(api,store,clock).run(run,request);

            String scope = "watch/" + cfg.corp() + "/" + batch.request.scope().to() + "/" + run + ".json";
            Path snapshot = cfg.storage().resolve(scope);
            Files.createDirectories(snapshot.getParent());
            Path journal = dir.resolve("state.json");
            // A crash before COMMIT replays this exact snapshot. Never replace a committed audit file.
            if (!Files.exists(snapshot)) {
                Path tmp = Files.createTempFile(snapshot.getParent(), ".save-", ".tmp");
                try {
                    Files.copy(journal, tmp, StandardCopyOption.REPLACE_EXISTING);
                    try (var file = java.nio.channels.FileChannel.open(tmp, StandardOpenOption.WRITE)) { file.force(true); }
                    Files.move(tmp, snapshot, StandardCopyOption.ATOMIC_MOVE);
                } finally { Files.deleteIfExists(tmp); }
            }
            require(Files.mismatch(journal, snapshot) == -1, "SNAPSHOT_CONFLICT");
            if (batch.state == State.COMPLETE)
                for (var item : batch.items.values()) store.verifyReceipt(item);
            connection.setAutoCommit(false);
            try {
                catalog.register(scope, batch);
                connection.commit();
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
            Files.delete(journal);
            System.out.printf("WATCH REGISTERED run=%s state=%s items=%d calls=%d%n",
                    run, batch.state, batch.items.size(), batch.calls.size());
            if (batch.state != State.COMPLETE) throw new DartFailure(Objects.requireNonNullElse(batch.failureCode,"INCOMPLETE"));
        }
    }
}
