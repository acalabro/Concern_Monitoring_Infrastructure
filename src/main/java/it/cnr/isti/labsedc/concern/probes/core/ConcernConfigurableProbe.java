package it.cnr.isti.labsedc.concern.probes.core;

import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;
import it.cnr.isti.labsedc.concern.probes.buffer.OfflineBuffer;
import it.cnr.isti.labsedc.concern.probes.jms.ActiveMqPublisher;
import it.cnr.isti.labsedc.concern.probes.source.SourceLog;
import it.cnr.isti.labsedc.concern.probes.source.SourceSink;
import it.cnr.isti.labsedc.concern.probes.util.PlaceholderResolver;
import jakarta.jms.JMSException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Probe configurabile: costruisce gli eventi e li pubblica con il proprio publisher JMS.
 *
 * Se il broker non risponde, la probe entra in buffering: l'evento va nel buffer offline e il
 * log della probe registra l'inizio con la causa. Finché il buffer non è vuoto gli eventi nuovi
 * vengono accodati dietro a quelli vecchi, così l'ordine si conserva. Quando lo svuotamento
 * periodico svuota la coda, il log registra la fine con eventi accodati e svuotati.
 *
 * Contatori e log appartengono al manager e sopravvivono alla ricreazione dell'istanza.
 */
public class ConcernConfigurableProbe implements SourceSink {

    private static final Logger log = LoggerFactory.getLogger(ConcernConfigurableProbe.class);

    private final ProbeDefinition   def;
    private final ActiveMqPublisher publisher;
    private final EventBuilder      eventBuilder;
    private final OfflineBuffer     buffer;
    private final ProbeCounters     counters;
    private final ProbeActivity     activity;
    private final BrokerConfig      effectiveBroker;

    public ConcernConfigurableProbe(ProbeDefinition def, String nodeId, String localBrokerUrl,
                                    OfflineBuffer buffer, ProbeCounters counters, ProbeActivity activity) {
        this.def             = def;
        this.buffer          = buffer;
        this.counters        = counters;
        this.activity        = activity;
        this.eventBuilder    = new EventBuilder(def, nodeId);
        this.effectiveBroker = BrokerConfig.effective(def.broker, localBrokerUrl,
                new PlaceholderResolver(Map.of(), Map.of("probe.id", def.id, "node", nodeId)));
        this.publisher       = new ActiveMqPublisher(effectiveBroker, def.id, def.probeType, nodeId);
    }

    // ── ingresso degli eventi ────────────────────────────────────────────────

    /** Ingest HTTP (POST :8282/ingest/{path}). */
    public IngestResult ingestHttp(Map<String, Object> payload) {
        return ingest(payload, EventBuilder.SOURCE_HTTP_INGEST);
    }

    /** Chiamato dalle sorgenti attive (csv-file, tail-file, synthetic, http-poll, …). */
    @Override
    public void accept(Map<String, Object> payload, String sourceLabel) {
        ingest(payload, sourceLabel);
    }

    public IngestResult ingest(Map<String, Object> payload, String sourceLabel) {
        counters.produced.incrementAndGet();
        ConcernBaseEvent<String> event;
        try {
            event = eventBuilder.build(payload, sourceLabel);
        } catch (RuntimeException e) {
            counters.failed.incrementAndGet();
            counters.lastError = "event build failed: " + e.getMessage();
            activity.error(counters.lastError);
            return IngestResult.failed(counters.lastError);
        }
        IngestResult r = dispatch(event);
        record(event, sourceLabel, r);
        return r;
    }

    // ── consegna ─────────────────────────────────────────────────────────────

    private synchronized IngestResult dispatch(ConcernBaseEvent<String> event) {
        counters.lastEventAt = System.currentTimeMillis();
        if (counters.isBuffering() && def.bufferEnabled()) {
            return enqueue(event);
        }
        try {
            publisher.send(event);
            counters.sent.incrementAndGet();
            counters.lastSuccessAt = System.currentTimeMillis();
            counters.lastError     = null;
            return IngestResult.sent(event.getSessionID());
        } catch (JMSException e) {
            counters.failed.incrementAndGet();
            counters.lastError = describe(e);
            log.warn("[{}] delivery failed: {}", def.id, counters.lastError);
            if (!def.bufferEnabled()) {
                activity.error("delivery failed, buffer disabled: " + counters.lastError);
                return IngestResult.failed(counters.lastError);
            }
            startBuffering(counters.lastError);
            return enqueue(event);
        }
    }

    private IngestResult enqueue(ConcernBaseEvent<String> event) {
        try {
            buffer.enqueue(def.id, event);
            counters.buffered.incrementAndGet();
            counters.episodeQueued.incrementAndGet();
            return IngestResult.buffered(event.getSessionID());
        } catch (Exception e) {
            counters.failed.incrementAndGet();
            counters.lastError = "buffer enqueue failed: " + e.getMessage();
            log.error("[{}] {}", def.id, counters.lastError);
            activity.error(counters.lastError);
            return IngestResult.failed(counters.lastError);
        }
    }

    /** Segna l'inizio di un episodio di buffering (idempotente). */
    synchronized void startBuffering(String cause) {
        if (counters.isBuffering()) return;
        counters.bufferingSince = System.currentTimeMillis();
        counters.episodeQueued.set(0);
        counters.episodeFlushed.set(0);
        String msg = "buffering started: broker " + effectiveBroker.url + " unreachable (" + cause + ")";
        log.warn("[{}] {}", def.id, msg);
        activity.warn(msg);
    }

    /**
     * Svuota il buffer verso il broker finché la consegna riesce.
     * @return eventi svuotati in questa chiamata
     */
    public synchronized int flushBuffer() {
        int flushed = 0;
        ConcernBaseEvent<?> e;
        while ((e = buffer.peek(def.id)) != null) {
            try {
                publisher.send(e);
            } catch (JMSException ex) {
                counters.lastError = describe(ex);
                break;
            }
            buffer.ack(def.id, e);
            counters.sent.incrementAndGet();
            counters.flushed.incrementAndGet();
            counters.episodeFlushed.incrementAndGet();
            counters.lastSuccessAt = System.currentTimeMillis();
            counters.lastError = null;
            flushed++;
        }
        if (flushed > 0) log.info("[{}] flushed {} buffered events", def.id, flushed);
        if (counters.isBuffering() && buffer.size(def.id) == 0) endBuffering();
        return flushed;
    }

    /** Chiude l'episodio di buffering, ad es. dopo lo svuotamento o lo scarto della coda. */
    synchronized void endBuffering() {
        if (!counters.isBuffering()) return;
        long secs = (System.currentTimeMillis() - counters.bufferingSince) / 1000;
        String msg = "buffering ended after " + secs + "s: " + counters.episodeQueued.get()
                + " events queued, " + counters.episodeFlushed.get() + " flushed";
        counters.bufferingSince = 0;
        log.info("[{}] {}", def.id, msg);
        activity.info(msg);
    }

    private void record(ConcernBaseEvent<String> e, String source, IngestResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ts",        e.getTimestamp());
        m.put("outcome",   r.status().name());
        m.put("source",    source);
        m.put("name",      e.getName());
        m.put("senderID",  e.getSenderID());
        m.put("sessionID", e.getSessionID());
        m.put("cepType",   String.valueOf(e.getCepType()));
        m.put("data",      e.getData());
        m.put("property",  e.getProperty());
        if (r.error() != null) m.put("error", r.error());
        activity.event(m);
    }

    private static String describe(JMSException e) {
        Throwable c = e;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        String msg = e.getMessage();
        if (c != e && c.getMessage() != null && (msg == null || !msg.contains(c.getMessage())))
            msg = (msg != null ? msg + ": " : "") + c.getMessage();
        return msg != null ? msg : e.getClass().getSimpleName();
    }

    public void close() { publisher.close(); }

    @Override public String        probeId()  { return def.id; }
    @Override public SourceLog     log()      { return activity; }

    public ProbeDefinition getDefinition()      { return def; }
    public BrokerConfig    getEffectiveBroker() { return effectiveBroker; }
    public ProbeCounters   getCounters()        { return counters; }
    public ProbeActivity   getActivity()        { return activity; }
}
