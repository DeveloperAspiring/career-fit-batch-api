package kr.dartbatch.collector;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static kr.dartbatch.collector.DartSamples.*;
import static org.assertj.core.api.Assertions.*;

class WatchJobTest {
    @TempDir Path root;
    private final LocalDate today = LocalDate.of(2026,1,2);

    private Map<String,String> options() {
        return new HashMap<>(Map.of("DART_COLLECTION_MODE","opendart","DART_CORP_CODE",CORP,
                "DART_DB_NAME","example","DART_DB_USER","trial","DART_DB_PASSWORD","private",
                "DART_STORAGE",root.toString(),"DART_API_KEY","k".repeat(40)));
    }

    @Test void dynamicWindowOverlapsAndCatchesUp() {
        var env = options();
        var config = WatchJob.Config.parse(env);
        assertThat(WatchJob.window(config,today,null).from()).isEqualTo(today.minusDays(1));
        var past = today.minusDays(90);
        assertThat(WatchJob.window(config,today,past).to()).isEqualTo(past.plusDays(28));
        assertThat(WatchJob.window(config,today,today).to()).isEqualTo(today);
        assertThat(config.toString()).doesNotContain("private", "kkkk");
        assertThat(config.approval()).isNull();
        env.put("DART_POLL_SECONDS","1");
        assertThatThrownBy(() -> WatchJob.Config.parse(env)).hasMessage("WATCH_CONFIG");
        env.remove("DART_POLL_SECONDS");
        env.put("DART_RIGHTS_REF","unbounded");
        assertThatThrownBy(() -> WatchJob.Config.parse(env)).hasMessage("RIGHTS_CONFIG");
    }

    @Test void restrictsKindsAndReadsRegistryStock() {
        assertThat(WatchCatalog.kind("분기보고서 (2026.09)")).isEqualTo("A003");
        assertThat(WatchCatalog.kind("반기보고서 (2026.06)")).isEqualTo("A002");
        assertThat(WatchCatalog.kind("사업보고서 (2025.12)")).isEqualTo("A001");
        assertThat(WatchCatalog.kind("[기재정정]분기보고서 (2026.09)")).isEqualTo("A");
        assertThat(WatchCatalog.kind("분기보고서 (2026.13)")).isEqualTo("A");
        assertThat(samples().client().issuer(SCOPE).stock()).isEqualTo("000001");
    }

    private DartSamples samples() {
        var source = new DartSamples();
        source.replies.put("registry", registry("<list><corp_name>테스트</corp_name><stock_code>000001</stock_code>"
                +"<corp_code>"+CORP+"</corp_code></list>"));
        source.replies.put("page1",page(1,100,1,row(R1,"사업보고서 (2025.12)","")));
        return source;
    }

    @Test @EnabledIfEnvironmentVariable(named="WATCH_TRIAL_NAME", matches="dart_test_[a-f0-9]{32}")
    void mysqlReplayAndRestrictions() throws Exception {
        var env = options();
        env.put("DART_DB_NAME",System.getenv("WATCH_TRIAL_NAME"));
        env.put("DART_DB_PASSWORD",System.getenv("WATCH_TRIAL_PASSWORD"));
        env.put("DART_DB_PORT",System.getenv("WATCH_TRIAL_PORT"));
        var cfg = WatchJob.Config.parse(env);
        var db = new JdbcTemplate(new DriverManagerDataSource(cfg.url(),cfg.user(),cfg.password()));
        var api = samples();
        var clock = Clock.fixed(Instant.parse("2026-01-01T16:00:00Z"),ZoneOffset.UTC);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM dart_report",Integer.class)).isZero();
        WatchJob.cycle(cfg, UUID.randomUUID(), api.client(), clock);
        String scope = db.queryForObject("SELECT scope_ref FROM dart_collection_batch",String.class);
        Files.copy(root.resolve(scope), root.resolve("watch/"+CORP+"/state.json"));
        api.calls.clear();
        WatchJob.cycle(cfg, UUID.randomUUID(), api.client(), clock);
        assertThat(api.calls).isEmpty();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM dart_collection_batch",Integer.class)).isOne();
        env.put("DART_RIGHTS_REF","TEST_ONLY");
        env.put("DART_RIGHTS_UNTIL","2026-01-02T16:00:00Z");
        var allowed = WatchJob.Config.parse(env);
        WatchJob.cycle(allowed,UUID.randomUUID(),api.client(),clock);
        assertThat(db.queryForObject("SELECT rights_state FROM dart_document_version",String.class)).isEqualTo("UNKNOWN");
        assertThat(db.queryForList("SELECT state FROM dart_collection_item ORDER BY id",String.class))
                .containsExactly("ACQUIRED","REUSED");
        api.replies.put(R1,document(R1,"replacement"));
        WatchJob.cycle(allowed,UUID.randomUUID(),api.client(),clock);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM dart_document_version",Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT rights_state FROM dart_document_version WHERE id=(SELECT current_version_id FROM dart_report)",String.class)).isEqualTo("ALLOWED");
        api.replies.put("page1",page(1,100,2,row(R1,"사업보고서 (2025.11)",""),row(R2,"분기보고서 (2025.09)","")));
        WatchJob.cycle(allowed,UUID.randomUUID(),api.client(),clock);
        assertThat(db.queryForList("SELECT state FROM dart_report ORDER BY id",String.class)).containsExactly("BLOCKED","VALID");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM dart_collection_item WHERE reason_code='METADATA_CONFLICT'",Integer.class)).isOne();
        api.replies.put("page1",page(1,100,1,row(R1,"사업보고서 (2025.12)","철")));
        api.replies.remove(R1);
        assertThatThrownBy(() -> WatchJob.cycle(cfg,UUID.randomUUID(),api.client(),clock)).isInstanceOf(DartFailure.class);
        assertThat(db.queryForObject("SELECT state FROM dart_report WHERE receipt_no=?",String.class,R1)).isEqualTo("WITHDRAWN");
        assertThat(db.queryForObject("SELECT state FROM dart_collection_batch ORDER BY id DESC LIMIT 1",String.class))
                .isEqualTo("PARTIAL");
    }
}
