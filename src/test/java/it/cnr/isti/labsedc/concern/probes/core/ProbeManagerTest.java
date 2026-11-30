package it.cnr.isti.labsedc.concern.probes.core;

import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;
import it.cnr.isti.labsedc.concern.probes.buffer.SqliteBuffer;
import it.cnr.isti.labsedc.concern.probes.jms.ActiveMqPublisher;
import it.cnr.isti.labsedc.concern.probes.persist.ProbeConfigStore;
import it.cnr.isti.labsedc.concern.probes.source.SourceRegistry;
import jakarta.jms.Connection;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.ObjectMessage;
import jakarta.jms.Session;
import org.apache.activemq.ActiveMQConnectionFactory;
import org.apache.activemq.broker.BrokerService;
import org.apache.activemq.broker.TransportConnector;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ProbeManagerTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private BrokerService broker;
    private String brokerUrl;
    private SqliteBuffer buffer;
    private ProbeManager mgr;
    private File probesDir;

    @Before
    public void setUp() throws Exception {
        broker = new BrokerService();
        broker.setPersistent(false);
        broker.setUseJmx(false);
        broker.setBrokerName("probes-test");
        TransportConnector c = broker.addConnector("tcp://127.0.0.1:0");
        broker.start();
        broker.waitUntilStarted();
        brokerUrl = c.getConnectUri().toString();

        probesDir = tmp.newFolder("probes");
        buffer = new SqliteBuffer(tmp.newFile("buf.sqlite").getAbsolutePath());
        mgr = newManager(brokerUrl);
    }

    private ProbeManager newManager(String localUrl) throws Exception {
        ProbeModuleConfig cfg = new ProbeModuleConfig();
        cfg.nodeId = "node-test";
        cfg.localBrokerUrl = localUrl;
        cfg.retryIntervalSeconds = 3600;   // nessuno svuotamento automatico durante i test
        return new ProbeManager(cfg, buffer, new ProbeConfigStore(probesDir.getAbsolutePath()), new SourceRegistry());
    }

    @After
    public void tearDown() throws Exception {
        if (mgr != null) mgr.shutdown();
        buffer.close();
        broker.stop();
    }

    private static ProbeDefinition ingestProbe(String id) {
        ProbeDefinition d = new ProbeDefinition();
        d.id = id;
        d.probeType = "ConcernSmokeProbe";
        d.ingest = new IngestConfig();
        d.ingest.path = "path-" + id;
        d.eventTemplate = new EventTemplate();
        d.eventTemplate.dataField = "${payload.value}";
        return d;
    }

    @Test
    public void createDoesNotStartAndAutoStartDefaultsFalse() throws Exception {
        ProbeStatus s = mgr.create(ingestProbe("p1"));
        assertEquals("CREATED", s.state);
        assertFalse(s.autoStart);
        assertEquals("local", s.brokerUrl);
        assertEquals(brokerUrl, s.effectiveBrokerUrl);
        assertFalse(mgr.hasRunningIngest());
        String yaml = Files.readString(probesDir.toPath().resolve("p1.yaml"));
        assertTrue(yaml, yaml.contains("url: \"local\"") || yaml.contains("url: local"));
    }

    @Test
    public void bootstrapStartsOnlyExplicitAutoStart() throws Exception {
        ProbeDefinition a = ingestProbe("auto");
        a.autoStart = true;
        mgr.create(a);
        mgr.create(ingestProbe("manual"));
        ProbeDefinition e = ingestProbe("edgy");
        e.deployment = "edge";
        e.autoStart = true;
        mgr.create(e);
        mgr.shutdown();

        mgr = newManager(brokerUrl);
        mgr.bootstrap();
        assertEquals("RUNNING", mgr.statusOf("auto").state);
        assertEquals("CREATED", mgr.statusOf("manual").state);
        assertEquals("CREATED", mgr.statusOf("edgy").state);
        assertTrue(mgr.hasRunningIngest());
    }

    @Test
    public void edgeProbeNeverStartsLocally() throws Exception {
        ProbeDefinition e = ingestProbe("edge1");
        e.deployment = "edge";
        mgr.create(e);
        try {
            mgr.start("edge1");
            fail("edge probe started");
        } catch (IllegalStateException expected) { }
        assertEquals(null, mgr.getByIngestPath("path-edge1"));
    }

    @Test
    public void duplicateIngestPathRejected() throws Exception {
        mgr.create(ingestProbe("p1"));
        ProbeDefinition d = ingestProbe("p2");
        d.ingest.path = "path-p1";
        try {
            mgr.create(d);
            fail("duplicate path accepted");
        } catch (IllegalArgumentException expected) { }
    }

    @Test
    public void publishesWithJmsHeadersAndCountersSurviveRestart() throws Exception {
        ActiveMQConnectionFactory f = new ActiveMQConnectionFactory(brokerUrl);
        f.setTrustAllPackages(true);
        Connection conn = f.createConnection();
        conn.start();
        Session session = conn.createSession(false, Session.AUTO_ACKNOWLEDGE);
        MessageConsumer consumer = session.createConsumer(session.createTopic("DROOLS-InstanceOne"));

        mgr.create(ingestProbe("p1"));
        mgr.start("p1");
        IngestResult r = mgr.get("p1").getProbe().ingestHttp(Map.of("value", 42));
        assertEquals(IngestResult.Status.SENT, r.status());

        Message m = consumer.receive(5000);
        assertNotNull(m);
        assertEquals("p1", m.getStringProperty(ActiveMqPublisher.HEADER_PROBE_ID));
        assertEquals("ConcernSmokeProbe", m.getStringProperty(ActiveMqPublisher.HEADER_PROBE_TYPE));
        assertEquals("node-test", m.getStringProperty(ActiveMqPublisher.HEADER_PROBE_NODE));
        ConcernBaseEvent<?> ev = (ConcernBaseEvent<?>) ((ObjectMessage) m).getObject();
        assertEquals("p1", ev.getSenderID());
        assertEquals("42", ev.getData());
        conn.close();

        mgr.stop("p1");
        mgr.start("p1");
        mgr.restart("p1");
        assertEquals(1, mgr.statusOf("p1").sentCount);
    }

    @Test
    public void buffersWhenBrokerDownAndLogsStartAndEnd() throws Exception {
        mgr.shutdown();
        mgr = newManager(brokerUrl);
        mgr.create(ingestProbe("p1"));
        mgr.start("p1");
        mgr.get("p1").getProbe().ingestHttp(Map.of("value", 1));     // inviato
        assertEquals(1, mgr.statusOf("p1").sentCount);

        broker.stop();
        broker.waitUntilStopped();
        for (int i = 0; i < 3; i++) {
            assertEquals(IngestResult.Status.BUFFERED, mgr.get("p1").getProbe().ingestHttp(Map.of("value", i)).status());
        }
        ProbeStatus s = mgr.statusOf("p1");
        assertEquals(3, s.bufferSize);
        assertTrue(s.bufferingSince > 0);

        // Broker di nuovo su: si riavvia sullo stesso indirizzo.
        broker = new BrokerService();
        broker.setPersistent(false);
        broker.setUseJmx(false);
        broker.addConnector(brokerUrl);
        broker.start();
        broker.waitUntilStarted();

        Map<String, Object> res = mgr.flush("p1");
        assertEquals(3, res.get("flushed"));
        s = mgr.statusOf("p1");
        assertEquals(0, s.bufferSize);
        assertEquals(0, s.bufferingSince);
        assertEquals(4, s.sentCount);

        List<Map<String, Object>> log = mgr.get("p1").getProbe().getActivity().recentLog();
        String all = log.toString();
        assertTrue(all, all.contains("buffering started"));
        assertTrue(all, all.contains("buffering ended") && all.contains("3 events queued, 3 flushed"));
    }

    @Test
    public void togglingAutoStartDoesNotRestart() throws Exception {
        mgr.create(ingestProbe("p1"));
        mgr.start("p1");
        ProbeRuntime before = mgr.get("p1");
        ProbeDefinition d = ingestProbe("p1");
        d.autoStart = true;
        ProbeStatus s = mgr.update("p1", d);
        assertTrue(s.autoStart);
        assertEquals("RUNNING", s.state);
        assertTrue("same instance expected", before == mgr.get("p1"));
        assertTrue(Files.readString(probesDir.toPath().resolve("p1.yaml")).contains("autoStart: true"));

        d = ingestProbe("p1");
        d.autoStart = true;
        d.description = "changed";
        mgr.update("p1", d);
        assertFalse("real change recreates the probe", before == mgr.get("p1"));
        assertEquals("RUNNING", mgr.statusOf("p1").state);
    }

    @Test
    public void timeseriesRecordsDeltas() {
        ProbeCounters c = new ProbeCounters();
        ProbeTimeseries ts = new ProbeTimeseries();
        long now = System.currentTimeMillis();
        ts.sample(now - 10_000, c, 0);
        c.produced.addAndGet(5);
        c.sent.addAndGet(4);
        c.buffered.addAndGet(1);
        ts.sample(now - 5_000, c, 1);
        c.produced.addAndGet(2);
        c.sent.addAndGet(2);
        ts.sample(now, c, 0);
        List<Map<String, Object>> s = ts.since(60_000);
        assertEquals(3, s.size());
        assertEquals(0L, s.get(0).get("sent"));
        assertEquals(4L, s.get(1).get("sent"));
        assertEquals(1L, s.get(1).get("buffered"));
        assertEquals(2L, s.get(2).get("produced"));
        assertEquals(0.4, (double) s.get(2).get("ratePerSec"), 1e-9);
        assertEquals(1, ts.since(2_000).size());
    }

    @Test
    public void senderIdIsReportedWhenStatic() throws Exception {
        mgr.create(ingestProbe("p1"));
        assertEquals("p1", mgr.statusOf("p1").senderId);
        ProbeDefinition d = ingestProbe("p2");
        d.eventTemplate.senderId = "${payload.gw}";
        mgr.create(d);
        assertEquals(null, mgr.statusOf("p2").senderId);
    }

    @Test
    public void deleteRemovesFileAndBuffer() throws Exception {
        mgr.create(ingestProbe("p1"));
        mgr.delete("p1");
        assertFalse(probesDir.toPath().resolve("p1.yaml").toFile().exists());
        assertEquals(null, mgr.get("p1"));
    }
}
