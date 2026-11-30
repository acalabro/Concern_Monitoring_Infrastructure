package it.cnr.isti.labsedc.concern.probes.ingest;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.cnr.isti.labsedc.concern.probes.core.IngestResult;
import it.cnr.isti.labsedc.concern.probes.core.ProbeDefinition;
import it.cnr.isti.labsedc.concern.probes.core.ProbeManager;
import it.cnr.isti.labsedc.concern.probes.core.ProbeRuntime;
import it.cnr.isti.labsedc.concern.probes.util.PlaceholderResolver;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ingest HTTP, con path e codici di risposta del runtime originale:
 * 200 inviato, 202 bufferizzato (o batch accettato), 400 body non valido, 401 token errato,
 * 404 path sconosciuto, 429 limite superato, 503 probe ferma o consegna fallita.
 *
 * <pre>
 * POST /ingest/{path}         body JSON (oggetto, o valore scalare → {"value": ...})
 * POST /ingest/{path}/batch   body JSON array di oggetti
 * </pre>
 */
@Path("ingest")
@Produces(MediaType.APPLICATION_JSON)
public class IngestResource {

    private static final ObjectMapper JSON = new ObjectMapper();

    @POST
    @Path("{path}")
    public Response ingestOne(@PathParam("path") String path,
                              @HeaderParam(HttpHeaders.AUTHORIZATION) String auth,
                              String body) {
        ProbeRuntime rt = resolve(path);
        Response err = check(rt, path, auth);
        if (err != null) return err;
        if (!rt.tryAcquireIngest()) return rateLimited(rt);

        Map<String, Object> payload;
        try {
            payload = readPayload(body);
        } catch (Exception e) {
            return json(400, Map.of("error", "invalid JSON body"));
        }
        IngestResult r = rt.getProbe().ingestHttp(payload);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status",  r.status().name().toLowerCase());
        m.put("eventId", r.eventId() != null ? r.eventId() : "");
        if (r.error() != null) m.put("error", r.error());
        return json(r.httpStatus(), m);
    }

    @POST
    @Path("{path}/batch")
    public Response ingestBatch(@PathParam("path") String path,
                                @HeaderParam(HttpHeaders.AUTHORIZATION) String auth,
                                String body) {
        ProbeRuntime rt = resolve(path);
        Response err = check(rt, path, auth);
        if (err != null) return err;

        List<Map<String, Object>> items;
        try {
            items = JSON.readValue(body, new TypeReference<List<Map<String, Object>>>() { });
            if (items == null) throw new IllegalArgumentException();
        } catch (Exception e) {
            return json(400, Map.of("error", "body must be a JSON array of objects"));
        }
        int sent = 0, buffered = 0, failed = 0, limited = 0;
        for (Map<String, Object> payload : items) {
            if (!rt.tryAcquireIngest()) { failed++; limited++; continue; }
            switch (rt.getProbe().ingestHttp(payload).status()) {
                case SENT:     sent++;     break;
                case BUFFERED: buffered++; break;
                default:       failed++;   break;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("received", items.size());
        m.put("sent", sent);
        m.put("buffered", buffered);
        m.put("failed", failed);
        if (limited > 0) m.put("rateLimited", limited);
        return json(202, m);
    }

    // ── helper ───────────────────────────────────────────────────────────────

    private static ProbeRuntime resolve(String path) {
        ProbeManager mgr = IngestServer.manager();
        return mgr == null ? null : mgr.getByIngestPath(path);
    }

    private static Response check(ProbeRuntime rt, String path, String auth) {
        if (rt == null || !rt.getDefinition().hasIngest() || rt.getDefinition().isEdge())
            return json(404, Map.of("error", "no probe with ingest path: " + path));
        ProbeDefinition d = rt.getDefinition();
        String expected = d.ingest.authToken != null
                ? new PlaceholderResolver(Map.of()).resolveOrNull(d.ingest.authToken) : null;
        if (d.ingest.authToken != null && !d.ingest.authToken.isBlank()) {
            if (expected == null || expected.isBlank()) {
                // Token configurato tramite ${env.*} ma variabile assente: meglio rifiutare che aprire.
                return json(401, Map.of("error", "ingest token not configured on the server"));
            }
            String given = auth != null && auth.startsWith("Bearer ") ? auth.substring(7).trim() : null;
            if (given == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                                                        given.getBytes(StandardCharsets.UTF_8)))
                return json(401, Map.of("error", "invalid or missing bearer token"));
        }
        if (rt.getState() != ProbeRuntime.State.RUNNING)
            return json(503, Map.of("error", "probe " + d.id + " is not running (state " + rt.getState() + ")"));
        return null;
    }

    private static Response rateLimited(ProbeRuntime rt) {
        return json(429, Map.of("error", "rate limit exceeded (" + rt.getDefinition().ingest.rateLimitPerSecond + "/s)"));
    }

    private static Map<String, Object> readPayload(String body) throws Exception {
        JsonNode node = JSON.readTree(body == null ? "" : body);
        if (node == null || node.isMissingNode()) throw new IllegalArgumentException("empty body");
        if (node.isObject()) return JSON.convertValue(node, new TypeReference<LinkedHashMap<String, Object>>() { });
        Map<String, Object> wrap = new LinkedHashMap<>();
        wrap.put("value", JSON.convertValue(node, Object.class));
        return wrap;
    }

    private static Response json(int status, Object entity) {
        try {
            return Response.status(status).type(MediaType.APPLICATION_JSON)
                    .entity(JSON.writeValueAsString(entity)).build();
        } catch (Exception e) {
            return Response.status(500).type(MediaType.APPLICATION_JSON).entity("{\"error\":\"serialization\"}").build();
        }
    }
}
