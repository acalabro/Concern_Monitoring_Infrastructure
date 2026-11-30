package it.cnr.isti.labsedc.concern.probes.core;

import it.cnr.isti.labsedc.concern.probes.source.SourceAdapter;
import it.cnr.isti.labsedc.concern.probes.source.SourceRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * Ciclo di vita di una probe con la sua sorgente attiva opzionale.
 * Ogni avvio crea un SourceRunner nuovo: gli executor fermati non si riavviano.
 */
public class ProbeRuntime {

    private static final Logger log = LoggerFactory.getLogger(ProbeRuntime.class);

    public enum State { CREATED, RUNNING, STOPPED, ERROR }

    private final ProbeDefinition          def;
    private final ConcernConfigurableProbe probe;
    private final SourceAdapter            sourceAdapter;   // null se nessuna sorgente
    private final Map<String, Object>      sourceParams;
    private final RateLimiter              rateLimiter;

    private volatile State        state         = State.CREATED;
    private volatile SourceRunner currentRunner = null;

    public ProbeRuntime(ProbeDefinition def, ConcernConfigurableProbe probe,
                        SourceAdapter sourceAdapter, Map<String, Object> sourceParams) {
        this.def           = def;
        this.probe         = probe;
        this.sourceAdapter = sourceAdapter;
        this.sourceParams  = sourceParams != null ? sourceParams : Map.of();
        int limit = def.ingest != null ? def.ingest.rateLimitPerSecond : 0;
        this.rateLimiter   = limit > 0 ? new RateLimiter(limit) : null;
    }

    /** @return true se la probe è in RUNNING dopo la chiamata. */
    public synchronized boolean start() {
        if (state == State.RUNNING) return true;
        if (def.source != null && def.source.type != null && sourceAdapter == null) {
            fail("unknown source type '" + def.source.type + "'");
            return false;
        }
        if (sourceAdapter != null) {
            try {
                currentRunner = sourceAdapter.create(probe, sourceParams);
                currentRunner.start();
            } catch (Exception e) {
                currentRunner = null;
                fail("source start failed: " + e.getMessage());
                return false;
            }
        }
        state = State.RUNNING;
        probe.getActivity().info("started");
        log.info("[{}] started", def.id);
        return true;
    }

    private void fail(String msg) {
        state = State.ERROR;
        probe.getCounters().lastError = msg;
        probe.getActivity().error(msg);
        log.error("[{}] {}", def.id, msg);
    }

    public synchronized void stop() {
        if (state != State.RUNNING) {
            if (state == State.ERROR) state = State.STOPPED;
            return;
        }
        if (currentRunner != null) {
            try { currentRunner.stop(); } catch (Exception ignored) { }
            currentRunner = null;
        }
        state = State.STOPPED;
        probe.getActivity().info("stopped");
        log.info("[{}] stopped", def.id);
    }

    public synchronized void destroy() {
        stop();
        probe.close();
    }

    /** Limite morbido di richieste di ingest al secondo; true se la richiesta è ammessa. */
    public boolean tryAcquireIngest() {
        return rateLimiter == null || rateLimiter.tryAcquire();
    }

    public ProbeDefinition          getDefinition() { return def; }
    public ConcernConfigurableProbe getProbe()      { return probe; }
    public State                    getState()      { return state; }

    /** Finestra fissa di un secondo. */
    private static final class RateLimiter {
        private final int limit;
        private long windowStart = System.currentTimeMillis();
        private int  used;

        RateLimiter(int limit) { this.limit = limit; }

        synchronized boolean tryAcquire() {
            long now = System.currentTimeMillis();
            if (now - windowStart >= 1000) { windowStart = now; used = 0; }
            if (used >= limit) return false;
            used++;
            return true;
        }
    }
}
