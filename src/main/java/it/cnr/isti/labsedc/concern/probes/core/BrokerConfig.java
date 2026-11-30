package it.cnr.isti.labsedc.concern.probes.core;

import com.fasterxml.jackson.annotation.JsonInclude;
import it.cnr.isti.labsedc.concern.probes.util.PlaceholderResolver;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class BrokerConfig {

    /** Valore speciale: il broker embedded del monitor. */
    public static final String LOCAL = "local";
    public static final String DEFAULT_TOPIC = "DROOLS-InstanceOne";
    public static final String DEFAULT_TRUSTED_PACKAGES =
            "it.cnr.isti.labsedc.concern,java.lang,java.util,javax.security";

    /** {@code local} (default), {@code tcp://host:61616} o {@code ssl://host:61617}. */
    public String url = LOCAL;
    /** Nome del topic SENZA prefisso jms., es. DROOLS-InstanceOne. */
    public String topic;
    public String username;
    public String password;
    public boolean ssl;
    public String keyStore;
    public String keyStorePassword;
    public String trustStore;
    public String trustStorePassword;
    /** Package fidati per la deserializzazione di oggetti Java (separati da virgola). */
    public String trustedPackages = DEFAULT_TRUSTED_PACKAGES;

    public static boolean isLocal(BrokerConfig b) {
        return b == null || b.url == null || b.url.isBlank() || LOCAL.equalsIgnoreCase(b.url.trim());
    }

    /**
     * Copia effettiva usata per la connessione: {@code local} diventa l'URL del broker embedded,
     * i placeholder ({@code ${env.*}}, …) nelle credenziali vengono risolti. La definizione
     * salvata non viene toccata.
     */
    public static BrokerConfig effective(BrokerConfig src, String localUrl, PlaceholderResolver r) {
        BrokerConfig b = new BrokerConfig();
        if (src != null) {
            b.url = src.url; b.topic = src.topic; b.username = src.username; b.password = src.password;
            b.ssl = src.ssl; b.keyStore = src.keyStore; b.keyStorePassword = src.keyStorePassword;
            b.trustStore = src.trustStore; b.trustStorePassword = src.trustStorePassword;
            b.trustedPackages = src.trustedPackages;
        }
        b.url = isLocal(src) ? localUrl : r.resolve(b.url.trim());
        if (b.topic == null || b.topic.isBlank()) b.topic = DEFAULT_TOPIC;
        b.username           = r.resolve(b.username);
        b.password           = r.resolve(b.password);
        b.keyStorePassword   = r.resolve(b.keyStorePassword);
        b.trustStorePassword = r.resolve(b.trustStorePassword);
        if (b.trustedPackages == null || b.trustedPackages.isBlank()) b.trustedPackages = DEFAULT_TRUSTED_PACKAGES;
        return b;
    }
}
