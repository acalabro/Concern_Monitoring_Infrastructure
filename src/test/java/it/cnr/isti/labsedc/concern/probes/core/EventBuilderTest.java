package it.cnr.isti.labsedc.concern.probes.core;

import it.cnr.isti.labsedc.concern.cep.CepType;
import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;
import it.cnr.isti.labsedc.concern.utils.ProbeUtils;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class EventBuilderTest {

    private static ProbeDefinition def() {
        ProbeDefinition d = new ProbeDefinition();
        d.id = "temp4";
        d.probeType = "ConcernTemperatureProbe";
        d.eventTemplate = new EventTemplate();
        d.eventTemplate.name = "TemperatureReading";
        d.eventTemplate.dataField = "${payload.value}";
        return d;
    }

    private static Map<String, Object> payload(Object v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("value", v);
        m.put("unit", "C");
        return m;
    }

    @Test
    public void senderIdDefaultsToProbeIdAndNodeGoesInProperty() {
        ConcernBaseEvent<String> e = new EventBuilder(def(), "edge-01").build(payload(41.5), "http-ingest");
        assertEquals("temp4", e.getSenderID());
        assertEquals("41.5", e.getData());
        assertEquals("TemperatureReading", e.getName());
        assertEquals(CepType.DROOLS, e.getCepType());
        assertEquals("edge-01", ProbeUtils.probeNode(e.getProperty()));
        assertEquals("ConcernTemperatureProbe", ProbeUtils.probeType(e.getProperty()));
        assertEquals(Double.valueOf(41.5), ProbeUtils.jsonDouble(e.getProperty(), "payload.value"));
    }

    @Test
    public void senderIdSupportsNodeAndLiterals() {
        ProbeDefinition d = def();
        d.eventTemplate.senderId = "${node}";
        assertEquals("edge-01", new EventBuilder(d, "edge-01").build(payload(1), "synthetic").getSenderID());
        d.eventTemplate.senderId = "gw-${probe.id}";
        assertEquals("gw-temp4", new EventBuilder(d, "edge-01").build(payload(1), "synthetic").getSenderID());
    }

    @Test
    public void unresolvedDataFieldFallsBackToPayloadJson() {
        ProbeDefinition d = def();
        d.eventTemplate.dataField = "${payload.missing}";
        ConcernBaseEvent<String> e = new EventBuilder(d, "n").build(payload(3), "http-ingest");
        assertEquals("{\"value\":3,\"unit\":\"C\"}", e.getData());
    }

    @Test
    public void ingestPassthroughIgnoresMapping() {
        ProbeDefinition d = def();
        d.ingest = new IngestConfig();
        d.ingest.payloadMode = IngestConfig.MODE_PASSTHROUGH;
        d.eventTemplate.propertyPayload.put("celsius", "${payload.value}");
        ConcernBaseEvent<String> e = new EventBuilder(d, "n").build(payload(7), "http-ingest");
        assertEquals("7", ProbeUtils.jsonField(e.getProperty(), "payload.value"));
        assertNull(ProbeUtils.jsonField(e.getProperty(), "payload.celsius"));
    }

    @Test
    public void ingestTemplateAppliesMapping() {
        ProbeDefinition d = def();
        d.ingest = new IngestConfig();
        d.ingest.payloadMode = IngestConfig.MODE_TEMPLATE;
        d.eventTemplate.propertyPayload.put("celsius", "${payload.value}");
        d.eventTemplate.dataField = "${payload.celsius}";
        ConcernBaseEvent<String> e = new EventBuilder(d, "n").build(payload(7), "http-ingest");
        assertEquals("7", ProbeUtils.jsonField(e.getProperty(), "payload.celsius"));
        assertNull(ProbeUtils.jsonField(e.getProperty(), "payload.value"));
        assertEquals("7", e.getData());
    }

    @Test
    public void sourcesApplyMappingWhenDefined() {
        ProbeDefinition d = def();
        d.eventTemplate.propertyPayload.put("celsius", "${payload.value}");
        ConcernBaseEvent<String> e = new EventBuilder(d, "n").build(payload(9), "csv-file");
        assertEquals("9", ProbeUtils.jsonField(e.getProperty(), "payload.celsius"));
    }

    @Test
    public void esperCepType() {
        ProbeDefinition d = def();
        d.eventTemplate.cepType = "esper";
        assertEquals(CepType.ESPER, new EventBuilder(d, "n").build(payload(1), "x").getCepType());
    }
}
