package it.cnr.isti.labsedc.concern.probes.ingest;

import it.cnr.isti.labsedc.concern.probes.core.ProbeManager;
import org.glassfish.grizzly.http.server.HttpServer;
import org.glassfish.jersey.grizzly2.httpserver.GrizzlyHttpServerFactory;
import org.glassfish.jersey.server.ResourceConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;

/**
 * Seconda istanza Grizzly, separata da quella su 8181: espone solo {@link IngestResource},
 * quindi resta fuori da JwtFilter (l'autenticazione è il token della singola probe).
 * La porta si apre con la prima probe locale con ingest avviata e si chiude con l'ultima.
 */
public class IngestServer {

    private static final Logger log = LoggerFactory.getLogger(IngestServer.class);

    private static volatile ProbeManager manager;

    private final int port;
    private HttpServer server;
    private String lastError;

    public IngestServer(int port, ProbeManager manager) {
        this.port = port;
        IngestServer.manager = manager;
    }

    /** Il manager usato da IngestResource (registrata per classe sull'istanza Grizzly). */
    static ProbeManager manager() { return manager; }

    /** Apre o chiude la porta secondo il bisogno. */
    public synchronized void sync(boolean needed) {
        if (needed && server == null) open();
        else if (!needed && server != null) close();
    }

    private void open() {
        try {
            ResourceConfig rc = new ResourceConfig().register(IngestResource.class);
            server = GrizzlyHttpServerFactory.createHttpServer(URI.create("http://0.0.0.0:" + port + "/"), rc);
            lastError = null;
            log.info("ingest server listening on :{}", port);
        } catch (Exception e) {
            server = null;
            lastError = e.getMessage();
            log.error("ingest server failed to open port {}: {}", port, e.getMessage());
        }
    }

    private void close() {
        try { server.shutdownNow(); } catch (Exception ignored) { }
        server = null;
        log.info("ingest server on :{} closed (no running probe with ingest)", port);
    }

    public synchronized boolean isOpen()  { return server != null && server.isStarted(); }
    public int                  port()    { return port; }
    public synchronized String  lastError() { return lastError; }
}
