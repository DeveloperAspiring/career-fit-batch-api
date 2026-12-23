package kr.dartbatch.collector;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import kr.dartbatch.collector.CollectionHistory.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static kr.dartbatch.collector.DartSamples.*;
import static org.assertj.core.api.Assertions.*;

class CollectionRunTest {
    @TempDir Path root;
    private final DartSamples source = new DartSamples();
    private final UUID id = UUID.randomUUID();
    private final Request request = new Request(SCOPE, "fixture", Map.of());

    private LocalCollectionStore store() { return new LocalCollectionStore(root); }

    private CollectionRun runWith(OpenDartClient client) {
        return new CollectionRun(client, store(), Clock.systemUTC());
    }

    private Batch collect() { return runWith(source.client()).run(id, request); }

    private Map<String, Report> reports() {
        return store().locked(history -> history.reports);
    }

    private void rows(String... records) {
        source.replies.put("page1", page(1, 100, records.length, records));
    }

    @Test
    void repeatsCompletedRunWithoutExternalCallsAndRejectsScopeReuse() {
        var batch = collect();
        assertThat(batch.state).isEqualTo(State.COMPLETE);
        assertThat(batch.expectedPages).isEqualTo(1);
        assertThat(batch.receivedPages).isEqualTo(1);
        assertThat(source.calls).containsExactly("registry", "page1", R1, "page1");
        source.calls.clear();
        assertThat(collect().items.get(R1).acquiredAt).isEqualTo(batch.items.get(R1).acquiredAt);
        assertThat(source.calls).isEmpty();
        assertThatThrownBy(() -> runWith(source.client()).run(id, new Request(SCOPE, "other", Map.of())))
                .hasMessage("REQUEST_CONFLICT");
    }

    @Test
    void sameXmlInAnotherZipKeepsOneVersionButPreservesBothAcquisitions() {
        var original = collect().items.get(R1);
        source.replies.put(R1, zip("extra.txt", "attachment", R1 + ".xml", "<DOCUMENT>first</DOCUMENT>"));
        var second = runWith(source.client()).run(UUID.randomUUID(), request).items.get(R1);
        assertThat(second.archiveHash).isNotEqualTo(original.archiveHash);
        assertThat(second.contentHash).isEqualTo(original.contentHash);
        assertThat(second.acquiredAt).isNotNull();
        assertThat(reports().get(R1).versions).hasSize(1);
        source.replies.put(R1, document(R1, "revised"));
        var third = runWith(source.client()).run(UUID.randomUUID(), request).items.get(R1);
        var report = reports().get(R1);
        assertThat(report.current).isEqualTo(third.contentHash).isNotEqualTo(original.contentHash);
        assertThat(report.versions).hasSize(2);
        assertThat(report.versions.get(original.contentHash).rightsState()).isEqualTo("UNKNOWN");
        assertThat(Files.isRegularFile(root.resolve(original.archiveHash + ".zip"))).isTrue();
        assertThat(Files.isRegularFile(root.resolve(second.archiveHash + ".zip"))).isTrue();
    }

    @Test
    void quotaStopsRemainingDocumentsAndResumePreservesEarlierSuccess() {
        rows(row(R1, "one", ""), row(R2, "two", ""), row(R3, "three", ""));
        source.replies.put(R2, "<result><status>020</status></result>".getBytes(UTF_8));
        var first = collect();
        assertThat(first.state).isEqualTo(State.PARTIAL);
        assertThat(first.items.get(R2).acquiredAt).isNull();
        assertThat(first.items.get(R3).state).isEqualTo(ItemState.PENDING);
        source.replies.put(R2, document(R2, "restored"));
        source.calls.clear();
        var second = collect();
        assertThat(second.state).isEqualTo(State.COMPLETE);
        assertThat(source.calls).containsExactly("registry", "page1", R2, R3, "page1");
        assertThat(second.items.get(R1).acquiredAt).isEqualTo(first.items.get(R1).acquiredAt);
        assertThat(second.items.get(R2).attempts).extracting(Attempt::result).containsExactly("DART_020", "000");
    }

    @Test
    void changedFinalSnapshotCannotPublishOrResumeStaleWork() {
        var pages = new AtomicInteger();
        var unstable = new OpenDartClient((endpoint, query) -> {
            if (endpoint == DartTransport.Endpoint.LIST && pages.incrementAndGet() == 2)
                return page(1, 100, 1, row(R1, "사업보고서", "철"));
            return source.get(endpoint, query);
        }, ignored -> {}, 10);
        var result = runWith(unstable).run(id, request);
        assertThat(result.failureCode).isEqualTo("LIST_CHANGED");
        assertThat(reports()).isEmpty();
        rows(row(R2, "changed", ""));
        assertThat(collect().failureCode).isEqualTo("LIST_CHANGED");
        runWith(source.client()).run(UUID.randomUUID(), request);
        assertThatThrownBy(this::collect).hasMessage("STALE_RUN");
    }

    @Test
    void pendingCorrectionNeedsTrustedLinkAndWithdrawalCannotRevive() {
        rows(row(R1, "original", "정"), row(R2, "[기재정정]original", ""));
        collect();
        assertThat(reports().get(R1).status).isEqualTo(Status.BLOCKED);
        assertThat(reports().get(R2).status).isEqualTo(Status.HELD);
        var links = Map.of(R2, new Evidence(R1, "approval-1"));
        runWith(source.client()).run(UUID.randomUUID(), new Request(SCOPE, "fixture", links));
        assertThat(reports().get(R1).status).isEqualTo(Status.SUPERSEDED);
        assertThat(reports().get(R2).previous.previousReceipt()).isEqualTo(R1);
        rows(row(R3, "철회신고서", ""));
        var withdrawal = Map.of(R3, new Evidence(R2, "approval-2"));
        runWith(source.client()).run(UUID.randomUUID(), new Request(SCOPE, "fixture", withdrawal));
        assertThat(reports().get(R2).status).isEqualTo(Status.WITHDRAWN);
        rows(row(R2, "[기재정정]original", ""));
        runWith(source.client()).run(UUID.randomUUID(), request);
        assertThat(reports().get(R2).status).isEqualTo(Status.WITHDRAWN);
    }

    @Test
    void withdrawalNoticeBlocksExistingVersionBeforeQuotaFailure() {
        collect();
        String version = reports().get(R1).current;
        rows(row(R1, "사업보고서", "철"));
        source.replies.put(R1, "<result><status>020</status></result>".getBytes(UTF_8));
        var retryId = UUID.randomUUID();
        var partial = runWith(source.client()).run(retryId, request);
        assertThat(partial.failureCode).isEqualTo("DART_020");
        assertThat(reports().get(R1).status).isEqualTo(Status.BLOCKED);
        assertThat(reports().get(R1).current).isEqualTo(version);
        source.replies.put(R1, document(R1, "first"));
        assertThat(runWith(source.client()).run(retryId, request).state).isEqualTo(State.COMPLETE);
        assertThat(reports().get(R1).status).isEqualTo(Status.WITHDRAWN);
    }

    @Test
    void correctionSeenOnlyDuringFinalVerificationCannotLeaveOriginalUsable() {
        collect();
        var pages = new AtomicInteger();
        var changed = new OpenDartClient((endpoint, query) -> {
            if (endpoint == DartTransport.Endpoint.LIST && pages.incrementAndGet() == 2)
                return page(1, 100, 1, row(R1, "사업보고서", "정"));
            return source.get(endpoint, query);
        }, ignored -> {}, 10);
        assertThat(runWith(changed).run(UUID.randomUUID(), request).failureCode).isEqualTo("LIST_CHANGED");
        assertThat(reports().get(R1).status).isEqualTo(Status.BLOCKED);
    }

    @Test
    void absentReportIsNotWithdrawalButExplicitMarkerIs() {
        collect();
        source.replies.put("page1", "{\"status\":\"013\"}".getBytes(UTF_8));
        var empty = runWith(source.client()).run(UUID.randomUUID(), request);
        assertThat(empty.state).isEqualTo(State.COMPLETE);
        assertThat(empty.expectedPages).isZero();
        assertThat(reports().get(R1).status).isEqualTo(Status.VALID);
        rows(row(R1, "사업보고서", "유철"));
        source.replies.put(R1, "<result><status>014</status></result>".getBytes(UTF_8));
        var partial = runWith(source.client()).run(UUID.randomUUID(), request);
        assertThat(partial.items.get(R1).state).isEqualTo(ItemState.HELD);
        assertThat(partial.items.get(R1).acquiredAt).isNull();
        assertThat(reports().get(R1).status).isEqualTo(Status.WITHDRAWN);
    }

    @Test
    void rejectsUnverifiedForeignAndFuturePredecessors() {
        collect();
        rows(row(R2, "[정정]original", ""));
        for (String bad : List.of(R3, "20250101000001")) {
            var links = Map.of(R2, new Evidence(bad, "test"));
            var result = runWith(source.client()).run(UUID.randomUUID(), new Request(SCOPE, "fixture", links));
            assertThat(result.failureCode).isEqualTo("INVALID_LINEAGE");
            assertThat(reports()).doesNotContainKey(R2);
        }
        store().locked(history -> {
            history.reports.get(R1).corp = "00000002";
            store().save(history);
            return null;
        });
        var requestWithLink = new Request(SCOPE, "fixture", Map.of(R2, new Evidence(R1, "test")));
        var failed = runWith(source.client()).run(UUID.randomUUID(), requestWithLink);
        assertThat(failed.failureCode).isEqualTo("INVALID_LINEAGE");
        rows(row(R1, "original", ""));
        assertThat(runWith(source.client()).run(UUID.randomUUID(), request).failureCode)
                .isEqualTo("ISSUER_CONFLICT");
    }

    @Test
    void damagedArchiveOrStateFailsClosed() throws Exception {
        var batch = collect();
        Files.writeString(root.resolve(batch.items.get(R1).archiveHash + ".zip"), "corrupt");
        assertThatThrownBy(this::collect).hasMessage("DAMAGED_OBJECT");
        Files.writeString(root.resolve("state.json"), "{bad");
        assertThatThrownBy(this::collect).hasMessage("INVALID_STATE");
    }

    @Test
    void exclusiveRunDoesNotStartSecondRequest() {
        store().locked(history -> {
            assertThatThrownBy(this::collect).hasMessage("BUSY");
            return null;
        });
        assertThat(source.calls).isEmpty();
    }

    @Test
    void retriesAfterCrashKeepTheirBudgetAndRecordIndividualResponses() {
        source.replies.remove(R1);
        var interrupted = new OpenDartClient(source, attempt -> {
            if (attempt == 2) throw new IllegalStateException("simulated crash");
        }, 10);
        assertThatThrownBy(() -> runWith(interrupted).run(id, request)).hasMessage("simulated crash");
        var failed = collect();
        assertThat(failed.state).isEqualTo(State.PARTIAL);
        assertThat(failed.calls.stream().filter(call -> R1.equals(call.target())))
                .extracting(Call::attempt).containsExactly(1, 2, 3);
        assertThat(failed.items.get(R1).acquiredAt).isNull();
        source.replies.put(R1, document(R1, "fixed"));
        assertThat(collect().state).isEqualTo(State.COMPLETE);
    }

    @Test
    void crashedCallsAreReservedBeforeDispatchAndCannotExceedThree() {
        var started = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            var interrupted = new OpenDartClient((endpoint, query) -> {
                if (endpoint == DartTransport.Endpoint.DOCUMENT) {
                    started.incrementAndGet();
                    throw new IllegalStateException("simulated crash");
                }
                return source.get(endpoint, query);
            }, ignored -> {}, 8);
            assertThatThrownBy(() -> runWith(interrupted).run(id, request)).hasMessage("simulated crash");
        }
        var result = collect();
        assertThat(result.items.get(R1).reason).isEqualTo("RETRY_EXHAUSTED");
        assertThat(result.items.get(R1).state).isEqualTo(ItemState.HELD);
        assertThat(started.get()).isEqualTo(3);
        assertThat(result.calls.stream().filter(c -> c.target().equals(R1)))
                .extracting(Call::outcome).containsExactly("UNKNOWN", "UNKNOWN", "UNKNOWN");
    }

    @Test
    void unreferencedArchiveNeverCreatesAReportOnItsOwn() {
        var doc = source.client().document(R1);
        store().locked(history -> {
            store().preserve(doc);
            return null;
        });
        source.replies.put("page1", "{\"status\":\"013\"}".getBytes(UTF_8));
        assertThat(collect().items).isEmpty();
        assertThat(reports()).isEmpty();
        rows(row(R1, "original", ""));
        source.calls.clear();
        runWith(source.client()).run(UUID.randomUUID(), request);
        assertThat(source.calls).contains(R1);
        assertThat(reports().get(R1).current).isEqualTo(doc.contentHash());
    }

    @Test
    void simulatedProcessLossResumesCommittedDocuments() {
        rows(row(R1, "first", ""), row(R2, "second", ""));
        var interrupted = new OpenDartClient((endpoint, query) -> {
            if (R2.equals(query.get("rcept_no"))) throw new IllegalStateException("simulated crash");
            return source.get(endpoint, query);
        }, ignored -> {}, 10);
        assertThatThrownBy(() -> runWith(interrupted).run(id, request)).hasMessage("simulated crash");
        source.calls.clear();
        assertThat(collect().state).isEqualTo(State.COMPLETE);
        assertThat(source.calls).doesNotContain(R1);
    }
}
