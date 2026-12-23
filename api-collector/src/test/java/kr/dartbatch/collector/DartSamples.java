package kr.dartbatch.collector;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;

final class DartSamples implements DartTransport {
    static final String CORP = "00000001";
    static final String R1 = "20260101000001";
    static final String R2 = "20260102000002";
    static final String R3 = "20260103000003";
    static final OpenDartClient.Scope SCOPE = new OpenDartClient.Scope(CORP,
            LocalDate.parse("2026-01-01"), LocalDate.parse("2026-01-31"), "");

    final List<String> calls = new ArrayList<>();
    final List<Integer> delays = new ArrayList<>();
    final Map<String, byte[]> replies = new java.util.HashMap<>();
    Map<String, String> lastQuery;

    DartSamples() {
        replies.put("registry", registry("<list><corp_name>가상법인</corp_name><corp_code>" + CORP + "</corp_code></list>"));
        replies.put("page1", page(1, 100, 1, row(R1, "사업보고서", "")));
        replies.put(R1, document(R1, "first"));
        replies.put(R2, document(R2, "second"));
        replies.put(R3, document(R3, "third"));
    }

    OpenDartClient client() {
        return new OpenDartClient(this, delays::add, 100);
    }

    @Override
    public byte[] get(Endpoint endpoint, Map<String, String> query) throws IOException {
        lastQuery = query;
        String key = switch (endpoint) {
            case CORPORATIONS -> "registry";
            case LIST -> "page" + query.get("page_no");
            case DOCUMENT -> query.get("rcept_no");
        };
        calls.add(key);
        if (!replies.containsKey(key)) throw new IOException("secret-marker");
        return replies.get(key);
    }

    static String row(String id, String title, String remarks) {
        return """
                {"corp_code":"%s","report_nm":"%s","rcept_no":"%s","rcept_dt":"%s","rm":"%s"}
                """.formatted(CORP, title, id, id.substring(0, 8), remarks);
    }

    static byte[] page(int number, int size, int total, String... rows) {
        return """
                {"status":"000","page_no":%d,"page_count":"%d","total_count":%d,"total_page":%d,"list":[%s]}
                """.formatted(number, size, total, Math.ceilDiv(total, size), String.join(",", rows)).getBytes(UTF_8);
    }

    static byte[] registry(String rows) {
        return zip("CORPCODE.xml", "<result>" + rows + "</result>");
    }

    static byte[] document(String receipt, String body) {
        return zip(receipt + ".xml", "<DOCUMENT>" + body + "</DOCUMENT>");
    }

    static byte[] zip(String... pairs) {
        var result = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(result)) {
            for (int i = 0; i < pairs.length; i += 2) {
                zip.putNextEntry(new ZipEntry(pairs[i]));
                zip.write(pairs[i + 1].getBytes(UTF_8));
                zip.closeEntry();
            }
        } catch (IOException ex) {
            throw new AssertionError(ex);
        }
        return result.toByteArray();
    }
}
