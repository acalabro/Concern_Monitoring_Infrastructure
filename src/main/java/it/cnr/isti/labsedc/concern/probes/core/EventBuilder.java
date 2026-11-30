package it.cnr.isti.labsedc.concern.probes.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.cnr.isti.labsedc.concern.cep.CepType;
import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;
import it.cnr.isti.labsedc.concern.probes.util.PlaceholderResolver;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Converte un payload arbitrario in un {@code ConcernBaseEvent<String>}.
 * I campi specifici della probe vanno nella stringa JSON {@code property}:
 * <pre>
 * { "schemaVersion": "1.0", "probeId": "...", "probeType": "ConcernXxx", "probeNode": "edge-01",
 *   "producedAt": 1714000000000, "source": "http-ingest"|"csv-file"|..., "payload": { ... } }
 * </pre>
 * Le regole leggono questi campi con {@code utils.ProbeUtils}.
 */
public class EventBuilder {

    public static final String SOURCE_HTTP_INGEST = "http-ingest";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ProbeDefinition def;
    private final String nodeId;
    private final Map<String, String> vars;

    public EventBuilder(ProbeDefinition def, String nodeId) {
        this.def    = def;
        this.nodeId = nodeId;
        this.vars   = Map.of("probe.id", def.id, "node", nodeId);
    }

    public ConcernBaseEvent<String> build(Map<String, Object> rawPayload, String sourceLabel) {
        long now = System.currentTimeMillis();
        EventTemplate t = def.eventTemplate != null ? def.eventTemplate : new EventTemplate();

        Map<String, Object> payload = mappingApplies(sourceLabel) ? applyMapping(rawPayload) : safe(rawPayload);

        Map<String, Object> property = new LinkedHashMap<>();
        property.put("schemaVersion", "1.0");
        property.put("probeId",       def.id);
        property.put("probeType",     def.probeType);
        property.put("probeNode",     nodeId);
        property.put("producedAt",    now);
        property.put("source",        sourceLabel);
        property.put("payload",       payload);

        String propertyJson;
        try {
            propertyJson = MAPPER.writeValueAsString(property);
        } catch (JsonProcessingException e) {
            propertyJson = "{\"schemaVersion\":\"1.0\",\"_error\":\"serialization failed\"}";
        }

        PlaceholderResolver r = new PlaceholderResolver(payload, vars);
        String eventName = orDefault(r.resolve(t.name), "ProbeEvent");
        String dest      = orDefault(r.resolve(t.destinationId), "Monitoring");
        String sid       = t.sessionId != null ? r.resolve(t.sessionId) : UUID.randomUUID().toString();
        String sender    = orDefault(r.resolveOrNull(t.senderId != null ? t.senderId : EventTemplate.DEFAULT_SENDER_ID), def.id);

        // data non deve mai essere null: MySQLStorageController chiama getData().getClass().
        // Se dataField manca o non si risolve, si usa il payload serializzato.
        String data = t.dataField != null ? r.resolveOrNull(t.dataField) : null;
        if (data == null || data.isEmpty()) {
            try { data = MAPPER.writeValueAsString(payload); }
            catch (Exception ignored) { data = payload.toString(); }
        }

        CepType cep = CepType.DROOLS;
        if (t.cepType != null) {
            try { cep = CepType.valueOf(t.cepType.trim().toUpperCase()); }
            catch (IllegalArgumentException ignored) { /* default DROOLS */ }
        }

        return new ConcernBaseEvent<>(now, sender, dest, sid, "noChecksum", eventName,
                                      data, cep, false, propertyJson);
    }

    /**
     * La mappatura propertyPayload si applica: per l'ingest HTTP solo con payloadMode=template;
     * per le sorgenti attive (e gli eventi di test) quando è definita.
     */
    boolean mappingApplies(String sourceLabel) {
        Map<String, String> m = def.eventTemplate != null ? def.eventTemplate.propertyPayload : null;
        if (m == null || m.isEmpty()) return false;
        if (SOURCE_HTTP_INGEST.equals(sourceLabel)) {
            return def.ingest != null && IngestConfig.MODE_TEMPLATE.equalsIgnoreCase(def.ingest.payloadMode);
        }
        return true;
    }

    private Map<String, Object> applyMapping(Map<String, Object> raw) {
        PlaceholderResolver r = new PlaceholderResolver(safe(raw), vars);
        Map<String, Object> out = new LinkedHashMap<>();
        def.eventTemplate.propertyPayload.forEach((k, v) -> out.put(k, r.resolveOrNull(v)));
        return out;
    }

    private static Map<String, Object> safe(Map<String, Object> m) {
        return m != null ? m : Map.of();
    }

    private static String orDefault(String v, String d) {
        return v == null || v.isBlank() ? d : v;
    }
}
