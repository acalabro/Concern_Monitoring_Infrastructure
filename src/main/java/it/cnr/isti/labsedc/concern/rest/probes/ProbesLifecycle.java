package it.cnr.isti.labsedc.concern.rest.probes;

import it.cnr.isti.labsedc.concern.probes.core.ProbeModule;
import jakarta.ws.rs.ext.Provider;
import org.glassfish.jersey.server.spi.Container;
import org.glassfish.jersey.server.spi.ContainerLifecycleListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Avvia e ferma il Probe Manager insieme al server Jersey della porta 8181.
 * Registrato dalla scansione del package {@code concern.rest} in {@code rest.Main}.
 * Il manager parte sempre, anche senza probe definite.
 */
@Provider
public class ProbesLifecycle implements ContainerLifecycleListener {

    private static final Logger log = LoggerFactory.getLogger(ProbesLifecycle.class);

    @Override
    public void onStartup(Container container) {
        log.info("ProbesLifecycle.onStartup: starting the Probe Manager");
        try {
            ProbeModule.startFromLifecycle();
        } catch (Exception e) {
            // Non si blocca il monitor: /api/probes riproverà in modo lazy.
            log.error("Probe Manager startup failed: {}", e.getMessage(), e);
        }
    }

    @Override
    public void onReload(Container container) {
        // Nessuna azione: il modulo non dipende dalla configurazione Jersey.
    }

    @Override
    public void onShutdown(Container container) {
        log.info("ProbesLifecycle.onShutdown: stopping the Probe Manager");
        ProbeModule.shutdown();
    }
}
