package it.cnr.isti.labsedc.concern.probes.core;

import java.net.InetAddress;

/**
 * Configurazione del modulo probe, letta dalle variabili d'ambiente.
 * I percorsi relativi sono risolti rispetto alla working directory, come il resto del monitor.
 *
 * <pre>
 * PROBE_NODE_ID                 nodo riportato in property.probeNode (default: hostname)
 * PROBES_DIR                    definizioni YAML           (default config/probes)
 * BUFFER_DB_PATH                buffer offline SQLite      (default data/buffer.sqlite)
 * PROBES_RETRY_INTERVAL_SECONDS svuotamento del buffer    (default 15)
 * PROBES_INGEST_PORT            porta dell'ingest HTTP     (default 8282)
 * PROBES_LOCAL_BROKER_URL       risoluzione di "local"     (default tcp://localhost:61616)
 * PROBES_PUBLIC_BROKER_URL      "local" negli export       (default tcp://<hostname>:61616)
 * PROBES_TEMPLATES_DIR          template utente            (default <PROBES_DIR>/templates)
 * EDGE_JAR_PATH                 jar del runtime edge       (default lib/edge/concern-probe-edge.jar)
 * CONCERN_MODE                  full | probes              (default full; probes = solo Probe Manager)
 * PROBES_OBSERVER_TOPICS        topic osservati per la Flotta (default DROOLS-InstanceOne,ESPER-InstanceTwo)
 * PROBES_FLEET_OFFLINE_SECONDS  silenzio oltre il quale una probe è offline (default 300)
 * </pre>
 */
public class ProbeModuleConfig {

    public String nodeId;
    public String probesDir            = "config/probes";
    public String bufferDbPath         = "data/buffer.sqlite";
    public int    retryIntervalSeconds = 15;
    public int    ingestPort           = 8282;
    public String localBrokerUrl       = "tcp://localhost:61616";
    public String publicBrokerUrl;
    public String templatesDir;
    public String edgeJarPath          = "lib/edge/concern-probe-edge.jar";
    /** full: Concern + Probe Manager; probes: solo Probe Manager (niente monitoraggio locale). */
    public String mode                 = "full";
    public java.util.List<String> observerTopics = java.util.List.of("DROOLS-InstanceOne", "ESPER-InstanceTwo");
    public int    fleetOfflineSeconds  = 300;

    public boolean standalone() { return "probes".equals(mode); }

    public static ProbeModuleConfig fromEnv() {
        ProbeModuleConfig c = new ProbeModuleConfig();
        String v;
        if ((v = env("PROBE_NODE_ID"))                 != null) c.nodeId               = v;
        if ((v = env("PROBES_DIR"))                    != null) c.probesDir            = v;
        if ((v = env("BUFFER_DB_PATH"))                != null) c.bufferDbPath         = v;
        if ((v = env("PROBES_RETRY_INTERVAL_SECONDS")) != null) c.retryIntervalSeconds = Integer.parseInt(v);
        if ((v = env("PROBES_INGEST_PORT"))            != null) c.ingestPort           = Integer.parseInt(v);
        if ((v = env("PROBES_LOCAL_BROKER_URL"))       != null) c.localBrokerUrl       = v;
        if ((v = env("PROBES_PUBLIC_BROKER_URL"))      != null) c.publicBrokerUrl      = v;
        if ((v = env("PROBES_TEMPLATES_DIR"))          != null) c.templatesDir         = v;
        if ((v = env("EDGE_JAR_PATH"))                 != null) c.edgeJarPath          = v;
        if ((v = env("CONCERN_MODE"))                  != null) c.mode                 = v.toLowerCase();
        if ((v = env("PROBES_OBSERVER_TOPICS"))        != null) c.observerTopics       = java.util.Arrays.stream(v.split(","))
                .map(String::trim).filter(x -> !x.isEmpty()).toList();
        if ((v = env("PROBES_FLEET_OFFLINE_SECONDS"))  != null) c.fleetOfflineSeconds  = Integer.parseInt(v);
        String sysMode = System.getProperty("concern.mode");
        if (sysMode != null && !sysMode.isBlank()) c.mode = sysMode.trim().toLowerCase();
        if (c.templatesDir == null) c.templatesDir = java.nio.file.Path.of(c.probesDir, "templates").toString();
        if (c.nodeId == null) {
            try { c.nodeId = InetAddress.getLocalHost().getHostName(); }
            catch (Exception e) { c.nodeId = "concern-monitor"; }
        }
        if (c.publicBrokerUrl == null) c.publicBrokerUrl = "tcp://" + c.nodeId + ":61616";
        if (c.retryIntervalSeconds < 1) c.retryIntervalSeconds = 1;
        return c;
    }

    private static String env(String k) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? null : v.trim();
    }
}
