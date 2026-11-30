package it.cnr.isti.labsedc.concern.probes.jms;

import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;
import it.cnr.isti.labsedc.concern.probes.core.BrokerConfig;
import jakarta.jms.Connection;
import jakarta.jms.JMSException;
import jakarta.jms.MessageProducer;
import jakarta.jms.ObjectMessage;
import jakarta.jms.Session;
import jakarta.jms.Topic;
import org.apache.activemq.ActiveMQConnectionFactory;
import org.apache.activemq.ActiveMQSslConnectionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * Publisher JMS di una singola probe, senza stato statico.
 *
 * La connessione si apre alla prima pubblicazione; se il broker non risponde il chiamante riceve
 * una JMSException e bufferizza. Ogni messaggio porta gli header di identificazione
 * {@code concernProbeId}, {@code concernProbeType}, {@code concernProbeNode}, letti dall'Observer
 * senza deserializzare il corpo.
 */
public class ActiveMqPublisher {

    public static final String HEADER_PROBE_ID   = "concernProbeId";
    public static final String HEADER_PROBE_TYPE = "concernProbeType";
    public static final String HEADER_PROBE_NODE = "concernProbeNode";

    private static final Logger log = LoggerFactory.getLogger(ActiveMqPublisher.class);

    private final BrokerConfig cfg;
    private final String probeId;
    private final String probeType;
    private final String nodeId;

    private Connection      connection;
    private Session         session;
    private MessageProducer producer;

    /** @param cfg configurazione già effettiva ({@link BrokerConfig#effective}). */
    public ActiveMqPublisher(BrokerConfig cfg, String probeId, String probeType, String nodeId) {
        this.cfg       = cfg;
        this.probeId   = probeId;
        this.probeType = probeType;
        this.nodeId    = nodeId;
    }

    /** Pubblica un evento; riconnette una volta se la sessione è scaduta. */
    public synchronized void send(ConcernBaseEvent<?> event) throws JMSException {
        if (!isConnected()) doConnect();
        try {
            doSend(event);
        } catch (JMSException e) {
            log.warn("[{}] send failed ({}), reconnecting once", probeId, e.getMessage());
            closeQuietly();
            doConnect();
            doSend(event);
        }
    }

    public synchronized boolean isConnected() {
        return session != null && producer != null;
    }

    private void doConnect() throws JMSException {
        try {
            ActiveMQConnectionFactory factory = cfg.ssl ? buildSslFactory() : buildPlainFactory();
            connection = factory.createConnection(cfg.username, cfg.password);
            session    = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
            Topic topic = session.createTopic(cfg.topic);
            producer   = session.createProducer(topic);
            connection.start();
            log.info("[{}] connected to broker {} topic {}", probeId, cfg.url, cfg.topic);
        } catch (JMSException e) {
            closeQuietly();
            throw e;
        } catch (RuntimeException e) {
            closeQuietly();
            JMSException j = new JMSException("broker connection failed: " + e.getMessage());
            j.initCause(e);
            throw j;
        }
    }

    private void doSend(ConcernBaseEvent<?> event) throws JMSException {
        ObjectMessage msg = session.createObjectMessage();
        msg.setObject(event);
        msg.setStringProperty(HEADER_PROBE_ID,   probeId);
        if (probeType != null) msg.setStringProperty(HEADER_PROBE_TYPE, probeType);
        if (nodeId    != null) msg.setStringProperty(HEADER_PROBE_NODE, nodeId);
        producer.send(msg);
    }

    private ActiveMQConnectionFactory buildPlainFactory() {
        ActiveMQConnectionFactory f = new ActiveMQConnectionFactory(cfg.url);
        f.setTrustAllPackages(false);
        f.setTrustedPackages(new ArrayList<>(Arrays.asList(cfg.trustedPackages.split(","))));
        return f;
    }

    private ActiveMQConnectionFactory buildSslFactory() throws JMSException {
        try {
            ActiveMQSslConnectionFactory f = new ActiveMQSslConnectionFactory(cfg.url);
            if (cfg.keyStore != null)           f.setKeyStore(cfg.keyStore);
            if (cfg.keyStorePassword != null)   f.setKeyStorePassword(cfg.keyStorePassword);
            if (cfg.trustStore != null)         f.setTrustStore(cfg.trustStore);
            if (cfg.trustStorePassword != null) f.setTrustStorePassword(cfg.trustStorePassword);
            f.setTrustAllPackages(false);
            f.setTrustedPackages(new ArrayList<>(Arrays.asList(cfg.trustedPackages.split(","))));
            return f;
        } catch (Exception e) {
            throw new JMSException("SSL factory init failed: " + e.getMessage());
        }
    }

    public synchronized void close() { closeQuietly(); }

    private void closeQuietly() {
        try { if (producer   != null) producer.close(); }   catch (Exception ignored) { }
        try { if (session    != null) session.close(); }    catch (Exception ignored) { }
        try { if (connection != null) connection.close(); } catch (Exception ignored) { }
        producer = null; session = null; connection = null;
    }
}
