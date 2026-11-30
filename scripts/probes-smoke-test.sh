#!/usr/bin/env bash
# Smoke test del Probe Manager integrato nel monitor (fase 1).
# Adattato da scripts/smoke-test.sh di concern-probes-runtime:
#   - il JWT si ottiene da POST /api/auth/login (non c'è più ADMIN_TOKEN);
#   - la gestione è su /api/probes (porta 8181), l'ingest su /ingest (porta 8282);
#   - creare una probe non la avvia: va avviata con POST /api/probes/{id}/start.
#
# Uso: probes-smoke-test.sh [API_BASE] [INGEST_BASE] [ADMIN_USER] [ADMIN_PASSWORD]
#   default: http://localhost:8181  http://localhost:8282  admin  admin123
# Variabili opzionali: VIEWER_USER / VIEWER_PASSWORD (default user / user123) per il controllo dei ruoli.
set -euo pipefail
API="${1:-http://localhost:8181}"
ING="${2:-http://localhost:8282}"
ADMIN_USER="${3:-admin}"
ADMIN_PASS="${4:-admin123}"
VIEWER_USER="${VIEWER_USER:-user}"
VIEWER_PASS="${VIEWER_PASSWORD:-user123}"
ID="smoke-$(date +%s)"
TYPE="ConcernSmokeProbe$(date +%s)"
ITOK="ingest-$(openssl rand -hex 4 2>/dev/null || echo dead)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

green(){ printf '\033[32m✓  %s\033[0m\n' "$*"; }
red(){   printf '\033[31m✗  %s\033[0m\n' "$*"; exit 1; }
info(){  printf '\033[36m→  %s\033[0m\n' "$*"; }
JSON=(-H "Content-Type: application/json")

login() {  # login USER PASSWORD → stampa il token
  curl -fsS "${JSON[@]}" -X POST "$API/api/auth/login" \
       --data "{\"username\":\"$1\",\"password\":\"$2\"}" \
    | grep -o '"token" *: *"[^"]*"' | sed 's/.*"\([^"]*\)"$/\1/'
}
code() { curl -s -o "$TMP/body" -w '%{http_code}' "$@"; }

info "[1/9] health"
curl -fsS "$API/api/health" > /dev/null || red "/api/health not reachable"
green "monitor alive"

info "[2/9] login"
TOK="$(login "$ADMIN_USER" "$ADMIN_PASS")" || true
[ -n "$TOK" ] || red "login as $ADMIN_USER failed"
ADMIN=(-H "Authorization: Bearer $TOK")
green "JWT obtained for $ADMIN_USER"

info "[3/9] list probes"
[ "$(code "$API/api/probes")" = 401 ] || red "/api/probes without JWT should be 401"
curl -fsS "${ADMIN[@]}" "$API/api/probes" > /dev/null || red "/api/probes failed"
curl -fsS "${ADMIN[@]}" "$API/api/probes/overview" > /dev/null || red "/api/probes/overview failed"
green "probes list OK (401 without JWT)"

info "[4/9] create probe $ID"
curl -fsS "${ADMIN[@]}" "${JSON[@]}" -X POST "$API/api/probes" --data-binary @- <<EOF > "$TMP/cr.json" || red "create failed"
{"id":"$ID","name":"$TYPE","probeType":"$TYPE",
 "broker":{"url":"local","topic":"DROOLS-InstanceOne"},
 "ingest":{"enabled":true,"path":"$TYPE","authToken":"$ITOK","payloadMode":"passthrough"},
 "eventTemplate":{"name":"SmokeEvent","cepType":"DROOLS","dataField":"\${payload.value}"},
 "buffer":{"enabled":true},"autoStart":false}
EOF
grep -q '"state":"CREATED"' "$TMP/cr.json" || red "new probe should be CREATED (not started): $(cat "$TMP/cr.json")"
green "probe created, not started"

info "[5/9] start probe (opens ingest port)"
curl -fsS "${ADMIN[@]}" -X POST "$API/api/probes/$ID/start" > "$TMP/st.json" || red "start failed"
grep -q '"state":"RUNNING"' "$TMP/st.json" || red "probe not RUNNING: $(cat "$TMP/st.json")"
green "probe RUNNING"

info "[6/9] push 3 events to $ING/ingest/$TYPE"
[ "$(code "${JSON[@]}" -X POST "$ING/ingest/$TYPE" --data '{"value":0}')" = 401 ] || red "ingest without token should be 401"
for i in 1 2 3; do
  c="$(code -H "Authorization: Bearer $ITOK" "${JSON[@]}" -X POST "$ING/ingest/$TYPE" --data "{\"value\":$i.0}")"
  case "$c" in 200|202) ;; *) red "ingest failed on event $i: HTTP $c $(cat "$TMP/body")";; esac
done
green "3 events pushed (401 without token)"

sleep 1

info "[7/9] check counters"
STATUS=$(curl -fsS "${ADMIN[@]}" "$API/api/probes/$ID")
SENT=$(echo "$STATUS" | grep -o '"sentCount":[0-9]*' | head -1 | cut -d: -f2 || echo 0)
BUF=$(echo  "$STATUS" | grep -o '"bufferedCount":[0-9]*' | head -1 | cut -d: -f2 || echo 0)
TOTAL=$(( ${SENT:-0} + ${BUF:-0} ))
[ "$TOTAL" -ge 3 ] || red "expected sent+buffered>=3, got $TOTAL (sent=$SENT buf=$BUF)"
green "counters OK (sent=$SENT buffered=$BUF)"

info "[8/9] roles: $VIEWER_USER can read but not write"
VTOK="$(login "$VIEWER_USER" "$VIEWER_PASS")" || true
if [ -n "$VTOK" ]; then
  [ "$(code -H "Authorization: Bearer $VTOK" "$API/api/probes/$ID")" = 200 ] || red "viewer GET should be 200"
  [ "$(code -H "Authorization: Bearer $VTOK" -X POST "$API/api/probes/$ID/stop")" = 403 ] || red "viewer POST should be 403"
  green "viewer: GET 200, POST 403"
else
  info "login as $VIEWER_USER failed: role check skipped"
fi

info "[9/9] cleanup"
curl -fsS "${ADMIN[@]}" -X DELETE "$API/api/probes/$ID" > /dev/null || red "delete failed"
[ "$(code "${ADMIN[@]}" "$API/api/probes/$ID")" = 404 ] || red "probe still present after delete"
OPEN=$(curl -fsS "${ADMIN[@]}" "$API/api/probes/overview" | grep -o '"open":[a-z]*' | cut -d: -f2)
if [ "$OPEN" = "false" ]; then green "probe deleted, ingest port closed"
else green "probe deleted (ingest port still open: other probes with ingest are running)"; fi

printf '\n\033[32m══ SMOKE TEST PASSED ══\033[0m\n\n'
