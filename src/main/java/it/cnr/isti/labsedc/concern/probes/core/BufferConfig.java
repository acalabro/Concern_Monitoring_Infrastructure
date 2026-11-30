package it.cnr.isti.labsedc.concern.probes.core;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class BufferConfig {
    public boolean enabled = true;
    /** Dimensione massima degli eventi in coda per questa probe; oltre si scartano i più vecchi. 0 = nessun limite. */
    public int maxSizeMB = 50;
    /** Età massima di un evento in coda; oltre viene scartato. 0 = nessun limite. */
    public int maxAgeHours = 24;
    /** Mantenuto per compatibilità con le definizioni esistenti: l'intervallo è globale (PROBES_RETRY_INTERVAL_SECONDS). */
    public int retryIntervalSeconds = 15;
}
