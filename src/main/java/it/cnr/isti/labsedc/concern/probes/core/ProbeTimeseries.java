package it.cnr.isti.labsedc.concern.probes.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Throughput di una probe campionato lato server: un campione ogni {@link #STEP_MS} per l'ultima ora.
 * Ogni campione contiene gli incrementi dei contatori nell'intervallo e la coda del buffer.
 * Conservato dal manager per id: sopravvive ad arresto e riavvio.
 */
public class ProbeTimeseries {

    public static final long STEP_MS     = 5_000;
    public static final int  MAX_SAMPLES = 720;      // 1 h

    private final long[][] ring = new long[MAX_SAMPLES][];
    private int next, size;

    // Totali al campione precedente, per calcolare gli incrementi.
    private long lastProduced = -1, lastSent, lastFailed, lastBuffered, lastFlushed;

    /** Registra un campione dai contatori attuali. */
    public synchronized void sample(long ts, ProbeCounters c, long bufferSize) {
        long produced = c.produced.get(), sent = c.sent.get(), failed = c.failed.get(),
             buffered = c.buffered.get(), flushed = c.flushed.get();
        if (lastProduced < 0) {   // primo campione: solo la base
            lastProduced = produced; lastSent = sent; lastFailed = failed; lastBuffered = buffered; lastFlushed = flushed;
        }
        ring[next] = new long[] {
                ts,
                Math.max(0, produced - lastProduced),
                Math.max(0, sent - lastSent),
                Math.max(0, failed - lastFailed),
                Math.max(0, buffered - lastBuffered),
                Math.max(0, flushed - lastFlushed),
                bufferSize };
        next = (next + 1) % MAX_SAMPLES;
        if (size < MAX_SAMPLES) size++;
        lastProduced = produced; lastSent = sent; lastFailed = failed; lastBuffered = buffered; lastFlushed = flushed;
    }

    /** Campioni degli ultimi {@code rangeMs}, dal più vecchio. */
    public synchronized List<Map<String, Object>> since(long rangeMs) {
        long from = System.currentTimeMillis() - rangeMs;
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            long[] s = ring[(next - size + i + MAX_SAMPLES) % MAX_SAMPLES];
            if (s[0] < from) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ts",         s[0]);
            m.put("produced",   s[1]);
            m.put("sent",       s[2]);
            m.put("failed",     s[3]);
            m.put("buffered",   s[4]);
            m.put("flushed",    s[5]);
            m.put("bufferSize", s[6]);
            m.put("ratePerSec", s[2] * 1000.0 / STEP_MS);
            out.add(m);
        }
        return out;
    }
}
