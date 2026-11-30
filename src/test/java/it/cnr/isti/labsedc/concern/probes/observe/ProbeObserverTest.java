package it.cnr.isti.labsedc.concern.probes.observe;

import it.cnr.isti.labsedc.concern.cep.CepType;
import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;
import it.cnr.isti.labsedc.concern.probes.core.BrokerConfig;
import it.cnr.isti.labsedc.concern.probes.jms.ActiveMqPublisher;
import it.cnr.isti.labsedc.concern.probes.util.PlaceholderResolver;
import jakarta.jms.Connection;
import jakarta.jms.MessageProducer;
import jakarta.jms.ObjectMessage;
import jakarta.jms.Session;
import org.apache.activemq.ActiveMQConnectionFactory;
import org.apache.activemq.broker.BrokerService;
import org.apache.activemq.broker.TransportConnector;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ProbeObserverTest {

    private BrokerService broker;
    private String url;
    private ProbeObserver observer;

    @Before
    public void setUp() throws Exception {
        broker = new BrokerService();
        broker.setPersistent(false);
        broker.setUseJmx(false);
        broker.setBrokerName("observer-test");
        TransportConnector c = broker.addConnector("tcp://127.0.0.1:0");
        broker.start();
        broker.waitUntilStarted();
        url = c.getConnectUri().toString();
        observer = new ProbeObserver(url, List.of("DROOLS-InstanceOne"), 60_000);
        observer.start();
        for (int i = 0; i < 100 && !observer.isConnected(); i++) Thread.sleep(50);
    }

    @After
    public void tearDown() throws Exception {
        observer.stop();
        broker.stop();
    }

    private static ConcernBaseEvent<String> event(String sender) {
        return new ConcernBaseEvent<>(System.currentTimeMillis(), sender, "Monitoring", "s", "noChecksum",
                "LegacyEvent", "1", CepType.DROOLS, false, "{}");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void countsProbesByHeaderAndGroupsLegacySenders() throws Exception {
        assertTrue("observer connected", observer.isConnected());
        BrokerConfig b = BrokerConfig.effective(null, url, new PlaceholderResolver(Map.of()));
        ActiveMqPublisher edge = new ActiveMqPublisher(b, "temp-1", "ConcernTemperatureProbe", "edge-node-01");
        for (int i = 0; i < 3; i++) edge.send(event("temp-1"));
        edge.close();

        // Messaggio senza header: una probe Java legacy.
        ActiveMQConnectionFactory f = new ActiveMQConnectionFactory(url);
        f.setTrustAllPackages(true);
        try (Connection c = f.createConnection()) {
            Session s = c.createSession(false, Session.AUTO_ACKNOWLEDGE);
            MessageProducer p = s.createProducer(s.createTopic("DROOLS-InstanceOne"));
            ObjectMessage m = s.createObjectMessage(event("SUA_probe"));
            p.send(m);
        }

        for (int i = 0; i < 100 && (observer.arrivedCount("temp-1") == null || observer.arrivedCount("temp-1") < 3); i++) Thread.sleep(50);
        for (int i = 0; i < 100 && ((List<?>) observer.snapshot().get("unmanaged")).isEmpty(); i++) Thread.sleep(50);

        assertEquals(Long.valueOf(3), observer.arrivedCount("temp-1"));
        Map<String, Object> snap = observer.snapshot();
        List<Map<String, Object>> probes = (List<Map<String, Object>>) snap.get("probes");
        assertEquals(1, probes.size());
        assertEquals("edge-node-01", probes.get(0).get("node"));
        assertEquals("ConcernTemperatureProbe", probes.get(0).get("probeType"));
        assertEquals("active", probes.get(0).get("state"));
        assertEquals(3L, probes.get(0).get("eventsLastMinute"));
        List<Map<String, Object>> legacy = (List<Map<String, Object>>) snap.get("unmanaged");
        assertEquals("SUA_probe", legacy.get(0).get("senderID"));
        assertEquals(List.of("LegacyEvent"), legacy.get(0).get("eventNames"));
    }

    @Test
    public void reconnectsWhenTheBrokerComesBack() throws Exception {
        broker.stop();
        broker.waitUntilStopped();
        for (int i = 0; i < 100 && observer.isConnected(); i++) Thread.sleep(50);
        assertEquals(false, observer.isConnected());
        broker = new BrokerService();
        broker.setPersistent(false);
        broker.setUseJmx(false);
        broker.addConnector(url);
        broker.start();
        broker.waitUntilStarted();
        for (int i = 0; i < 300 && !observer.isConnected(); i++) Thread.sleep(50);   // retry ogni 10 s
        assertTrue("reconnected", observer.isConnected());
    }

    @Test
    public void states() {
        long now = 1_000_000;
        assertEquals("active",  ProbeObserver.state(now, now - 1_000, 10, 1_000, 60_000));
        assertEquals("active",  ProbeObserver.state(now, now - 3_500, 10, 1_000, 60_000));   // sotto i 5 s minimi
        assertEquals("silent",  ProbeObserver.state(now, now - 7_000, 10, 2_000, 60_000));
        assertEquals("silent",  ProbeObserver.state(now, now - 31_000, 10, 10_000, 60_000));
        assertEquals("active",  ProbeObserver.state(now, now - 25_000, 10, 10_000, 60_000));
        assertEquals("offline", ProbeObserver.state(now, now - 61_000, 10, 1_000, 60_000));
        assertEquals("active",  ProbeObserver.state(now, now - 30_000, 1, 0, 60_000));
    }
}
