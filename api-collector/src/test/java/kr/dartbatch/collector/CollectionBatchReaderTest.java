package kr.dartbatch.collector;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CollectionBatchReaderTest {
    private final DataSource dataSource = mock(DataSource.class);
    private final CollectionBatchReader reader = new CollectionBatchReader(dataSource);

    @Test
    void bindsIdMapsRowAndClosesResources() throws Exception {
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT id, state FROM dart_collection_batch WHERE id = ?")).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getLong("id")).thenReturn(42L);
        when(rs.getString("state")).thenReturn("PARTIAL");
        assertThat(reader.find(42)).contains(new CollectionBatchReader.Snapshot(42, "PARTIAL"));
        verify(statement).setObject(1, 42L);
        verify(rs).close();
        verify(statement).close();
        verify(connection).close();
        assertThat(reader.find(43)).isEmpty();
    }

    @Test
    void rejectsInvalidKeyWithoutOpeningAConnection() {
        assertThatIllegalArgumentException().isThrownBy(() -> reader.find(0));
        verifyNoInteractions(dataSource);
    }

    @Test
    void doesNotTreatConnectionFailureAsMissing() throws Exception {
        when(dataSource.getConnection()).thenThrow(new SQLException("offline"));
        assertThatThrownBy(() -> reader.find(1)).isInstanceOf(DataAccessException.class);
    }
}
