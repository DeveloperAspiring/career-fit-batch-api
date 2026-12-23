package kr.dartbatch.collector;

import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Diagnostic snapshot only. It does not grant ownership or lock a row. */
public final class CollectionBatchReader {
    public record Snapshot(long id, String state) {}

    private final JdbcClient jdbc;

    public CollectionBatchReader(DataSource source) {
        jdbc = JdbcClient.create(source);
    }

    public Optional<Snapshot> find(long id) {
        if (id < 1) {
            throw new IllegalArgumentException("Expected a positive identifier");
        }
        return jdbc.sql("SELECT id, state FROM dart_collection_batch WHERE id = ?")
                .param(id)
                .query((rs, row) -> new Snapshot(rs.getLong("id"), rs.getString("state")))
                .optional();
    }
}
