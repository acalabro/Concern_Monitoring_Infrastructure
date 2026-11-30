package it.cnr.isti.labsedc.concern.probes.core;

import it.cnr.isti.labsedc.concern.probes.buffer.NoopBuffer;
import it.cnr.isti.labsedc.concern.probes.buffer.OfflineBuffer;
import it.cnr.isti.labsedc.concern.probes.buffer.SqliteBuffer;
import it.cnr.isti.labsedc.concern.probes.catalog.TemplateRegistry;
import it.cnr.isti.labsedc.concern.probes.export.ExportService;
import it.cnr.isti.labsedc.concern.probes.preview.PreviewService;
import it.cnr.isti.labsedc.concern.probes.ingest.IngestServer;
import it.cnr.isti.labsedc.concern.probes.observe.ProbeObserver;
import it.cnr.isti.labsedc.concern.probes.persist.ProbeConfigStore;
import it.cnr.isti.labsedc.concern.probes.source.SourceRegistry;
import it.cnr.isti.labsedc.concern.probes.violations.ViolationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Il modulo Probe Manager nella JVM del monitor: buffer, store, manager e server di ingest.
 *
 * Normalmente lo avvia {@code rest.probes.ProbesLifecycle} all'avvio del server Jersey; se il
 * listener non è stato invocato, {@link #get()} lo inizializza alla prima chiamata e lo segnala.
 */
public final class ProbeModule {

    private static final Logger log = LoggerFactory.getLogger(ProbeModule.class);

    public enum StartedBy { LIFECYCLE, LAZY }

    private static ProbeModule instance;

    private final ProbeModuleConfig cfg;
    private final OfflineBuffer     buffer;
    private final ProbeConfigStore  store;
    private final SourceRegistry    sources;
    private final ProbeManager      manager;
    private final IngestServer      ingestServer;
    private final ViolationRepository violations = new ViolationRepository();
    private final TemplateRegistry  templates;
    private final PreviewService    preview;
    private final ExportService     export;
    private final ProbeObserver     observer;
    private final StartedBy         startedBy;
    private final long              startedAt = System.currentTimeMillis();

    private ProbeModule(ProbeModuleConfig cfg, StartedBy startedBy) throws Exception {
        this.cfg          = cfg;
        this.startedBy    = startedBy;
        this.buffer       = createBuffer(cfg.bufferDbPath);
        this.store        = new ProbeConfigStore(cfg.probesDir);
        this.sources      = new SourceRegistry();
        this.manager      = new ProbeManager(cfg, buffer, store, sources);
        this.ingestServer = new IngestServer(cfg.ingestPort, manager);
        manager.setViolationRepository(violations);
        this.templates    = new TemplateRegistry(cfg.templatesDir, sources);
        this.preview      = new PreviewService(cfg, sources, manager);
        this.export       = new ExportService(cfg, sources);
        this.observer     = new ProbeObserver(cfg.localBrokerUrl, cfg.observerTopics, cfg.fleetOfflineSeconds * 1000L);
        manager.setObserver(observer);
        manager.setIngestListener(() -> ingestServer.sync(manager.hasRunningIngest()));
    }

    /** Avvio dal ContainerLifecycleListener. Idempotente. */
    public static synchronized ProbeModule startFromLifecycle() {
        if (instance == null) instance = create(StartedBy.LIFECYCLE);
        return instance;
    }

    /** Il modulo avviato; se il listener non è stato scoperto lo inizializza ora (lazy). */
    public static synchronized ProbeModule get() {
        if (instance == null) {
            log.warn("ProbesLifecycle was not invoked by Jersey: initialising the Probe Manager lazily "
                    + "on the first /api/probes call (auto-start probes start only now)");
            instance = create(StartedBy.LAZY);
        }
        return instance;
    }

    /** Il modulo se già avviato, altrimenti null (non lo inizializza). */
    public static synchronized ProbeModule peek() { return instance; }

    public static synchronized void shutdown() {
        if (instance == null) return;
        ProbeModule m = instance;
        instance = null;
        log.info("Probe Manager shutting down");
        try { m.observer.stop(); }        catch (Exception e) { log.warn("observer stop: {}", e.getMessage()); }
        try { m.manager.shutdown(); }      catch (Exception e) { log.warn("manager shutdown: {}", e.getMessage()); }
        try { m.ingestServer.sync(false); } catch (Exception e) { log.warn("ingest shutdown: {}", e.getMessage()); }
        try { m.violations.close(); }     catch (Exception ignored) { }
        try { m.buffer.close(); }          catch (Exception e) { log.warn("buffer close: {}", e.getMessage()); }
    }

    private static ProbeModule create(StartedBy by) {
        ProbeModuleConfig cfg = ProbeModuleConfig.fromEnv();
        log.info("Probe Manager starting (by {}, mode {}) node={} probesDir={} buffer={} ingestPort={} local broker={} edge jar={}",
                by, cfg.mode, cfg.nodeId, cfg.probesDir, cfg.bufferDbPath, cfg.ingestPort, cfg.localBrokerUrl, cfg.edgeJarPath);
        try {
            ProbeModule m = new ProbeModule(cfg, by);
            m.manager.bootstrap();
            m.observer.start();
            // Il server Grizzly del monitor non viene chiuso con Ctrl-C: si chiude il buffer comunque.
            Runtime.getRuntime().addShutdownHook(new Thread(ProbeModule::shutdown, "probes-shutdown"));
            return m;
        } catch (Exception e) {
            throw new IllegalStateException("Probe Manager failed to start: " + e.getMessage(), e);
        }
    }

    private static OfflineBuffer createBuffer(String path) {
        try {
            Path p = Path.of(path);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            return new SqliteBuffer(path);
        } catch (Exception e) {
            log.error("SQLite buffer failed ({}), events will not be buffered", e.getMessage());
            return new NoopBuffer();
        }
    }

    public ProbeModuleConfig config()       { return cfg; }
    public ProbeManager      manager()      { return manager; }
    public SourceRegistry    sources()      { return sources; }
    public IngestServer      ingestServer() { return ingestServer; }
    public OfflineBuffer     buffer()       { return buffer; }
    public TemplateRegistry  templates()    { return templates; }
    public PreviewService    preview()      { return preview; }
    public ExportService     export()       { return export; }
    public ProbeObserver     observer()     { return observer; }
    public StartedBy         startedBy()    { return startedBy; }
    public long              startedAt()    { return startedAt; }
}
