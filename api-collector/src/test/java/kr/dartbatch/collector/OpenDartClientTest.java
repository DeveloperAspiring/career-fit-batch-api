package kr.dartbatch.collector;

import java.util.ArrayList;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import static java.nio.charset.StandardCharsets.UTF_8;
import static kr.dartbatch.collector.DartSamples.*;
import static org.assertj.core.api.Assertions.*;

class OpenDartClientTest {
    private final DartSamples source = new DartSamples();
    private final OpenDartClient api = source.client();

    @Test
    void resolvesOnlyAnUnambiguousIssuer() {
        assertThat(api.issuer(SCOPE).name()).isEqualTo("가상법인");
        String duplicate = "<list><corp_code>00000001</corp_code><corp_name>A</corp_name></list>";
        source.replies.put("registry", registry(duplicate.repeat(2)));
        assertThatThrownBy(() -> api.issuer(SCOPE)).hasMessage("AMBIGUOUS_ISSUER");
        source.replies.put("registry", registry(""));
        assertThatThrownBy(() -> api.issuer(SCOPE)).hasMessage("UNKNOWN_ISSUER");
    }

    @Test
    void includesAllReportsAndTracksPages() {
        source.replies.put("page1", page(1, 1, 2, row(R1, "사업보고서", "정")));
        source.replies.put("page2", page(2, 1, 2, row(R2, "[기재정정]사업보고서", "")));
        var progress = new ArrayList<Integer>();
        var list = api.listings(SCOPE, 1, (total, seen) -> progress.add(seen));
        assertThat(progress).containsExactly(1, 2);
        assertThat(list.notices()).extracting(OpenDartClient.Notice::receipt).containsExactly(R1, R2);
        assertThat(source.lastQuery).containsEntry("last_reprt_at", "N").containsEntry("corp_code", CORP)
                .containsEntry("bgn_de", "20260101").containsEntry("end_de", "20260131")
                .doesNotContainKeys("crtfc_key", "pblntf_ty");
    }

    @Test
    void rejectsOverlapMissingRowsAndCountDrift() {
        String one = row(R1, "원본", "");
        source.replies.put("page1", page(1, 1, 2, one));
        source.replies.put("page2", page(2, 1, 2, one));
        assertThatThrownBy(this::list).hasMessage("DUPLICATE_RECEIPT");
        for (byte[] bad : new byte[][]{page(2, 1, 2), page(2, 1, 3, one),
                page(1, 1, 2, one), "{\"status\":\"013\"}".getBytes(UTF_8)}) {
            source.replies.put("page2", bad);
            assertThatThrownBy(this::list).hasMessage("PAGE_DRIFT");
        }
    }

    private OpenDartClient.Listing list() {
        return api.listings(SCOPE, 1, (expected, received) -> {});
    }

    @Test
    void distinguishesEmptyResultsFromInvalidScope() {
        source.replies.put("page1", "{\"status\":\"013\"}".getBytes(UTF_8));
        assertThat(list().notices()).isEmpty();
        source.replies.put("page1", page(1, 1, 1, row(R1, "보고서", "").replace(CORP, "12345678")));
        assertThatThrownBy(this::list).hasMessage("ISSUER_CONFLICT");
        source.replies.put("page1", page(1, 1, 1, row("20260201000001", "보고서", "")));
        assertThatThrownBy(this::list).hasMessage("OUT_OF_RANGE");
    }

    @Test
    void hashesExactMemberWithoutRewritingBody() {
        String original = "<DOCUMENT>R&D</DOCUMENT>";
        var archive = zip("other.xml", "<other/>", R1 + ".xml", original);
        source.replies.put(R1, archive);
        var doc = api.document(R1);
        assertThat(doc.contentHash()).isEqualTo(DartArchive.hash(original.getBytes(UTF_8)));
        assertThat(doc.archiveHash()).isEqualTo(DartArchive.hash(archive));
        assertThat(doc.zip()).isEqualTo(archive);
    }

    @Test
    void rejectsCorruptionTraversalDoctypeAndAmbiguousMembers() {
        String file = R1 + ".xml";
        for (byte[] bytes : new byte[][]{document(R2, "different"), Arrays.copyOf(document(R1, "x"), 33),
                zip(file, "<DOCUMENT/>", "../bad", "bad"), zip(file, "<DOCUMENT/>", R1 + ".XML", "x"),
                zip(file, "<!DOCTYPE DOCUMENT [<!ENTITY x 'x'>]><DOCUMENT>&x;</DOCUMENT>"),
                zip(file, "<DOCUMENT>truncated"), zip(file, "<result/>")}) {
            source.replies.put(R1, bytes);
            assertThatThrownBy(() -> api.document(R1)).isInstanceOf(DartFailure.class);
        }
        assertThatThrownBy(() -> DartArchive.member(zip(file, "x"), file, 0)).hasMessage("ARCHIVE_LIMIT");
    }

    @Test
    void rejectsLocalHeaderAliasAndBadChecksum() {
        byte[] archive = document(R1, "normal");
        // ZIP local-file header's first filename byte. Central directory is unchanged.
        archive[30] = '9';
        source.replies.put(R1, archive);
        assertThatThrownBy(() -> api.document(R1)).hasMessage("HEADER_MISMATCH");
        byte[] damaged = document(R1, "normal");
        damaged[30 + R1.length() + 4 + 2] ^= 1;
        source.replies.put(R1, damaged);
        assertThatThrownBy(() -> api.document(R1)).isInstanceOf(DartFailure.class);
    }

    @Test
    void boundsTransientRetriesAndDoesNotExposePayloads() {
        source.replies.remove(R1);
        assertThatThrownBy(() -> api.document(R1)).hasMessage("NETWORK").hasNoCause();
        assertThat(source.delays).containsExactly(1, 2, 3);
        source.replies.put(R1, "<result><status>800</status></result>".getBytes(UTF_8));
        assertThatThrownBy(() -> api.document(R1)).hasMessage("DART_800");
        source.replies.put(R1, "<result><status>014</status></result>".getBytes(UTF_8));
        assertThatThrownBy(() -> api.document(R1)).hasMessage("DART_014");
        assertThat(source.calls).hasSize(7);
    }

    @Test
    void constructsFixedOriginRequestsWithoutContactingTheNetwork() {
        for (var endpoint : DartTransport.Endpoint.values()) {
            var uri = DartTransport.request(endpoint, java.util.Map.of("rcept_no", "value&unexpected=1"), "x".repeat(40));
            assertThat(uri.getScheme()).isEqualTo("https");
            assertThat(uri.getHost()).isEqualTo("opendart.fss.or.kr");
            assertThat(uri.getPath()).isEqualTo("/api/" + endpoint.path);
            assertThat(uri.getRawQuery()).endsWith("&rcept_no=value%26unexpected%3D1");
        }
        assertThatThrownBy(() -> DartTransport.request(DartTransport.Endpoint.LIST,
                java.util.Map.of("crtfc_key", "unexpected"), "x".repeat(40))).hasMessage("INVALID_PARAMETER");
    }

    @Test
    void stopsAtQuotaAndRejectsRedirects() {
        source.replies.put("page1", "{\"status\":\"020\",\"message\":\"secret-marker\"}".getBytes(UTF_8));
        assertThatThrownBy(this::list).hasMessage("DART_020").hasNoCause();
        assertThat(source.calls).hasSize(1);
        assertThatThrownBy(() -> DartTransport.checkStatus(302)).hasMessage("HTTP_REJECTED");
        assertThatThrownBy(() -> DartTransport.checkStatus(429)).hasMessage("RATE_LIMIT");
        assertThatThrownBy(() -> DartTransport.https("secret-marker")).hasMessage("INVALID_KEY");
        var limited = new OpenDartClient(source, ignored -> {}, 1);
        limited.issuer(SCOPE);
        assertThatThrownBy(() -> limited.document(R1)).hasMessage("BUDGET");
    }
}
