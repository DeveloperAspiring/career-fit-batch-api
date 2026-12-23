package kr.dartbatch.collector;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.IntConsumer;

import kr.dartbatch.collector.DartTransport.Endpoint;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static kr.dartbatch.collector.DartFailure.require;

final class OpenDartClient {
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final DateTimeFormatter BASIC = DateTimeFormatter.BASIC_ISO_DATE;

    record Scope(String corp, LocalDate from, LocalDate to, String type) {
        Scope {
            require(corp != null && corp.matches("[0-9]{8}") && from != null && to != null
                    && !to.isBefore(from) && type != null && type.matches("[A-J]?"), "INVALID_SCOPE");
        }
    }

    record Issuer(String name, String registryHash, String stock) {}
    record Notice(String corp, String receipt, LocalDate date, String title, String remarks) {}
    record Listing(int pages, List<Notice> notices) {}
    record Document(byte[] zip, String archiveHash, String contentHash) {}

    private final DartTransport transport;
    private final IntConsumer delay;
    private int remaining;
    private Calls calls = new Calls() {};

    interface Calls {
        default int previous(String target) { return 0; }
        default void reserve(String target, int attempt) {}
        default void record(String target, int attempt, String outcome) {}
    }

    void track(Calls calls) {
        this.calls = calls;
    }

    OpenDartClient(DartTransport transport, IntConsumer delay, int budget) {
        this.transport = transport;
        this.delay = delay;
        this.remaining = budget;
    }

    Issuer issuer(Scope scope) {
        return fetch(Endpoint.CORPORATIONS, Map.of(), bytes -> {
            checkArchive(bytes);
            byte[] xml = DartArchive.member(bytes, "CORPCODE.xml", 100);
            return DartArchive.issuer(xml, scope.corp(), DartArchive.hash(bytes));
        });
    }

    Listing listings(Scope scope, int pageSize, PageObserver observer) {
        require(pageSize >= 1 && pageSize <= 100, "INVALID_PAGE_SIZE");
        var rows = new LinkedHashMap<String, Notice>();
        int expected = -1;
        for (int page = 1; ; page++) {
            var query = new LinkedHashMap<String, String>();
            query.put("corp_code", scope.corp());
            query.put("bgn_de", BASIC.format(scope.from()));
            query.put("end_de", BASIC.format(scope.to()));
            if (!scope.type().isEmpty()) query.put("pblntf_ty", scope.type());
            query.put("last_reprt_at", "N");
            query.put("sort", "date");
            query.put("sort_mth", "asc");
            query.put("page_no", String.valueOf(page));
            query.put("page_count", String.valueOf(pageSize));
            var body = fetch(Endpoint.LIST, query, OpenDartClient::listResponse);
            if ("013".equals(text(body, "status"))) {
                require(page == 1 && (!body.has("list") || body.get("list").isArray() && body.get("list").isEmpty())
                        && (!body.has("total_count") || count(body, "total_count") == 0), "PAGE_DRIFT");
                observer.accept(0, 0);
                return new Listing(0, List.of());
            }
            int total = count(body, "total_count");
            int pages = count(body, "total_page");
            require(total > 0 && pages <= 99999 && pages == Math.ceilDiv(total, pageSize)
                    && count(body, "page_no") == page && count(body, "page_count") == pageSize
                    && (expected < 0 || total == expected), "PAGE_DRIFT");
            expected = total;
            var list = body.path("list");
            require(list.isArray() && list.size() == Math.min(pageSize, total - rows.size()), "PAGE_DRIFT");
            for (var node : list) {
                var notice = notice(node, scope);
                require(rows.putIfAbsent(notice.receipt(), notice) == null, "DUPLICATE_RECEIPT");
            }
            observer.accept(pages, page);
            if (page == pages) {
                require(rows.size() == total, "PAGE_DRIFT");
                return new Listing(pages, List.copyOf(rows.values()));
            }
        }
    }

    record Listed(Notice notice, String market, String name, String stock) {}
    record MarketPage(int total, int pages, List<Listed> rows) {}

    int remaining() { return remaining; }
    void limit(int cap) { remaining = Math.min(remaining,cap); }

    MarketPage marketPage(LocalDate day, int page) {
        require(page > 0, "INVALID_PAGE");
        String date = BASIC.format(day);
        var query = Map.of("bgn_de",date, "end_de",date, "pblntf_ty","A", "last_reprt_at","N",
                "sort","date", "sort_mth","asc", "page_no",Integer.toString(page), "page_count","100");
        var body = fetch(Endpoint.LIST,query,OpenDartClient::listResponse);
        if ("013".equals(text(body,"status"))) {
            require(page == 1 && (!body.has("list") || body.path("list").isArray() && body.path("list").isEmpty())
                    && (!body.has("total_count") || count(body,"total_count")==0), "PAGE_DRIFT");
            return new MarketPage(0,0,List.of());
        }
        int total = count(body,"total_count"), pages = count(body,"total_page");
        var rows = body.path("list");
        require(total>0 && total<=100000 && pages==Math.ceilDiv(total,100) && page<=pages
                && count(body,"page_no")==page && count(body,"page_count")==100
                && rows.isArray() && rows.size()==Math.min(100,total-100*(page-1)), "PAGE_DRIFT");
        var result = new java.util.ArrayList<Listed>();
        for (var row: rows) {
            String market = text(row,"corp_cls");
            if ("E".equals(market)) continue;
            require(market.matches("[YKN]"), "UNKNOWN_MARKET");
            String corp = text(row,"corp_code"), name = text(row,"corp_name").strip();
            String stock = row.path("stock_code").asString("").strip();
            require(!name.isBlank() && name.length()<=512, "INVALID_ISSUER");
            var n = notice(row,new Scope(corp,day,day,"A"));
            result.add(new Listed(n,market,name,stock));
        }
        return new MarketPage(total,pages,List.copyOf(result));
    }

    interface PageObserver {
        void accept(int expected, int received);
    }

    Document document(String receipt) {
        require(receipt.matches("[0-9]{14}"), "INVALID_RECEIPT");
        return fetch(Endpoint.DOCUMENT, Map.of("rcept_no", receipt), bytes -> {
            checkArchive(bytes);
            return inspect(bytes, receipt);
        });
    }

    static Document inspect(byte[] bytes, String receipt) {
        byte[] xml = DartArchive.member(bytes, receipt + ".xml", 64);
        DartArchive.checkDocument(xml);
        return new Document(bytes, DartArchive.hash(bytes), DartArchive.hash(xml));
    }

    private static Notice notice(JsonNode row, Scope scope) {
        String corp = text(row, "corp_code");
        String receipt = text(row, "rcept_no");
        String date = text(row, "rcept_dt");
        String title = text(row, "report_nm");
        String remarks = row.hasNonNull("rm") ? text(row, "rm") : "";
        require(scope.corp().equals(corp), "ISSUER_CONFLICT");
        require(receipt.matches("[0-9]{14}") && date.matches("[0-9]{8}") && receipt.startsWith(date)
                && !title.isBlank() && title.length() <= 512 && remarks.length() <= 64, "INVALID_RECEIPT");
        try {
            var parsed = LocalDate.parse(date, BASIC);
            require(!parsed.isBefore(scope.from()) && !parsed.isAfter(scope.to()), "OUT_OF_RANGE");
            return new Notice(corp, receipt, parsed, title, remarks);
        } catch (DateTimeParseException ex) {
            throw new DartFailure("INVALID_DATE");
        }
    }

    private static JsonNode listResponse(byte[] bytes) {
        try {
            var node = JSON.readTree(bytes);
            String status = text(node, "status");
            if (!status.equals("013") && !status.equals("000")) failStatus(status);
            return node;
        } catch (JacksonException ex) {
            throw new DartFailure("INVALID_JSON");
        }
    }

    private static String text(JsonNode node, String name) {
        require(node != null && node.path(name).isString(), "INVALID_RESPONSE");
        return node.get(name).stringValue();
    }

    private static int count(JsonNode node, String name) {
        var value = node.path(name);
        if (value.isString() && value.stringValue().matches("[0-9]{1,8}"))
            return Integer.parseInt(value.stringValue());
        require(value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0, "INVALID_COUNT");
        return value.intValue();
    }

    private static void checkArchive(byte[] bytes) {
        if (bytes.length < 2 || bytes[0] != 'P' || bytes[1] != 'K') {
            if (bytes[0] == '{') failStatus(text(listResponse(bytes), "status"));
            failStatus(DartArchive.errorCode(bytes));
        }
    }

    private static void failStatus(String status) {
        require(status.matches("[0-9]{3}") && !"000".equals(status), "INVALID_RESPONSE");
        throw new DartFailure("DART_" + status);
    }

    private <T> T fetch(Endpoint endpoint, Map<String, String> query, Function<byte[], T> decoder) {
        String target = switch (endpoint) {
            case DOCUMENT -> query.get("rcept_no");
            case LIST -> "page:" + query.get("page_no");
            case CORPORATIONS -> "registry";
        };
        for (int attempt = calls.previous(target) + 1; ; attempt++) {
            require(attempt <= 3, "RETRY_EXHAUSTED");
            require(remaining > 0, "BUDGET");
            remaining--;
            delay.accept(attempt);
            calls.reserve(target, attempt);
            try {
                byte[] bytes;
                try {
                    bytes = transport.get(endpoint, Map.copyOf(query));
                } catch (IOException ex) {
                    throw new DartFailure("NETWORK");
                }
                require(bytes.length > 0 && bytes.length <= endpoint.maximum, "RESPONSE_LIMIT");
                var result = decoder.apply(bytes);
                calls.record(target, attempt, "OK");
                return result;
            } catch (DartFailure failure) {
                calls.record(target, attempt, failure.code);
                if (!failure.temporary() || attempt == 3) throw failure;
            }
        }
    }
}
