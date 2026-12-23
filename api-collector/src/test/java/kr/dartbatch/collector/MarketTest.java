package kr.dartbatch.collector;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static kr.dartbatch.collector.DartSamples.*;

class MarketTest {
    @TempDir Path dir;
    static final Instant NOW=Instant.parse("2026-01-01T16:00:00Z");
    static final LocalDate DAY=LocalDate.parse("2026-01-02");
    static final Clock CLOCK=Clock.fixed(NOW,ZoneOffset.UTC);

    static String receipt(int i) { return "20260102%06d".formatted(i); }
    static String row(String market,int i,String stock) {
        return """
                {"corp_cls":"%s","corp_code":"%08d","corp_name":"예시%d","stock_code":"%s",
                 "rcept_no":"%s","rcept_dt":"20260102","report_nm":"분기보고서 (2025.09)"}
                """.formatted(market,i+100,i,stock,receipt(i));
    }

    static DartSamples listed() {
        var api=new DartSamples();
        api.replies.put("page1",page(1,100,4,row("Y",11,"000011"),row("K",12,"0017J0"),
                row("N",13,"000013"),row("E",14,"000014")));
        for (int i=11;i<=13;i++) api.replies.put(receipt(i),document(receipt(i),"example"));
        return api;
    }

    @Test void marketPagesKeepOnlyListedAndRequestAllIssuers() {
        var samples=listed();
        var data=samples.client().marketPage(DAY,1);
        assertThat(samples.lastQuery).doesNotContainKey("corp_code").containsEntry("pblntf_ty","A")
                .containsEntry("page_count","100").containsEntry("bgn_de","20260102").containsEntry("end_de","20260102");
        assertThat(data.rows()).extracting(OpenDartClient.Listed::market).containsExactly("Y","K","N");
        assertThat(data.rows().get(1).stock()).isEqualTo("0017J0");
        samples.replies.put("page1",page(1,100,1,row("X",15,"000015")));
        assertThatThrownBy(()->samples.client().marketPage(DAY,1)).hasMessage("UNKNOWN_MARKET");
        samples.replies.put("page1","{\"status\":\"013\"}".getBytes(UTF_8));
        assertThat(samples.client().marketPage(DAY,1).rows()).isEmpty();
        samples.replies.put("page2",page(2,100,101,row("N",16,"000016")));
        assertThat(samples.client().marketPage(DAY,2).pages()).isEqualTo(2);
    }

    @Test void dailyReservationsSurviveRestartAndIncludeTransportFailures() throws Exception {
        var samples=listed();
        samples.replies.remove("page1");
        var api=samples.client();
        api.track(new MarketBudget(dir,CLOCK,2));
        assertThatThrownBy(()->api.marketPage(DAY,1)).hasMessage("DAILY_LIMIT");
        assertThat(samples.calls).hasSize(2);
        var restarted=new MarketBudget(dir,CLOCK,2);
        assertThatThrownBy(()->restarted.reserve("page:1",1)).hasMessage("DAILY_LIMIT");
        var next=new MarketBudget(dir,Clock.offset(CLOCK,Duration.ofDays(1)),2);
        next.reserve("page:1",1);
        assertThat(next.spent()).isOne();
    }

    @Test void serverLimitsBlockSubsequentNetworkRequests() throws Exception {
        for (String code:List.of("RATE_LIMIT","DART_020")) {
            Path folder=Files.createDirectory(dir.resolve(code));
            var api=new OpenDartClient((endpoint,query)->{
                if ("RATE_LIMIT".equals(code)) DartTransport.checkStatus(429);
                return "{\"status\":\"020\"}".getBytes(UTF_8);
            },ignored->{},100);
            api.track(new MarketBudget(folder,CLOCK,100));
            assertThatThrownBy(()->api.marketPage(DAY,1)).hasMessage(code);
            var restarted=new MarketBudget(folder,Clock.offset(CLOCK,Duration.ofMinutes(59)),100);
            assertThatThrownBy(()->restarted.reserve("page:1",1)).hasMessage("COOLDOWN");
            var afterHour=new MarketBudget(folder,Clock.offset(CLOCK,Duration.ofHours(1)),100);
            if (code.equals("RATE_LIMIT")) afterHour.reserve("page:1",1);
            else {
                assertThatThrownBy(()->afterHour.reserve("page:1",1)).hasMessage("COOLDOWN");
                var midnight=Clock.fixed(DAY.plusDays(1).atStartOfDay(MarketBudget.KST).toInstant(),ZoneOffset.UTC);
                var resumed=new MarketBudget(folder,midnight,100);
                resumed.reserve("page:1",1);
                assertThat(resumed.spent()).isOne();
            }
        }
    }
}
