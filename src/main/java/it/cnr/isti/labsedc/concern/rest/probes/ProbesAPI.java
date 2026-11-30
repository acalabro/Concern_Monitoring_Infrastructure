package it.cnr.isti.labsedc.concern.rest.probes;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.cnr.isti.labsedc.concern.ConcernApp;
import it.cnr.isti.labsedc.concern.probes.core.IngestResult;
import it.cnr.isti.labsedc.concern.probes.core.ProbeDefinition;
import it.cnr.isti.labsedc.concern.probes.core.ProbeManager;
import it.cnr.isti.labsedc.concern.probes.core.ProbeModule;
import it.cnr.isti.labsedc.concern.probes.core.ProbeRuntime;
import it.cnr.isti.labsedc.concern.probes.core.ProbeStatus;
import it.cnr.isti.labsedc.concern.probes.core.ProbeTimeseries;
import it.cnr.isti.labsedc.concern.probes.export.ExportService;
import it.cnr.isti.labsedc.concern.probes.ingest.IngestServer;
import it.cnr.isti.labsedc.concern.probes.preview.RuleSkeleton;
import it.cnr.isti.labsedc.concern.probes.source.SourceAdapter;
import it.cnr.isti.labsedc.concern.probes.persist.ProbeConfigStore;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.Callable;

/**
 * API di gestione delle probe sulla porta 8181, dietro JwtFilter: le GET sono aperte a ogni ruolo
 * autenticato, POST/PUT/DELETE richiedono ADMIN. L'ingest dei dati è sulla porta 8282.
 *
 * Fase 1: CRUD, ciclo di vita, eventi di prova, buffer, eventi recenti e log, sorgenti, metriche.
 * Fase 2: throughput campionato lato server e violazioni attribuite a ogni probe.
 * Fase 3: catalogo dei template, anteprima dell'evento, scheletro di regola, export (solo ADMIN).
 * Fase 4: flotta remota vista dall'Observer JMS, export di più probe in un pacchetto.
 */
@Path("api/probes")
@Produces(MediaType.APPLICATION_JSON)
public class ProbesAPI {

    private static final Logger log = LoggerFactory.getLogger(ProbesAPI.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    // ── elenco e panoramica ─────────────────────────────────────────────────

    @GET
    public Response list() {
        return run(() -> ok(manager().listStatus()));
    }

    @GET
    @Path("overview")
    public Response overview() {
        return run(() -> {
            ProbeModule mod = ProbeModule.get();
            List<ProbeStatus> all = mod.manager().listStatus();
            long sent = 0, failed = 0, buffered = 0, queued = 0, produced = 0;
            Long violationsTotal = null;
            int running = 0, local = 0, edge = 0, errors = 0, buffering = 0;
            for (ProbeStatus s : all) {
                sent += s.sentCount; failed += s.failedCount; buffered += s.bufferedCount; queued += s.bufferSize;
                if ("RUNNING".equals(s.state)) running++;
                if ("ERROR".equals(s.state)) errors++;
                if ("edge".equals(s.deployment)) edge++; else local++;
                if (s.bufferingSince > 0) buffering++;
                produced += s.producedCount;
                if (s.violationCount != null) violationsTotal = (violationsTotal == null ? 0 : violationsTotal) + s.violationCount;
            }
            IngestServer ing = mod.ingestServer();
            Map<String, Object> ingest = new LinkedHashMap<>();
            ingest.put("port", ing.port());
            ingest.put("open", ing.isOpen());
            if (ing.lastError() != null) ingest.put("lastError", ing.lastError());

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("mode",              mod.config().mode);
            // In modalità "solo Probe Manager" il monitoraggio non è in questa JVM: stato non noto.
            m.put("monitoringRunning", mod.config().standalone() ? null : ConcernApp.isRunning());
            m.put("nodeId",            mod.config().nodeId);
            m.put("localBrokerUrl",    mod.config().localBrokerUrl);
            m.put("publicBrokerUrl",   mod.config().publicBrokerUrl);
            Map<String, Object> edgeRt = new LinkedHashMap<>();
            edgeRt.put("available", mod.export().edgeJarAvailable());
            edgeRt.put("version", mod.export().edgeJarVersion());
            m.put("edgeRuntime",       edgeRt);
            m.put("probesDir",         mod.config().probesDir);
            m.put("startedBy",         mod.startedBy().name());
            m.put("startedAt",         mod.startedAt());
            m.put("probes",            all.size());
            m.put("running",           running);
            m.put("errors",            errors);
            m.put("local",             local);
            m.put("edge",              edge);
            m.put("buffering",         buffering);
            m.put("producedCount",     produced);
            m.put("sentCount",         sent);
            m.put("failedCount",       failed);
            m.put("bufferedCount",     buffered);
            m.put("bufferSize",        queued);
            m.put("violationCount",    violationsTotal);
            m.put("ingest",            ingest);
            return ok(m);
        });
    }

    @GET
    @Path("sources")
    public Response sources() {
        return run(() -> {
            List<Map<String, Object>> out = new java.util.ArrayList<>();
            for (SourceAdapter a : ProbeModule.get().sources().all().values()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("type", a.type());
                m.put("description", a.description());
                m.put("edgeSupported", a.edgeSupported());
                m.put("params", a.params());
                out.add(m);
            }
            return ok(out);
        });
    }

    /** Contatori in formato Prometheus. */
    @GET
    @Path("metrics")
    @Produces("text/plain; version=0.0.4")
    public Response metrics() {
        try {
            List<ProbeStatus> all = manager().listStatus();
            StringBuilder sb = new StringBuilder();
            metric(sb, "concern_probe_events_sent_total",     "Events delivered to the broker",           "counter", all, s -> s.sentCount);
            metric(sb, "concern_probe_events_failed_total",   "Delivery failures",                        "counter", all, s -> s.failedCount);
            metric(sb, "concern_probe_events_buffered_total", "Events put in the offline buffer",         "counter", all, s -> s.bufferedCount);
            metric(sb, "concern_probe_events_dropped_total",  "Buffered events discarded",                "counter", all, s -> s.droppedCount);
            metric(sb, "concern_probe_buffer_size",           "Events currently in the offline buffer",   "gauge",   all, s -> s.bufferSize);
            metric(sb, "concern_probe_running",               "1 if the probe is running",                "gauge",   all, s -> "RUNNING".equals(s.state) ? 1 : 0);
            return Response.ok(sb.toString()).type("text/plain; version=0.0.4").build();
        } catch (Exception e) {
            log.error("metrics failed", e);
            return Response.status(500).type(MediaType.TEXT_PLAIN).entity("# error: " + e.getMessage() + "\n").build();
        }
    }

    // ── CRUD ─────────────────────────────────────────────────────────────────

    /** Crea da JSON o YAML (Content-Type application/yaml). Non avvia la probe. */
    @POST
    @Consumes(MediaType.WILDCARD)
    public Response create(@HeaderParam(HttpHeaders.CONTENT_TYPE) String contentType, String body) {
        return run(() -> json(201, manager().create(parse(contentType, body))));
    }

    @GET
    @Path("{id}")
    public Response get(@PathParam("id") String id) {
        return run(() -> {
            ProbeManager mgr = manager();
            ProbeRuntime rt = mgr.required(id);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", mgr.statusOf(id));
            m.put("definition", rt.getDefinition());
            return ok(m);
        });
    }

    /** Definizione in YAML, come salvata su disco. */
    @GET
    @Path("{id}/yaml")
    @Produces("application/yaml")
    public Response getYaml(@PathParam("id") String id) {
        return run(() -> Response.ok(ProbeConfigStore.YAML.writerWithDefaultPrettyPrinter()
                .writeValueAsString(manager().required(id).getDefinition())).type("application/yaml").build());
    }

    @PUT
    @Path("{id}")
    @Consumes(MediaType.WILDCARD)
    public Response update(@PathParam("id") String id,
                           @HeaderParam(HttpHeaders.CONTENT_TYPE) String contentType, String body) {
        return run(() -> {
            ProbeDefinition def = parse(contentType, body);
            if (def.id != null && !def.id.equals(id))
                throw new IllegalArgumentException("id in body (" + def.id + ") differs from path (" + id + ")");
            return ok(manager().update(id, def));
        });
    }

    @DELETE
    @Path("{id}")
    public Response delete(@PathParam("id") String id) {
        return run(() -> {
            manager().delete(id);
            return Response.noContent().build();
        });
    }

    // ── ciclo di vita ────────────────────────────────────────────────────────

    @POST
    @Path("{id}/start")
    public Response start(@PathParam("id") String id) {
        return run(() -> ok(manager().start(id)));
    }

    @POST
    @Path("{id}/stop")
    public Response stop(@PathParam("id") String id) {
        return run(() -> ok(manager().stop(id)));
    }

    @POST
    @Path("{id}/restart")
    public Response restart(@PathParam("id") String id) {
        return run(() -> ok(manager().restart(id)));
    }

    /** Pubblica un evento di prova; il body (opzionale) è il payload JSON. */
    @POST
    @Path("{id}/test-event")
    @Consumes(MediaType.WILDCARD)
    public Response testEvent(@PathParam("id") String id, String body) {
        return run(() -> {
            Map<String, Object> payload = null;
            if (body != null && !body.isBlank()) {
                try {
                    payload = JSON.readValue(body, new TypeReference<LinkedHashMap<String, Object>>() { });
                } catch (Exception e) {
                    throw new IllegalArgumentException("test-event body must be a JSON object");
                }
            }
            IngestResult r = manager().testEvent(id, payload);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", r.status().name().toLowerCase());
            m.put("eventId", r.eventId() != null ? r.eventId() : "");
            if (r.error() != null) m.put("error", r.error());
            return json(r.httpStatus(), m);
        });
    }

    // ── osservazione ────────────────────────────────────────────────────────

    /** Ultimi eventi prodotti e log della probe, dal più recente. */
    @GET
    @Path("{id}/events")
    public Response events(@PathParam("id") String id) {
        return run(() -> {
            ProbeRuntime rt = manager().required(id);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("probeId", id);
            m.put("events", rt.getProbe().getActivity().recentEvents());
            m.put("log", rt.getProbe().getActivity().recentLog());
            return ok(m);
        });
    }

    /** Throughput campionato lato server ogni 5 s; range: 5m, 15m, 30m, 1h (default). */
    @GET
    @Path("{id}/timeseries")
    public Response timeseries(@PathParam("id") String id, @QueryParam("range") String range) {
        return run(() -> {
            long rangeMs = parseRange(range);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("probeId", id);
            m.put("stepMs", ProbeTimeseries.STEP_MS);
            m.put("rangeMs", rangeMs);
            m.put("samples", manager().timeseries(id, rangeMs));
            return ok(m);
        });
    }

    /** Violazioni attribuite alla probe (probeNameThatTriggersError = senderId). */
    @GET
    @Path("{id}/violations")
    public Response violations(@PathParam("id") String id, @QueryParam("limit") Integer limit) {
        return run(() -> ok(manager().violations(id, limit != null ? limit : 50)));
    }

    // ── catalogo dei template ───────────────────────────────────────────────

    @GET
    @Path("catalog")
    public Response catalog() {
        return run(() -> ok(ProbeModule.get().templates().list()));
    }

    @GET
    @Path("catalog/{templateId}")
    public Response template(@PathParam("templateId") String templateId) {
        return run(() -> {
            var reg = ProbeModule.get().templates();
            var t = reg.get(templateId);
            boolean user = reg.list().stream().anyMatch(m -> templateId.equals(m.get("id")) && "user".equals(m.get("origin")));
            return ok(reg.describe(t, user ? "user" : "builtin"));
        });
    }

    /**
     * Crea una probe da un template. Body: {"params": {...}, "id", "name", "probeType", "description",
     * "deployment": "local"|"edge", "start": false, "dryRun": false}. Con dryRun restituisce solo la
     * definizione (per l'anteprima del wizard) senza salvarla.
     */
    @POST
    @Path("catalog/{templateId}/instantiate")
    @Consumes(MediaType.WILDCARD)
    public Response instantiate(@PathParam("templateId") String templateId, String body) {
        return run(() -> {
            Map<String, Object> req = body == null || body.isBlank() ? Map.of()
                    : JSON.readValue(body, new TypeReference<LinkedHashMap<String, Object>>() { });
            @SuppressWarnings("unchecked")
            Map<String, Object> params = req.get("params") instanceof Map ? (Map<String, Object>) req.get("params") : Map.of();
            ProbeDefinition def = ProbeModule.get().templates().instantiate(templateId, params);
            if (req.get("id") instanceof String s && !s.isBlank())          def.id = s.trim();
            if (req.get("name") instanceof String s && !s.isBlank())        def.name = s.trim();
            if (req.get("probeType") instanceof String s && !s.isBlank())   def.probeType = s.trim();
            if (req.get("description") instanceof String s)                 def.description = s;
            if (req.get("deployment") instanceof String s && !s.isBlank())  def.deployment = s.trim();
            if (Boolean.TRUE.equals(req.get("dryRun"))) {
                ProbeManager.normalise(def);
                return ok(def);
            }
            ProbeManager mgr = manager();
            ProbeStatus st = mgr.create(def);
            if (Boolean.TRUE.equals(req.get("start")) && !"edge".equals(st.deployment)) st = mgr.start(st.id);
            return json(201, st);
        });
    }

    @DELETE
    @Path("catalog/{templateId}")
    public Response deleteTemplate(@PathParam("templateId") String templateId) {
        return run(() -> {
            if (!ProbeModule.get().templates().deleteUserTemplate(templateId))
                throw new NoSuchElementException("no user template: " + templateId + " (built-in templates cannot be deleted)");
            return Response.noContent().build();
        });
    }

    /** Salva la probe come template utente. Body opzionale: {"templateId", "title", "category", "description"}. */
    @POST
    @Path("{id}/save-as-template")
    @Consumes(MediaType.WILDCARD)
    public Response saveAsTemplate(@PathParam("id") String id, String body) {
        return run(() -> {
            Map<String, Object> req = body == null || body.isBlank() ? Map.of()
                    : JSON.readValue(body, new TypeReference<LinkedHashMap<String, Object>>() { });
            ProbeDefinition def = manager().required(id).getDefinition();
            return json(201, ProbeModule.get().templates().saveUserTemplate(def,
                    str(req.get("templateId")), str(req.get("title")), str(req.get("category")), str(req.get("description"))));
        });
    }

    // ── anteprima e regola ──────────────────────────────────────────────────

    /**
     * Esegue la sorgente una volta (o usa samplePayload) e restituisce l'evento senza pubblicarlo.
     * Body: {"definition": {...} | "id": "<probe esistente>", "samplePayload": {...},
     *        "rule": {"field": "payload.value", "operator": ">", "threshold": 40}}.
     */
    @POST
    @Path("preview")
    @Consumes(MediaType.WILDCARD)
    public Response preview(String body) {
        return run(() -> {
            Map<String, Object> req = body == null || body.isBlank() ? Map.of()
                    : JSON.readValue(body, new TypeReference<LinkedHashMap<String, Object>>() { });
            ProbeDefinition def;
            if (req.get("definition") instanceof Map<?, ?> d) def = JSON.convertValue(d, ProbeDefinition.class);
            else if (req.get("id") instanceof String s) def = copy(manager().required(s).getDefinition());
            else throw new IllegalArgumentException("body needs 'definition' or 'id'");
            @SuppressWarnings("unchecked")
            Map<String, Object> sample = req.get("samplePayload") instanceof Map ? (Map<String, Object>) req.get("samplePayload") : null;
            @SuppressWarnings("unchecked")
            Map<String, Object> rule = req.get("rule") instanceof Map ? (Map<String, Object>) req.get("rule") : Map.of();
            Double thr = rule.get("threshold") instanceof Number n ? n.doubleValue() : null;
            return ok(ProbeModule.get().preview().preview(def, sample, str(rule.get("field")), str(rule.get("operator")), thr));
        });
    }

    /** Scheletro .drl per una probe salvata; il salvataggio passa per /api/rules/upload. */
    @GET
    @Path("{id}/rule-skeleton")
    public Response ruleSkeleton(@PathParam("id") String id, @QueryParam("field") String field,
                                 @QueryParam("operator") String operator, @QueryParam("threshold") Double threshold,
                                 @QueryParam("name") String name) {
        return run(() -> {
            ProbeDefinition def = manager().required(id).getDefinition();
            String f = field != null && !field.isBlank() ? field : "payload.value";
            String op = operator != null && !operator.isBlank() ? operator : ">";
            String rn = name != null && !name.isBlank() ? name : RuleSkeleton.defaultRuleName(def, f, op);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", rn);
            m.put("fileName", RuleSkeleton.fileName(rn));
            m.put("field", f);
            m.put("operator", op);
            m.put("threshold", threshold != null ? threshold : 0.0);
            m.put("drl", RuleSkeleton.generate(def, f, op, threshold != null ? threshold : 0.0, rn));
            return ok(m);
        });
    }

    // ── export ──────────────────────────────────────────────────────────────

    /** Verifiche e contenuto del pacchetto, senza generarlo. */
    @GET
    @Path("{id}/export/checks")
    public Response exportChecks(@PathParam("id") String id, @QueryParam("format") String format,
                                 @QueryParam("brokerUrl") String brokerUrl, @QueryParam("includeSecrets") boolean includeSecrets) {
        return run(() -> ok(ProbeModule.get().export().checks(manager().required(id).getDefinition(),
                new ExportService.Options(ExportService.Format.parse(format), brokerUrl, includeSecrets))));
    }

    /**
     * Pacchetto di installazione (docker, jar) o definizione (yaml). Solo ADMIN: JwtFilter lascia
     * passare le GET a ogni ruolo, quindi il ruolo si verifica qui.
     */
    @GET
    @Path("{id}/export")
    @Produces({"application/zip", "application/yaml", MediaType.APPLICATION_JSON})
    public Response export(@PathParam("id") String id, @QueryParam("format") String format,
                           @QueryParam("brokerUrl") String brokerUrl, @QueryParam("includeSecrets") boolean includeSecrets,
                           @Context ContainerRequestContext request) {
        if (!"ADMIN".equals(request.getProperty("role"))) return error(403, "Administrator access required");
        return run(() -> {
            ExportService.Package pkg = ProbeModule.get().export().build(manager().required(id).getDefinition(),
                    new ExportService.Options(ExportService.Format.parse(format), brokerUrl, includeSecrets));
            return Response.ok(pkg.bytes(), pkg.contentType())
                    .header("Content-Disposition", "attachment; filename=\"" + pkg.fileName() + "\"")
                    .header("Access-Control-Expose-Headers", "Content-Disposition")
                    .build();
        });
    }

    // ── flotta ──────────────────────────────────────────────────────────────

    /**
     * Probe viste arrivare al broker dall'Observer (header JMS), locali e remote, con stato
     * attiva/silente/offline, più i mittenti senza header (probe legacy) raggruppati per senderID.
     */
    @GET
    @Path("fleet")
    @SuppressWarnings("unchecked")
    public Response fleet() {
        return run(() -> {
            ProbeModule mod = ProbeModule.get();
            Map<String, Object> snap = mod.observer().snapshot();
            ProbeManager mgr = mod.manager();
            for (Map<String, Object> p : (List<Map<String, Object>>) snap.get("probes")) {
                ProbeRuntime rt = mgr.get(String.valueOf(p.get("probeId")));
                boolean here = rt != null && !rt.getDefinition().isEdge()
                        && mod.config().nodeId.equals(p.get("node"));
                p.put("managedHere", here);
                p.put("known", rt != null);
                if (rt != null) p.put("deployment", rt.getDefinition().deployment);
            }
            snap.put("nodeId", mod.config().nodeId);
            return ok(snap);
        });
    }

    /** Toglie una probe dalla vista Flotta (es. nodo dismesso); ricompare al prossimo messaggio. */
    @DELETE
    @Path("fleet/{probeId}")
    public Response forgetFleetProbe(@PathParam("probeId") String probeId) {
        return run(() -> {
            if (!ProbeModule.get().observer().forget(probeId)) throw new NoSuchElementException("not in the fleet: " + probeId);
            return Response.noContent().build();
        });
    }

    // ── export di più probe ─────────────────────────────────────────────────

    @GET
    @Path("export/checks")
    public Response exportChecksMany(@QueryParam("ids") String ids, @QueryParam("format") String format,
                                     @QueryParam("brokerUrl") String brokerUrl, @QueryParam("includeSecrets") boolean includeSecrets) {
        return run(() -> ok(ProbeModule.get().export().checks(definitions(ids),
                new ExportService.Options(ExportService.Format.parse(format), brokerUrl, includeSecrets))));
    }

    /** Un pacchetto con più probe (ids separati da virgola); solo ADMIN. */
    @GET
    @Path("export")
    @Produces({"application/zip", "application/yaml", MediaType.APPLICATION_JSON})
    public Response exportMany(@QueryParam("ids") String ids, @QueryParam("format") String format,
                               @QueryParam("brokerUrl") String brokerUrl, @QueryParam("includeSecrets") boolean includeSecrets,
                               @Context ContainerRequestContext request) {
        if (!"ADMIN".equals(request.getProperty("role"))) return error(403, "Administrator access required");
        return run(() -> {
            ExportService.Package pkg = ProbeModule.get().export().build(definitions(ids),
                    new ExportService.Options(ExportService.Format.parse(format), brokerUrl, includeSecrets));
            return Response.ok(pkg.bytes(), pkg.contentType())
                    .header("Content-Disposition", "attachment; filename=\"" + pkg.fileName() + "\"")
                    .header("Access-Control-Expose-Headers", "Content-Disposition")
                    .build();
        });
    }

    private static List<ProbeDefinition> definitions(String ids) {
        if (ids == null || ids.isBlank()) throw new IllegalArgumentException("ids is required, e.g. ?ids=probe-a,probe-b");
        List<ProbeDefinition> out = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (String id : ids.split(",")) {
            String t = id.trim();
            if (!t.isEmpty() && seen.add(t)) out.add(manager().required(t).getDefinition());
        }
        if (out.isEmpty()) throw new IllegalArgumentException("ids is empty");
        return out;
    }

    private static ProbeDefinition copy(ProbeDefinition d) {
        return JSON.convertValue(JSON.valueToTree(d), ProbeDefinition.class);
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    // ── buffer offline ──────────────────────────────────────────────────────

    @GET
    @Path("{id}/buffer")
    public Response buffer(@PathParam("id") String id) {
        return run(() -> ok(manager().bufferInfo(id)));
    }

    @POST
    @Path("{id}/buffer/flush")
    public Response flush(@PathParam("id") String id) {
        return run(() -> ok(manager().flush(id)));
    }

    @DELETE
    @Path("{id}/buffer")
    public Response discard(@PathParam("id") String id) {
        return run(() -> ok(manager().discardBuffer(id)));
    }

    // ── helper ───────────────────────────────────────────────────────────────

    private static ProbeManager manager() {
        return ProbeModule.get().manager();
    }

    private static long parseRange(String range) {
        if (range == null || range.isBlank()) return 3_600_000L;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)([smh])").matcher(range.trim());
        if (!m.matches()) throw new IllegalArgumentException("range must look like 5m, 15m or 1h");
        long n = Long.parseLong(m.group(1));
        long ms = n * ("s".equals(m.group(2)) ? 1_000L : "m".equals(m.group(2)) ? 60_000L : 3_600_000L);
        return Math.max(ProbeTimeseries.STEP_MS, Math.min(ms, ProbeTimeseries.STEP_MS * ProbeTimeseries.MAX_SAMPLES));
    }

    private static ProbeDefinition parse(String contentType, String body) throws Exception {
        if (body == null || body.isBlank()) throw new IllegalArgumentException("empty body: a probe definition is required");
        boolean yaml = contentType != null && (contentType.contains("yaml") || contentType.contains("yml"));
        if (!yaml && contentType == null && !body.trim().startsWith("{")) yaml = true;
        try {
            ProbeDefinition def = yaml ? ProbeConfigStore.YAML.readValue(body, ProbeDefinition.class)
                                       : JSON.readValue(body, ProbeDefinition.class);
            if (def == null) throw new IllegalArgumentException("empty definition");
            return def;
        } catch (com.fasterxml.jackson.core.JacksonException e) {
            throw new IllegalArgumentException("invalid " + (yaml ? "YAML" : "JSON") + " definition: " + e.getOriginalMessage());
        }
    }

    private static Response run(Callable<Response> action) {
        try {
            return action.call();
        } catch (NoSuchElementException e) {
            return error(404, e.getMessage());
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        } catch (IllegalStateException e) {
            return error(409, e.getMessage());
        } catch (Exception e) {
            log.error("probes API error", e);
            return error(500, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    private static Response ok(Object entity) throws Exception {
        return json(200, entity);
    }

    private static Response json(int status, Object entity) throws Exception {
        return Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(JSON.writeValueAsString(entity)).build();
    }

    private static Response error(int status, String message) {
        try {
            return json(status, Map.of("error", message != null ? message : "error"));
        } catch (Exception e) {
            return Response.status(status).type(MediaType.APPLICATION_JSON).entity("{\"error\":\"error\"}").build();
        }
    }

    private interface Extract { long of(ProbeStatus s); }

    private static void metric(StringBuilder sb, String name, String help, String type,
                               List<ProbeStatus> all, Extract f) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(' ').append(type).append('\n');
        for (ProbeStatus s : all) {
            sb.append(name).append("{probe=\"").append(esc(s.id)).append("\",type=\"").append(esc(s.probeType))
              .append("\"} ").append(f.of(s)).append('\n');
        }
    }

    private static String esc(String v) {
        return v == null ? "" : v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}
