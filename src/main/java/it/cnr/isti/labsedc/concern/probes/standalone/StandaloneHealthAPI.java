package it.cnr.isti.labsedc.concern.probes.standalone;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * GET /api/health per la modalità "solo Probe Manager" (stesso path pubblico del monitor,
 * usato dagli healthcheck). Registrata a mano da ProbeManagerMain: fuori dal package scansionato.
 */
@Path("api/health")
public class StandaloneHealthAPI {

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public String health() {
        return "{\"status\":\"UP\",\"mode\":\"probes\",\"timestamp\":" + System.currentTimeMillis() + "}";
    }
}
