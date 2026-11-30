package it.cnr.isti.labsedc.concern.probes.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import it.cnr.isti.labsedc.concern.probes.core.ProbeDefinition;
import it.cnr.isti.labsedc.concern.probes.persist.ProbeConfigStore;
import it.cnr.isti.labsedc.concern.probes.source.ParamSpec;
import it.cnr.isti.labsedc.concern.probes.source.SourceAdapter;
import it.cnr.isti.labsedc.concern.probes.source.SourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Catalogo dei template: quelli di serie in {@code src/main/resources/probes/catalog/} (elencati in
 * {@code index.txt}, così funziona anche dentro un jar) e quelli utente in PROBES_TEMPLATES_DIR.
 * Un template utente con lo stesso id di uno di serie lo sostituisce.
 */
public class TemplateRegistry {

    private static final Logger log = LoggerFactory.getLogger(TemplateRegistry.class);
    private static final String CLASSPATH_DIR = "probes/catalog/";
    private static final Pattern WHOLE_PARAM = Pattern.compile("^\\$\\{param\\.([A-Za-z0-9_.-]+)}$");
    private static final Pattern PARAM = Pattern.compile("\\$\\{param\\.([A-Za-z0-9_.-]+)}");
    private static final ObjectMapper YAML = ProbeConfigStore.YAML;
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String ORIGIN_BUILTIN = "builtin";
    public static final String ORIGIN_USER    = "user";

    private final Path userDir;
    private final SourceRegistry sources;
    private final Map<String, ProbeTemplate> builtin = new LinkedHashMap<>();

    public TemplateRegistry(String userDir, SourceRegistry sources) {
        this.userDir = Path.of(userDir);
        this.sources = sources;
        loadBuiltin();
    }

    private void loadBuiltin() {
        ClassLoader cl = TemplateRegistry.class.getClassLoader();
        try (InputStream idx = cl.getResourceAsStream(CLASSPATH_DIR + "index.txt")) {
            if (idx == null) { log.warn("template catalog index not found on the classpath"); return; }
            BufferedReader r = new BufferedReader(new InputStreamReader(idx, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                try (InputStream in = cl.getResourceAsStream(CLASSPATH_DIR + line)) {
                    if (in == null) { log.warn("template {} listed in index.txt but missing", line); continue; }
                    ProbeTemplate t = parse(YAML.readValue(in, ProbeTemplate.class), line);
                    builtin.put(t.template.id, t);
                } catch (Exception e) {
                    log.warn("skipping template {}: {}", line, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("template catalog not loaded: {}", e.getMessage());
        }
        log.info("template catalog: {} built-in templates", builtin.size());
    }

    private static ProbeTemplate parse(ProbeTemplate t, String file) {
        if (t.template == null || t.template.id == null || t.template.id.isBlank())
            throw new IllegalArgumentException("template.id missing in " + file);
        if (t.probe == null) throw new IllegalArgumentException("probe section missing in " + file);
        ProbeConfigStore.validateId(t.template.id);
        if (t.template.title == null) t.template.title = t.template.id;
        if (t.template.params == null) t.template.params = new LinkedHashMap<>();
        t.template.params.forEach((name, spec) -> spec.name = name);
        return t;
    }

    // ── interrogazioni ───────────────────────────────────────────────────────

    /** Tutti i template, di serie e utente, ordinati per categoria e titolo. */
    public List<Map<String, Object>> list() {
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        builtin.values().forEach(t -> byId.put(t.template.id, describe(t, ORIGIN_BUILTIN)));
        userTemplates().forEach(t -> byId.put(t.template.id, describe(t, ORIGIN_USER)));
        List<Map<String, Object>> out = new ArrayList<>(byId.values());
        out.sort((a, b) -> {
            int c = String.valueOf(a.get("category")).compareToIgnoreCase(String.valueOf(b.get("category")));
            return c != 0 ? c : String.valueOf(a.get("title")).compareToIgnoreCase(String.valueOf(b.get("title")));
        });
        return out;
    }

    public ProbeTemplate get(String id) {
        for (ProbeTemplate t : userTemplates()) if (t.template.id.equals(id)) return t;
        ProbeTemplate t = builtin.get(id);
        if (t == null) throw new NoSuchElementException("no template: " + id);
        return t;
    }

    public Map<String, Object> describe(ProbeTemplate t, String origin) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id",          t.template.id);
        m.put("version",     t.template.version);
        m.put("category",    t.template.category);
        m.put("title",       t.template.title);
        m.put("description", t.template.description);
        m.put("origin",      origin);
        String sourceType = t.probe.path("source").path("type").asText(null);
        boolean ingest    = t.probe.path("ingest").path("enabled").asBoolean(t.probe.has("ingest"));
        m.put("sourceType",  sourceType);
        m.put("ingest",      ingest);
        m.put("exportable",  exportable(t, sourceType, ingest));
        m.put("params",      new ArrayList<>(t.template.params.values()));
        m.put("probe",       t.probe);
        return m;
    }

    /**
     * Esportabile su edge se il template non lo esclude e la sorgente è supportata dal runtime edge;
     * le probe solo-ingest sono esportabili (ingest nell'edge dalla 0.3.0).
     */
    private boolean exportable(ProbeTemplate t, String sourceType, boolean ingest) {
        if (Boolean.FALSE.equals(t.template.exportable)) return false;
        if (sourceType == null) return ingest;
        SourceAdapter a = sources.getAdapter(sourceType);
        return a != null && a.edgeSupported();
    }

    // ── istanziazione ───────────────────────────────────────────────────────

    /**
     * Crea una definizione di probe dal template: i parametri (validati e convertiti nel loro tipo)
     * sostituiscono {@code ${param.*}}; un valore che è solo "${param.x}" prende il tipo del parametro.
     * Gli altri placeholder (${payload.*}, ${probe.id}, ${env.*}, …) restano per il runtime.
     */
    public ProbeDefinition instantiate(String templateId, Map<String, Object> rawParams) throws IOException {
        ProbeTemplate t = get(templateId);
        Map<String, Object> params = coerce(t, rawParams != null ? rawParams : Map.of());
        JsonNode resolved = resolve(t.probe.deepCopy(), params);
        ProbeDefinition def = JSON.treeToValue(resolved, ProbeDefinition.class);
        def.autoStart = false;
        return def;
    }

    static Map<String, Object> coerce(ProbeTemplate t, Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (ParamSpec spec : t.template.params.values()) {
            Object v = raw.get(spec.name);
            if (v instanceof String s && s.isBlank()) v = null;
            if (v == null) v = spec.defaultValue;
            if (v == null) {
                if (spec.required) throw new IllegalArgumentException("parameter '" + spec.name + "' is required");
                out.put(spec.name, null);
                continue;
            }
            out.put(spec.name, convert(spec, v));
        }
        for (String k : raw.keySet())
            if (!t.template.params.containsKey(k)) throw new IllegalArgumentException("unknown parameter '" + k + "'");
        return out;
    }

    private static Object convert(ParamSpec spec, Object v) {
        String name = spec.name;
        try {
            switch (spec.type == null ? "string" : spec.type) {
                case "integer": {
                    long n = v instanceof Number num ? num.longValue() : Long.parseLong(v.toString().trim());
                    checkRange(spec, n);
                    return n;
                }
                case "number": {
                    double d = v instanceof Number num ? num.doubleValue() : Double.parseDouble(v.toString().trim());
                    checkRange(spec, d);
                    return d;
                }
                case "boolean":
                    if (v instanceof Boolean b) return b;
                    String s = v.toString().trim().toLowerCase();
                    if (!s.equals("true") && !s.equals("false")) throw new IllegalArgumentException();
                    return Boolean.parseBoolean(s);
                case "enum":
                    if (spec.options != null && !spec.options.contains(v.toString()))
                        throw new IllegalArgumentException("parameter '" + name + "' must be one of " + spec.options);
                    return v.toString();
                case "map":
                    if (!(v instanceof Map)) throw new IllegalArgumentException("parameter '" + name + "' must be a map");
                    return v;
                default:
                    return v.toString();
            }
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("parameter")) throw e;
            throw new IllegalArgumentException("parameter '" + name + "' must be of type " + spec.type + ": " + v);
        }
    }

    private static void checkRange(ParamSpec spec, double v) {
        if (spec.min != null && v < spec.min)
            throw new IllegalArgumentException("parameter '" + spec.name + "' must be >= " + fmt(spec.min));
        if (spec.max != null && v > spec.max)
            throw new IllegalArgumentException("parameter '" + spec.name + "' must be <= " + fmt(spec.max));
    }

    private static String fmt(double d) { return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d); }

    static JsonNode resolve(JsonNode n, Map<String, Object> params) {
        if (n.isTextual()) {
            String text = n.asText();
            Matcher whole = WHOLE_PARAM.matcher(text);
            if (whole.matches()) {
                String k = whole.group(1);
                if (!params.containsKey(k)) throw new IllegalArgumentException("template uses undeclared parameter '" + k + "'");
                Object v = params.get(k);
                return v == null ? NullNode.getInstance() : JSON.valueToTree(v);
            }
            Matcher m = PARAM.matcher(text);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String k = m.group(1);
                if (!params.containsKey(k)) throw new IllegalArgumentException("template uses undeclared parameter '" + k + "'");
                Object v = params.get(k);
                m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? "" : v.toString()));
            }
            m.appendTail(sb);
            return TextNode.valueOf(sb.toString());
        }
        if (n.isObject()) {
            ObjectNode o = (ObjectNode) n;
            Iterator<Map.Entry<String, JsonNode>> it = o.fields();
            List<String> drop = new ArrayList<>();
            Map<String, JsonNode> repl = new LinkedHashMap<>();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                JsonNode r = resolve(e.getValue(), params);
                // Un parametro opzionale non valorizzato elimina la chiave (es. columnFilter assente).
                if (r.isNull() && !e.getValue().isNull()) drop.add(e.getKey()); else repl.put(e.getKey(), r);
            }
            drop.forEach(o::remove);
            repl.forEach(o::set);
            return o;
        }
        if (n.isArray()) {
            ArrayNode a = (ArrayNode) n;
            for (int i = 0; i < a.size(); i++) a.set(i, resolve(a.get(i), params));
            return a;
        }
        return n;
    }

    // ── template utente ─────────────────────────────────────────────────────

    /** Salva una probe esistente come template utente (senza parametri: la definizione tale e quale). */
    public Map<String, Object> saveUserTemplate(ProbeDefinition def, String templateId, String title,
                                                String category, String description) throws IOException {
        String id = templateId != null && !templateId.isBlank() ? templateId.trim() : def.id;
        ProbeConfigStore.validateId(id);
        if (builtin.containsKey(id))
            throw new IllegalStateException("'" + id + "' is a built-in template id: choose another one");
        ProbeTemplate t = new ProbeTemplate();
        t.template.id = id;
        t.template.title = title != null && !title.isBlank() ? title : (def.name != null ? def.name : id);
        t.template.category = category != null && !category.isBlank() ? category : "My templates";
        t.template.description = description != null ? description : def.description;
        ObjectNode probe = JSON.valueToTree(def);
        probe.remove("id");
        probe.remove("autoStart");
        t.probe = probe;
        Files.createDirectories(userDir);
        Path target = userDir.resolve(id + ".yaml");
        Path tmp = userDir.resolve("." + id + ".yaml.tmp");
        YAML.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), t);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return describe(t, ORIGIN_USER);
    }

    public boolean deleteUserTemplate(String id) throws IOException {
        ProbeConfigStore.validateId(id);
        return Files.deleteIfExists(userDir.resolve(id + ".yaml"));
    }

    private List<ProbeTemplate> userTemplates() {
        List<ProbeTemplate> out = new ArrayList<>();
        if (!Files.isDirectory(userDir)) return out;
        try (Stream<Path> files = Files.list(userDir)) {
            for (Path p : (Iterable<Path>) files.sorted()::iterator) {
                String n = p.getFileName().toString();
                if (!Files.isRegularFile(p) || !(n.endsWith(".yaml") || n.endsWith(".yml"))) continue;
                try {
                    out.add(parse(YAML.readValue(p.toFile(), ProbeTemplate.class), n));
                } catch (Exception e) {
                    log.warn("skipping user template {}: {}", n, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("user templates not readable: {}", e.getMessage());
        }
        return out;
    }
}
