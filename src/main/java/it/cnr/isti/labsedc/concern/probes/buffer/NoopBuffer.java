package it.cnr.isti.labsedc.concern.probes.buffer;

import it.cnr.isti.labsedc.concern.event.ConcernBaseEvent;

/** Usato se il buffer SQLite non si apre: nessun evento viene accodato. */
public class NoopBuffer implements OfflineBuffer {
    @Override public void enqueue(String p, ConcernBaseEvent<?> e) throws Exception {
        throw new IllegalStateException("offline buffer not available");
    }
    @Override public ConcernBaseEvent<?> peek(String p) { return null; }
    @Override public void ack(String p, ConcernBaseEvent<?> e) {}
    @Override public long size(String p) { return 0; }
    @Override public long oldestTimestamp(String p) { return 0; }
    @Override public long clear(String p) { return 0; }
    @Override public long prune(String p, long maxBytes, long maxAgeMs) { return 0; }
    @Override public void close() {}
}
