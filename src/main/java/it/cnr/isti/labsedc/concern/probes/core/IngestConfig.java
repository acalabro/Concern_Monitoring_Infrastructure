package it.cnr.isti.labsedc.concern.probes.core;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class IngestConfig {

    public static final String MODE_PASSTHROUGH = "passthrough";
    public static final String MODE_TEMPLATE    = "template";

    public boolean enabled = true;
    /** Segmento di URL: POST :8282/ingest/{path}. Default: probeType. */
    public String path;
    /** Bearer token richiesto dall'endpoint. Null = aperto. Ammette ${env.*}. */
    public String authToken;
    /** Limite morbido di richieste al secondo. 0 = illimitato. */
    public int rateLimitPerSecond = 0;
    /**
     * passthrough (default): il body diventa property.payload così com'è.
     * template: si applica la mappatura eventTemplate.propertyPayload.
     */
    public String payloadMode = MODE_PASSTHROUGH;
}
