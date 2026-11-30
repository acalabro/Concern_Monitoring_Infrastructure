package it.cnr.isti.labsedc.concern.probes.buffer;

import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;

/** Coda persistente per probe degli eventi non consegnati al broker. */
public interface OfflineBuffer extends AutoCloseable {

    void enqueue(String probeId, ConcernBaseEvent<?> event) throws Exception;

    /** Il più vecchio evento in coda, o null. Va confermato con {@link #ack}. */
    ConcernBaseEvent<?> peek(String probeId);

    void ack(String probeId, ConcernBaseEvent<?> event);

    long size(String probeId);

    /** Timestamp dell'evento più vecchio in coda, 0 se vuota. */
    long oldestTimestamp(String probeId);

    /** Scarta tutti gli eventi della probe; restituisce quanti ne ha rimossi. */
    long clear(String probeId);

    /**
     * Applica i limiti del buffer: rimuove gli eventi più vecchi di {@code maxAgeMs} e poi i più
     * vecchi finché la coda non scende sotto {@code maxBytes}. Un limite ≤ 0 è disattivato.
     * @return eventi scartati
     */
    long prune(String probeId, long maxBytes, long maxAgeMs);

    @Override void close();
}
