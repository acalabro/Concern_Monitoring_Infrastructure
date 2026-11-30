package it.cnr.isti.labsedc.concern.probes.core;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProbeDefinition {

    public static final String DEPLOYMENT_LOCAL = "local";
    public static final String DEPLOYMENT_EDGE  = "edge";

    public String id;
    public String name;
    /** Nome logico del tipo: finisce in property.probeType. */
    public String probeType;
    public String description;
    /** {@code local} (default): gira nel monitor. {@code edge}: solo preview ed export, mai avviata qui. */
    public String deployment = DEPLOYMENT_LOCAL;
    public BrokerConfig broker;
    /** Sorgente attiva opzionale (csv-file, synthetic, tail-file, http-poll). */
    public SourceConfig source;
    /** Endpoint di ingest HTTP opzionale (porta 8282). */
    public IngestConfig ingest;
    /** Come costruire l'evento dal payload grezzo. */
    public EventTemplate eventTemplate;
    /** Buffer offline SQLite. */
    public BufferConfig buffer;
    /** Avvio all'avvio del monitor: solo se esplicitamente true. Creare o importare non avvia. */
    public boolean autoStart = false;

    @JsonIgnore
    public boolean isEdge() {
        return DEPLOYMENT_EDGE.equalsIgnoreCase(deployment);
    }

    @JsonIgnore
    public boolean hasIngest() {
        return ingest != null && ingest.enabled;
    }

    /** Path di ingest effettivo (default: probeType), o null se l'ingest non è attivo. */
    @JsonIgnore
    public String ingestPath() {
        if (!hasIngest()) return null;
        return ingest.path != null && !ingest.path.isBlank() ? ingest.path : probeType;
    }

    @JsonIgnore
    public boolean bufferEnabled() {
        return buffer != null && buffer.enabled;
    }
}
