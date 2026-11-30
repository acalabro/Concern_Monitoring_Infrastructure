# **CONCERN** - COmplex eveNt proCEssing monitoR iNfrastructure

## 🚀 Quick Start

### Prerequisites
- Docker
- Docker Compose
- For the Probe Manager: the sources of [concern-probes-runtime](https://github.com/acalabro/concern-probes-runtime) next to this repository

### Install

```bash
# Clone repositories
git clone https://github.com/acalabro/Concern_Monitoring_Infrastructure.git
git clone https://github.com/acalabro/concern-probes-runtime.git
cd Concern_Monitoring_Infrastructure

# Choose what to install and start it
./install.sh
```

`install.sh` asks what to install and saves the choice in `.env` (read by `docker-compose`):

| Mode | What you get |
|------|--------------|
| `concern` | Concern only: CEP, broker, storage and dashboard, without the Probe Manager |
| `full` (default) | Concern + Probe Manager |
| `probes` | Probe Manager only: manages and exports probes that publish to a remote Concern |

```bash
./install.sh --mode full                                   # non-interactive
./install.sh --mode probes --remote-broker tcp://concern.example.org:61616
./install.sh --mode full --runtime-dir ../concern-probes-runtime --public-broker ssl://monitor.example.org:61617
./install.sh --local --mode full                           # build without Docker (JDK 21, Maven, Node.js)
```

The plain `docker-compose build && docker-compose up -d` still works and installs Concern + Probe Manager.

### Access

- **Dashboard**: http://localhost
- **API**: http://localhost:8181/api/health
- **Probe ingest**: http://localhost:8282/ingest/{path} (also proxied as http://localhost/ingest/)
- **MySQL**: localhost:3306 (user: `concern`, password: `un53cur3!!`)
- **Default users**: `admin` / `admin123` (ADMIN), `user` / `user123` (read only)

### Stop

```bash
docker-compose down
```

---

## 📋 Manual Setup (Development)

### Backend

Java 21 and Maven are required. The Probe Manager depends on the shared source adapters of
concern-probes-runtime, installed once in the local Maven repository:

```bash
(cd ../concern-probes-runtime && mvn -DskipTests -pl sources,edge -am install)

cd Concern_Monitoring_Infrastructure
mvn clean compile                       # Concern + Probe Manager
mvn clean compile -P concern-only       # Concern only
mvn exec:java -Dexec.mainClass="it.cnr.isti.labsedc.concern.rest.Main"
# Probe Manager only:
mvn exec:java -Dexec.mainClass="it.cnr.isti.labsedc.concern.probes.standalone.ProbeManagerMain"
```

Monitoring and the embedded broker (port 61616) start with `POST /api/start` or with **Start** in the dashboard.

### Frontend

```bash
cd frontend
npm install
npm run dev                                   # http://localhost:3000, proxy /api → 8181
VITE_CONCERN_MODE=probes npm run dev          # dashboard of the "Probe Manager only" mode
```

### Database

```bash
mysql -u concern -pun53cur3!! -e "CREATE DATABASE eventdb;"
mysql -u concern -pun53cur3!! eventdb < docker/init-db/init-eventdb.sh
```

---

## 🛠️ Configuration

### Environment Variables

| Variable | Default | Description |
|----------|---------|-------------|
| `MYSQL_HOST` | `localhost` | MySQL hostname |
| `MYSQL_PORT` | `3306` | MySQL port |
| `MYSQL_USER` | `concern` | MySQL username |
| `MYSQL_PASSWORD` | `un53cur3!!` | MySQL password |
| `MYSQL_DATABASE` | `eventdb` | Database name |

### Probe Manager

| Variable | Default | Description |
|----------|---------|-------------|
| `CONCERN_MODE` | `full` | `full` or `probes` (set by `install.sh`) |
| `PROBES_DIR` | `config/probes` | Probe definitions (one YAML file per probe) |
| `PROBES_TEMPLATES_DIR` | `config/probes/templates` | User templates |
| `BUFFER_DB_PATH` | `data/buffer.sqlite` | Offline buffer |
| `PROBE_NODE_ID` | hostname | Node name in `property.probeNode` |
| `PROBES_INGEST_PORT` | `8282` | HTTP ingest port (opened only while a probe with ingest runs) |
| `PROBES_LOCAL_BROKER_URL` | `tcp://localhost:61616` | Broker used for `url: local`; in `probes` mode, the remote Concern |
| `PROBES_PUBLIC_BROKER_URL` | `tcp://<hostname>:61616` | Broker written in exported packages instead of `local` |
| `PROBES_RETRY_INTERVAL_SECONDS` | `15` | Offline buffer flush interval |
| `PROBES_OBSERVER_TOPICS` | `DROOLS-InstanceOne,ESPER-InstanceTwo` | Topics watched for the Fleet view |
| `PROBES_FLEET_OFFLINE_SECONDS` | `300` | Silence after which a remote probe is offline |
| `EDGE_JAR_PATH` | `lib/edge/concern-probe-edge.jar` | Edge runtime included in exports |

---

## 📊 Features

- Real-time event monitoring
- Complex Event Processing (Drools CEP)
- Event statistics and violations tracking
- Interactive dashboard
- RESTful API
- Rule management (upload, validate, load)
- **Probe Manager** (Probes tab):
  - declarative probes (YAML) that publish `ConcernBaseEvent` to the embedded broker, with offline SQLite buffer
  - sources: synthetic, CSV replay, log tail, sysfs sensors, HTTP/JSON poll, host metrics, TCP checks, MQTT bridge; HTTP ingest on port 8282
  - catalog of templates and 4-step wizard with event preview and an example Drools rule
  - start/stop, auto-start, bulk actions, YAML edit with diff, clone, import
  - throughput, end-to-end chain (produced → buffer → broker → violations), recent events, probe log
  - violations attributed to each probe (`senderID` = probe id)
  - export for edge nodes: Docker, JAR + systemd or YAML, one or more probes per package, secrets only in `.env`
  - Fleet view: probes running on edge nodes, active / silent / offline

---

## 🔌 Probe Manager

Probes are managed from the **Probes** tab or the REST API (port 8181, JWT; write operations require ADMIN).
External senders push data to `POST :8282/ingest/{path}` with the probe token.

```bash
TOKEN=$(curl -s -H 'Content-Type: application/json' -X POST localhost:8181/api/auth/login \
        -d '{"username":"admin","password":"admin123"}' | jq -r .token)

# Create a probe from the catalog and start it
curl -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
     -X POST localhost:8181/api/probes/catalog/sysfs-temperature/instantiate \
     -d '{"id":"room-temp","params":{"intervalMs":2000},"start":true}'

# Export two probes for an edge node (ZIP with edge runtime, YAML files, .env, systemd unit)
curl -H "Authorization: Bearer $TOKEN" -o probes.zip \
     "localhost:8181/api/probes/export?ids=room-temp,lab-gateway&format=jar&brokerUrl=tcp://monitor.example.org:61616"
```

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/api/probes`, `/api/probes/overview` | Probes with status and counters, KPIs |
| `POST` / `PUT` / `DELETE` | `/api/probes[/{id}]` | Create (JSON or YAML), replace, delete |
| `POST` | `/api/probes/{id}/start`, `/stop`, `/restart`, `/test-event` | Lifecycle, test event |
| `GET` | `/api/probes/{id}/events`, `/timeseries`, `/violations`, `/buffer` | Monitoring of one probe |
| `GET` / `POST` | `/api/probes/catalog`, `/catalog/{id}/instantiate` | Templates |
| `POST` | `/api/probes/preview` | Run the source once and return the event, without publishing |
| `GET` | `/api/probes/{id}/rule-skeleton` | Example `.drl`, saved with `/api/rules/upload` |
| `GET` | `/api/probes/{id}/export`, `/api/probes/export?ids=…` | Export packages (ADMIN) |
| `GET` | `/api/probes/fleet` | Probes seen on the broker, local and remote |
| `GET` | `/api/probes/metrics` | Prometheus format |
| `POST` | `:8282/ingest/{path}`, `/ingest/{path}/batch` | Ingest (probe token) |

Phase 1 smoke test: `./scripts/probes-smoke-test.sh`. The design is described in
[docs/probes-integration/PROPOSTA.md](docs/probes-integration/PROPOSTA.md).

---

## 🐛 Troubleshooting

```bash
# View logs
docker-compose logs -f backend

# Restart services
docker-compose restart

# Reset database (⚠️ deletes data!)
docker-compose down -v
docker-compose up -d
```

---

![Dashboard](https://github.com/acalabro/Concern_Monitoring_Infrastructure/blob/master/src/main/resources/img/1.jpg?raw=true)
![Statistics](https://github.com/acalabro/Concern_Monitoring_Infrastructure/blob/master/src/main/resources/img/2.jpg?raw=true)
![Rules Management](https://github.com/acalabro/Concern_Monitoring_Infrastructure/blob/master/src/main/resources/img/3.jpg?raw=true)
<!-- TODO image: Probes tab, list with the detail of a probe open (throughput, end-to-end chain, violations) -->
![Probes](https://github.com/acalabro/Concern_Monitoring_Infrastructure/blob/master/src/main/resources/img/4.jpg?raw=true)
<!-- TODO image: Probes tab, template catalog -->
![Probe Catalog](https://github.com/acalabro/Concern_Monitoring_Infrastructure/blob/master/src/main/resources/img/5.jpg?raw=true)
<!-- TODO image: New probe wizard, step 3 (event preview and example rule) -->
![New Probe Wizard](https://github.com/acalabro/Concern_Monitoring_Infrastructure/blob/master/src/main/resources/img/6.jpg?raw=true)
<!-- TODO image: export dialog for several probes -->
![Probe Export](https://github.com/acalabro/Concern_Monitoring_Infrastructure/blob/master/src/main/resources/img/7.jpg?raw=true)
<!-- TODO image: Fleet view with probes on edge nodes -->
![Overview](https://github.com/acalabro/Concern_Monitoring_Infrastructure/blob/master/src/main/resources/img/overview.jpg?raw=true)

![Rules Editor](https://github.com/acalabro/Concern_Monitoring_Infrastructure/blob/master/src/main/resources/img/ruleseditor.jpg?raw=true)

![Violation Monitor](https://github.com/acalabro/Concern_Monitoring_Infrastructure/blob/master/src/main/resources/img/violationsmonitor.jpg?raw=true)


## 📝 License

GPL 3.0

## 👥 Contributors

- Antonello Calabrò - [Google Scholar](https://scholar.google.com/citations?user=jfxosJMAAAAJ&hl=it)
