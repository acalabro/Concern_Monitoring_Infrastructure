package it.cnr.isti.labsedc.concern.probes.preview;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;
import it.cnr.isti.labsedc.concern.probes.core.BrokerConfig;
import it.cnr.isti.labsedc.concern.probes.core.EventBuilder;
import it.cnr.isti.labsedc.concern.probes.core.ProbeActivity;
import it.cnr.isti.labsedc.concern.probes.core.ProbeDefinition;
import it.cnr.isti.labsedc.concern.probes.core.ProbeManager;
import it.cnr.isti.labsedc.concern.probes.core.ProbeModuleConfig;
import it.cnr.isti.labsedc.concern.probes.source.SourceAdapter;
import it.cnr.isti.labsedc.concern.probes.source.SourceLog;
import it.cnr.isti.labsedc.concern.probes.source.SourceRegistry;
import it.cnr.isti.labsedc.concern.probes.source.SourceRunner;
import it.cnr.isti.labsedc.concern.probes.source.SourceSink;
import it.cnr.isti.labsedc.concern.probes.util.PlaceholderResolver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Anteprima di una probe: esegue la sorgente una volta (o usa un payload di esempio per le probe
 * solo-ingest) e restituisce il payload grezzo, la stringa property e il ConcernBaseEvent finale,
 * senza pubblicare nulla. Restituisce anche i campi del payload, per sceglierne uno come dataField,
 * e uno scheletro di regola.
 */
public class PreviewService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MAX_WAIT_MS = 15_000;

    private final ProbeModuleConfig cfg;
    private final SourceRegistry sources;
    private final ProbeManager manager;

    public PreviewService(ProbeModuleConfig cfg, SourceRegistry sources, ProbeManager manager) {
        this.cfg = cfg;
        this.sources = sources;
        this.manager = manager;
    }

    public Map<String, Object> preview(ProbeDefinition def, Map<String, Object> samplePayload,
                                       String ruleField, String ruleOperator, Double ruleThreshold) throws Exception {
        ProbeManager.normalise(def);
        if (def.id == null || def.id.isBlank()) def.id = "preview";

        List<String> notes = new ArrayList<>();
        Map<String, Object> raw;
        String label;
        if (samplePayload != null && !samplePayload.isEmpty()) {
            raw = samplePayload;
            label = def.source != null ? def.source.type : EventBuilder.SOURCE_HTTP_INGEST;
            notes.add("built from the sample payload you provided");
        } else if (def.source != null && def.source.type != null) {
            label = def.source.type;
            raw = runOnce(def, notes);
        } else {
            throw new IllegalArgumentException("this probe has no source: provide a sample payload to preview the event");
        }

        ConcernBaseEvent<String> e = new EventBuilder(def, cfg.nodeId).build(raw, label);
        Map<String, Object> property = JSON.readValue(e.getProperty(), new TypeReference<LinkedHashMap<String, Object>>() { });
        BrokerConfig broker = BrokerConfig.effective(def.broker, cfg.localBrokerUrl,
                new PlaceholderResolver(Map.of(), Map.of("probe.id", def.id, "node", cfg.nodeId)));

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("timestamp",     e.getTimestamp());
        event.put("name",          e.getName());
        event.put("senderID",      e.getSenderID());
        event.put("destinationID", e.getDestinationID());
        event.put("sessionID",     e.getSessionID());
        event.put("data",          e.getData());
        event.put("cepType",       String.valueOf(e.getCepType()));
        event.put("property",      e.getProperty());

        List<Map<String, Object>> fields = new ArrayList<>();
        collectFields("payload", property.get("payload"), fields);

        // Campo per la regola: quello richiesto, altrimenti il dataField se è ${payload.x}, altrimenti il primo numerico.
        String field = ruleField;
        if (field == null || field.isBlank()) {
            String df = def.eventTemplate != null ? def.eventTemplate.dataField : null;
            if (df != null && df.matches("\\$\\{payload\\.[A-Za-z0-9_.-]+}")) field = df.substring(2, df.length() - 1);
        }
        if (field == null || field.isBlank()) {
            field = fields.stream().filter(f -> "number".equals(f.get("type"))).map(f -> (String) f.get("path"))
                    .findFirst().orElse("payload.value");
        }
        double threshold = ruleThreshold != null ? ruleThreshold : suggestThreshold(fields, field);
        String op = ruleOperator != null && !ruleOperator.isBlank() ? ruleOperator : ">";

        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("field", field);
        rule.put("operator", op);
        rule.put("threshold", threshold);
        String ruleName = RuleSkeleton.defaultRuleName(def, field, op);
        rule.put("name", ruleName);
        rule.put("fileName", RuleSkeleton.fileName(ruleName));
        rule.put("drl", RuleSkeleton.generate(def, field, op, threshold, ruleName));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rawPayload", raw);
        m.put("property",   property);
        m.put("event",      event);
        m.put("topic",      broker.topic);
        m.put("brokerUrl",  broker.url);
        m.put("senderIdDynamic", manager.effectiveSenderId(def) == null);
        m.put("fields",     fields);
        m.put("rule",       rule);
        m.put("published",  false);
        m.put("notes",      notes);
        return m;
    }

    /** Avvia la sorgente, raccoglie il primo payload e la ferma. Nessun evento viene pubblicato. */
    private Map<String, Object> runOnce(ProbeDefinition def, List<String> notes) throws Exception {
        SourceAdapter adapter = sources.getAdapter(def.source.type);
        if (adapter == null) throw new IllegalArgumentException("unknown source type '" + def.source.type + "'");
        Map<String, Object> params = new LinkedHashMap<>(def.source.config != null ? def.source.config : Map.of());
        PlaceholderResolver r = new PlaceholderResolver(Map.of(), Map.of("probe.id", def.id, "node", cfg.nodeId));
        params.replaceAll((k, v) -> v instanceof String s && s.contains("${") ? r.resolve(s) : v);
        if ("tail-file".equals(def.source.type) && !"poll".equals(String.valueOf(params.getOrDefault("mode", "tail")))) {
            params.put("fromBeginning", true);   // in tail mode servono righe già presenti
            notes.add("tail mode: the preview reads the first line already in the file");
        }

        CountDownLatch got = new CountDownLatch(1);
        AtomicReference<Map<String, Object>> first = new AtomicReference<>();
        ProbeActivity activity = new ProbeActivity();
        SourceSink sink = new SourceSink() {
            @Override public void accept(Map<String, Object> payload, String sourceLabel) {
                if (first.compareAndSet(null, payload)) got.countDown();
            }
            @Override public String probeId() { return def.id + "(preview)"; }
            @Override public SourceLog log() { return activity; }
        };

        SourceRunner runner = adapter.create(sink, params);
        long wait = Math.min(MAX_WAIT_MS, waitFor(params));
        try {
            runner.start();
            if (!got.await(wait, TimeUnit.MILLISECONDS)) {
                List<Map<String, Object>> log = activity.recentLog();
                String why = log.isEmpty() ? "" : ": " + log.get(0).get("message");
                throw new IllegalStateException("the source produced nothing within " + wait / 1000 + " s" + why);
            }
        } finally {
            try { runner.stop(); } catch (Exception ignored) { }
        }
        notes.add("source " + def.source.type + " executed once, nothing published");
        return first.get();
    }

    private static long waitFor(Map<String, Object> p) {
        long interval = 0;
        for (String k : List.of("intervalMs", "pollIntervalMs", "perRowDelayMs")) {
            Object v = p.get(k);
            if (v instanceof Number n) interval = Math.max(interval, n.longValue());
            else if (v instanceof String s) try { interval = Math.max(interval, Long.parseLong(s.trim())); } catch (NumberFormatException ignored) { }
        }
        return Math.max(5_000, interval + 3_000);
    }

    @SuppressWarnings("unchecked")
    private static void collectFields(String prefix, Object v, List<Map<String, Object>> out) {
        if (v instanceof Map<?, ?> map) {
            ((Map<String, Object>) map).forEach((k, x) -> collectFields(prefix + "." + k, x, out));
            return;
        }
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("path", prefix);
        f.put("value", v);
        String type = v == null ? "null" : v instanceof Number ? "number" : v instanceof Boolean ? "boolean" : "string";
        if ("string".equals(type)) {
            try { Double.parseDouble(v.toString().trim()); type = "number"; } catch (NumberFormatException ignored) { }
        }
        f.put("type", type);
        out.add(f);
    }

    private static double suggestThreshold(List<Map<String, Object>> fields, String path) {
        for (Map<String, Object> f : fields) {
            if (path.equals(f.get("path")) && "number".equals(f.get("type"))) {
                try {
                    double v = Double.parseDouble(String.valueOf(f.get("value")));
                    double t = Math.abs(v) < 1e-9 ? 1 : v * 1.2;
                    return Math.round(t * 100) / 100.0;
                } catch (NumberFormatException ignored) { }
            }
        }
        return 0;
    }
}
