# Concern — Integrazione del Probe Manager

Proposta di integrazione di [concern-probes-runtime](https://github.com/acalabro/concern-probes-runtime)
dentro Concern Monitoring Infrastructure. Decisioni chiuse il 30/11/2026 (sezione 13).

La versione con diagrammi e sketch grafici è il Claude Doc
"Concern: integrazione del Probe Manager — Proposta"; questo file ne è la trasposizione testuale
per lo sviluppo.

---

## 1. Sintesi

Il runtime delle probe diventa un modulo aggiuntivo del backend di Concern, senza modificare il
codice del core. Il modulo si registra da solo tramite la scansione JAX-RS già presente
(`ResourceConfig.packages("it.cnr.isti.labsedc.concern.rest")`), riusa il broker ActiveMQ embedded
e l'autenticazione JWT esistente.

- **Generazione semplificata**: un wizard in 4 passi parte da un template, mostra l'evento
  `ConcernBaseEvent` risultante prima del salvataggio e genera lo scheletro della regola Drools.
- **Probe standard**: un catalogo di template versionati nel backend, dai generatori di test ai
  sensori sysfs, alle metriche host e al bridge MQTT.
- **Esportazione**: pacchetto Docker, JAR standalone con unità systemd oppure solo YAML, senza
  credenziali in chiaro nella definizione della probe.
- **Management e monitoraggio grafico**: una nuova scheda Probe nella dashboard React con stato,
  throughput, buffer, ultimi eventi e violazioni attribuite a ogni probe, comprese quelle remote.

Fuori dal codice nuovo si toccano solo file di build e di deploy: dipendenze nel `pom.xml`, tre
righe in `frontend/src/App.jsx`, una porta e due volumi in `docker-compose.yml`, una location in
`docker/nginx.conf`.

---

## 2. Cosa c'è oggi

| Aggancio nel monitor | File | Cosa permette |
| --- | --- | --- |
| Scansione JAX-RS del package `…concern.rest` | `rest/Main.java` | Una nuova risorsa `ProbesAPI` viene registrata senza toccare `Main` |
| `JwtFilter` come `@Provider` globale | `rest/auth/JwtFilter.java` | Le nuove API ereditano login e ruoli: scrittura solo per ADMIN |
| Broker ActiveMQ embedded su `:61616` | `broker/ActiveMQBrokerManager.java` | Le probe locali pubblicano sul topic `DROOLS-InstanceOne` già sottoscritto dal CEP |
| `ProbeUtils` già presente | `utils/ProbeUtils.java` | Identico al `monitor-addon`: le regole leggono già `property.payload.*` |

Le copie di `ConcernBaseEvent`, `ConcernAbstractEvent` e `CepType` nel runtime sono compatibili con
le originali. Dentro il monitor vanno eliminate: due classi con lo stesso nome qualificato nello
stesso classpath sono un errore.

Punti di attrito:

- **Stack diverso**: il runtime usa Javalin, Logback e Java 21; il monitor usa Jersey/Grizzly,
  Log4j2 + slf4j-simple e Java 17. Il codice del runtime compila su Java 17 (record e pattern
  `instanceof` sono già in 16): si sostituiscono solo lo strato HTTP e il logging.
- **Ingest e JWT**: `JwtFilter` blocca ogni path non pubblico, quindi l'ingest HTTP (token per
  probe, non JWT) non può stare sulla porta 8181 senza modificare il filtro.
- **Ciclo di vita del broker**: il broker nasce con `POST /api/start` e muore con `/api/stop`.
- **Attribuzione delle violazioni**: il runtime imposta sempre `senderID = nodeId`, mentre
  `NotificationManager` salva la violazione con il `senderID` dell'evento: oggi tutte le probe di un
  nodo appaiono come una sola.

---

## 3. Architettura

```
          Nodi edge (probe esportate)              Sorgenti esterne
                    │ stesso topic                   │ POST /ingest/<path>
┌─ Backend Concern · una JVM ─────────────────────────┼───────────────────────────┐
│ ┌─ Core Concern · invariato ─────────────────┐   ┌─▼─ Nuovo modulo probes ────┐ │
│ │                     ┌─────────────────┐    │   │ IngestServer :8282         │ │
│ │ CEP Drools/Esper ◄──┤ Broker ActiveMQ │◄───┼───┤ ProbeManager (pubblica)    │ │
│ │        │            │ embedded :61616 │    │   │ Buffer SQLite              │ │
│ │ Storage MySQL       │                 ├┄┄┄┄┼┄┄►│ Observer JMS (solo header) │ │
│ │                     └─────────────────┘    │   │ Exporter Docker/JAR/YAML   │ │
│ │ MonitoringAPI /api/*                       │   │ ProbesAPI /api/probes      │ │
│ └──────────▲─────────────────────────────────┘   └─────────────▲──────────────┘ │
└────────────┼───────────────────────────────────────────────────┼────────────────┘
             └──────────── Dashboard React (scheda Probe) ───────┘
```

Il modulo vive nella stessa JVM del backend Jersey e separa il piano di controllo
(`/api/probes`, porta 8181, JWT) dal piano dati (`/ingest`, porta 8282, token per probe). Le probe
locali raggiungono il CEP solo attraverso il broker, come quelle esterne; l'Observer riceve una
copia di ogni messaggio ma ne legge solo gli header JMS.

Il manager parte sempre con il server REST (`rest.Main`), anche senza probe definite:
un'installazione può servire solo a generare ed esportare probe per altri sistemi. All'avvio una
probe parte solo se ha `autoStart: true`; le altre restano ferme finché non le si avvia dalla UI o
dalle API. La porta 8282 si apre solo quando parte la prima probe locale con ingest.

`POST /api/stop` spegne il broker ma non le probe avviate, che passano al buffer SQLite e lo
svuotano alla ripartenza.

---

## 4. Mappa delle modifiche

Il core Java resta intatto: nessuna modifica a `ConcernApp`, CEP, broker, storage,
`MonitoringAPI` o `JwtFilter`.

| Area | Tipo | Cosa cambia |
| --- | --- | --- |
| `concern/probes/**` | Nuovo | Porting di `core`, `source`, `buffer`, `persist`, `util` del runtime; il publisher aggiunge header JMS di identificazione |
| `concern/probes/catalog/**` | Nuovo | `TemplateRegistry` e template YAML in `src/main/resources/probes/catalog/` |
| `concern/probes/export/**` | Nuovo | `ExportService` con tre formati; sostituisce `ProbeExportController` |
| `concern/probes/observe/ProbeObserver` | Nuovo | Sottoscrittore JMS in sola lettura che conta gli eventi per probe |
| `concern/probes/ingest/IngestServer` | Nuovo | Seconda istanza Grizzly sulla porta 8282, aperta solo se una probe locale con ingest è avviata, con la sola `IngestResource`, fuori dal `JwtFilter` |
| `concern/rest/probes/ProbesAPI` | Nuovo | Risorsa JAX-RS `/api/probes/**`, registrata dalla scansione esistente |
| `concern/rest/probes/ProbesLifecycle` | Nuovo | `ContainerLifecycleListener` annotato `@Provider`: avvia e ferma il manager insieme al server Jersey |
| `frontend/src/probes/**` | Nuovo | `ProbesManagement.jsx` e sotto-viste |
| `frontend/src/App.jsx` | Modifica, 3 righe | Import, pulsante della scheda, render della scheda |
| `pom.xml` | Modifica | `jackson-databind` e `jackson-dataformat-yaml` in scope compile (oggi Jackson arriva solo a runtime tramite `jjwt-jackson`), `sqlite-jdbc`, inclusione del jar edge |
| `docker-compose.yml`, `docker/nginx.conf` | Modifica | Porta 8282, volumi per definizioni e buffer, location `/ingest/` |
| Javalin, Logback, `AuthFilter`, copie delle classi evento | Rimosso | Sostituiti da Jersey, slf4j del monitor, `JwtFilter` e classi originali |

Il mini-runtime `edge/` resta nel repository delle probe come progetto separato: il monitor lo usa
solo come artefatto da includere negli export.

---

## 5. Requisito 1 — Generazione semplificata

Il wizard nasconde tutto ciò che il monitor sa già e chiede solo il resto.

1. **Template**: si sceglie dal catalogo o si parte da zero. Il template precompila sorgente,
   evento e parametri; ID e `probeType` vengono proposti dal nome.
2. **Sorgente**: un form generato dallo schema del template sostituisce il campo
   "Source params (JSON)". Ogni parametro ha tipo, default, unità e validazione
   (es. `intervalMs` ≥ 100).
3. **Evento**: il pulsante "Prova" esegue la sorgente una volta senza pubblicare e mostra payload
   grezzo, `property` JSON e `ConcernBaseEvent` finale. Si clicca un campo del payload per
   assegnarlo a `dataField`.
4. **Destinazione**: "Esegui qui" oppure "Solo export". Una probe "Solo export" viene salvata con
   `deployment: edge`: non si avvia mai localmente, ma si può provare con "Prova" e ha un filtro
   dedicato in "Le mie probe". Il motore si sceglie per nome (Drools InstanceOne,
   Esper InstanceTwo) e imposta insieme topic e `cepType`.

Automatismi:

- **Broker implicito**: per le probe locali il campo URL sparisce e il valore `local` viene
  risolto in `tcp://localhost:61616`, il broker embedded.
- **senderID per probe**: nuovo campo `eventTemplate.senderId`, default `${probe.id}`, così ogni
  violazione viene attribuita alla probe che l'ha generata. Il nodo resta leggibile nelle regole
  con `ProbeUtils.probeNode(property)`; `${node}` o un valore letterale restano disponibili.
- **Regola di esempio**: dal passo 3 si genera uno scheletro `.drl` con
  `ProbeUtils.probeType(...)` e una soglia sul campo scelto. Il file passa per
  `POST /api/rules/validate` e `/api/rules/upload`, già esistenti, e compare nella scheda Regole.

Nuovi placeholder: `${probe.id}`, `${node}`, `${param.*}` (parametri del template, risolti alla
creazione), oltre a quelli esistenti (`${payload.*}`, `${uuid}`, `${now}`, `${env.*}`).

---

## 6. Requisito 2 — Catalogo delle probe standard

Template YAML versionati in `src/main/resources/probes/catalog/`, caricati da un
`TemplateRegistry` all'avvio. Un template è una definizione di probe con in più categoria,
descrizione, schema dei parametri e compatibilità con l'export.

| Template | Sorgente | Adapter | Esportabile su edge |
| --- | --- | --- | --- |
| Generatore sintetico | `synthetic` | Esistente | Sì |
| Gateway HTTP push | ingest | Esistente | Dopo l'ingest nell'edge (fase 4) |
| Replay CSV | `csv-file` | Esistente | Sì |
| Tail di log | `tail-file`, modo `tail` | Esistente | Sì |
| Sensore sysfs (es. `thermal_zone0/temp`) | `tail-file`, modo `poll` | Esistente | Sì |
| Poll HTTP / JSON | `http-poll` | Esistente | Sì |
| Metriche host (CPU, memoria, disco) | `host-metrics` | Nuovo, solo JDK | Sì |
| Raggiungibilità TCP e latenza | `tcp-check` | Nuovo, solo JDK | Sì |
| Bridge MQTT | `mqtt` | Nuovo; Paho è già nel `pom.xml` del monitor | Sì, con Paho nel jar edge |

```yaml
template:
  id: sysfs-temperature
  version: 1
  category: Sistema
  title: Sensore sysfs
  exportable: true
  params:
    path:       { type: path, required: true, default: /sys/class/thermal/thermal_zone0/temp }
    intervalMs: { type: integer, default: 1000, min: 100, unit: ms }
probe:
  probeType: ConcernTemperatureProbe
  source:
    type: tail-file
    config: { path: "${param.path}", mode: poll, pollIntervalMs: "${param.intervalMs}" }
  eventTemplate: { name: TemperatureReading, dataField: "${payload.value}" }
```

Tutti i template producono `ConcernBaseEvent`. Le probe con classi evento dedicate, come
`ConcernICTGatewayEvent` o `ConcernDTForecast`, sono **fuori perimetro**: richiedono modifiche
anche lato Concern e restano a carico dell'utente.

Ogni probe esistente si può salvare come template utente in `config/probes/templates/`,
separato dai template di serie.

---

## 7. Requisito 3 — Esportazione

| Formato | Contenuto | Destinazione tipica |
| --- | --- | --- |
| Docker | `Dockerfile`, `docker-compose.yml`, `.env`, `probe.yaml`, `concern-probe-edge.jar`, `README.md`, `MANIFEST.json` | Nodi con Docker |
| JAR standalone | jar edge, `probe.yaml`, `.env`, `run.sh`, unità systemd `concern-probe-<id>.service` | Nodi senza Docker |
| Solo YAML | `probe.yaml` | Un altro Concern o un runtime già installato |

Regole comuni:

- **Nessun segreto nella definizione**: password del broker e token di ingest escono come
  `${env.BROKER_PASSWORD}` nel `probe.yaml` e hanno valore solo in `.env`. Il dialogo chiede se
  includere i valori o lasciarli vuoti.
- **Broker riscritto**: `local` diventa l'URL pubblico del broker, configurato nel modulo
  (`PROBES_PUBLIC_BROKER_URL`) e modificabile nel dialogo.
- **Cartella radice**: lo ZIP contiene `concern-probe-<id>-<timestamp>/`.
- **Manifest**: `MANIFEST.json` con versione della definizione, versione del jar edge, SHA-256 dei
  file e data di export.
- **Solo ADMIN**: `JwtFilter` lascia passare le GET a ogni ruolo, quindi `ProbesAPI` verifica il
  ruolo per l'export.
- **Verifiche prima del download**: sorgente supportata dall'edge, file locali richiesti sul nodo
  (es. il CSV di una probe `csv-file`), assenza di password nel `probe.yaml`.

L'edge attuale termina se la probe non ha una sorgente: le probe solo-ingest non sono esportabili
finché l'edge non riceve un ingest minimale basato su `com.sun.net.httpserver` (fase 4). Anche i
pacchetti con più probe sono in fase 4.

---

## 8. Requisito 4 — Management e monitoraggio grafico

**Gestione** (scrittura solo ADMIN, lettura per tutti i ruoli):

- avvio, arresto, riavvio e avvio automatico, anche su selezione multipla;
- modifica con le differenze YAML mostrate prima del salvataggio, clonazione, eliminazione,
  import di uno YAML;
- invio di un evento di test;
- buffer offline: eventi in coda, età del più vecchio, svuota verso il broker, scarta.

**Monitoraggio per probe**, oltre ai contatori sent, failed e buffered:

- throughput calcolato lato server, un campione ogni 5 s per l'ultima ora;
- ultimi 50 eventi prodotti e log della probe (errori, inizio e fine del buffering), in un buffer
  circolare per probe;
- contatori che sopravvivono ad arresto e riavvio;
- violazioni attribuite alla probe, lette dalla tabella `violation` dove
  `probeNameThatTriggersError` è il `senderId` della probe.

**Catena end-to-end**: prodotti → bufferizzati → arrivati al broker → violazioni. Gli arrivi li
conta `ProbeObserver`, sottoscrittore non durevole sullo stesso topic del CEP, leggendo solo gli
header JMS aggiunti dal publisher (`concernProbeId`, `concernProbeType`, `concernProbeNode`).

**Flotta remota**: lo stesso Observer vede le probe esportate, perché il jar edge aggiunge gli
stessi header. Ogni probe remota mostra nodo, tipo, ultimo evento e tasso; è "silente" quando il
silenzio supera tre volte l'intervallo medio osservato e "offline" dopo un timeout configurabile.
I messaggi senza header (probe Java legacy) vengono deserializzati e raggruppati per `senderID`
come "non gestite".

**Monitoraggio fermo**: quando il broker non risponde le probe locali bufferizzano e lo scrivono
nel proprio log: una riga all'inizio, con la causa, e una alla fine, con gli eventi accodati e
quelli svuotati. Se `ConcernApp.isRunning()` è falso la scheda mostra anche un banner.

---

## 9. API REST

Gestione sotto `/api/probes` (porta 8181, `JwtFilter`: ADMIN per POST, PUT, DELETE).
Ingest sulla porta 8282 con path e codici di risposta del runtime attuale.

| Metodo | Path | Ruolo | Funzione |
| --- | --- | --- | --- |
| GET | `/api/probes` | tutti | Elenco con stato e contatori |
| GET | `/api/probes/overview` | tutti | KPI aggregati e stato del monitoraggio |
| POST | `/api/probes` | ADMIN | Crea da JSON o YAML |
| GET | `/api/probes/{id}` | tutti | Definizione e stato |
| PUT | `/api/probes/{id}` | ADMIN | Sostituisce la definizione |
| DELETE | `/api/probes/{id}` | ADMIN | Elimina |
| POST | `/api/probes/{id}/start`, `/stop`, `/restart` | ADMIN | Ciclo di vita |
| POST | `/api/probes/preview` | ADMIN | Esegue la sorgente una volta e restituisce l'evento senza pubblicarlo |
| POST | `/api/probes/{id}/test-event` | ADMIN | Pubblica un evento di prova |
| GET | `/api/probes/{id}/events` | tutti | Ultimi eventi e log |
| GET | `/api/probes/{id}/timeseries?range=1h` | tutti | Throughput campionato lato server |
| GET | `/api/probes/{id}/buffer` | tutti | Eventi in coda ed età del più vecchio |
| POST | `/api/probes/{id}/buffer/flush` | ADMIN | Svuota il buffer verso il broker |
| DELETE | `/api/probes/{id}/buffer` | ADMIN | Scarta gli eventi in coda |
| GET | `/api/probes/{id}/rule-skeleton` | tutti | Scheletro `.drl`; il salvataggio usa `/api/rules/upload` |
| GET | `/api/probes/{id}/export?format=docker` (o `jar`, `yaml`) | ADMIN, verificato nella risorsa | Pacchetto di installazione |
| GET | `/api/probes/catalog` | tutti | Template con schema dei parametri |
| POST | `/api/probes/catalog/{templateId}/instantiate` | ADMIN | Crea una probe dai parametri |
| POST | `/api/probes/{id}/save-as-template` | ADMIN | Salva come template utente |
| GET | `/api/probes/sources` | tutti | Adapter disponibili e loro schema |
| GET | `/api/probes/fleet` | tutti | Probe remote viste dall'Observer |
| GET | `/api/probes/metrics` | tutti | Formato Prometheus |
| POST | `:8282/ingest/{path}` e `/ingest/{path}/batch` | token della probe | Ingest, invariato |

---

## 10. UI — sketch

La scheda **Probe** si inserisce tra Regole e Sistema e riprende lo schema a pillole della scheda
Regole. Componenti in `frontend/src/probes/`, chiamate via `axios` (header JWT già impostato da
`AuthContext`), prop `isAdmin` per nascondere le azioni di scrittura.

### Le mie probe (con dettaglio aperto)

```
[Overview] [Eventi] [Violazioni] [Regole] [Probe] [Sistema]
 (Le mie probe 3) (Catalogo) (+ Nuova probe) (Flotta remota)        (Importa YAML)
 ┌ Inviati 4 ┐ ┌ Falliti 0 ┐ ┌ In buffer 0 ┐ ┌ Probe attive 2/3 ┐
 Probe           Tipo                      Stato     Inviati Buffer Violazioni Azioni
 temp4           ConcernTemperatureProbe4  RUNNING   4       0      —          ■ ✎ ⬇ ⋯
 ┌─────────────────────────────────────────────────────────────────────────────────┐
 │ Throughput · ultima ora  ▁▂▂▃▃▅▅▆▆▇   │ Catena end-to-end                       │
 │ un campione ogni 5 s                   │ [prodotti 4]→[buffer 0]→[broker 4]→[viol —]│
 │                                        │ Eventi recenti | Log | YAML | Buffer    │
 └─────────────────────────────────────────────────────────────────────────────────┘
 temperature1    ConcernTemperatureProbe1  RUNNING   0       0      —          ■ ✎ ⬇ ⋯
 gnb-mac-replay  ConcernGnbMacProbe        CREATED   0       0      —          ▶ ✎ ⬇ ⋯
```

### Nuova probe — passo 3 (Evento)

```
 ✓ Template ── ✓ Sorgente ── ③ Evento ── ④ Destinazione
 (Template: Sensore sysfs) (tail-file · poll ogni 1000 ms)
 ┌ Payload di prova [Prova] ┐ ┌ ConcernBaseEvent ───────────┐ ┌ Regola di esempio ─────────────┐
 │ value  41250   [→ data]  │ │ name      TemperatureReading│ │ rule "temperatura-alta"        │
 │ ts     1714000000000     │ │ senderID  temp-sysfs        │ │ when $e : ConcernBaseEvent(    │
 │                          │ │ data      41250             │ │  ProbeUtils.probeType(property)│
 │ sorgente eseguita una    │ │ cepType   DROOLS            │ │  == "ConcernTemperatureProbe", │
 │ volta, nessun evento     │ │ topic     DROOLS-InstanceOne│ │  ProbeUtils.jsonDouble(property│
 │ pubblicato               │ │ property.probeType / payload│ │  ,"payload.value") > 40000)    │
 └──────────────────────────┘ └─────────────────────────────┘ │ then … end [Valida][Salva in Regole]
 Data field [payload.value]   senderID [id della probe ▾]   Motore CEP [Drools · InstanceOne ▾]
                                                                       [Indietro] [Avanti]
```

### Dialogo di export

```
 Esporta gnb-mac-replay                                                        ✕
 Formato: (●) Docker   ( ) JAR + systemd   ( ) Solo YAML
 Broker raggiungibile dal nodo [ssl://monitor.example.org:61617]  sostituisce local
 Credenziali: ( ) Includi i valori in .env   (●) Lascia vuoti password e token in .env
 Contenuto del pacchetto                     Verifiche prima del download
  concern-probe-gnb-mac-replay-<ts>/          ● Sorgente csv-file supportata dall'edge
    Dockerfile, docker-compose.yml, .env      ▲ /data/GNB_MacScheduler.csv deve esistere sul nodo
    config/probes/probe.yaml                  ● Nessuna password in probe.yaml
    concern-probe-edge.jar, MANIFEST.json     ● Header JMS per la vista Flotta
    README.md                                                      [Annulla] [Scarica ZIP]
```

### Altre viste

- **Catalogo**: card raggruppate per categoria con titolo, sorgente, badge "esportabile" e
  pulsante Usa, che apre il wizard al passo 2 con i parametri precompilati.
- **Flotta remota**: tabella delle probe viste dall'Observer con nodo, tipo, ultimo evento, tasso
  e stato (attiva, silente, offline), più le probe legacy raggruppate per `senderID`.

---

## 11. Debito tecnico del runtime da sanare nel porting

| Problema | Dove | Correzione |
| --- | --- | --- |
| Copia obsoleta e divergente di `runtime/src`; importa `com.sun.org.slf4j.internal.LoggerFactory` e non compila | `src/` alla radice del repo runtime | Ignorarla nel porting ed eliminarla dal repo runtime |
| Lo ZIP non ha cartella radice ma il README generato dice `cd concern-probe-<id>-*/` | `ProbeExportController.buildZip` | Cartella radice nell'export |
| Password del broker in chiaro in `probe.yaml` | `ProbeExportController` | Segreti solo in `.env` |
| `maxSizeMB` e `maxAgeHours` dichiarati ma mai applicati | `BufferConfig`, `SqliteBuffer` | Potatura periodica del buffer |
| `payloadMode` ignorato: la mappatura si applica sempre se `propertyPayload` non è vuoto | `IngestConfig`, `EventBuilder` | Rispettare `passthrough` e `template` |
| `BROKER_URL` applicato solo dall'edge, mentre `/health` lo mostra come se valesse anche nel runtime | `ProbesApplication.applyEnv`, `HealthController` | Sostituito dal broker `local` |
| Arresto e riavvio ricreano la probe e azzerano i contatori | `ProbeManager.start` | Contatori separati dall'istanza |
| Due implementazioni degli adapter: push (`SourceRunner`) nel runtime, pull (`next()`) nell'edge con `switch` cablato | `runtime/source`, `edge/source` | Modulo `concern-probe-sources` comune con SPI (fase 4) |

---

## 12. Piano di realizzazione

| Fase | Contenuto | Criterio di uscita |
| --- | --- | --- |
| 1. Porting backend | Runtime nel monitor, API `/api/probes`, ingest su porta 8282, debito tecnico sanato | `scripts/smoke-test.sh` del runtime, adattato al login JWT, passa contro il monitor |
| 2. Scheda Probe | Gestione delle probe, throughput lato server, catena end-to-end | Le probe locali si gestiscono interamente dalla UI |
| 3. Wizard ed export | Template e catalogo, anteprima evento e regola, export in tre formati | Una probe esportata gira su un nodo edge e i suoi eventi arrivano al CEP |
| 4. Flotta remota | Observer JMS, pacchetti multi-probe, ingest nell'edge, adapter comuni runtime/edge | Le probe edge compaiono nella vista Flotta |

Lo smoke test crea una probe, invia 3 eventi via ingest, verifica i contatori e la cancella.

---

## 13. Decisioni prese

Fuori perimetro: le probe con classi evento dedicate, a carico dell'utente perché richiedono
modifiche anche lato Concern.

| Tema | Scelta | Effetto sul progetto |
| --- | --- | --- |
| Ingest | Porta 8282 separata | `JwtFilter` intatto; `nginx.conf` inoltra `/ingest/` a `backend:8282`; la porta si apre solo con una probe locale con ingest avviata |
| `senderID` di default | `${probe.id}` | Violazioni attribuite alla singola probe; il nodo resta in `property.probeNode`, leggibile con `ProbeUtils.probeNode(property)` |
| Avvio del manager | Sempre, con il server REST, tramite `ContainerLifecycleListener` | Funziona anche senza probe locali: catalogo, wizard, export e Flotta restano disponibili. La scoperta del listener si verifica in fase 1 |
| Avvio delle probe | Solo con `autoStart: true` esplicito | Default `false`, al contrario del runtime attuale, dove `ProbeDefinition` ha `true` e la creazione via API avvia subito la probe. Una probe creata o importata resta ferma finché non la si avvia |
| Probe locali a monitoraggio fermo | Bufferizzare, con notifica nel log della probe | Il log registra inizio e fine del buffering con gli eventi accodati e svuotati |
| Broker locale | `tcp://localhost:61616` | Il valore `local` viene risolto a questo URL; nessun trasporto `vm://` |
| Definizioni delle probe | YAML su volume | Come i file `.drl`; versionabili con git |
| Java dell'edge | 21 o successiva | Il modulo nel monitor resta compilabile con Java 17; jar edge e immagine `eclipse-temurin:21-jre-alpine` restano su 21 |
