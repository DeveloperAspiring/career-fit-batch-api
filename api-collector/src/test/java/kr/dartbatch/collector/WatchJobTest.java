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

        // LISTED discovers Y/K/N in one query and leaves the third document pending across cycles.
        env.remove("DART_CORP_CODE");
        env.put("DART_UNIVERSE","LISTED");
        env.put("DART_WATCH_FROM","2026-01-02");
        env.put("DART_CALL_BUDGET","4");
        var market=WatchJob.Config.parse(env);
        var sample=MarketTest.listed();
        for (int cycle=0;cycle<3;cycle++) {
            sample.calls.clear();
            var client=new OpenDartClient(sample,ignored->{},market.budget());
            ListedFeed.cycle(market,client,clock);
            assertThat(sample.calls).hasSize(4-cycle);
            assertThat(sample.calls).doesNotContain("registry",MarketTest.receipt(14));
            assertThat(db.queryForObject("SELECT COUNT(*) FROM dart_collection_batch WHERE state='RUNNING'",Integer.class))
                    .isEqualTo(cycle==0?1:0);
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM dart_report WHERE corp_code IN ('00000111','00000112','00000113') AND state='VALID'",Integer.class)).isEqualTo(3);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM dart_collection_item WHERE corp_code='00000112' AND state='ACQUIRED'",Integer.class)).isOne();
        env.put("DART_UNIVERSE","SINGLE");
        env.put("DART_CORP_CODE","00000112");
        assertThat(new WatchCatalog(db,WatchJob.Config.parse(env)).lastDate()).isNull();
        env.remove("DART_CORP_CODE");
        env.put("DART_UNIVERSE","LISTED");
        sample.replies.put("page1",page(1,100,1,MarketTest.row("K",15,"000015")));
        env.put("DART_CALL_BUDGET","10");
        var retryConfig=WatchJob.Config.parse(env);
        for (int cycle=0;cycle<3;cycle++) {
            // A missing archive gets a bounded number of retries. Expire the delay in this disposable DB.
            db.update("UPDATE dart_collection_item SET next_retry_at=UTC_TIMESTAMP(6) WHERE corp_code='00000115'");
            ListedFeed.cycle(retryConfig,new OpenDartClient(sample,ignored->{},10),clock);
        }
        assertThat(db.queryForObject("SELECT state FROM dart_collection_item WHERE corp_code='00000115'",String.class)).isEqualTo("HELD");

        // More than one page with only one listed row on page two. A changed total
        // after the first pass resets the scanner without losing the discovered receipt.
        String[] excluded=java.util.stream.IntStream.range(100,200)
                .mapToObj(i->MarketTest.row("E",i,"")).toArray(String[]::new);
        sample.replies.put("page1",page(1,100,101,excluded));
        sample.replies.put("page2",page(2,100,101,MarketTest.row("N",16,"000016")));
        sample.replies.put(MarketTest.receipt(16),document(MarketTest.receipt(16),"N"));
        sample.calls.clear();
        ListedFeed.cycle(market,new OpenDartClient(sample,ignored->{},4),clock);
        assertThat(sample.calls).containsExactly("page1","page2","page1",MarketTest.receipt(16));
        sample.replies.put("page2",page(2,100,102,MarketTest.row("N",16,"000016"),MarketTest.row("Y",17,"000017")));
        sample.replies.put(MarketTest.receipt(17),document(MarketTest.receipt(17),"Y"));
        ListedFeed.cycle(market,new OpenDartClient(sample,ignored->{},4),clock);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM dart_collection_item WHERE corp_code IN ('00000116','00000117') AND state='ACQUIRED'",Integer.class)).isEqualTo(2);
        // The last request can fail transiently. A budget stop must not turn that receipt into HELD.
        sample.replies.put("page1",page(1,100,2,MarketTest.row("N",18,"000018"),MarketTest.row("Y",19,"000019")));
        sample.replies.put(MarketTest.receipt(18),document(MarketTest.receipt(18),"N"));
        ListedFeed.cycle(market,new OpenDartClient(sample,ignored->{},4),clock);
        assertThat(db.queryForObject("SELECT state FROM dart_collection_item WHERE corp_code='00000119'",String.class)).isEqualTo("PENDING");
        sample.replies.put(MarketTest.receipt(19),document(MarketTest.receipt(19),"Y"));
        ListedFeed.cycle(market,new OpenDartClient(sample,ignored->{},4),clock);
        assertThat(db.queryForObject("SELECT state FROM dart_collection_item WHERE corp_code='00000119'",String.class)).isEqualTo("ACQUIRED");

        // An append between pages must not restart the first pass at page one.
        sample.replies.put("page1",page(1,100,101,excluded));
        sample.replies.put("page2",page(2,100,201,excluded));
        sample.replies.put("page3",page(3,100,201,MarketTest.row("K",20,"000020")));
        sample.replies.put(MarketTest.receipt(20),document(MarketTest.receipt(20),"K"));
        sample.calls.clear();
        ListedFeed.cycle(market,new OpenDartClient(sample,ignored->{},4),clock);
        assertThat(sample.calls).containsExactly("page1","page2","page3",MarketTest.receipt(20));
        // The first server limit persists. Neither this job nor its next run fails.
        sample.replies.put("page1","{\"status\":\"020\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        sample.calls.clear();
        for (int cycle=0;cycle<2;cycle++)
            ListedFeed.cycle(market,new OpenDartClient(sample,ignored->{},4),clock);
        assertThat(sample.calls).containsExactly("page1");
    }
}
