package it.cnr.isti.labsedc.concern.probes.violations;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lettura (sola) delle violazioni attribuite alle probe: righe della tabella {@code violation} in cui
 * {@code probeNameThatTriggersError} è il senderID della probe. Usa una connessione propria con le
 * stesse variabili MYSQL_* del monitor, così funziona anche a monitoraggio fermo.
 * Se il database non è raggiungibile restituisce null (la UI mostra "—").
 */
public class ViolationRepository {

    private static final Logger log = LoggerFactory.getLogger(ViolationRepository.class);
    private static final long CACHE_MS = 3_000;
    private static final long RETRY_AFTER_FAILURE_MS = 15_000;

    /** Conteggio e ultima violazione di un senderID. */
    public record Summary(long count, long lastTimestamp) { }

    private final String url, user, password;
    private Connection conn;
    private long failedAt;
    private Map<String, Summary> cache = Map.of();
    private long cacheAt;

    public ViolationRepository() {
        String host = env("MYSQL_HOST", "localhost");
        String port = env("MYSQL_PORT", "3306");
        String db   = env("MYSQL_DATABASE", "eventdb");
        this.url      = "jdbc:mysql://" + host + ":" + port + "/" + db + "?connectTimeout=2000&socketTimeout=5000";
        this.user     = env("MYSQL_USER", "concern");
        this.password = env("MYSQL_PASSWORD", "un53cur3!!");
    }

    /** Riepilogo per tutti i senderID dati, o null se il database non risponde. */
    public synchronized Map<String, Summary> summaries(Collection<String> senders) {
        long now = System.currentTimeMillis();
        if (now - cacheAt < CACHE_MS && cache.keySet().containsAll(senders)) return cache;
        if (senders.isEmpty()) return Map.of();
        Connection c = connection();
        if (c == null) return null;
        StringBuilder sql = new StringBuilder(
                "SELECT probeNameThatTriggersError, COUNT(*), MAX(violationTimestamp) FROM violation "
              + "WHERE probeNameThatTriggersError IN (");
        for (int i = 0; i < senders.size(); i++) sql.append(i == 0 ? "?" : ",?");
        sql.append(") GROUP BY probeNameThatTriggersError");
        try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
            int i = 1;
            for (String s : senders) ps.setString(i++, s);
            Map<String, Summary> out = new HashMap<>();
            for (String s : senders) out.put(s, new Summary(0, 0));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.put(rs.getString(1), new Summary(rs.getLong(2), rs.getLong(3)));
            }
            cache = out;
            cacheAt = now;
            return out;
        } catch (SQLException e) {
            fail(e);
            return null;
        }
    }

    /** Ultime violazioni di un senderID, o null se il database non risponde. */
    public synchronized List<Map<String, Object>> recent(String sender, int limit) {
        Connection c = connection();
        if (c == null) return null;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, ruleViolatedName, violationMessage, violationTimestamp FROM violation "
              + "WHERE probeNameThatTriggersError = ? ORDER BY violationTimestamp DESC LIMIT ?")) {
            ps.setString(1, sender);
            ps.setInt(2, Math.max(1, Math.min(limit, 500)));
            List<Map<String, Object>> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id",        rs.getLong(1));
                    m.put("rule",      rs.getString(2));
                    m.put("message",   rs.getString(3));
                    m.put("timestamp", rs.getLong(4));
                    out.add(m);
                }
            }
            return out;
        } catch (SQLException e) {
            fail(e);
            return null;
        }
    }

    private Connection connection() {
        try {
            if (conn != null && conn.isValid(1)) return conn;
        } catch (SQLException ignored) { }
        closeQuietly();
        if (System.currentTimeMillis() - failedAt < RETRY_AFTER_FAILURE_MS) return null;
        try {
            conn = DriverManager.getConnection(url, user, password);
            return conn;
        } catch (SQLException e) {
            fail(e);
            return null;
        }
    }

    private void fail(SQLException e) {
        if (failedAt == 0 || System.currentTimeMillis() - failedAt > 60_000)
            log.warn("violation lookup unavailable: {}", e.getMessage());
        failedAt = System.currentTimeMillis();
        closeQuietly();
    }

    private void closeQuietly() {
        try { if (conn != null) conn.close(); } catch (SQLException ignored) { }
        conn = null;
    }

    public synchronized void close() { closeQuietly(); }

    private static String env(String k, String d) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? d : v;
    }
}
