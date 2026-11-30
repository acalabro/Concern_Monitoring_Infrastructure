package it.cnr.isti.labsedc.concern.probes.core;

import it.cnr.isti.labsedc.concern.probes.buffer.OfflineBuffer;
import it.cnr.isti.labsedc.concern.probes.persist.ProbeConfigStore;
import it.cnr.isti.labsedc.concern.probes.source.SourceAdapter;
import it.cnr.isti.labsedc.concern.probes.source.SourceRegistry;
import it.cnr.isti.labsedc.concern.probes.util.PlaceholderResolver;
import it.cnr.isti.labsedc.concern.probes.violations.ViolationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Registro delle probe: definizioni persistite, istanze in esecuzione, contatori e log per probe.
 *
 * Errori: {@link NoSuchElementException} probe inesistente, {@link IllegalArgumentException}
 * definizione non valida, {@link IllegalStateException} operazione non ammessa nello stato attuale.
 */
public class ProbeManager {

    private static final Logger log = LoggerFactory.getLogger(ProbeManager.class);

    /** Id riservati ai sotto-percorsi di /api/probes. */
    private static final Set<String> RESERVED_IDS =
            Set.of("overview", "sources", "metrics", "catalog", "fleet", "preview", "import", "export");

    private final ProbeModuleConfig cfg;
    private final OfflineBuffer     buffer;
    private final ProbeConfigStore  store;
    private final SourceRegistry    sources;

    private final ConcurrentMap<String, ProbeRuntime>  byId       = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String>         byPath     = new ConcurrentHashMap<>(); // ingest path → id
    private final ConcurrentMap<String, ProbeCounters>  counters   = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ProbeActivity>  activities = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ProbeTimeseries> series    = new ConcurrentHashMap<>();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ScheduledExecutorService flushExec;
    private final ScheduledExecutorService samplerExec;
    private volatile ViolationRepository violations;
    private volatile it.cnr.isti.labsedc.concern.probes.observe.ProbeObserver observer;
    private volatile Runnable ingestListener = () -> { };

    public ProbeManager(ProbeModuleConfig cfg, OfflineBuffer buffer, ProbeConfigStore store, SourceRegistry sources) {
        this.cfg     = cfg;
        this.buffer  = buffer;
        this.store   = store;
        this.sources = sources;
        this.flushExec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "probes-buffer-flush");
            t.setDaemon(true);
            return t;
        });
        this.samplerExec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "probes-sampler");
            t.setDaemon(true);
            return t;
        });
    }

    /** Sorgente delle violazioni per probe (opzionale). */
    public void setViolationRepository(ViolationRepository repo) { this.violations = repo; }

    /** Observer JMS: fornisce gli arrivi al broker per la catena end-to-end (opzionale). */
    public void setObserver(it.cnr.isti.labsedc.concern.probes.observe.ProbeObserver o) { this.observer = o; }

    /** Chiamato quando cambia l'insieme delle probe locali con ingest in esecuzione. */
    public void setIngestListener(Runnable r) { this.ingestListener = r != null ? r : () -> { }; }

    public ProbeModuleConfig config() { return cfg; }
    public SourceRegistry    sources() { return sources; }

    /** Carica le definizioni e avvia solo quelle locali con autoStart: true. */
    public void bootstrap() {
        int loaded = 0, started = 0;
        try {
            for (ProbeDefinition def : store.loadAll()) {
                try {
                    normalise(def);
                    validate(def, null);
                    register(def);
                    loaded++;
                    if (def.autoStart && !def.isEdge()) {
                        if (byId.get(def.id).start()) started++;
                    }
                } catch (Exception e) {
                    log.error("bootstrap failed for {}: {}", def.id, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.error("bootstrap error: {}", e.getMessage());
        }
        log.info("probes loaded from {}: {} ({} auto-started)", store.directory().toAbsolutePath(), loaded, started);
        fireIngestChange();
        flushExec.scheduleWithFixedDelay(this::maintenance,
                cfg.retryIntervalSeconds, cfg.retryIntervalSeconds, TimeUnit.SECONDS);
        samplerExec.scheduleAtFixedRate(this::sampleAll,
                ProbeTimeseries.STEP_MS, ProbeTimeseries.STEP_MS, TimeUnit.MILLISECONDS);
    }

    // ── CRUD ─────────────────────────────────────────────────────────────────

    /** Crea una probe nuova; non la avvia. */
    public synchronized ProbeStatus create(ProbeDefinition def) throws Exception {
        normalise(def);
        if (def.id != null && byId.containsKey(def.id))
            throw new IllegalStateException("probe already exists: " + def.id);
        validate(def, null);
        store.save(def);            // assegna l'id se manca
        if (byId.containsKey(def.id)) throw new IllegalStateException("probe already exists: " + def.id);
        register(def);
        byId.get(def.id).getProbe().getActivity().info("created");
        return statusOf(def.id);
    }

    /** Sostituisce la definizione; se la probe girava viene riavviata con la nuova. */
    public synchronized ProbeStatus update(String id, ProbeDefinition def) throws Exception {
        ProbeRuntime old = required(id);
        def.id = id;
        normalise(def);
        validate(def, id);
        boolean wasRunning = old.getState() == ProbeRuntime.State.RUNNING;
        if (differsOnlyInAutoStart(old.getDefinition(), def)) {
            // Cambia solo l'avvio automatico: si salva senza fermare la probe.
            store.save(def);
            old.getDefinition().autoStart = def.autoStart;
            old.getProbe().getActivity().info("autoStart set to " + def.autoStart);
            return statusOf(id);
        }
        store.save(def);
        destroyInternal(id);
        register(def);
        ProbeRuntime rt = byId.get(id);
        rt.getProbe().getActivity().info("definition updated");
        if (wasRunning && !def.isEdge()) rt.start();
        fireIngestChange();
        return statusOf(id);
    }

    public synchronized void delete(String id) throws Exception {
        required(id);
        destroyInternal(id);
        store.delete(id);
        long dropped = buffer.clear(id);
        if (dropped > 0) log.info("[{}] deleted with {} buffered events discarded", id, dropped);
        counters.remove(id);
        activities.remove(id);
        series.remove(id);
        fireIngestChange();
    }

    // ── ciclo di vita ────────────────────────────────────────────────────────

    public synchronized ProbeStatus start(String id) {
        ProbeRuntime rt = required(id);
        ProbeDefinition def = rt.getDefinition();
        if (def.isEdge())
            throw new IllegalStateException("probe " + id + " has deployment 'edge': it never runs locally");
        if (rt.getState() != ProbeRuntime.State.RUNNING) {
            // Istanza nuova a ogni avvio: i runner fermati non ripartono. Contatori e log restano.
            destroyInternal(id);
            register(def);
            rt = byId.get(id);
            if (!rt.start()) {
                throw new IllegalStateException("probe " + id + " failed to start: " + rt.getProbe().getCounters().lastError);
            }
            ProbeRuntime started = rt;
            if (buffer.size(id) > 0) flushExec.execute(() -> flushQuietly(started));
        }
        fireIngestChange();
        return statusOf(id);
    }

    public synchronized ProbeStatus stop(String id) {
        required(id).stop();
        fireIngestChange();
        return statusOf(id);
    }

    public synchronized ProbeStatus restart(String id) {
        ProbeRuntime rt = required(id);
        if (rt.getDefinition().isEdge())
            throw new IllegalStateException("probe " + id + " has deployment 'edge': it never runs locally");
        rt.stop();
        return start(id);
    }

    // ── eventi di prova e buffer ─────────────────────────────────────────────

    /** Pubblica un evento di prova con il payload dato (o uno di default). */
    public IngestResult testEvent(String id, Map<String, Object> payload) {
        ProbeRuntime rt = required(id);
        if (rt.getDefinition().isEdge())
            throw new IllegalStateException("probe " + id + " has deployment 'edge': use preview instead");
        Map<String, Object> p = payload;
        if (p == null || p.isEmpty()) {
            p = new LinkedHashMap<>();
            p.put("value", 0);
            p.put("test", true);
            p.put("ts", System.currentTimeMillis());
        }
        return rt.getProbe().ingest(p, "test-event");
    }

    public Map<String, Object> bufferInfo(String id) {
        ProbeRuntime rt = required(id);
        Map<String, Object> m = new LinkedHashMap<>();
        long oldest = buffer.oldestTimestamp(id);
        ProbeCounters c = rt.getProbe().getCounters();
        m.put("probeId",         id);
        m.put("enabled",         rt.getDefinition().bufferEnabled());
        m.put("size",            buffer.size(id));
        m.put("oldestTimestamp", oldest);
        m.put("oldestAgeMs",     oldest > 0 ? System.currentTimeMillis() - oldest : 0);
        m.put("bufferingSince",  c.bufferingSince);
        m.put("bufferedTotal",   c.buffered.get());
        m.put("flushedTotal",    c.flushed.get());
        m.put("droppedTotal",    c.dropped.get());
        if (rt.getDefinition().buffer != null) {
            m.put("maxSizeMB",   rt.getDefinition().buffer.maxSizeMB);
            m.put("maxAgeHours", rt.getDefinition().buffer.maxAgeHours);
        }
        return m;
    }

    /** Svuota subito il buffer verso il broker, anche a probe ferma. */
    public Map<String, Object> flush(String id) {
        ProbeRuntime rt = required(id);
        int flushed = rt.getProbe().flushBuffer();
        Map<String, Object> m = bufferInfo(id);
        m.put("flushed", flushed);
        if (rt.getProbe().getCounters().lastError != null && (long) m.get("size") > 0)
            m.put("error", rt.getProbe().getCounters().lastError);
        return m;
    }

    /** Scarta gli eventi in coda. */
    public Map<String, Object> discardBuffer(String id) {
        ProbeRuntime rt = required(id);
        long dropped;
        synchronized (rt.getProbe()) {
            dropped = buffer.clear(id);
            rt.getProbe().getCounters().dropped.addAndGet(dropped);
            if (dropped > 0) rt.getProbe().getActivity().warn(dropped + " buffered events discarded on request");
            rt.getProbe().endBuffering();
        }
        Map<String, Object> m = bufferInfo(id);
        m.put("discarded", dropped);
        return m;
    }

    // ── throughput e violazioni ─────────────────────────────────────────────

    /** Campioni di throughput degli ultimi rangeMs (max 1 h). */
    public List<Map<String, Object>> timeseries(String id, long rangeMs) {
        required(id);
        ProbeTimeseries ts = series.get(id);
        return ts == null ? List.of() : ts.since(rangeMs);
    }

    /** Ultime violazioni attribuite alla probe; null se il DB non risponde, vuoto se il senderId è dinamico. */
    public Map<String, Object> violations(String id, int limit) {
        ProbeRuntime rt = required(id);
        String sender = effectiveSenderId(rt.getDefinition());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("probeId", id);
        m.put("senderId", sender);
        ViolationRepository repo = violations;
        if (sender == null) {
            m.put("available", false);
            m.put("reason", "senderId depends on the payload: violations cannot be attributed to this probe");
            m.put("violations", List.of());
            return m;
        }
        List<Map<String, Object>> list = repo == null ? null : repo.recent(sender, limit);
        m.put("available", list != null);
        if (list == null) m.put("reason", "violation database not reachable");
        m.put("violations", list != null ? list : List.of());
        return m;
    }

    // ── interrogazioni ───────────────────────────────────────────────────────

    public ProbeRuntime get(String id) { return byId.get(id); }

    public ProbeRuntime getByIngestPath(String path) {
        String id = byPath.get(path);
        return id != null ? byId.get(id) : null;
    }

    public List<ProbeStatus> listStatus() {
        List<ProbeStatus> out = new ArrayList<>();
        for (ProbeRuntime rt : byId.values()) out.add(toStatus(rt));
        out.sort(Comparator.comparing(s -> s.id));
        attachViolations(out);
        return out;
    }

    public ProbeStatus statusOf(String id) {
        ProbeStatus s = toStatus(required(id));
        attachViolations(List.of(s));
        return s;
    }

    private void attachViolations(List<ProbeStatus> list) {
        ViolationRepository repo = violations;
        if (repo == null) return;
        Set<String> senders = new HashSet<>();
        for (ProbeStatus s : list) if (s.senderId != null) senders.add(s.senderId);
        if (senders.isEmpty()) return;
        Map<String, ViolationRepository.Summary> sum = repo.summaries(senders);
        if (sum == null) return;
        for (ProbeStatus s : list) {
            ViolationRepository.Summary v = s.senderId != null ? sum.get(s.senderId) : null;
            if (v == null) continue;
            s.violationCount  = v.count();
            s.lastViolationAt = v.lastTimestamp() > 0 ? v.lastTimestamp() : null;
        }
    }

    /** senderID degli eventi se non dipende dal payload, altrimenti null. */
    public String effectiveSenderId(ProbeDefinition d) {
        String tmpl = d.eventTemplate != null && d.eventTemplate.senderId != null
                ? d.eventTemplate.senderId : EventTemplate.DEFAULT_SENDER_ID;
        if (tmpl.contains("${payload") || tmpl.contains("${uuid}") || tmpl.contains("${now}")) return null;
        return new PlaceholderResolver(Map.of(), Map.of("probe.id", d.id, "node", cfg.nodeId)).resolveOrNull(tmpl);
    }

    private static boolean differsOnlyInAutoStart(ProbeDefinition oldDef, ProbeDefinition newDef) {
        if (oldDef.autoStart == newDef.autoStart) return false;
        ObjectNode a = JSON.valueToTree(oldDef), b = JSON.valueToTree(newDef);
        a.remove("autoStart");
        b.remove("autoStart");
        return a.equals(b);
    }

    private void sampleAll() {
        long now = System.currentTimeMillis();
        for (ProbeRuntime rt : byId.values()) {
            String id = rt.getDefinition().id;
            try {
                series.computeIfAbsent(id, k -> new ProbeTimeseries())
                      .sample(now, rt.getProbe().getCounters(), buffer.size(id));
            } catch (Exception e) {
                log.debug("sampling error {}: {}", id, e.getMessage());
            }
        }
    }

    public ProbeRuntime required(String id) {
        ProbeRuntime rt = id == null ? null : byId.get(id);
        if (rt == null) throw new NoSuchElementException("no probe: " + id);
        return rt;
    }

    /** True se almeno una probe locale con ingest è in esecuzione: serve la porta 8282. */
    public boolean hasRunningIngest() {
        for (ProbeRuntime rt : byId.values()) {
            if (rt.getState() == ProbeRuntime.State.RUNNING && !rt.getDefinition().isEdge()
                    && rt.getDefinition().hasIngest()) return true;
        }
        return false;
    }

    // ── interni ──────────────────────────────────────────────────────────────

    /** Valori di default che rendono una definizione utilizzabile. */
    public static void normalise(ProbeDefinition def) {
        if (def.id != null) def.id = def.id.trim();
        if (def.deployment == null || def.deployment.isBlank()) def.deployment = ProbeDefinition.DEPLOYMENT_LOCAL;
        def.deployment = def.deployment.trim().toLowerCase();
        if (def.probeType == null || def.probeType.isBlank()) def.probeType = def.name != null ? def.name : def.id;
        if (def.name == null || def.name.isBlank()) def.name = def.probeType;
        if (def.broker == null) def.broker = new BrokerConfig();
        if (def.eventTemplate == null) def.eventTemplate = new EventTemplate();
        if (def.eventTemplate.senderId == null || def.eventTemplate.senderId.isBlank())
            def.eventTemplate.senderId = EventTemplate.DEFAULT_SENDER_ID;
        if (def.buffer == null) def.buffer = new BufferConfig();
        if (def.ingest != null && (def.ingest.payloadMode == null || def.ingest.payloadMode.isBlank()))
            def.ingest.payloadMode = IngestConfig.MODE_PASSTHROUGH;
    }

    private void validate(ProbeDefinition def, String existingId) {
        if (def.id != null) {
            ProbeConfigStore.validateId(def.id);
            if (RESERVED_IDS.contains(def.id)) throw new IllegalArgumentException("probe id '" + def.id + "' is reserved");
        }
        if (def.probeType == null || def.probeType.isBlank())
            throw new IllegalArgumentException("probeType is required");
        if (!ProbeDefinition.DEPLOYMENT_LOCAL.equals(def.deployment) && !ProbeDefinition.DEPLOYMENT_EDGE.equals(def.deployment))
            throw new IllegalArgumentException("deployment must be 'local' or 'edge'");
        if (def.source == null && !def.hasIngest())
            throw new IllegalArgumentException("a probe needs a source, an enabled ingest, or both");
        if (def.source != null) {
            if (def.source.type == null || def.source.type.isBlank())
                throw new IllegalArgumentException("source.type is required");
            if (sources.getAdapter(def.source.type) == null)
                throw new IllegalArgumentException("unknown source type '" + def.source.type
                        + "', available: " + sources.all().keySet());
        }
        String cep = def.eventTemplate.cepType;
        if (cep != null && !cep.equalsIgnoreCase("DROOLS") && !cep.equalsIgnoreCase("ESPER"))
            throw new IllegalArgumentException("eventTemplate.cepType must be DROOLS or ESPER");
        if (def.ingest != null) {
            String mode = def.ingest.payloadMode;
            if (!IngestConfig.MODE_PASSTHROUGH.equalsIgnoreCase(mode) && !IngestConfig.MODE_TEMPLATE.equalsIgnoreCase(mode))
                throw new IllegalArgumentException("ingest.payloadMode must be 'passthrough' or 'template'");
            if (def.ingest.rateLimitPerSecond < 0)
                throw new IllegalArgumentException("ingest.rateLimitPerSecond must be >= 0");
        }
        String path = def.ingestPath();
        if (path != null) {
            if (!path.matches("[A-Za-z0-9._-]+"))
                throw new IllegalArgumentException("ingest path '" + path + "' may contain only letters, digits, '.', '_' or '-'");
            for (ProbeRuntime other : byId.values()) {
                String otherId = other.getDefinition().id;
                if (otherId.equals(existingId) || otherId.equals(def.id)) continue;
                if (path.equals(other.getDefinition().ingestPath()))
                    throw new IllegalArgumentException("ingest path '" + path + "' already used by probe " + otherId);
            }
        }
        if (def.buffer.maxSizeMB < 0 || def.buffer.maxAgeHours < 0)
            throw new IllegalArgumentException("buffer limits must be >= 0");
    }

    private void register(ProbeDefinition def) {
        ProbeCounters c = counters.computeIfAbsent(def.id, k -> new ProbeCounters());
        ProbeActivity a = activities.computeIfAbsent(def.id, k -> new ProbeActivity());
        ConcernConfigurableProbe probe = new ConcernConfigurableProbe(def, cfg.nodeId, cfg.localBrokerUrl, buffer, c, a);
        SourceAdapter adapter = null;
        Map<String, Object> sourceParams = Map.of();
        if (def.source != null && def.source.type != null) {
            adapter = sources.getAdapter(def.source.type);
            if (adapter == null) log.warn("unknown source type '{}' for probe {}", def.source.type, def.id);
            sourceParams = resolveParams(def, def.source.config != null ? def.source.config : Map.of());
        }
        byId.put(def.id, new ProbeRuntime(def, probe, adapter, sourceParams));
        String path = def.ingestPath();
        if (path != null && !def.isEdge()) byPath.put(path, def.id);
        // Eventi rimasti in coda (es. da un'esecuzione precedente): i nuovi vanno accodati dietro.
        if (def.bufferEnabled() && !c.isBuffering() && buffer.size(def.id) > 0) {
            probe.startBuffering("events pending in the offline buffer");
        }
    }

    /** Risolve ${env.*}, ${probe.id}, ${node} nei parametri testuali della sorgente (la definizione resta invariata). */
    private Map<String, Object> resolveParams(ProbeDefinition def, Map<String, Object> params) {
        PlaceholderResolver r = new PlaceholderResolver(Map.of(), Map.of("probe.id", def.id, "node", cfg.nodeId));
        Map<String, Object> out = new LinkedHashMap<>();
        params.forEach((k, v) -> out.put(k, v instanceof String s && s.contains("${") ? r.resolve(s) : v));
        return out;
    }

    private void destroyInternal(String id) {
        ProbeRuntime rt = byId.remove(id);
        if (rt == null) return;
        rt.destroy();
        byPath.values().removeIf(id::equals);
    }

    /** Ogni retryIntervalSeconds: limiti del buffer per tutte le probe, svuotamento per quelle avviate. */
    private void maintenance() {
        for (ProbeRuntime rt : byId.values()) {
            ProbeDefinition d = rt.getDefinition();
            try {
                if (d.bufferEnabled()) {
                    long dropped = buffer.prune(d.id, d.buffer.maxSizeMB * 1024L * 1024L, d.buffer.maxAgeHours * 3_600_000L);
                    if (dropped > 0) {
                        rt.getProbe().getCounters().dropped.addAndGet(dropped);
                        String msg = dropped + " buffered events discarded (limits maxSizeMB=" + d.buffer.maxSizeMB
                                + ", maxAgeHours=" + d.buffer.maxAgeHours + ")";
                        rt.getProbe().getActivity().warn(msg);
                        log.warn("[{}] {}", d.id, msg);
                    }
                }
                if (rt.getState() == ProbeRuntime.State.RUNNING) flushQuietly(rt);
            } catch (Exception e) {
                log.debug("maintenance error {}: {}", d.id, e.getMessage());
            }
        }
    }

    private void flushQuietly(ProbeRuntime rt) {
        try {
            if (buffer.size(rt.getDefinition().id) > 0 || rt.getProbe().getCounters().isBuffering())
                rt.getProbe().flushBuffer();
        } catch (Exception e) {
            log.debug("flush error {}: {}", rt.getDefinition().id, e.getMessage());
        }
    }

    private void fireIngestChange() {
        try { ingestListener.run(); }
        catch (Exception e) { log.error("ingest listener failed: {}", e.getMessage()); }
    }

    private ProbeStatus toStatus(ProbeRuntime rt) {
        ProbeDefinition d = rt.getDefinition();
        ProbeCounters   c = rt.getProbe().getCounters();
        ProbeStatus s = new ProbeStatus();
        s.id                 = d.id;
        s.name               = d.name;
        s.probeType          = d.probeType;
        s.deployment         = d.deployment;
        s.autoStart          = d.autoStart;
        s.state              = rt.getState().name();
        s.brokerUrl          = d.broker != null && d.broker.url != null ? d.broker.url : BrokerConfig.LOCAL;
        s.effectiveBrokerUrl = rt.getProbe().getEffectiveBroker().url;
        s.topic              = rt.getProbe().getEffectiveBroker().topic;
        s.ingestEnabled      = d.hasIngest();
        s.ingestPath         = d.ingestPath();
        s.sourceEnabled      = d.source != null;
        s.sourceType         = d.source != null ? d.source.type : null;
        s.senderId           = effectiveSenderId(d);
        s.producedCount      = c.produced.get();
        s.sentCount          = c.sent.get();
        s.arrivedCount       = observer != null ? observer.arrivedCount(d.id) : null;
        s.failedCount        = c.failed.get();
        s.bufferedCount      = c.buffered.get();
        s.flushedCount       = c.flushed.get();
        s.droppedCount       = c.dropped.get();
        s.bufferSize         = buffer.size(d.id);
        s.bufferingSince     = c.bufferingSince;
        s.lastEventAt        = c.lastEventAt;
        s.lastSuccessAt      = c.lastSuccessAt;
        s.lastError          = c.lastError;
        return s;
    }

    public void shutdown() {
        flushExec.shutdownNow();
        samplerExec.shutdownNow();
        for (String id : new ArrayList<>(byId.keySet())) {
            try { destroyInternal(id); } catch (Exception ignored) { }
        }
        fireIngestChange();
    }
}
