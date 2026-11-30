package it.cnr.isti.labsedc.concern.probes.core;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProbeStatus {
    public String  id;
    public String  name;
    public String  probeType;
    public String  deployment;
    public boolean autoStart;
    public String  state;
    /** URL configurato (può essere "local"). */
    public String  brokerUrl;
    /** URL effettivamente usato per la connessione. */
    public String  effectiveBrokerUrl;
    public String  topic;
    public boolean ingestEnabled;
    public String  ingestPath;
    public boolean sourceEnabled;
    public String  sourceType;
    /** senderID effettivo degli eventi; null se dipende dal payload. */
    public String  senderId;
    /** Contatori cumulativi: sopravvivono ad arresto, riavvio e modifica della probe. */
    public long    producedCount;
    public long    sentCount;
    /** Messaggi visti arrivare al broker dall'Observer (header JMS); null se l'Observer non l'ha mai vista. */
    public Long    arrivedCount;
    public long    failedCount;
    public long    bufferedCount;
    public long    flushedCount;
    public long    droppedCount;
    /** Eventi attualmente in coda nel buffer offline. */
    public long    bufferSize;
    /** Inizio dell'episodio di buffering in corso, 0 se nessuno. */
    public long    bufferingSince;
    public long    lastEventAt;
    public long    lastSuccessAt;
    public String  lastError;
    /** Violazioni con probeNameThatTriggersError = senderId; null se non note (DB non raggiungibile). */
    public Long    violationCount;
    public Long    lastViolationAt;
}
