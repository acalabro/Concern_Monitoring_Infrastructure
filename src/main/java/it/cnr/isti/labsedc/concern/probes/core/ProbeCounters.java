package it.cnr.isti.labsedc.concern.probes.core;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Contatori e stato di buffering di una probe, separati dall'istanza che pubblica:
 * il manager li conserva per id, quindi sopravvivono ad arresto, riavvio e modifica.
 */
public class ProbeCounters {

    /** Eventi prodotti dalla probe (sorgente, ingest o test), qualunque sia l'esito. */
    public final AtomicLong produced = new AtomicLong();
    public final AtomicLong sent     = new AtomicLong();
    public final AtomicLong failed   = new AtomicLong();
    /** Eventi finiti nel buffer offline (cumulativo). */
    public final AtomicLong buffered = new AtomicLong();
    /** Eventi svuotati dal buffer verso il broker (cumulativo). */
    public final AtomicLong flushed  = new AtomicLong();
    /** Eventi scartati dal buffer per età/dimensione o su richiesta (cumulativo). */
    public final AtomicLong dropped  = new AtomicLong();

    public volatile long   lastEventAt;
    public volatile long   lastSuccessAt;
    public volatile String lastError;

    // ── episodio di buffering in corso ──────────────────────────────────────
    public volatile long bufferingSince;          // 0 = nessun episodio
    public final AtomicLong episodeQueued  = new AtomicLong();
    public final AtomicLong episodeFlushed = new AtomicLong();

    public boolean isBuffering() { return bufferingSince > 0; }
}
