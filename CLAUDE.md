# CLAUDE.md — Concern Monitoring Infrastructure

Concern è un'infrastruttura di monitoring a eventi: CEP Drools/Esper, broker ActiveMQ embedded,
storage MySQL, API REST Jersey/Grizzly, dashboard React.

Il lavoro in corso è l'integrazione di **concern-probes-runtime** come modulo "Probe Manager".
La specifica completa e approvata è in `docs/probes-integration/PROPOSTA.md`: leggila prima di
iniziare qualsiasi fase. In caso di dubbio prevale la sezione 13 (Decisioni prese).

## Vincolo principale: il core non si modifica

Non modificare questi file e package:

- `src/main/java/it/cnr/isti/labsedc/concern/ConcernApp.java`
- `broker/`, `cep/`, `storage/`, `notification/`, `event/`, `register/`, `consumer/`,
  `eventListener/`, `mediator/`, `probe/`, `utils/` (incluso `utils/ProbeUtils.java`, già presente)
- `rest/Main.java`, `rest/api/*`, `rest/auth/*` (in particolare `JwtFilter.PUBLIC_PATHS`),
  `rest/monitoring/*`
- `init-db.sql`, `docker/init-db/*`, le regole in `src/main/resources/rules/`

Modifiche ammesse fuori dal codice nuovo: `pom.xml`, `frontend/src/App.jsx` (solo le 3 righe che
montano la scheda Probe), `docker-compose.yml`, `docker/nginx.conf`, `docker/Dockerfile.backend`
se serve per i volumi. Se un passo sembra richiedere una modifica al core, fermati e chiedi.

## Sorgenti da portare

Repository: https://github.com/acalabro/concern-probes-runtime. Clonalo accanto a questo
(`../concern-probes-runtime`) e usalo come riferimento in sola lettura.

- Codice canonico: `runtime/src/main/java/...` e `edge/`.
- La cartella `src/` alla radice di quel repository è una copia obsoleta che non compila: ignorala.
- Non copiare `cep/CepType.java` né `event/*`: usa le classi originali del monitor.
- Non copiare `monitor-addon/ProbeUtils.java`: è già in `utils/` ed è identico.

## Comandi

- Build backend: `mvn clean compile` (Java 21, come da `pom.xml` e `docker/Dockerfile.backend`).
  Profilo `-P concern-only` per compilare il solo Concern senza il Probe Manager.
- Avvio backend: `mvn exec:java -Dexec.mainClass=it.cnr.isti.labsedc.concern.rest.Main`
  (REST su 8181). Il monitoraggio e il broker su 61616 partono con `POST /api/start`.
- Login: `POST /api/auth/login` con `{"username": "...", "password": "..."}` restituisce il JWT.
- Frontend: `cd frontend && npm install && npm run dev` (porta 3000, proxy `/api` → 8181).
- Stack completo: `docker-compose build && docker-compose up -d`.
- Test: JUnit 4 è già nel `pom.xml`; usalo invece di aggiungere JUnit 5.
- Installazione: `./install.sh --mode concern|full|probes` (solo Concern, Concern + Probe Manager,
  solo Probe Manager). La build passa da Docker; il jar edge si compila dai sorgenti in
  `PROBES_RUNTIME_DIR` (default `../concern-probes-runtime`).

## Struttura del codice nuovo

```
src/main/java/it/cnr/isti/labsedc/concern/
├── probes/                    ← FUORI dal package scansionato da Jersey
│   ├── core/                  ProbeDefinition, ProbeManager, ProbeRuntime, EventBuilder, …
│   ├── (source/)              SPI e adapter: modulo concern-probe-sources del repo runtime (fase 4)
│   ├── buffer/                OfflineBuffer, SqliteBuffer, NoopBuffer
│   ├── persist/               ProbeConfigStore (YAML)
│   ├── jms/                   ActiveMqPublisher (+ header JMS)
│   ├── ingest/                IngestServer (Grizzly :8282) + IngestResource
│   ├── catalog/               TemplateRegistry            (fase 3)
│   ├── export/                ExportService               (fase 3)
│   ├── preview/               PreviewService, RuleSkeleton (fase 3)
│   ├── violations/            ViolationRepository (violazioni per probe, fase 2)
│   ├── standalone/            ProbeManagerMain: modalità "solo Probe Manager"
│   ├── observe/               ProbeObserver: Observer JMS per la vista Flotta (fase 4)
│   └── util/                  PlaceholderResolver
└── rest/probes/               ← DENTRO il package scansionato: solo queste due classi
    ├── ProbesAPI.java         @Path("api/probes")
    └── ProbesLifecycle.java   @Provider, implements ContainerLifecycleListener
src/main/resources/probes/catalog/*.yaml   template di serie (fase 3)
frontend/src/probes/                       ProbesManagement.jsx e sotto-viste (fase 2)
```

Tutto ciò che sta sotto `concern.rest` viene registrato da Jersey sulla porta 8181 dietro
`JwtFilter`. Per questo `IngestResource` deve stare in `probes/ingest/` ed essere registrata a mano
sulla seconda istanza Grizzly: `new ResourceConfig().register(IngestResource.class)`.

## Regole di implementazione

- **Java 21** ovunque (monitor, runtime, edge): decisione del 30/11/2026 che sostituisce Java 17.
- **Logging**: solo `org.slf4j` API (il binding è `slf4j-simple`, già presente). Niente Logback.
- **HTTP**: niente Javalin. API in JAX-RS come `MonitoringAPI`; JSON con Jackson.
- **Dipendenze `pom.xml`**: `jackson-databind` e `jackson-dataformat-yaml` in scope compile (oggi
  Jackson è solo runtime tramite `jjwt-jackson`), `sqlite-jdbc`. Allinea le versioni a quelle del
  runtime (Jackson 2.17.2, sqlite-jdbc 3.46.1.3) salvo conflitti.
- **Ciclo di vita**: `ProbesLifecycle.onStartup` crea e avvia il manager sempre, anche senza probe;
  `onShutdown` ferma probe, IngestServer, Observer e chiude il buffer. Se la scansione non scopre il
  listener, ripiega su un'inizializzazione lazy alla prima chiamata a `ProbesAPI` e segnalalo.
- **autoStart**: default `false` in `ProbeDefinition`. Una probe parte all'avvio solo con
  `autoStart: true` esplicito. Creare o importare una probe non la avvia.
- **deployment**: campo opzionale, `local` (default) o `edge`. Una probe `edge` non si avvia mai
  localmente; restano disponibili preview ed export.
- **IngestServer**: la porta 8282 si apre quando parte la prima probe locale con ingest e si chiude
  quando non ne resta nessuna. Path e codici di risposta come nel runtime (200, 202, 401, 404, 429, 503).
- **Broker**: il valore `local` in `broker.url` viene risolto in `tcp://localhost:61616`.
- **senderID**: nuovo `eventTemplate.senderId`, default `${probe.id}`. Nuovi placeholder
  `${probe.id}`, `${node}`, `${param.*}`.
- **Header JMS** su ogni messaggio pubblicato: `concernProbeId`, `concernProbeType`, `concernProbeNode`.
- **Buffering**: quando il broker non risponde la probe bufferizza e scrive nel proprio log
  (ring buffer per probe) una riga di inizio con la causa e una di fine con eventi accodati e svuotati.
- **Ruoli**: `JwtFilter` impone ADMIN su POST/PUT/DELETE. L'export (GET) va verificato nella
  risorsa leggendo `ContainerRequestContext.getProperty("role")`.
- **Percorsi**: definizioni in `PROBES_DIR` (default `config/probes`), buffer in `BUFFER_DB_PATH`
  (default `data/buffer.sqlite`), relativi alla working directory come il resto del monitor.
- **Fuori perimetro**: probe con classi evento dedicate (`ConcernICTGatewayEvent`,
  `ConcernDTForecast`, …). Tutti gli eventi generati sono `ConcernBaseEvent<String>`.
- Correggi durante il porting il debito tecnico elencato nella sezione 11 della proposta.

## Frontend

- Il frontend attivo è `frontend/src/`. I file `.jsx` in `src/` alla radice del repository non sono
  usati: non toccarli.
- Riusa lo stile di `App.css` e lo schema a pillole di `RulesManagement.jsx`.
- `axios` ha già l'header JWT impostato da `context/AuthContext.jsx`; passa `isAdmin` alla scheda
  per nascondere le azioni di scrittura.
- Grafici con `recharts`, icone con `lucide-react`, già nelle dipendenze.

## Deploy

- `docker-compose.yml`: esponi `8282:8282` sul servizio `backend`; aggiungi volumi per
  `/app/config/probes` e `/app/data`.
- `docker/nginx.conf`: location `/ingest/` → `http://backend:8282/ingest/`.

## Modo di lavorare

- Una fase alla volta, nell'ordine della sezione 12 della proposta. Commit piccoli, uno per passo.
- A fine fase verifica il criterio di uscita e fermati con un riepilogo prima della fase successiva.
- Fase 1: il criterio è `scripts/smoke-test.sh` del repo runtime, adattato per ottenere prima il JWT
  da `/api/auth/login` e per usare `/api/probes` su 8181 e `/ingest` su 8282.
- Fase 3, jar edge: l'artefatto `concern-probe-edge` non è pubblicato su un repository Maven. Prima
  di scegliere come includerlo (`maven-dependency-plugin` dopo `mvn install` locale, oppure jar
  versionato in `src/main/resources/probes/edge/`), chiedi.
- Le modifiche al repo runtime (header JMS nell'edge, ingest nell'edge, adapter comuni,
  Java 21+) sono in fase 4 e vanno fatte in quel repository, non qui.
