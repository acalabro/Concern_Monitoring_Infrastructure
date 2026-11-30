package it.cnr.isti.labsedc.concern.probes.catalog;

import it.cnr.isti.labsedc.concern.probes.core.ProbeDefinition;
import it.cnr.isti.labsedc.concern.probes.source.SourceRegistry;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class TemplateRegistryTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private TemplateRegistry reg;

    @Before public void setUp() throws Exception {
        reg = new TemplateRegistry(tmp.newFolder("templates").getAbsolutePath(), new SourceRegistry());
    }

    @Test
    public void allBuiltinTemplatesLoadAndInstantiateWithDefaults() throws Exception {
        List<Map<String, Object>> all = reg.list();
        assertEquals(9, all.size());
        Map<String, Map<String, Object>> required = Map.of(
                "csv-replay", Map.of("path", "/tmp/x.csv"),
                "http-json-poll", Map.of("url", "http://localhost/x"),
                "tcp-check", Map.of("host", "localhost", "port", 22));
        for (Map<String, Object> t : all) {
            String id = (String) t.get("id");
            ProbeDefinition def = reg.instantiate(id, required.getOrDefault(id, Map.of()));
            assertNotNull(id, def.probeType);
            assertFalse(id + " must not auto-start", def.autoStart);
        }
    }

    @Test
    public void exportableFollowsEdgeSupport() {
        Map<String, Boolean> exp = new java.util.HashMap<>();
        reg.list().forEach(t -> exp.put((String) t.get("id"), (Boolean) t.get("exportable")));
        // Dalla 0.3.0 l'edge condivide gli adapter e ha l'ingest: tutti i template sono esportabili.
        exp.forEach((id, e) -> assertTrue(id, e));
    }

    @Test
    public void paramsAreTypedAndOptionalOnesDropped() throws Exception {
        ProbeDefinition d = reg.instantiate("csv-replay", Map.of("path", "/data/a.csv", "perRowDelayMs", "250"));
        assertEquals(250L, ((Number) d.source.config.get("perRowDelayMs")).longValue());
        assertTrue(d.source.config.get("perRowDelayMs") instanceof Number);
        assertEquals(Boolean.TRUE, d.source.config.get("hasHeader"));
        assertFalse("unset optional param removed", d.source.config.containsKey("columnFilter"));
        assertEquals("/data/a.csv", d.source.config.get("path"));
        assertEquals("${probe.id}", d.eventTemplate.senderId);
    }

    @Test
    public void validation() throws Exception {
        expectError(() -> reg.instantiate("csv-replay", Map.of()), "required");
        expectError(() -> reg.instantiate("synthetic-generator", Map.of("intervalMs", 10)), ">= 100");
        expectError(() -> reg.instantiate("synthetic-generator", Map.of("intervalMs", "fast")), "integer");
        expectError(() -> reg.instantiate("host-metrics", Map.of("metric", "gpu")), "one of");
        expectError(() -> reg.instantiate("synthetic-generator", Map.of("bogus", 1)), "unknown parameter");
    }

    @Test
    public void userTemplatesRoundTrip() throws Exception {
        ProbeDefinition d = reg.instantiate("sysfs-temperature", Map.of());
        d.id = "room-temp";
        Map<String, Object> saved = reg.saveUserTemplate(d, "my-temp", "Room temperature", null, null);
        assertEquals("user", saved.get("origin"));
        assertEquals(10, reg.list().size());
        ProbeDefinition again = reg.instantiate("my-temp", Map.of());
        assertEquals("tail-file", again.source.type);
        expectError(() -> reg.saveUserTemplate(d, "csv-replay", null, null, null), "built-in");
        assertTrue(reg.deleteUserTemplate("my-temp"));
        assertEquals(9, reg.list().size());
    }

    private interface Body { void run() throws Exception; }

    private static void expectError(Body b, String fragment) {
        try {
            b.run();
            fail("expected an error containing '" + fragment + "'");
        } catch (Exception e) {
            assertTrue(e.getMessage(), e.getMessage().contains(fragment));
        }
    }
}
