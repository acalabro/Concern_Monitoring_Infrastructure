package it.cnr.isti.labsedc.concern.probes.observe;

import it.cnr.isti.labsedc.concern.event.ConcernAbstractEvent;
import jakarta.jms.Connection;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.ObjectMessage;
import jakarta.jms.Session;
import org.apache.activemq.ActiveMQConnectionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Sottoscrittore JMS in sola lettura e non durevole sugli stessi topic dei CEP: riceve una copia
 * di ogni messaggio e ne legge solo gli header {@code concernProbeId}, {@code concernProbeType},
 * {@code concernProbeNode} aggiunti dal Probe Manager e dal runtime edge.
 *
 * Conta gli arrivi per probe (catena end-to-end) e tiene lo stato della flotta: attiva, silente
 * (silenzio oltre 3 volte l'intervallo medio osservato, e almeno 5 s) o offline (oltre il timeout configurato).
 * I messaggi senza header (probe Java legacy) vengono deserializzati e raggruppati per senderID.
 *
 * Il broker esiste solo quando il monitoraggio è avviato: la connessione si ritenta ogni 10 s.
 */
public class ProbeObserver {

    private static final Logger log = LoggerFactory.getLogger(ProbeObserver.class);

    private static final long RECONNECT_MS = 10_000;
    private static final int  MAX_ENTRIES  = 2_000;
    private static final long RATE_WINDOW_MS = 60_000;
    /** Silenzio minimo prima di "silente", per non far oscillare lo stato dopo una raffica. */
    static final long MIN_SILENT_MS = 5_000;

    public static final String STATE_ACTIVE  = "active";
    public static final String STATE_SILENT  = "silent";
    public static final String STATE_OFFLINE = "offline";

    private final String brokerUrl;
    private final List<String> topics;
    private final long offlineAfterMs;

    private final Map<String, ProbeSeen>   probes   = new ConcurrentHashMap<>();
    private final Map<String, LegacySeen>  unmanaged = new ConcurrentHashMap<>();
    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "probes-observer"); t.setDaemon(true); return t;
    });

    private volatile Connection connection;
    private volatile boolean connected;
    private volatile String lastError;
    private volatile long connectedSince;
    private boolean warnedDown;

    public ProbeObserver(String brokerUrl, List<String> topics, long offlineAfterMs) {
        this.brokerUrl = brokerUrl;
        this.topics = List.copyOf(topics);
        this.offlineAfterMs = offlineAfterMs;
    }

    public void start() {
        exec.scheduleWithFixedDelay(this::ensureConnected, 0, RECONNECT_MS, TimeUnit.MILLISECONDS);
    }

    public void stop() {
        exec.shutdownNow();
        closeQuietly();
    }

    // ── connessione ─────────────────────────────────────────────────────────

    private synchronized void ensureConnected() {
        if (connected) return;
        closeQuietly();
        try {
            ActiveMQConnectionFactory f = new ActiveMQConnectionFactory(brokerUrl);
            f.setTrustAllPackages(false);
            f.setTrustedPackages(new ArrayList<>(List.of("it.cnr.isti.labsedc.concern", "java.lang", "java.util", "javax.security")));
            Connection c = f.createConnection();
            c.setExceptionListener(e -> {
                connected = false;
                lastError = e.getMessage();
                log.info("observer disconnected from {}: {}", brokerUrl, e.getMessage());
            });
            Session s = c.createSession(false, Session.AUTO_ACKNOWLEDGE);
            for (String t : topics) {
                MessageConsumer consumer = s.createConsumer(s.createTopic(t));
                consumer.setMessageListener(m -> onMessage(t, m));
            }
            c.start();
            connection = c;
            connected = true;
            connectedSince = System.currentTimeMillis();
            lastError = null;
            warnedDown = false;
            log.info("observer subscribed to {} on {}", topics, brokerUrl);
        } catch (Exception e) {
            connected = false;
            lastError = e.getMessage();
            if (!warnedDown) {
                log.info("observer: broker {} not reachable yet ({}), retrying every {} s", brokerUrl, e.getMessage(), RECONNECT_MS / 1000);
                warnedDown = true;
            }
            closeQuietly();
        }
    }

    private void closeQuietly() {
        Connection c = connection;
        connection = null;
        if (c != null) try { c.close(); } catch (Exception ignored) { }
    }

    // ── messaggi ────────────────────────────────────────────────────────────

    void onMessage(String topic, Message m) {
        long now = System.currentTimeMillis();
        try {
            String id = m.getStringProperty("concernProbeId");
            if (id != null && !id.isBlank()) {
                if (!probes.containsKey(id) && probes.size() >= MAX_ENTRIES) return;
                probes.computeIfAbsent(id, ProbeSeen::new)
                      .seen(now, m.getStringProperty("concernProbeType"), m.getStringProperty("concernProbeNode"), topic);
                return;
            }
            // Senza header: probe legacy. Si raggruppa per senderID leggendo l'evento.
            String sender = "(unknown)", name = null, cls = null;
            if (m instanceof ObjectMessage om) {
                Object o = om.getObject();
                if (o instanceof ConcernAbstractEvent<?> e) {
                    sender = e.getSenderID() != null ? e.getSenderID() : "(none)";
                    name = e.getName();
                }
                if (o != null) cls = o.getClass().getSimpleName();
            } else if (m != null) {
                cls = m.getClass().getSimpleName();
            }
            if (!unmanaged.containsKey(sender) && unmanaged.size() >= MAX_ENTRIES) return;
            unmanaged.computeIfAbsent(sender, LegacySeen::new).seen(now, name, cls, topic);
        } catch (JMSException | RuntimeException e) {
            log.debug("observer: unreadable message on {}: {}", topic, e.getMessage());
        }
    }

    // ── interrogazioni ──────────────────────────────────────────────────────

    public boolean isConnected() { return connected; }
    public String  brokerUrl()   { return brokerUrl; }

    /** Messaggi arrivati al broker per una probe, o null se mai vista. */
    public Long arrivedCount(String probeId) {
        ProbeSeen s = probes.get(probeId);
        return s == null ? null : s.count;
    }

    public Map<String, Object> snapshot() {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> ps = new ArrayList<>();
        for (ProbeSeen s : probes.values()) ps.add(s.describe(now, offlineAfterMs));
        ps.sort(Comparator.comparing((Map<String, Object> x) -> String.valueOf(x.get("node")))
                .thenComparing(x -> String.valueOf(x.get("probeId"))));
        List<Map<String, Object>> legacy = new ArrayList<>();
        for (LegacySeen s : unmanaged.values()) legacy.add(s.describe(now, offlineAfterMs));
        legacy.sort(Comparator.comparing(x -> String.valueOf(x.get("senderID"))));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connected", connected);
        m.put("brokerUrl", brokerUrl);
        m.put("topics", topics);
        m.put("connectedSince", connected ? connectedSince : 0);
        if (lastError != null && !connected) m.put("lastError", lastError);
        m.put("offlineAfterSeconds", offlineAfterMs / 1000);
        m.put("probes", ps);
        m.put("unmanaged", legacy);
        return m;
    }

    /** Dimentica una probe della flotta (es. nodo dismesso). */
    public boolean forget(String probeId) { return probes.remove(probeId) != null; }

    static String state(long now, long lastSeen, long count, double avgIntervalMs, long offlineAfterMs) {
        long silence = now - lastSeen;
        if (silence > offlineAfterMs) return STATE_OFFLINE;
        if (count >= 2 && avgIntervalMs > 0 && silence > Math.max(3 * avgIntervalMs, MIN_SILENT_MS)) return STATE_SILENT;
        return STATE_ACTIVE;
    }

    /** Statistiche comuni: conteggio, intervallo medio (EWMA) e tasso dell'ultimo minuto. */
    abstract static class Seen {
        volatile long firstSeen, lastSeen, count;
        volatile double avgIntervalMs;
        volatile String topic;
        private final Deque<Long> recent = new ArrayDeque<>();

        synchronized void tick(long now, String topic) {
            if (count > 0) {
                double d = now - lastSeen;
                avgIntervalMs = count == 1 ? d : avgIntervalMs * 0.8 + d * 0.2;
            } else {
                firstSeen = now;
            }
            lastSeen = now;
            count++;
            this.topic = topic;
            recent.addLast(now);
            while (!recent.isEmpty() && now - recent.peekFirst() > RATE_WINDOW_MS) recent.removeFirst();
        }

        synchronized long lastMinute(long now) {
            while (!recent.isEmpty() && now - recent.peekFirst() > RATE_WINDOW_MS) recent.removeFirst();
            return recent.size();
        }

        void common(Map<String, Object> m, long now, long offlineAfterMs) {
            m.put("count", count);
            m.put("firstSeen", firstSeen);
            m.put("lastSeen", lastSeen);
            m.put("silenceMs", now - lastSeen);
            m.put("eventsLastMinute", lastMinute(now));
            m.put("avgIntervalMs", Math.round(avgIntervalMs));
            m.put("topic", topic);
            m.put("state", state(now, lastSeen, count, avgIntervalMs, offlineAfterMs));
        }
    }

    static final class ProbeSeen extends Seen {
        final String probeId;
        volatile String probeType, node;
        ProbeSeen(String id) { this.probeId = id; }

        void seen(long now, String type, String node, String topic) {
            if (type != null) this.probeType = type;
            if (node != null) this.node = node;
            tick(now, topic);
        }

        Map<String, Object> describe(long now, long offlineAfterMs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("probeId", probeId);
            m.put("probeType", probeType);
            m.put("node", node);
            common(m, now, offlineAfterMs);
            return m;
        }
    }

    static final class LegacySeen extends Seen {
        final String senderID;
        final Set<String> names = new LinkedHashSet<>();
        volatile String eventClass;
        LegacySeen(String s) { this.senderID = s; }

        synchronized void seen(long now, String name, String cls, String topic) {
            if (name != null && names.size() < 5) names.add(name);
            if (cls != null) eventClass = cls;
            tick(now, topic);
        }

        Map<String, Object> describe(long now, long offlineAfterMs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("senderID", senderID);
            m.put("eventClass", eventClass);
            synchronized (this) { m.put("eventNames", new ArrayList<>(names)); }
            common(m, now, offlineAfterMs);
            return m;
        }
    }
}
