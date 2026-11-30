package it.cnr.isti.labsedc.concern.probes.core;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.HashMap;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class EventTemplate {

    public static final String DEFAULT_SENDER_ID = "${probe.id}";

    public String name = "ProbeEvent";
    public String destinationId = "Monitoring";
    /** Null = un UUID per evento. */
    public String sessionId;
    /** Valori dell'enum CepType: DROOLS o ESPER. */
    public String cepType = "DROOLS";
    /**
     * senderID dell'evento: è il valore con cui il monitor attribuisce le violazioni.
     * Default {@code ${probe.id}}; il nodo resta in property.probeNode. Ammette {@code ${node}} o un letterale.
     */
    public String senderId = DEFAULT_SENDER_ID;
    /** Espressione per ConcernBaseEvent.data, es. ${payload.value}. */
    public String dataField;
    /** Mappatura campo → espressione applicata a property.payload (vedi IngestConfig.payloadMode). */
    public Map<String, String> propertyPayload = new HashMap<>();
}
