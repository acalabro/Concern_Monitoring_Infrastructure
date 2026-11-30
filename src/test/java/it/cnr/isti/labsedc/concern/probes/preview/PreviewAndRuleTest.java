package it.cnr.isti.labsedc.concern.probes.preview;

import it.cnr.isti.labsedc.concern.probes.buffer.NoopBuffer;
import it.cnr.isti.labsedc.concern.probes.catalog.TemplateRegistry;
import it.cnr.isti.labsedc.concern.probes.core.ProbeDefinition;
import it.cnr.isti.labsedc.concern.probes.core.ProbeManager;
import it.cnr.isti.labsedc.concern.probes.core.ProbeModuleConfig;
import it.cnr.isti.labsedc.concern.probes.persist.ProbeConfigStore;
import it.cnr.isti.labsedc.concern.probes.source.SourceRegistry;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.kie.api.builder.Message;
import org.kie.api.builder.Results;
import org.kie.api.io.ResourceType;
import org.kie.internal.utils.KieHelper;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PreviewAndRuleTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private PreviewService preview;
    private TemplateRegistry templates;

    @Before
    public void setUp() throws Exception {
        ProbeModuleConfig cfg = new ProbeModuleConfig();
        cfg.nodeId = "node-test";
        SourceRegistry sources = new SourceRegistry();
        ProbeManager mgr = new ProbeManager(cfg, new NoopBuffer(),
                new ProbeConfigStore(tmp.newFolder("probes").getAbsolutePath()), sources);
        preview = new PreviewService(cfg, sources, mgr);
        templates = new TemplateRegistry(tmp.newFolder("tpl").getAbsolutePath(), sources);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void previewRunsTheSourceOnceWithoutPublishing() throws Exception {
        File sensor = tmp.newFile("temp");
        Files.writeString(sensor.toPath(), "41250\n");
        ProbeDefinition def = templates.instantiate("sysfs-temperature", Map.of("path", sensor.getAbsolutePath()));
        def.id = "temp-sysfs";
        Map<String, Object> r = preview.preview(def, null, null, null, null);

        assertEquals(false, r.get("published"));
        Map<String, Object> ev = (Map<String, Object>) r.get("event");
        assertEquals("temp-sysfs", ev.get("senderID"));
        assertEquals("41250", ev.get("data"));
        assertEquals("TemperatureReading", ev.get("name"));
        assertEquals("DROOLS-InstanceOne", r.get("topic"));
        List<Map<String, Object>> fields = (List<Map<String, Object>>) r.get("fields");
        assertTrue(fields.stream().anyMatch(f -> "payload.value".equals(f.get("path")) && "number".equals(f.get("type"))));
        Map<String, Object> rule = (Map<String, Object>) r.get("rule");
        assertEquals("payload.value", rule.get("field"));
        assertEquals(49500.0, (double) rule.get("threshold"), 0.001);
        assertCompiles((String) rule.get("drl"));
    }

    @Test
    public void ingestOnlyNeedsASample() throws Exception {
        ProbeDefinition def = templates.instantiate("http-gateway", Map.of());
        def.id = "gw";
        try {
            preview.preview(def, null, null, null, null);
            fail("expected an error");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("sample payload"));
        }
        Map<String, Object> r = preview.preview(def, Map.of("value", 7, "room", "lab"), null, "<", 3.0);
        @SuppressWarnings("unchecked")
        Map<String, Object> ev = (Map<String, Object>) r.get("event");
        assertEquals("7", ev.get("data"));
        @SuppressWarnings("unchecked")
        Map<String, Object> rule = (Map<String, Object>) r.get("rule");
        assertTrue(((String) rule.get("drl")).contains("< 3.0"));
    }

    @Test
    public void skeletonCompilesForEveryOperator() {
        ProbeDefinition def = new ProbeDefinition();
        def.id = "p1";
        def.probeType = "ConcernX";
        for (String op : List.of(">", ">=", "<", "<=", "==", "!=")) {
            assertCompiles(RuleSkeleton.generate(def, "payload.a.b", op, 12.5, null));
        }
        try {
            RuleSkeleton.generate(def, "payload.value\"); drop", ">", 1, null);
            fail("unsafe field accepted");
        } catch (IllegalArgumentException expected) { }
    }

    private static void assertCompiles(String drl) {
        KieHelper helper = new KieHelper();
        helper.addContent(drl, ResourceType.DRL);
        Results results = helper.verify();
        List<Message> errors = results.getMessages(Message.Level.ERROR);
        assertFalse(errors + "\n" + drl, results.hasMessages(Message.Level.ERROR));
    }
}
