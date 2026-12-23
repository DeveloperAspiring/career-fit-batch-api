package kr.dartbatch.collector;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import static kr.dartbatch.collector.CollectionHistory.*;
import static kr.dartbatch.collector.DartFailure.require;

/** Caller holds the issuer lock and commits the batch, items and current pointers together. */
record WatchCatalog(JdbcTemplate db, WatchJob.Config config) {
    private static final Pattern TITLE = Pattern.compile("(사업|반기|분기)보고서\\([0-9]{4}\\.(0[1-9]|1[0-2])\\)");

    static String kind(String title) {
        var match = TITLE.matcher(title.replaceAll("\\s+", ""));
        if (!match.matches()) return "A";
        return switch (match.group(1)) {
            case "사업" -> "A001";
            case "반기" -> "A002";
            default -> "A003";
        };
    }

    LocalDate lastDate() {
        String last = db.queryForObject("""
                SELECT MAX(SUBSTRING_INDEX(SUBSTRING_INDEX(scope_ref,'/',3),'/',-1))
                FROM dart_collection_batch b WHERE b.state='COMPLETE' AND b.scope_ref LIKE ?
                AND NOT EXISTS (SELECT 1 FROM dart_collection_item i WHERE i.batch_id=b.id
                    AND b.request_key=UNHEX(SHA2(CONCAT('listed/A/',i.receipt_no),256)))
                """, String.class, "watch/" + config.corp() + "/%");
        return last == null ? null : LocalDate.parse(last);
    }

    private long inserted() { return db.queryForObject("SELECT LAST_INSERT_ID()", Long.class); }

    void register(String scope, Batch batch) {
        require(batch.state != State.RUNNING && batch.request.scope().corp().equals(config.corp()),"BAD_BATCH");
        var prior = db.queryForList("SELECT scope_ref FROM dart_collection_batch WHERE request_key=UNHEX(?)",
                String.class, batch.requestKey);
        if (!prior.isEmpty()) {
            require(prior.getFirst().equals(scope), "REPLAY_CONFLICT");
            return;
        }
        db.update("""
                INSERT INTO dart_collection_batch(request_key,started_at,ended_at,state,scope_ref,
                    expected_pages,received_pages,failure_code) VALUES(UNHEX(?),?,?,?,?,?,?,?)
                """, batch.requestKey,Timestamp.from(batch.startedAt),Timestamp.from(batch.endedAt),
                batch.state.name(),scope,batch.expectedPages,batch.receivedPages,batch.failureCode);
        long batchId = inserted();
        batch.marks.values().forEach(this::block);
        for (var item : batch.items.values()) {
            var notice = item.notice;
            require(notice.corp().equals(config.corp()), "ISSUER_CONFLICT");
            if (batch.state == State.COMPLETE) {
                require(item.state == ItemState.ACQUIRED && batch.listed, "INCOMPLETE");
                registerItem(batchId,batch,item);
            } else {
                // An unstable listing cannot introduce a valid input. Negative marks still take effect.
                block(notice);
                db.update("""
                    INSERT INTO dart_collection_item(batch_id,target_key,corp_code,receipt_no,attempted_at,state,reason_code)
                    VALUES(?,?,?,?,?,?,?)
                    """, batchId,notice.receipt(),notice.corp(),notice.receipt(),Timestamp.from(batch.startedAt),
                        item.state == ItemState.FAILED ? "FAILED" : "HELD",
                        item.reason == null ? "INCOMPLETE_BATCH" : item.reason);
            }
        }
    }

    void block(OpenDartClient.Notice n) {
        boolean withdrawn = n.remarks().contains("철");
        if (!withdrawn && !n.remarks().contains("정")) return;
        db.update("""
                UPDATE dart_report SET state=?, reason_code=?, updated_at=UTC_TIMESTAMP(6)
                WHERE receipt_no=? AND corp_code=? AND state NOT IN ('SUPERSEDED','WITHDRAWN')
                """, withdrawn ? "WITHDRAWN" : "BLOCKED", withdrawn ? "WITHDRAWAL_MARK" : "CORRECTION_MARK",
                n.receipt(), n.corp());
    }

    void registerItem(long batchId, Batch batch, Item item) {
        var n = item.notice;
        var change = CollectionHistory.classify(n.title());
        String kind = kind(n.title());
        db.update("""
                INSERT INTO dart_report(corp_code,receipt_no,report_name,kind,release_date,change_type,state,updated_at)
                VALUES(?,?,?,?,?,?,'PENDING',UTC_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE id=id
                """,n.corp(),n.receipt(),n.title(),kind,n.date(),change.name());
        var match = db.queryForList("""
                SELECT id FROM dart_report WHERE receipt_no=? AND corp_code=? AND change_type=?
                AND report_name=? AND release_date=? AND kind=? FOR UPDATE
                """,Long.class,n.receipt(),n.corp(),change.name(),n.title(),n.date(),kind);
        block(n);
        if (match.isEmpty()) {
            db.update("""
                    UPDATE dart_report SET state='BLOCKED',reason_code='METADATA_CONFLICT',updated_at=UTC_TIMESTAMP(6)
                    WHERE receipt_no=? AND corp_code=? AND state IN ('VALID','PENDING')
                    """,n.receipt(),n.corp());
            db.update("""
                    INSERT INTO dart_collection_item(batch_id,target_key,corp_code,receipt_no,attempted_at,state,reason_code)
                    VALUES(?,?,?,?,?,'HELD','METADATA_CONFLICT')
                    ON DUPLICATE KEY UPDATE state='HELD',reason_code='METADATA_CONFLICT',next_retry_at=NULL
                    """,batchId,n.receipt(),n.corp(),n.receipt(),Timestamp.from(batch.startedAt));
            System.err.println("WATCH METADATA_CONFLICT receipt=" + n.receipt());
            return;
        }
        long report = match.getFirst();
        var old = db.queryForList("""
                SELECT id FROM dart_document_version WHERE report_id=? AND content_hash=UNHEX(?) FOR UPDATE
                """,Long.class,report,item.contentHash);
        boolean fresh = old.isEmpty();
        long version;
        if (fresh) {
            boolean allowed = config.approval()!=null && config.until().isAfter(batch.endedAt);
            String ref = "watch/" + n.corp() + "/" + item.archiveHash + ".zip";
            db.update("""
                    INSERT INTO dart_document_version(corp_code,report_id,content_hash,archive_hash,original_ref,
                        rights_state,rights_version,rights_ref,rights_scope,rights_checked_at,rights_until,created_at)
                    VALUES(?,?,UNHEX(?),UNHEX(?),?,?,1,?,CAST(? AS JSON),?,?,UTC_TIMESTAMP(6))
                    """,n.corp(),report,item.contentHash,item.archiveHash,ref,allowed ? "ALLOWED" : "UNKNOWN",
                    allowed ? config.approval() : null,allowed ? "{\"PRIMARY\":true,\"SECONDARY\":true}" : "{}",
                    allowed ? Timestamp.from(batch.endedAt) : null,allowed ? Timestamp.from(config.until()) : null);
            version = inserted();
        } else version = old.getFirst();

        boolean supported = !kind.equals("A") && change == Change.ORIGINAL && batch.issuer.stock()!=null
                && batch.issuer.stock().matches("[0-9A-Z]{6}");
        // Preserve explicit holds, revocations and a newer pointer if a previous version reappears.
        if (fresh) {
            db.update("""
                    UPDATE dart_report SET current_version_id=?,state=?,reason_code=?,updated_at=UTC_TIMESTAMP(6)
                    WHERE id=? AND (state='VALID' OR (state='PENDING' AND reason_code IS NULL))
                    """,version,supported ? "VALID" : "HELD",supported ? null : "MANUAL_REVIEW",report);
        } else {
            db.update("""
                    UPDATE dart_report SET state='BLOCKED',reason_code='VERSION_REGRESSION',updated_at=UTC_TIMESTAMP(6)
                    WHERE id=? AND state='VALID' AND current_version_id<>?
                    """,report,version);
        }
        db.update("""
                INSERT INTO dart_collection_item(batch_id,target_key,corp_code,receipt_no,version_id,attempted_at,
                    acquired_at,response_code,state,archive_hash,rights_version)
                SELECT ?,?,?,?,id,?,?,'000',?,UNHEX(?),rights_version FROM dart_document_version WHERE id=?
                ON DUPLICATE KEY UPDATE version_id=VALUES(version_id),attempted_at=VALUES(attempted_at),
                acquired_at=VALUES(acquired_at),response_code='000',state=VALUES(state),
                archive_hash=VALUES(archive_hash),rights_version=VALUES(rights_version),reason_code=NULL,next_retry_at=NULL
                """,batchId,n.receipt(),n.corp(),n.receipt(),Timestamp.from(item.attempts.isEmpty() ? batch.startedAt : item.attempts.getLast().attemptedAt()),
                fresh ? Timestamp.from(item.acquiredAt) : null,fresh ? "ACQUIRED" : "REUSED",item.archiveHash,version);
    }
}
