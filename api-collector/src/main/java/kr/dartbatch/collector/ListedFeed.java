package kr.dartbatch.collector;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import static java.nio.charset.StandardCharsets.UTF_8;
import static kr.dartbatch.collector.CollectionHistory.*;
import static kr.dartbatch.collector.OpenDartClient.*;
import static kr.dartbatch.collector.DartFailure.require;

/** A durable market scan and independent per-receipt downloads. Workers still consume watch-v1. */
final class ListedFeed {
    private final WatchJob.Config cfg;
    private final OpenDartClient api;
    private final Clock clock;
    private final Connection connection;
    private final JdbcTemplate db;
    private final WatchCatalog catalog;
    private final Path cursor;
    private static final String PREFIX = "listed/A/";

    record Scan(LocalDate day, int page, int total, Map<String,Listed> first, Map<String,Listed> rows) {
        static Scan start(LocalDate day) { return new Scan(day,1,-1,null,new LinkedHashMap<>()); }
    }
    record Pending(long id, String scope, String receipt, String corp, String failure) {}

    private ListedFeed(WatchJob.Config cfg, OpenDartClient api, Clock clock, Connection connection, Path dir) {
        this.cfg=cfg;
        this.api=api;
        this.clock=clock.withZone(MarketBudget.KST);
        this.connection=connection;
        this.db=new JdbcTemplate(new SingleConnectionDataSource(connection,true));
        this.catalog=new WatchCatalog(db,cfg);
        this.cursor=dir.resolve("cursor.json");
    }

    static void cycle(WatchJob.Config cfg, OpenDartClient api, Clock clock) throws Exception {
        Path dir=cfg.storage().resolve("listed");
        Files.createDirectories(dir);
        try (var channel=FileChannel.open(dir.resolve(".lock"),StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
             var lock=channel.tryLock();
             var conn=DriverManager.getConnection(cfg.url(),cfg.user(),cfg.password())) {
            require(lock!=null,"BUSY");
            var feed=new ListedFeed(cfg,api,clock,conn,dir);
            require(Integer.valueOf(1).equals(feed.db.queryForObject(
                    "SELECT GET_LOCK('dart.watch.LISTED',0)",Integer.class)), "BUSY");
            var budget=new MarketBudget(dir,clock,cfg.daily());
            api.track(budget);
            try {
                api.limit(Math.min(cfg.budget(),budget.available()));
                if (api.remaining()==0) System.out.println("LISTED PAUSED code=DAILY_LIMIT");
                else feed.run();
            } catch (DartFailure pause) {
                if (!Set.of("COOLDOWN","DAILY_LIMIT","RATE_LIMIT","DART_020").contains(pause.code)) throw pause;
                // A persisted upstream pause is scheduled work, not a failed job or item attempt.
                System.out.println("LISTED PAUSED code="+pause.code);
            } finally {
                System.out.printf("LISTED CALLS cycle=%d spentToday=%d limit=%d%n",
                        budget.reserved(),budget.spent(),cfg.daily());
            }
        }
    }

    private void transaction(Runnable work) throws SQLException {
        connection.setAutoCommit(false);
        try {
            work.run();
            connection.commit();
        } catch (RuntimeException | SQLException failure) {
            connection.rollback();
            throw failure;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private void run() throws Exception {
        LocalDate today=LocalDate.now(clock);
        LocalDate first=cfg.start()==null ? today.minusDays(1) : cfg.start();
        Scan scan=Files.notExists(cursor) ? Scan.start(first) : JSON.readValue(Files.readAllBytes(cursor),Scan.class);
        require(!scan.day().isAfter(today),"FUTURE_SCOPE");
        int reserved=pending(1).isEmpty() ? Math.min(1,api.remaining()-1) : Math.max(1,api.remaining()/2);
        int pages=0;
        try {
            while (api.remaining()>reserved) {
                LocalDate day=scan.day();
                MarketPage page=api.marketPage(day,scan.page());
                pages++;
                int queued=0;
                for (Listed row:page.rows()) {
                    require(scan.rows().putIfAbsent(row.notice().receipt(),row)==null,"PAGE_DRIFT");
                    if (discover(row)) queued++;
                }
                if (queued>0) System.out.printf("LISTED DISCOVER day=%s page=%d queued=%d%n",day,scan.page(),queued);
                // A growing list cannot starve independently verified documents. Only the day cursor
                // needs two equal passes; discovered receipts are durable and idempotent.
                // Ascending receipts may grow while scanning. Finish discovery before
                // comparing a fresh full pass. Never advance the date on growth alone.
                require(scan.total()==-1 || scan.total()==page.total()
                        || (scan.first()==null && page.total()>scan.total()),"PAGE_DRIFT");
                boolean done=false;
                if (scan.page()<page.pages()) {
                    scan=new Scan(day,scan.page()+1,page.total(),scan.first(),scan.rows());
                } else if (scan.first()==null) {
                    scan=new Scan(day,1,page.total(),scan.rows(),new LinkedHashMap<>());
                } else {
                    require(scan.rows().equals(scan.first()),"PAGE_DRIFT");
                    System.out.printf("LISTED SCAN day=%s total=%d listed=%d%n",day,page.total(),scan.rows().size());
                    done=day.equals(today);
                    LocalDate next=done ? today.minusDays(1) : day.plusDays(1);
                    if (done && cfg.start()!=null && next.isBefore(cfg.start())) next=cfg.start();
                    scan=Scan.start(next);
                }
                MarketBudget.save(cursor,scan);
                if (done) break;
            }
        } catch (DartFailure failure) {
            if ("PAGE_DRIFT".equals(failure.code)) {
                MarketBudget.save(cursor,Scan.start(scan.day()));
                System.err.println("LISTED PAGE_DRIFT day="+scan.day());
            } else if (!failure.temporary() && !"BUDGET".equals(failure.code)) throw failure;
            else System.err.println("LISTED LIST_RETRY code="+failure.code);
        }
        int completed=0;
        for (Pending item:pending(api.remaining())) {
            if (api.remaining()==0) break;
            try {
                download(item);
                completed++;
            } catch (DartFailure failure) {
                if ("BUDGET".equals(failure.code)) break;
                if (failure.stopBatch() || failure.code.startsWith("STORAGE")
                        || Set.of("COOLDOWN","DAILY_LIMIT","CLOCK_REGRESSION").contains(failure.code)) throw failure;
                defer(item,failure.code,failure.temporary() || "DART_014".equals(failure.code));
            } catch (IOException | tools.jackson.core.JacksonException failure) {
                defer(item,"INVALID_ENTRY",true);
            }
        }
        System.out.printf("LISTED REGISTERED pages=%d documents=%d%n",pages,completed);
    }

    private static String key(String receipt) { return DartArchive.hash((PREFIX+receipt).getBytes(UTF_8)); }

    private boolean discover(Listed row) throws SQLException {
        Notice n=row.notice();
        String request=key(n.receipt());
        // Existing single-issuer versions and in-flight market work must not be downloaded again.
        boolean known=Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM dart_collection_batch WHERE request_key=UNHEX(?))
                    OR EXISTS(SELECT 1 FROM dart_report WHERE receipt_no=? AND current_version_id IS NOT NULL)
                """,Boolean.class,request,n.receipt()));
        if (known) {
            catalog.block(n);
            db.update("""
                    UPDATE dart_report SET state='BLOCKED',reason_code='METADATA_CONFLICT',updated_at=UTC_TIMESTAMP(6)
                    WHERE receipt_no=? AND state IN ('VALID','PENDING')
                    AND (corp_code<>? OR report_name<>? OR NOT (release_date <=> ?))
                    """,n.receipt(),n.corp(),n.title(),n.date());
            return false;
        }
        String scope="watch/"+n.corp()+"/"+n.date()+"/"+UUID.randomUUID()+".json";
        Path entry=cfg.storage().resolve(scope+".entry");
        try { Files.createDirectories(entry.getParent()); }
        catch (IOException failure) { throw new DartFailure("STORAGE_WRITE"); }
        MarketBudget.save(entry,row);
        transaction(()->{
            db.update("""
                    INSERT INTO dart_collection_batch(request_key,started_at,state,scope_ref,expected_pages,received_pages)
                    VALUES(UNHEX(?),UTC_TIMESTAMP(6),'RUNNING',?,1,1)
                    """,request,scope);
            long id=db.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
            db.update("""
                    INSERT INTO dart_collection_item(batch_id,target_key,corp_code,receipt_no,attempted_at,state)
                    VALUES(?,?,?,?,UTC_TIMESTAMP(6),'PENDING')
                    """,id,n.receipt(),n.corp(),n.receipt());
            db.update("""
                    INSERT INTO dart_report(corp_code,receipt_no,report_name,kind,release_date,change_type,state,updated_at)
                    VALUES(?,?,?,?,?,?,'PENDING',UTC_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE id=id
                    """,n.corp(),n.receipt(),n.title(),WatchCatalog.kind(n.title()),n.date(),CollectionHistory.classify(n.title()).name());
            catalog.block(n);
        });
        return true;
    }

    private List<Pending> pending(int limit) {
        return db.query("""
                SELECT b.id,b.scope_ref,i.receipt_no,i.corp_code,b.failure_code FROM dart_collection_item i
                JOIN dart_collection_batch b ON b.id=i.batch_id
                WHERE i.state IN ('PENDING','FAILED') AND b.state='RUNNING'
                AND b.request_key=UNHEX(SHA2(CONCAT('listed/A/',i.receipt_no),256))
                AND (i.next_retry_at IS NULL OR i.next_retry_at<=UTC_TIMESTAMP(6))
                ORDER BY i.attempted_at,i.id LIMIT ?
                """,(rs,n)->new Pending(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5)),limit);
    }

    private void defer(Pending item,String reason,boolean retryable) throws SQLException {
        int count=switch (Objects.toString(item.failure(),"")) {
            case "" -> 1;
            case "RETRY_1" -> 2;
            default -> 3;
        };
        boolean retry=retryable && count<3;
        transaction(()->{
            db.update("""
                    UPDATE dart_collection_item SET state=?,reason_code=?,attempted_at=UTC_TIMESTAMP(6),
                    next_retry_at=IF(?,TIMESTAMPADD(HOUR,1,UTC_TIMESTAMP(6)),NULL) WHERE batch_id=?
                    """,retry?"FAILED":"HELD",reason,retry,item.id());
            if (retry) db.update("UPDATE dart_collection_batch SET failure_code=? WHERE id=?","RETRY_"+count,item.id());
            else db.update("""
                    UPDATE dart_collection_batch SET state='FAILED',failure_code=?,ended_at=UTC_TIMESTAMP(6) WHERE id=?
                    """,reason,item.id());
        });
        System.err.printf("LISTED %s receipt=%s code=%s%n",retry?"RETRY":"HELD",item.receipt(),reason);
    }

    private void download(Pending job) throws Exception {
        require(job.scope().matches("watch/[0-9]{8}/[0-9]{4}-[0-9]{2}-[0-9]{2}/[a-f0-9-]{36}\\.json"),"BAD_SCOPE");
        Path file=cfg.storage().resolve(job.scope());
        Listed row=JSON.readValue(Files.readAllBytes(file.resolveSibling(file.getFileName()+".entry")),Listed.class);
        Notice n=row.notice();
        require(n.corp().equals(job.corp()) && n.receipt().equals(job.receipt()) && row.market().matches("[YKN]")
                && job.scope().startsWith("watch/"+n.corp()+"/"+n.date()+"/"),"BAD_ENTRY");
        String run=file.getFileName().toString().substring(0,36);
        var store=new LocalCollectionStore(file.getParent().getParent());
        Batch batch;
        if (Files.exists(file)) {
            batch=JSON.readValue(Files.readAllBytes(file),CollectionHistory.class).batches.get(run);
            require(batch!=null && key(n.receipt()).equals(batch.requestKey) && batch.state==State.COMPLETE
                    && batch.items.size()==1 && batch.items.containsKey(n.receipt())
                    && n.equals(batch.items.get(n.receipt()).notice),"BAD_SNAPSHOT");
            store.verifyReceipt(batch.items.get(n.receipt()));
        } else {
            batch=new Batch();
            batch.request=new Request(new Scope(n.corp(),n.date(),n.date(),"A"),"opendart",Map.of());
            batch.requestKey=key(n.receipt());
            batch.startedAt=clock.instant();
            batch.issuer=new Issuer(row.name(),null,row.stock());
            var document=api.document(n.receipt());
            store.preserve(document);
            var item=new Item();
            item.notice=n;
            item.state=ItemState.ACQUIRED;
            item.archiveHash=document.archiveHash();
            item.contentHash=document.contentHash();
            item.acquiredAt=clock.instant();
            item.attempts.add(new Attempt(batch.startedAt,"000"));
            batch.items.put(n.receipt(),item);
            batch.expectedPages=1;
            batch.receivedPages=1;
            batch.listed=true;
            batch.state=State.COMPLETE;
            batch.endedAt=clock.instant();
            var history=new CollectionHistory();
            history.batches.put(run,batch);
            history.apply(batch);
            MarketBudget.save(file,history);
        }
        transaction(()->{
            catalog.registerItem(job.id(),batch,batch.items.get(n.receipt()));
            require(db.update("""
                    UPDATE dart_collection_batch SET state='COMPLETE',failure_code=NULL,ended_at=UTC_TIMESTAMP(6)
                    WHERE id=? AND state='RUNNING'
                    """,job.id())==1,"STATE_CONFLICT");
        });
        System.out.println("LISTED STORED market="+row.market()+" receipt="+n.receipt());
    }
}
