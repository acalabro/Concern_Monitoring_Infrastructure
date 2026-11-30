package it.cnr.isti.labsedc.concern.probes.export;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.cnr.isti.labsedc.concern.probes.core.BrokerConfig;
import it.cnr.isti.labsedc.concern.probes.core.ProbeDefinition;
import it.cnr.isti.labsedc.concern.probes.core.ProbeManager;
import it.cnr.isti.labsedc.concern.probes.core.ProbeModuleConfig;
import it.cnr.isti.labsedc.concern.probes.persist.ProbeConfigStore;
import it.cnr.isti.labsedc.concern.probes.source.ParamSpec;
import it.cnr.isti.labsedc.concern.probes.source.SourceAdapter;
import it.cnr.isti.labsedc.concern.probes.source.SourceRegistry;
import it.cnr.isti.labsedc.concern.probes.util.PlaceholderResolver;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Pacchetti di installazione per un nodo edge, con una o più probe:
 * <ul>
 *   <li>docker: Dockerfile, docker-compose.yml, .env, config/probes/&lt;id&gt;.yaml, concern-probe-edge.jar, README.md, MANIFEST.json</li>
 *   <li>jar: concern-probe-edge.jar, probes/&lt;id&gt;.yaml, .env, run.sh, &lt;nome&gt;.service, README.md, MANIFEST.json</li>
 *   <li>yaml: solo &lt;id&gt;.yaml (una probe alla volta)</li>
 * </ul>
 * Regole comuni: nessun segreto nei YAML (vanno in .env come ${env.*}), "local" diventa l'URL
 * pubblico del broker, lo ZIP ha una cartella radice &lt;nome&gt;-&lt;timestamp&gt;/. Tutte le probe di un
 * pacchetto usano lo stesso broker (BROKER_URL nel .env vale per tutte).
 */
public class ExportService {

    public enum Format {
        DOCKER, JAR, YAML;

        public static Format parse(String s) {
            if (s == null || s.isBlank()) return DOCKER;
            try { return valueOf(s.trim().toUpperCase(Locale.ROOT)); }
            catch (IllegalArgumentException e) { throw new IllegalArgumentException("format must be docker, jar or yaml"); }
        }
        public String id() { return name().toLowerCase(Locale.ROOT); }
    }

    /** @param brokerUrl URL raggiungibile dal nodo che sostituisce "local"; null = PROBES_PUBLIC_BROKER_URL. */
    public record Options(Format format, String brokerUrl, boolean includeSecrets) { }

    /** Esito di una verifica: ok, warn (si può scaricare), error (export bloccato). */
    public record Check(String level, String message) {
        static Check ok(String m)    { return new Check("ok", m); }
        static Check warn(String m)  { return new Check("warn", m); }
        static Check error(String m) { return new Check("error", m); }
    }

    /** Pacchetto pronto: nome del file da scaricare, tipo MIME e contenuto. */
    public record Package(String fileName, String contentType, byte[] bytes) { }

    /** Versione minima del runtime edge che capisce il formato degli export di questo monitor. */
    static final int[] MIN_EDGE_VERSION = {0, 3};

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper YAML = ProbeConfigStore.YAML;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final String EDGE_JAR = "concern-probe-edge.jar";
    private static final int DEFAULT_INGEST_PORT = 8282;

    private final ProbeModuleConfig cfg;
    private final SourceRegistry sources;

    public ExportService(ProbeModuleConfig cfg, SourceRegistry sources) {
        this.cfg = cfg;
        this.sources = sources;
    }

    // ── piano di export ─────────────────────────────────────────────────────

    private final class Plan {
        final List<ProbeDefinition> defs = new ArrayList<>();
        final Options opt;
        final boolean multi;
        final String brokerUrl;
        final String name;
        final String rootDir;
        final Map<String, String> env = new LinkedHashMap<>();
        final Map<String, String> yamls = new LinkedHashMap<>();   // id → contenuto
        final List<String> secrets = new ArrayList<>();            // valori reali da non trovare nei YAML
        final List<Check> checks = new ArrayList<>();
        final List<String> hostFiles = new ArrayList<>();
        final Set<String> secretKeys = new LinkedHashSet<>();
        boolean anyIngest;

        Plan(List<ProbeDefinition> originals, Options opt) throws IOException {
            if (originals.isEmpty()) throw new IllegalArgumentException("no probe to export");
            this.opt = opt;
            this.multi = originals.size() > 1;
            for (ProbeDefinition o : originals) {
                ProbeDefinition d = JSON.treeToValue(JSON.valueToTree(o), ProbeDefinition.class);   // copia
                ProbeManager.normalise(d);
                defs.add(d);
            }
            this.brokerUrl = opt.brokerUrl() != null && !opt.brokerUrl().isBlank() ? opt.brokerUrl().trim() : cfg.publicBrokerUrl;
            this.name = multi ? "concern-probes-" + defs.size() + "-" + defs.get(0).id : "concern-probe-" + defs.get(0).id;
            this.rootDir = name + "-" + LocalDateTime.now(ZoneOffset.UTC).format(TS);
            build();
        }

        private void build() throws IOException {
            boolean onEdge = opt.format() != Format.YAML;
            if (opt.format() == Format.YAML && multi)
                checks.add(Check.error("YAML export is for one probe at a time: choose Docker or JAR for several probes"));

            env.put("BROKER_URL", "");
            Set<String> urls = new LinkedHashSet<>(), users = new LinkedHashSet<>();
            Map<String, String> ingestPaths = new LinkedHashMap<>();

            for (ProbeDefinition def : defs) {
                String tag = multi ? def.id + ": " : "";
                String prefix = multi ? def.id.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_") + "_" : "";
                SourceAdapter adapter = def.source != null ? sources.getAdapter(def.source.type) : null;
                PlaceholderResolver res = new PlaceholderResolver(Map.of(), Map.of("probe.id", def.id, "node", cfg.nodeId));

                // ── sorgente e ingest ──
                if (onEdge && def.source != null) {
                    if (adapter == null || !adapter.edgeSupported())
                        checks.add(Check.error(tag + "source " + def.source.type + " is not supported by the edge runtime"));
                    else
                        checks.add(Check.ok(tag + "source " + def.source.type + " supported by the edge runtime"));
                }
                if (def.hasIngest()) {
                    anyIngest = true;
                    String other = ingestPaths.put(def.ingestPath(), def.id);
                    if (other != null) checks.add(Check.error("ingest path /" + def.ingestPath() + " used by both " + other + " and " + def.id));
                    if (onEdge) checks.add(Check.ok(tag + "HTTP ingest on the node: POST :" + DEFAULT_INGEST_PORT + "/ingest/" + def.ingestPath()));
                }
                if (def.source == null && !def.hasIngest())
                    checks.add(Check.error(tag + "neither a source nor an enabled ingest"));
                if (def.source != null && def.source.config != null
                        && ("csv-file".equals(def.source.type) || "tail-file".equals(def.source.type))) {
                    Object p = def.source.config.get("path");
                    if (p != null && !String.valueOf(p).isBlank()) {
                        String f = String.valueOf(p);
                        hostFiles.add(f);
                        boolean kernel = f.startsWith("/sys/") || f.startsWith("/proc/");
                        String how = opt.format() != Format.DOCKER ? ""
                                : kernel ? " (the container sees the host's " + f.substring(0, f.indexOf('/', 1) + 1) + ")"
                                         : " (mounted read-only into the container)";
                        checks.add(Check.warn(tag + f + " must exist on the node" + how));
                    }
                }

                // ── broker ──
                BrokerConfig b = def.broker != null ? def.broker : new BrokerConfig();
                def.broker = b;
                if (BrokerConfig.isLocal(b)) b.url = brokerUrl;
                if (b.topic == null || b.topic.isBlank()) b.topic = BrokerConfig.DEFAULT_TOPIC;
                urls.add(b.url == null ? "" : res.resolve(b.url));
                if (b.username != null) users.add(res.resolve(b.username));
                secret("BROKER_PASSWORD", b.password, ref -> b.password = ref, res, true);
                secret("KEYSTORE_PASSWORD", b.keyStorePassword, ref -> b.keyStorePassword = ref, res, true);
                secret("TRUSTSTORE_PASSWORD", b.trustStorePassword, ref -> b.trustStorePassword = ref, res, true);

                // ── segreti della probe ──
                if (def.ingest != null)
                    secret(prefix + "INGEST_TOKEN", def.ingest.authToken, ref -> def.ingest.authToken = ref, res, false);
                if (adapter != null && def.source.config != null) {
                    for (ParamSpec ps : adapter.params()) {
                        if (!"secret".equals(ps.type)) continue;
                        Object v = def.source.config.get(ps.name);
                        if (v == null) continue;
                        String key = prefix + "SOURCE_" + ps.name.replaceAll("([a-z])([A-Z])", "$1_$2").toUpperCase(Locale.ROOT);
                        secret(key, String.valueOf(v), ref -> def.source.config.put(ps.name, ref), res, false);
                    }
                }

                def.deployment = ProbeDefinition.DEPLOYMENT_LOCAL;
                yamls.put(def.id, "# Exported by the Concern Probe Manager on " + LocalDateTime.now(ZoneOffset.UTC) + " UTC\n"
                        + "# Secrets are referenced as ${env.*}: their values are in .env (or in the service environment).\n"
                        + YAML.writerWithDefaultPrettyPrinter().writeValueAsString(def));
            }

            // ── broker comune ──
            if (urls.size() > 1)
                checks.add(Check.error("Probes in one package must use the same broker (BROKER_URL in .env applies to all): " + urls));
            String url = urls.iterator().next();
            env.put("BROKER_URL", url);
            if (url.isBlank()) checks.add(Check.error("Broker URL reachable from the node is required (replaces 'local')"));
            else if (url.matches("(?i)[a-z]+://(localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0)(:.*)?"))
                checks.add(Check.warn("Broker " + url + " points to the node itself: set the monitor's public address"));
            else checks.add(Check.ok("Broker " + url + (brokerUrl != null && defs.stream().anyMatch(d -> brokerUrl.equals(d.broker.url)) ? " (replaces 'local')" : "")));
            if (users.size() > 1) checks.add(Check.error("Probes in one package must use the same broker user: " + users));
            if (!users.isEmpty()) env.put("BROKER_USER", users.iterator().next());

            env.put("PROBE_NODE_ID", "");
            if (anyIngest && onEdge) env.put("INGEST_PORT", String.valueOf(DEFAULT_INGEST_PORT));

            // ── nessun segreto nei YAML ──
            // Un segreto non deve comparire come valore di una chiave YAML (confronto sul valore intero,
            // così un token corto non dà falsi positivi dentro altre parole).
            boolean leak = yamls.values().stream().anyMatch(y -> secrets.stream().anyMatch(s -> !s.isEmpty()
                    && Pattern.compile("(?m):\\s*\"?" + Pattern.quote(s) + "\"?\\s*$").matcher(y).find()));
            checks.add(leak ? Check.error("A secret value would end up in a probe YAML")
                            : Check.ok("No password or token in the probe YAML"));
            if (opt.format() == Format.YAML && !secretKeys.isEmpty())
                checks.add(Check.warn("Set " + String.join(", ", secretKeys) + " in the environment of the Concern or runtime that loads this file"));
            for (Map.Entry<String, String> e : env.entrySet()) {
                String v = e.getValue();
                if (v != null && (v.contains("'") || v.contains("\n")))
                    checks.add(Check.error(e.getKey() + " contains a quote or a newline: not supported in .env"));
            }
            if (onEdge) checks.add(Check.ok("senderID per probe and JMS headers for the Fleet view"));

            // ── jar edge ──
            if (onEdge) {
                Path jar = Path.of(cfg.edgeJarPath);
                if (!Files.isReadable(jar)) {
                    checks.add(Check.error("Edge runtime jar not found at " + jar.toAbsolutePath()
                            + ": reinstall with ./install.sh (mode full or probes) or set EDGE_JAR_PATH"));
                } else {
                    String v = edgeVersion(jar);
                    if (olderThanMin(v))
                        checks.add(Check.error("Edge runtime " + v + " is older than " + MIN_EDGE_VERSION[0] + "." + MIN_EDGE_VERSION[1]
                                + ": rebuild it with ./install.sh"));
                    else checks.add(Check.ok("Edge runtime " + v + " included"));
                }
            }
        }

        /**
         * Sposta un segreto dal YAML al .env: nel YAML resta ${env.KEY}. Con includeSecrets il valore
         * va nel .env, altrimenti resta vuoto. Le chiavi condivise (broker) devono avere un solo valore.
         */
        private void secret(String key, String value, Consumer<String> setRef, PlaceholderResolver res, boolean shared) {
            if (value == null || value.isBlank()) return;
            String real = res.resolveOrNull(value);
            if (real != null && !real.isEmpty() && !value.equals("${env." + key + "}")) secrets.add(real);
            if (real != null && !value.contains("${")) secrets.add(value);
            setRef.accept("${env." + key + "}");
            String envValue = opt.includeSecrets() && real != null ? real : "";
            String prev = env.get(key);
            if (shared && prev != null && !prev.equals(envValue))
                checks.add(Check.error("Probes in one package must share " + key));
            env.put(key, envValue);
            secretKeys.add(key);
        }

        String probesDir() { return opt.format() == Format.DOCKER ? "config/probes" : "probes"; }

        boolean blocked() { return checks.stream().anyMatch(c -> "error".equals(c.level())); }
    }

    // ── API pubblica ────────────────────────────────────────────────────────

    public Map<String, Object> checks(ProbeDefinition def, Options opt) throws IOException {
        return checks(List.of(def), opt);
    }

    /** Verifiche e contenuto previsto, senza generare il pacchetto. */
    public Map<String, Object> checks(List<ProbeDefinition> defs, Options opt) throws IOException {
        Plan p = new Plan(defs, opt);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("format",           opt.format().id());
        m.put("probeIds",         p.defs.stream().map(d -> d.id).toList());
        m.put("brokerUrl",        p.env.get("BROKER_URL"));
        m.put("defaultBrokerUrl", cfg.publicBrokerUrl);
        m.put("includeSecrets",   opt.includeSecrets());
        m.put("rootDir",          opt.format() == Format.YAML ? null : p.rootDir + "/");
        m.put("files",            fileNames(p));
        m.put("envVars",          new ArrayList<>(p.secretKeys));
        m.put("checks",           p.checks);
        m.put("ok",               !p.blocked());
        m.put("probeYaml",        p.yamls.values().iterator().next());
        return m;
    }

    public Package build(ProbeDefinition def, Options opt) throws IOException {
        return build(List.of(def), opt);
    }

    /** Genera il pacchetto; IllegalStateException se una verifica lo blocca. */
    public Package build(List<ProbeDefinition> defs, Options opt) throws IOException {
        Plan p = new Plan(defs, opt);
        if (p.blocked()) {
            StringBuilder sb = new StringBuilder("export blocked:");
            p.checks.stream().filter(c -> "error".equals(c.level())).forEach(c -> sb.append(' ').append(c.message()).append(';'));
            throw new IllegalStateException(sb.toString());
        }
        if (opt.format() == Format.YAML) {
            ProbeDefinition d = p.defs.get(0);
            return new Package(d.id + ".yaml", "application/yaml", p.yamls.get(d.id).getBytes(StandardCharsets.UTF_8));
        }

        Map<String, byte[]> files = new LinkedHashMap<>();
        byte[] jar = Files.readAllBytes(Path.of(cfg.edgeJarPath));
        byte[] envFile = envFile(p).getBytes(StandardCharsets.UTF_8);
        if (opt.format() == Format.DOCKER) {
            files.put("Dockerfile", dockerfile(p).getBytes(StandardCharsets.UTF_8));
            files.put("docker-compose.yml", compose(p).getBytes(StandardCharsets.UTF_8));
            files.put(".env", envFile);
        } else {
            files.put(EDGE_JAR, jar);
            files.put(".env", envFile);
            files.put("run.sh", runSh(p).getBytes(StandardCharsets.UTF_8));
            files.put(p.name + ".service", systemdUnit(p).getBytes(StandardCharsets.UTF_8));
        }
        p.yamls.forEach((id, y) -> files.put(p.probesDir() + "/" + id + ".yaml", y.getBytes(StandardCharsets.UTF_8)));
        if (opt.format() == Format.DOCKER) files.put(EDGE_JAR, jar);
        files.put("README.md", (opt.format() == Format.DOCKER ? readmeDocker(p) : readmeJar(p)).getBytes(StandardCharsets.UTF_8));
        files.put("MANIFEST.json", manifest(p, files, jar));

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bos)) {
            zip.putNextEntry(new ZipEntry(p.rootDir + "/"));
            zip.closeEntry();
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(p.rootDir + "/" + f.getKey()));
                zip.write(f.getValue());
                zip.closeEntry();
            }
        }
        return new Package(p.rootDir + ".zip", "application/zip", bos.toByteArray());
    }

    // ── contenuti ───────────────────────────────────────────────────────────

    private List<String> fileNames(Plan p) {
        List<String> out = new ArrayList<>();
        switch (p.opt.format()) {
            case YAML:
                out.add(p.defs.get(0).id + ".yaml");
                return out;
            case DOCKER:
                out.addAll(List.of("Dockerfile", "docker-compose.yml", ".env"));
                p.yamls.keySet().forEach(id -> out.add("config/probes/" + id + ".yaml"));
                out.addAll(List.of(EDGE_JAR, "README.md", "MANIFEST.json"));
                return out;
            default:
                out.addAll(List.of(EDGE_JAR, ".env", "run.sh", p.name + ".service"));
                p.yamls.keySet().forEach(id -> out.add("probes/" + id + ".yaml"));
                out.addAll(List.of("README.md", "MANIFEST.json"));
                return out;
        }
    }

    private static String envFile(Plan p) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Environment of ").append(p.multi ? "probes " + String.join(", ", p.yamls.keySet()) : "probe " + p.defs.get(0).id)
          .append(" (read by docker compose, run.sh and systemd).\n");
        sb.append("# BROKER_* override the broker of every probe. PROBE_NODE_ID empty = host name.\n");
        if (!p.opt.includeSecrets() && !p.secretKeys.isEmpty())
            sb.append("# Fill in the empty secrets before starting: ").append(String.join(", ", p.secretKeys)).append('\n');
        p.env.forEach((k, v) -> sb.append(k).append("='").append(v == null ? "" : v).append("'\n"));
        return sb.toString();
    }

    private static String dockerfile(Plan p) {
        return "FROM eclipse-temurin:21-jre-alpine\n"
             + "RUN addgroup -S probe && adduser -S probe -G probe\n"
             + "WORKDIR /opt/concern-probe\n"
             + "COPY " + EDGE_JAR + " ./\n"
             + "COPY config/probes/ ./config/probes/\n"
             + "USER probe\n"
             + (p.anyIngest ? "EXPOSE " + DEFAULT_INGEST_PORT + "\n" : "")
             + "ENTRYPOINT [\"java\", \"-XX:MaxRAMPercentage=75\", \"-jar\", \"" + EDGE_JAR + "\", \"config/probes\"]\n";
    }

    private static String compose(Plan p) {
        String svc = p.name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]", "-");
        StringBuilder sb = new StringBuilder();
        sb.append("services:\n");
        sb.append("  ").append(svc).append(":\n");
        sb.append("    build: .\n");
        sb.append("    image: ").append(svc).append(":latest\n");
        sb.append("    container_name: ").append(svc).append('\n');
        sb.append("    env_file: .env\n");
        sb.append("    restart: unless-stopped\n");
        if (p.anyIngest) {
            sb.append("    ports:\n");
            sb.append("      - \"${INGEST_PORT:-").append(DEFAULT_INGEST_PORT).append("}:${INGEST_PORT:-").append(DEFAULT_INGEST_PORT).append("}\"\n");
        }
        List<String> mounts = new ArrayList<>();
        for (String f : p.hostFiles) if (!f.startsWith("/sys/") && !f.startsWith("/proc/")) mounts.add(f + ":" + f + ":ro");
        if (!mounts.isEmpty()) {
            sb.append("    volumes:\n");
            for (String m : mounts) sb.append("      - \"").append(m).append("\"\n");
        }
        return sb.toString();
    }

    private static String runSh(Plan p) {
        return "#!/bin/sh\n"
             + "# Starts the probe(s) in the foreground (Java 21 or later required).\n"
             + "set -e\n"
             + "cd \"$(dirname \"$0\")\"\n"
             + "set -a\n"
             + "[ -f .env ] && . ./.env\n"
             + "set +a\n"
             + "exec java ${JAVA_OPTS:-} -jar " + EDGE_JAR + " probes\n";
    }

    private static String systemdUnit(Plan p) {
        String dir = "/opt/" + p.name;
        return "[Unit]\n"
             + "Description=Concern " + (p.multi ? "probes " + String.join(", ", p.yamls.keySet()) : "probe " + p.defs.get(0).id) + "\n"
             + "After=network-online.target\n"
             + "Wants=network-online.target\n"
             + "\n"
             + "[Service]\n"
             + "Type=simple\n"
             + "DynamicUser=yes\n"
             + "WorkingDirectory=" + dir + "\n"
             + "EnvironmentFile=" + dir + "/.env\n"
             + "ExecStart=/usr/bin/env java -jar " + dir + "/" + EDGE_JAR + " " + dir + "/probes\n"
             + "Restart=on-failure\n"
             + "RestartSec=10\n"
             + "\n"
             + "[Install]\n"
             + "WantedBy=multi-user.target\n";
    }

    private static String common(Plan p) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(p.multi ? "Concern probes" : "Concern probe `" + p.defs.get(0).id + "`").append("\n\n");
        sb.append("| Probe | Type | Source | Ingest |\n|---|---|---|---|\n");
        for (ProbeDefinition d : p.defs) {
            sb.append("| `").append(d.id).append("` | `").append(d.probeType).append("` | ")
              .append(d.source != null ? "`" + d.source.type + "`" : "—").append(" | ")
              .append(d.hasIngest() ? "`POST :" + DEFAULT_INGEST_PORT + "/ingest/" + d.ingestPath() + "`" : "—").append(" |\n");
        }
        sb.append("\nBroker: `").append(p.env.get("BROKER_URL")).append("`\n\n");
        if (!p.secretKeys.isEmpty() && !p.opt.includeSecrets())
            sb.append("**Before starting**, fill in ").append(String.join(", ", p.secretKeys)).append(" in `.env`.\n\n");
        if (!p.hostFiles.isEmpty())
            sb.append("Files that must exist on the node: ").append(String.join(", ", p.hostFiles)).append(".\n\n");
        sb.append("Set `PROBE_NODE_ID` in `.env` to name this node (default: host name). It appears in the Fleet view of Concern.\n\n");
        return sb.toString();
    }

    private static String readmeDocker(Plan p) {
        return common(p)
             + "## Run with Docker\n\n"
             + "```bash\n"
             + "cd " + p.rootDir + "/\n"
             + "docker compose up -d --build\n"
             + "docker compose logs -f\n"
             + "```\n";
    }

    private static String readmeJar(Plan p) {
        String dir = "/opt/" + p.name;
        return common(p)
             + "Requires Java 21 or later on the node.\n\n"
             + "## Run in the foreground\n\n"
             + "```bash\n"
             + "cd " + p.rootDir + "/\n"
             + "chmod +x run.sh && ./run.sh\n"
             + "```\n\n"
             + "## Install as a systemd service\n\n"
             + "```bash\n"
             + "sudo mkdir -p " + dir + "\n"
             + "sudo cp -r " + p.rootDir + "/. " + dir + "/\n"
             + "sudo cp " + dir + "/" + p.name + ".service /etc/systemd/system/\n"
             + "sudo systemctl daemon-reload\n"
             + "sudo systemctl enable --now " + p.name + "\n"
             + "journalctl -u " + p.name + " -f\n"
             + "```\n";
    }

    private byte[] manifest(Plan p, Map<String, byte[]> files, byte[] jar) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> probes = new ArrayList<>();
        for (ProbeDefinition d : p.defs) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", d.id);
            x.put("probeType", d.probeType);
            x.put("definitionVersion", sha256(p.yamls.get(d.id).replaceFirst("(?m)^# Exported by.*\\n", "")
                    .getBytes(StandardCharsets.UTF_8)).substring(0, 12));
            probes.add(x);
        }
        m.put("probes",     probes);
        m.put("format",     p.opt.format().id());
        m.put("exportedAt", LocalDateTime.now(ZoneOffset.UTC) + "Z");
        m.put("exportedBy", cfg.nodeId);
        Map<String, Object> edge = new LinkedHashMap<>();
        edge.put("file", EDGE_JAR);
        edge.put("version", edgeVersion(Path.of(cfg.edgeJarPath)));
        edge.put("sha256", sha256(jar));
        m.put("edgeRuntime", edge);
        m.put("brokerUrl", p.env.get("BROKER_URL"));
        m.put("secretsIncluded", p.opt.includeSecrets());
        Map<String, String> hashes = new LinkedHashMap<>();
        files.forEach((k, v) -> hashes.put(k, sha256(v)));
        m.put("files", hashes);
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(m);
    }

    /** Versione dal pom.properties dentro il jar edge, o "unknown". */
    static String edgeVersion(Path jar) {
        try (JarFile jf = new JarFile(jar.toFile())) {
            var entry = jf.stream().filter(e -> e.getName().endsWith("/concern-probe-edge/pom.properties")).findFirst();
            if (entry.isPresent()) {
                try (InputStream in = jf.getInputStream(entry.get())) {
                    Properties pr = new Properties();
                    pr.load(in);
                    return pr.getProperty("version", "unknown");
                }
            }
        } catch (Exception ignored) { }
        return "unknown";
    }

    static boolean olderThanMin(String version) {
        Matcher m = Pattern.compile("^(\\d+)\\.(\\d+)").matcher(version == null ? "" : version);
        if (!m.find()) return true;
        int major = Integer.parseInt(m.group(1)), minor = Integer.parseInt(m.group(2));
        return major < MIN_EDGE_VERSION[0] || (major == MIN_EDGE_VERSION[0] && minor < MIN_EDGE_VERSION[1]);
    }

    public boolean edgeJarAvailable() { return Files.isReadable(Path.of(cfg.edgeJarPath)); }

    public String edgeJarVersion() { return edgeJarAvailable() ? edgeVersion(Path.of(cfg.edgeJarPath)) : null; }

    static String sha256(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
