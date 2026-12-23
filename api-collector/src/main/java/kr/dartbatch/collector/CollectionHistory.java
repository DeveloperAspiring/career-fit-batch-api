package kr.dartbatch.collector;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import kr.dartbatch.collector.OpenDartClient.Issuer;
import kr.dartbatch.collector.OpenDartClient.Notice;
import kr.dartbatch.collector.OpenDartClient.Scope;

import static kr.dartbatch.collector.DartFailure.require;

final class CollectionHistory {
    public int format = 1;
    public Map<String, Batch> batches = new LinkedHashMap<>();
    public Map<String, Report> reports = new LinkedHashMap<>();

    record Evidence(String previousReceipt, String evidenceId) {
        Evidence {
            require(previousReceipt != null && previousReceipt.matches("[0-9]{14}")
                    && evidenceId != null && evidenceId.matches("[A-Za-z0-9_-]{1,64}"), "INVALID_EVIDENCE");
        }
    }

    record Request(Scope scope, String source, Map<String, Evidence> links) {
        Request {
            links = Map.copyOf(links);
            links.forEach((receipt, link) -> require(receipt.matches("[0-9]{14}")
                    && !receipt.equals(link.previousReceipt()), "INVALID_EVIDENCE"));
        }
    }

    enum State { RUNNING, COMPLETE, PARTIAL, FAILED }
    enum ItemState { PENDING, ACQUIRED, FAILED, HELD }
    enum Change { ORIGINAL, CORRECTION, WITHDRAWAL }
    enum Status { PENDING, VALID, HELD, SUPERSEDED, WITHDRAWN, BLOCKED }

    record Call(String target, int attempt, Instant startedAt, Instant finishedAt, String outcome) {}

    static final class Batch {
        public List<Call> calls = new ArrayList<>();
        public Map<String, Integer> interruptedRetries = new LinkedHashMap<>();
        public Request request;
        public String requestKey;
        public Instant startedAt;
        public Instant endedAt;
        public State state;
        public Issuer issuer;
        public Integer expectedPages;
        public int receivedPages;
        public boolean listed;
        public String failureCode;
        public List<String> failures = new ArrayList<>();
        public Map<String, Notice> marks = new LinkedHashMap<>();
        public Map<String, Item> items = new LinkedHashMap<>();
    }

    record Attempt(Instant attemptedAt, String result) {}

    static final class Item {
        public Notice notice;
        public List<Attempt> attempts = new ArrayList<>();
        public ItemState state = ItemState.PENDING;
        public Instant acquiredAt;
        public String archiveHash;
        public String contentHash;
        public String reason;
    }

    record Version(String archiveHash, Instant firstAcquiredAt, String rightsState) {}

    static final class Report {
        public String corp;
        public String current;
        public Change change;
        public Evidence previous;
        public Status status;
        public String reason;
        public Map<String, Version> versions = new LinkedHashMap<>();
    }

    void checkOwnership(Notice notice) {
        Report known = reports.get(notice.receipt());
        require(known == null || known.corp.equals(notice.corp()), "ISSUER_CONFLICT");
    }

    // Publish the entire validated snapshot together. An exception discards these in-memory mutations.
    void apply(Batch batch) {
        for (var item : batch.items.values()) {
            Notice n = item.notice;
            checkOwnership(n);
            Report report = reports.computeIfAbsent(n.receipt(), ignored -> new Report());
            report.corp = n.corp();
            Change type = classify(n.title());
            require(report.change == null || report.change == type, "CHANGE_CONFLICT");
            report.change = type;
            if (item.state == ItemState.ACQUIRED) {
                report.versions.putIfAbsent(item.contentHash, new Version(item.archiveHash, item.acquiredAt, "UNKNOWN"));
                report.current = item.contentHash;
            }
            if (report.status != Status.WITHDRAWN && report.status != Status.SUPERSEDED) {
                if (n.remarks().contains("철")) set(report, Status.WITHDRAWN, "WITHDRAWAL_MARK");
                else if (n.remarks().contains("정")) set(report, Status.BLOCKED, "CORRECTION_MARK");
                else if (report.status != Status.BLOCKED) {
                    if (report.current == null) set(report, Status.PENDING, "MISSING_ORIGINAL");
                    else if (type != Change.ORIGINAL && report.previous == null)
                        set(report, Status.HELD, "UNVERIFIED_PREVIOUS");
                    else set(report, Status.VALID, null);
                }
            }
        }
        for (var entry : batch.request.links().entrySet()) {
            String receipt = entry.getKey();
            Evidence link = entry.getValue();
            var report = reports.get(receipt);
            var previous = reports.get(link.previousReceipt());
            require(batch.items.containsKey(receipt) && report != null && report.change != Change.ORIGINAL
                    && previous != null && previous.corp.equals(report.corp)
                    && link.previousReceipt().compareTo(receipt) < 0
                    && (report.previous == null || report.previous.equals(link)), "INVALID_LINEAGE");
            report.previous = link;
            if (report.status == Status.HELD && report.current != null) set(report, Status.VALID, null);
            if (report.change == Change.WITHDRAWAL) set(previous, Status.WITHDRAWN, "VERIFIED_WITHDRAWAL");
            else if (previous.status != Status.WITHDRAWN) set(previous, Status.SUPERSEDED, "VERIFIED_CORRECTION");
        }
    }

    private static void set(Report report, Status status, String reason) {
        report.status = status;
        report.reason = reason;
    }

    static Change classify(String title) {
        String name = title.strip();
        if (name.startsWith("철회신고") || name.startsWith("철회간주") || name.startsWith("[철회]"))
            return Change.WITHDRAWAL;
        if (name.startsWith("[기재정정]") || name.startsWith("[첨부정정]") || name.startsWith("[정정]"))
            return Change.CORRECTION;
        return Change.ORIGINAL;
    }
}
