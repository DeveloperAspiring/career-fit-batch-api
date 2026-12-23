package kr.dartbatch.collector;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.*;
import static kr.dartbatch.collector.DartFailure.require;
import static kr.dartbatch.collector.OpenDartClient.JSON;

/** The caller holds the LISTED storage lock throughout a cycle. Count attempts, not responses. */
final class MarketBudget implements OpenDartClient.Calls {
    static final ZoneId KST = ZoneId.of("Asia/Seoul");
    record Meter(LocalDate date, int spent, Instant resumeAt) {}
    private final Path file;
    private final Clock clock;
    private final int limit;
    private Meter meter;
    private int reserved;

    MarketBudget(Path dir, Clock clock, int limit) throws IOException {
        file = dir.resolve("budget.json");
        this.clock = clock.withZone(KST);
        this.limit = limit;
        meter = Files.notExists(file) ? new Meter(LocalDate.now(this.clock),0,Instant.EPOCH)
                : JSON.readValue(Files.readAllBytes(file),Meter.class);
        require(meter.spent()>=0 && meter.date()!=null && meter.resumeAt()!=null,"INVALID_METER");
    }

    static void save(Path path, Object value) {
        try {
            Path tmp = Files.createTempFile(path.getParent(),".writing-",".tmp");
            try {
                try (var file = FileChannel.open(tmp,StandardOpenOption.WRITE)) {
                    var bytes = ByteBuffer.wrap(JSON.writeValueAsBytes(value));
                    while (bytes.hasRemaining()) file.write(bytes);
                    file.force(true);
                }
                Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(tmp); }
        } catch (IOException e) { throw new DartFailure("STORAGE_WRITE"); }
    }

    int available() {
        LocalDate today = LocalDate.now(clock);
        require(!today.isBefore(meter.date()),"CLOCK_REGRESSION");
        require(!clock.instant().isBefore(meter.resumeAt()),"COOLDOWN");
        int used = today.equals(meter.date()) ? meter.spent() : 0;
        return Math.max(0,limit-used);
    }

    @Override public void reserve(String target,int attempt) {
        int remaining=available();
        require(remaining>0,"DAILY_LIMIT");
        LocalDate today=LocalDate.now(clock);
        int used=limit-remaining;
        meter = new Meter(today,used+1,meter.resumeAt());
        save(file,meter);
        reserved++;
    }

    @Override public void record(String target,int attempt,String outcome) {
        Instant resume = switch (outcome) {
            case "DART_020" -> LocalDate.now(clock).plusDays(1).atStartOfDay(KST).toInstant();
            case "RATE_LIMIT" -> clock.instant().plus(Duration.ofHours(1));
            default -> null;
        };
        if (resume!=null) {
            meter = new Meter(meter.date(),meter.spent(),resume);
            save(file,meter);
            System.err.println("LISTED PAUSED code="+outcome+" until="+resume);
        }
    }

    int spent() { return meter.date().equals(LocalDate.now(clock)) ? meter.spent() : 0; }
    int reserved() { return reserved; }
}
