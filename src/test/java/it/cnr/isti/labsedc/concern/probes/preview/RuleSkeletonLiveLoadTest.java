package it.cnr.isti.labsedc.concern.probes.preview;

import it.cnr.isti.labsedc.concern.cep.CepType;
import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;
import it.cnr.isti.labsedc.concern.probes.core.EventBuilder;
import it.cnr.isti.labsedc.concern.probes.core.EventTemplate;
import it.cnr.isti.labsedc.concern.probes.core.ProbeDefinition;
import org.drools.kiesession.rulebase.InternalKnowledgeBase;
import org.drools.kiesession.rulebase.KnowledgeBaseFactory;
import org.junit.Test;
import org.kie.api.event.rule.AfterMatchFiredEvent;
import org.kie.api.event.rule.DefaultAgendaEventListener;
import org.kie.api.io.ResourceType;
import org.kie.api.runtime.KieSession;
import org.kie.internal.builder.KnowledgeBuilder;
import org.kie.internal.builder.KnowledgeBuilderFactory;
import org.kie.internal.io.ResourceFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * Lo scheletro deve caricarsi come fa DroolsComplexEventProcessorManager.loadRule: compilato in un
 * KnowledgeBuilder a parte e unito con kbase.addPackages a una base che contiene già il package di
 * startupRule.drl. In quella fusione gli import del nuovo file non valgono per i vincoli MVEL.
 */
public class RuleSkeletonLiveLoadTest {

    private static void add(InternalKnowledgeBase kbase, String drl) {
        KnowledgeBuilder kb = KnowledgeBuilderFactory.newKnowledgeBuilder();
        kb.add(ResourceFactory.newByteArrayResource(drl.getBytes()), ResourceType.DRL);
        assertFalse(kb.getErrors().toString(), kb.hasErrors());
        kbase.addPackages(kb.getKnowledgePackages());
    }

    @Test
    public void loadsIntoTheLiveKnowledgeBaseAndFires() throws Exception {
        InternalKnowledgeBase kbase = KnowledgeBaseFactory.newKnowledgeBase();
        add(kbase, Files.readString(Path.of("src/main/resources/startupRule.drl")));

        ProbeDefinition def = new ProbeDefinition();
        def.id = "room-temp";
        def.probeType = "ConcernTemperatureProbe";
        def.eventTemplate = new EventTemplate();
        def.eventTemplate.dataField = "${payload.value}";
        String drl = RuleSkeleton.generate(def, "payload.value", ">", 45000, null);
        // Niente NotificationManager nel test: la conseguenza registra solo che la regola è scattata.
        drl = drl.replaceAll("(?s)then.*end", java.util.regex.Matcher.quoteReplacement("then\n        fired.add($e.getSenderID());\nend"))
                 .replace("dialect \"java\"\n\ndeclare", "dialect \"java\"\n\nglobal java.util.List fired;\n\ndeclare");
        add(kbase, drl);

        KieSession s = kbase.newKieSession();
        List<String> fired = new ArrayList<>();
        s.setGlobal("fired", fired);
        List<String> names = new ArrayList<>();
        s.addEventListener(new DefaultAgendaEventListener() {
            @Override public void afterMatchFired(AfterMatchFiredEvent e) { names.add(e.getMatch().getRule().getName()); }
        });
        EventBuilder b = new EventBuilder(def, "n1");
        s.insert(b.build(Map.of("value", 48000), "tail-file"));
        s.insert(b.build(Map.of("value", 30000), "tail-file"));
        ConcernBaseEvent<String> other = new ConcernBaseEvent<>(1, "x", "M", "s", "c", "E", "1", CepType.DROOLS, false, "{}");
        s.insert(other);
        s.fireAllRules();
        s.dispose();

        assertEquals(List.of("room-temp"), fired);
        assertEquals(List.of("room-temp-value-high"), names);
    }
}
