#!/usr/bin/env bash
# Installazione di Concern Monitoring Infrastructure.
#
# Modalità:
#   concern  solo Concern (CEP, broker, storage, dashboard) senza Probe Manager
#   full     Concern + Probe Manager (default)
#   probes   solo Probe Manager: gestisce ed esporta probe che pubblicano su un Concern remoto
#
# Uso:
#   ./install.sh                         chiede la modalità
#   ./install.sh --mode full [opzioni]
#
# Opzioni:
#   --mode concern|full|probes
#   --runtime-dir DIR      sorgenti di concern-probes-runtime per il jar edge
#                          (default ../concern-probes-runtime; servono per full e probes)
#   --public-broker URL    broker scritto negli export al posto di "local"
#                          (es. ssl://monitor.example.org:61617; default tcp://<hostname>:61616)
#   --remote-broker URL    solo per probes: broker del Concern remoto su cui pubblicano le probe locali
#   --local                compila senza Docker (servono JDK 21, Maven e Node.js) e non avvia nulla
#   --no-start             con Docker: costruisce le immagini senza avviarle
#   -y, --yes              non chiede conferma
#
# Le scelte vengono salvate in .env, letto da docker-compose.
set -euo pipefail
cd "$(dirname "$0")"

MODE="" MODE_ARG=0 RUNTIME_DIR="" PUBLIC_BROKER="" REMOTE_BROKER="" LOCAL=0 START=1 YES=0

die()  { printf '\033[31m✗  %s\033[0m\n' "$*" >&2; exit 1; }
info() { printf '\033[36m→  %s\033[0m\n' "$*"; }
ok()   { printf '\033[32m✓  %s\033[0m\n' "$*"; }

while [ $# -gt 0 ]; do
  case "$1" in
    --mode)          MODE="${2:-}"; MODE_ARG=1; shift 2 ;;
    --runtime-dir)   RUNTIME_DIR="${2:-}"; shift 2 ;;
    --public-broker) PUBLIC_BROKER="${2:-}"; shift 2 ;;
    --remote-broker) REMOTE_BROKER="${2:-}"; shift 2 ;;
    --local)         LOCAL=1; shift ;;
    --no-start)      START=0; shift ;;
    -y|--yes)        YES=1; shift ;;
    -h|--help)       sed -n '2,26p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *)               die "unknown option: $1 (see --help)" ;;
  esac
done

# Valori già salvati in .env, usati come default
env_get() { [ -f .env ] && sed -n "s/^$1=//p" .env | tail -1 || true; }
[ -n "$MODE" ]          || MODE="$(env_get CONCERN_MODE)"
[ -n "$RUNTIME_DIR" ]   || RUNTIME_DIR="$(env_get PROBES_RUNTIME_DIR)"
[ -n "$PUBLIC_BROKER" ] || PUBLIC_BROKER="$(env_get PROBES_PUBLIC_BROKER_URL)"
[ -n "$REMOTE_BROKER" ] || REMOTE_BROKER="$(env_get PROBES_LOCAL_BROKER_URL)"

# Menu interattivo se la modalità non è passata come argomento
if [ "$MODE_ARG" = 0 ] && [ "$YES" = 0 ] && [ -t 0 ]; then
  echo "Cosa vuoi installare?"
  echo "  1) Solo Concern"
  echo "  2) Concern + Probe Manager"
  echo "  3) Solo Probe Manager"
  default=2
  case "$MODE" in concern) default=1 ;; probes) default=3 ;; esac
  read -r -p "Scelta [$default]: " choice
  case "${choice:-$default}" in
    1) MODE=concern ;; 2) MODE=full ;; 3) MODE=probes ;;
    *) die "invalid choice" ;;
  esac
fi
MODE="${MODE:-full}"
case "$MODE" in concern|full|probes) ;; *) die "invalid mode '$MODE': use concern, full or probes" ;; esac

if [ "$MODE" != concern ]; then
  RUNTIME_DIR="${RUNTIME_DIR:-../concern-probes-runtime}"
  [ "$RUNTIME_DIR" = "./docker" ] && RUNTIME_DIR="../concern-probes-runtime"
  [ -f "$RUNTIME_DIR/edge/pom.xml" ] && [ -f "$RUNTIME_DIR/sources/pom.xml" ] \
    || die "concern-probes-runtime 0.3 sources (sources/ and edge/) not found in $RUNTIME_DIR (clone https://github.com/acalabro/concern-probes-runtime there, or pass --runtime-dir)"
else
  # Il contesto di build aggiuntivo deve esistere anche se non viene usato.
  RUNTIME_DIR="./docker"
fi
if [ "$MODE" = probes ] && [ -z "$REMOTE_BROKER" ]; then
  if [ -t 0 ] && [ "$YES" = 0 ]; then
    read -r -p "Broker del Concern remoto (es. tcp://concern.example.org:61616): " REMOTE_BROKER
  fi
  [ -n "$REMOTE_BROKER" ] || die "--remote-broker is required with --mode probes"
fi
[ "$MODE" = probes ] || REMOTE_BROKER=""

label() { case "$1" in concern) echo "solo Concern" ;; full) echo "Concern + Probe Manager" ;; probes) echo "solo Probe Manager" ;; esac; }
info "Modalità: $(label "$MODE")"
[ "$MODE" != concern ] && info "Sorgenti edge: $RUNTIME_DIR"
[ -n "$PUBLIC_BROKER" ] && info "Broker negli export: $PUBLIC_BROKER"
[ -n "$REMOTE_BROKER" ] && info "Broker remoto: $REMOTE_BROKER"

# ── .env ─────────────────────────────────────────────────────────────────────
env_set() {
  local key="$1" val="$2"
  touch .env
  if grep -q "^$key=" .env; then
    local tmp; tmp="$(mktemp)"
    awk -v k="$key" -v v="$val" 'BEGIN{FS=OFS="="} $1==k {print k "=" v; next} {print}' .env > "$tmp" && mv "$tmp" .env
  else
    printf '%s=%s\n' "$key" "$val" >> .env
  fi
}
env_set CONCERN_MODE "$MODE"
env_set PROBES_RUNTIME_DIR "$RUNTIME_DIR"
env_set PROBES_PUBLIC_BROKER_URL "$PUBLIC_BROKER"
env_set PROBES_LOCAL_BROKER_URL "$REMOTE_BROKER"
ok "settings saved in .env"

# ── build locale (senza Docker) ──────────────────────────────────────────────
if [ "$LOCAL" = 1 ]; then
  command -v mvn >/dev/null || die "Maven not found"
  jv="$(java -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1)"
  [ "${jv:-0}" -ge 21 ] || die "Java 21 or later is required (found ${jv:-none})"

  if [ "$MODE" != concern ]; then
    info "building shared source adapters and edge runtime from $RUNTIME_DIR"
    # concern-probe-sources va nel repository Maven locale: il backend ne dipende.
    (cd "$RUNTIME_DIR" && mvn -q -B -DskipTests -pl sources,edge -am install)
    mkdir -p lib/edge
    cp "$RUNTIME_DIR/edge/target/concern-probe-edge.jar" lib/edge/
    ok "lib/edge/concern-probe-edge.jar"
  fi

  info "building backend"
  if [ "$MODE" = concern ]; then mvn -q clean compile -P concern-only; else mvn -q clean compile; fi
  ok "backend compiled"

  if command -v node >/dev/null; then
    info "building dashboard"
    (cd frontend && npm ci --silent && VITE_CONCERN_MODE="$MODE" node node_modules/vite/bin/vite.js build --outDir dist --emptyOutDir >/dev/null)
    ok "dashboard in frontend/dist"
  else
    info "Node.js not found: dashboard not built"
  fi

  main=it.cnr.isti.labsedc.concern.rest.Main
  [ "$MODE" = probes ] && main=it.cnr.isti.labsedc.concern.probes.standalone.ProbeManagerMain
  echo
  echo "Avvio del backend:"
  echo "  set -a; . ./.env; set +a; CONCERN_MODE=$MODE mvn exec:java -Dexec.mainClass=$main"
  exit 0
fi

# ── Docker ───────────────────────────────────────────────────────────────────
docker compose version >/dev/null 2>&1 || die "docker compose not available (use --local to build without Docker)"
docker info >/dev/null 2>&1 || die "Docker daemon not reachable"

info "building images"
docker compose build
ok "images built"

if [ "$START" = 1 ]; then
  docker compose up -d
  ok "stack started: dashboard on http://localhost/ (admin/admin123 on first start)"
  [ "$MODE" != concern ] && echo "   ingest HTTP delle probe su :8282 (si apre con la prima probe con ingest avviata)"
fi
