package it.cnr.isti.labsedc.concern.probes.standalone;

import it.cnr.isti.labsedc.concern.rest.auth.AuthAPI;
import it.cnr.isti.labsedc.concern.rest.auth.JwtFilter;
import it.cnr.isti.labsedc.concern.rest.probes.ProbesAPI;
import it.cnr.isti.labsedc.concern.rest.probes.ProbesLifecycle;
import org.glassfish.grizzly.http.server.HttpServer;
import org.glassfish.jersey.grizzly2.httpserver.GrizzlyHttpServerFactory;
import org.glassfish.jersey.server.ResourceConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;

/**
 * Avvio della modalità "solo Probe Manager": niente broker, CEP o storage di Concern.
 *
 * Espone sulla porta 8181 solo login, health e /api/probes (con lo stesso JwtFilter del monitor);
 * l'ingest resta sulla 8282. Il valore {@code local} del broker va puntato al Concern remoto con
 * PROBES_LOCAL_BROKER_URL. MySQL serve per il login (tabella users), come nel monitor.
 *
 * <pre>mvn exec:java -Dexec.mainClass=it.cnr.isti.labsedc.concern.probes.standalone.ProbeManagerMain</pre>
 */
public final class ProbeManagerMain {

    private static final Logger log = LoggerFactory.getLogger(ProbeManagerMain.class);

    public static final String BASE_URI = "http://0.0.0.0:8181/";

    private ProbeManagerMain() { }

    public static void main(String[] args) throws Exception {
        // La modalità è letta da ProbeModuleConfig: qui è sempre "probes".
        System.setProperty("concern.mode", "probes");
        String uri = args.length > 0 ? args[0] : BASE_URI;

        ResourceConfig rc = new ResourceConfig()
                .register(JwtFilter.class)
                .register(AuthAPI.class)
                .register(StandaloneHealthAPI.class)
                .register(ProbesAPI.class)
                .register(ProbesLifecycle.class);

        HttpServer server = GrizzlyHttpServerFactory.createHttpServer(URI.create(uri), rc);
        log.info("Probe Manager (standalone) listening on {}", uri);
        Runtime.getRuntime().addShutdownHook(new Thread(server::shutdownNow, "standalone-shutdown"));
        Thread.currentThread().join();
    }
}
