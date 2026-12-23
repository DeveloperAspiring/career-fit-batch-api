package kr.dartbatch.collector;

import java.time.Clock;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import kr.dartbatch.collector.CollectionHistory.*;
import kr.dartbatch.collector.OpenDartClient.Listing;
import kr.dartbatch.collector.OpenDartClient.Notice;

import static java.nio.charset.StandardCharsets.UTF_8;
import static kr.dartbatch.collector.DartFailure.require;

final class CollectionRun {
    private final OpenDartClient api;
    private final LocalCollectionStore store;
    private final Clock clock;

    CollectionRun(OpenDartClient api, LocalCollectionStore store, Clock clock) {
        this.api = api;
        this.store = store;
        this.clock = clock;
    }

    Batch run(UUID runId, Request request) {
        return store.locked(history -> collect(history, runId.toString(), request));
    }

    private Batch collect(CollectionHistory history, String id, Request request) {
        String key = DartArchive.hash((id + "/" + request.source() + "/" + request.scope()
                + "/" + new TreeMap<>(request.links())).getBytes(UTF_8));
        Batch batch = history.batches.get(id);
        if (batch == null) {
            batch = new Batch();
            batch.request = request;
            batch.requestKey = key;
            batch.startedAt = clock.instant();
            history.batches.put(id, batch);
        } else {
            require(request.equals(batch.request) && key.equals(batch.requestKey), "REQUEST_CONFLICT");
            if (batch.state == State.COMPLETE) {
                require(batch.listed && batch.expectedPages != null && batch.receivedPages == batch.expectedPages
                        && batch.items.values().stream().allMatch(item -> item.state == ItemState.ACQUIRED),
                        "INVALID_STATE");
                verifyObjects(batch);
                return batch;
            }
            // A newer run may already have advanced the current version for this issuer.
            boolean seen = false;
            for (var entry : history.batches.entrySet()) {
                if (seen && request.scope().corp().equals(entry.getValue().request.scope().corp()))
                    throw new DartFailure("STALE_RUN");
                if (id.equals(entry.getKey())) seen = true;
            }
        }

        // An explicitly retried terminal run gets a fresh retry budget. A crash does not.
        if (batch.state != State.RUNNING) batch.interruptedRetries.clear();
        batch.state = State.RUNNING;
        batch.failureCode = null;
        batch.endedAt = null;
        batch.expectedPages = null;
        batch.receivedPages = 0;
        store.save(history);
        try {
            acquire(history, batch);
        } catch (DartFailure failure) {
            if (failure.code.startsWith("STORAGE") || "INTERRUPTED".equals(failure.code)) throw failure;
            return finish(history, batch, failure.code);
        }
        // Isolate changes to the catalog until every reference has passed validation.
        var next = new CollectionHistory();
        next.batches = history.batches;
        next.reports = OpenDartClient.JSON.readValue(OpenDartClient.JSON.writeValueAsBytes(history.reports),
                new tools.jackson.core.type.TypeReference<Map<String, Report>>() {});
        try {
            next.apply(batch);
        } catch (DartFailure failure) {
            return finish(history, batch, failure.code);
        }
        String failure = batch.items.values().stream().filter(item -> item.state != ItemState.ACQUIRED)
                .map(item -> item.reason).findFirst().orElse(null);
        return finish(next, batch, failure);
    }

    private void acquire(CollectionHistory history, Batch batch) {
        api.track(new OpenDartClient.Calls() {
            @Override
            public int previous(String target) {
                return batch.interruptedRetries.getOrDefault(target, 0);
            }

            @Override
            public void reserve(String target, int attempt) {
                batch.interruptedRetries.put(target, attempt);
                batch.calls.add(new Call(target, attempt, clock.instant(), null, "UNKNOWN"));
                store.save(history);
            }

            @Override
            public void record(String target, int attempt, String outcome) {
                int last = batch.calls.size() - 1;
                var pending = batch.calls.get(last);
                batch.calls.set(last, new Call(target, attempt, pending.startedAt(), clock.instant(), outcome));
                if ("OK".equals(outcome)) batch.interruptedRetries.remove(target);
                else {
                    batch.interruptedRetries.put(target, attempt);
                    store.save(history);
                }
            }
        });
        var scope = batch.request.scope();
        batch.issuer = api.issuer(scope);
        Listing first = api.listings(scope, 100, (expected, received) -> {
            batch.expectedPages = expected;
            batch.receivedPages = received;
            store.save(history);
        });
        var snapshot = index(first);
        blockMarkedReports(history, batch, snapshot);
        if (batch.listed) {
            var previous = new TreeMap<String, Notice>();
            batch.items.forEach((key, value) -> previous.put(key, value.notice));
            require(previous.equals(snapshot), "LIST_CHANGED");
        }
        for (var notice : snapshot.values()) {
            var item = batch.items.computeIfAbsent(notice.receipt(), ignored -> new Item());
            item.notice = notice;
        }
        batch.listed = true;
        store.save(history);

        for (var item : batch.items.values()) {
            if (item.state == ItemState.ACQUIRED) continue;
            var started = clock.instant();
            try {
                var document = api.document(item.notice.receipt());
                store.preserve(document);
                item.archiveHash = document.archiveHash();
                item.contentHash = document.contentHash();
                item.acquiredAt = clock.instant();
                item.attempts.add(new Attempt(started, "000"));
                item.state = ItemState.ACQUIRED;
                item.reason = null;
            } catch (DartFailure failure) {
                item.reason = failure.code;
                item.attempts.add(new Attempt(started, failure.code));
                item.state = failure.temporary() || failure.stopBatch() ? ItemState.FAILED : ItemState.HELD;
                if (failure.stopBatch()) throw failure;
            }
            store.save(history);
        }
        var last = api.listings(scope, 100, (expected, received) -> {});
        var verified = index(last);
        blockMarkedReports(history, batch, verified);
        require(snapshot.equals(verified), "LIST_CHANGED");
        verifyObjects(batch);
    }

    private void blockMarkedReports(CollectionHistory history, Batch batch, Map<String, Notice> snapshot) {
        snapshot.values().forEach(history::checkOwnership);
        boolean changed = false;
        for (var notice : snapshot.values()) {
            if (notice.remarks().contains("철") || notice.remarks().contains("정")) {
                batch.marks.merge(notice.receipt(), notice, (a,b) -> a.remarks().contains("철") ? a : b);
            }
            Report existing = history.reports.get(notice.receipt());
            if (existing == null || existing.status != Status.VALID) continue;
            boolean withdrawal = notice.remarks().contains("철");
            if (!withdrawal && !notice.remarks().contains("정")) continue;
            existing.status = Status.BLOCKED;
            existing.reason = withdrawal ? "WITHDRAWAL_PENDING" : "CORRECTION_PENDING";
            changed = true;
        }
        if (changed) store.save(history);
    }

    private static Map<String, Notice> index(Listing listing) {
        var map = new TreeMap<String, Notice>();
        for (var notice : listing.notices()) map.put(notice.receipt(), notice);
        return map;
    }

    private void verifyObjects(Batch batch) {
        for (var entry : batch.items.entrySet()) {
            var item = entry.getValue();
            require(entry.getKey().equals(item.notice.receipt()) && item.notice.corp().equals(batch.request.scope().corp()),
                    "INVALID_STATE");
            if (item.state == ItemState.ACQUIRED) {
                require(item.acquiredAt != null && item.contentHash != null, "INVALID_STATE");
                store.verifyReceipt(item);
            }
        }
    }

    private Batch finish(CollectionHistory history, Batch batch, String failure) {
        batch.endedAt = clock.instant();
        batch.failureCode = failure;
        if (failure == null) batch.state = State.COMPLETE;
        else {
            batch.failures.add(failure);
            batch.state = batch.receivedPages > 0 || batch.listed ? State.PARTIAL : State.FAILED;
        }
        store.save(history);
        return batch;
    }
}
