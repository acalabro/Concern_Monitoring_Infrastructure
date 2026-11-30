package it.cnr.isti.labsedc.concern.probes.buffer;

import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * Buffer offline su SQLite. Tutte le operazioni sono serializzate su un'unica connessione.
 * La deserializzazione è limitata alle classi del monitor e a java.lang/java.util.
 */
public class SqliteBuffer implements OfflineBuffer {

    private static final Logger log = LoggerFactory.getLogger(SqliteBuffer.class);

    private static final ObjectInputFilter FILTER = ObjectInputFilter.Config.createFilter(
            "it.cnr.isti.labsedc.concern.**;java.lang.*;java.util.*;!*");

    private final Connection conn;
    private final Object lock = new Object();
    private final Map<String, Long> peeked = new HashMap<>();

    public SqliteBuffer(String path) throws SQLException {
        conn = DriverManager.getConnection("jdbc:sqlite:" + path);
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("CREATE TABLE IF NOT EXISTS buffered_events ("
                    + " id          INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + " probe_id    TEXT    NOT NULL,"
                    + " event_ts    INTEGER NOT NULL,"
                    + " payload_b64 TEXT    NOT NULL)");
            st.execute("CREATE INDEX IF NOT EXISTS ix_probe ON buffered_events(probe_id, id)");
        }
        log.info("SQLite buffer ready at {}", path);
    }

    @Override
    public void enqueue(String probeId, ConcernBaseEvent<?> event) throws Exception {
        byte[] bytes;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             ObjectOutputStream oos = new ObjectOutputStream(baos)) {
            oos.writeObject(event);
            oos.flush();
            bytes = baos.toByteArray();
        }
        String b64 = Base64.getEncoder().encodeToString(bytes);
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO buffered_events(probe_id,event_ts,payload_b64) VALUES(?,?,?)")) {
                ps.setString(1, probeId);
                ps.setLong(2, event.getTimestamp());
                ps.setString(3, b64);
                ps.executeUpdate();
            }
        }
    }

    @Override
    public ConcernBaseEvent<?> peek(String probeId) {
        synchronized (lock) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id,payload_b64 FROM buffered_events WHERE probe_id=? ORDER BY id ASC LIMIT 1")) {
                ps.setString(1, probeId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    long rowId = rs.getLong("id");
                    byte[] bytes = Base64.getDecoder().decode(rs.getString("payload_b64"));
                    try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
                        ois.setObjectInputFilter(FILTER);
                        ConcernBaseEvent<?> e = (ConcernBaseEvent<?>) ois.readObject();
                        peeked.put(probeId, rowId);
                        return e;
                    } catch (Exception bad) {
                        // Riga illeggibile: la si scarta per non bloccare la coda.
                        log.warn("dropping unreadable buffered event {} of {}: {}", rowId, probeId, bad.getMessage());
                        deleteRow(rowId);
                        return null;
                    }
                }
            } catch (SQLException e) {
                log.warn("peek failed: {}", e.getMessage());
                return null;
            }
        }
    }

    @Override
    public void ack(String probeId, ConcernBaseEvent<?> event) {
        synchronized (lock) {
            Long rowId = peeked.remove(probeId);
            if (rowId != null) deleteRow(rowId);
        }
    }

    private void deleteRow(long rowId) {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM buffered_events WHERE id=?")) {
            ps.setLong(1, rowId);
            ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("delete failed: {}", e.getMessage());
        }
    }

    @Override
    public long size(String probeId) {
        return queryLong("SELECT COUNT(*) FROM buffered_events WHERE probe_id=?", probeId);
    }

    @Override
    public long oldestTimestamp(String probeId) {
        return queryLong("SELECT COALESCE(MIN(event_ts),0) FROM buffered_events WHERE probe_id=?", probeId);
    }

    @Override
    public long clear(String probeId) {
        synchronized (lock) {
            peeked.remove(probeId);
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM buffered_events WHERE probe_id=?")) {
                ps.setString(1, probeId);
                return ps.executeUpdate();
            } catch (SQLException e) {
                log.warn("clear failed: {}", e.getMessage());
                return 0;
            }
        }
    }

    @Override
    public long prune(String probeId, long maxBytes, long maxAgeMs) {
        long dropped = 0;
        synchronized (lock) {
            try {
                if (maxAgeMs > 0) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "DELETE FROM buffered_events WHERE probe_id=? AND event_ts<?")) {
                        ps.setString(1, probeId);
                        ps.setLong(2, System.currentTimeMillis() - maxAgeMs);
                        dropped += ps.executeUpdate();
                    }
                }
                if (maxBytes > 0) {
                    long total = queryLongUnlocked(
                            "SELECT COALESCE(SUM(LENGTH(payload_b64)),0) FROM buffered_events WHERE probe_id=?", probeId);
                    if (total > maxBytes) {
                        // Scorre dal più vecchio accumulando l'eccedenza da eliminare.
                        long excess = total - maxBytes, freed = 0, lastId = -1;
                        try (PreparedStatement ps = conn.prepareStatement(
                                "SELECT id, LENGTH(payload_b64) FROM buffered_events WHERE probe_id=? ORDER BY id ASC")) {
                            ps.setString(1, probeId);
                            try (ResultSet rs = ps.executeQuery()) {
                                while (freed < excess && rs.next()) {
                                    lastId = rs.getLong(1);
                                    freed += rs.getLong(2);
                                }
                            }
                        }
                        if (lastId >= 0) {
                            try (PreparedStatement ps = conn.prepareStatement(
                                    "DELETE FROM buffered_events WHERE probe_id=? AND id<=?")) {
                                ps.setString(1, probeId);
                                ps.setLong(2, lastId);
                                dropped += ps.executeUpdate();
                            }
                        }
                    }
                }
                if (dropped > 0) peeked.remove(probeId);
            } catch (SQLException e) {
                log.warn("prune failed for {}: {}", probeId, e.getMessage());
            }
        }
        return dropped;
    }

    private long queryLong(String sql, String probeId) {
        synchronized (lock) {
            try {
                return queryLongUnlocked(sql, probeId);
            } catch (SQLException e) {
                return 0L;
            }
        }
    }

    private long queryLongUnlocked(String sql, String probeId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, probeId);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getLong(1) : 0L; }
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            try { conn.close(); } catch (SQLException ignored) { }
        }
    }
}
