// Definizioni di partenza per "New probe". Il catalogo versionato con form guidato arriva in fase 3.
// Il broker "local" è quello embedded del monitor (tcp://localhost:61616).

export const STARTERS = [
  {
    key: 'ingest',
    title: 'HTTP ingest',
    hint: 'External senders POST JSON to :8282/ingest/<path>',
    yaml: `id: my-gateway
name: My HTTP gateway
probeType: ConcernGatewayProbe
description: Events pushed over HTTP
deployment: local
broker:
  url: local
  topic: DROOLS-InstanceOne
ingest:
  enabled: true
  path: my-gateway
  authToken: change-me
  rateLimitPerSecond: 0
  payloadMode: passthrough
eventTemplate:
  name: GatewayReading
  cepType: DROOLS
  senderId: \${probe.id}
  dataField: \${payload.value}
buffer:
  enabled: true
  maxSizeMB: 50
  maxAgeHours: 24
autoStart: false
`,
  },
  {
    key: 'synthetic',
    title: 'Synthetic generator',
    hint: 'Random values at a fixed rate, for tests',
    yaml: `id: synthetic-1
name: Synthetic generator
probeType: ConcernSyntheticProbe
deployment: local
broker:
  url: local
  topic: DROOLS-InstanceOne
source:
  type: synthetic
  config:
    intervalMs: 1000
    valueMin: 0
    valueMax: 100
eventTemplate:
  name: SyntheticReading
  cepType: DROOLS
  senderId: \${probe.id}
  dataField: \${payload.value}
buffer:
  enabled: true
autoStart: false
`,
  },
  {
    key: 'sysfs',
    title: 'sysfs sensor',
    hint: 'Re-reads a one-line file, e.g. a thermal zone',
    yaml: `id: temp-sysfs
name: CPU temperature
probeType: ConcernTemperatureProbe
deployment: local
broker:
  url: local
  topic: DROOLS-InstanceOne
source:
  type: tail-file
  config:
    path: /sys/class/thermal/thermal_zone0/temp
    mode: poll
    pollIntervalMs: 1000
eventTemplate:
  name: TemperatureReading
  cepType: DROOLS
  senderId: \${probe.id}
  dataField: \${payload.value}
buffer:
  enabled: true
autoStart: false
`,
  },
  {
    key: 'csv',
    title: 'CSV replay',
    hint: 'One event per row of a CSV file on the monitor host',
    yaml: `id: csv-replay
name: CSV replay
probeType: ConcernCsvProbe
deployment: local
broker:
  url: local
  topic: DROOLS-InstanceOne
source:
  type: csv-file
  config:
    path: /data/readings.csv
    hasHeader: true
    delimiter: ","
    loop: false
    perRowDelayMs: 500
eventTemplate:
  name: CsvReading
  cepType: DROOLS
  senderId: \${probe.id}
buffer:
  enabled: true
autoStart: false
`,
  },
  {
    key: 'http-poll',
    title: 'HTTP / JSON poll',
    hint: 'Polls a URL and extracts a JSON field',
    yaml: `id: http-poll-1
name: HTTP poll
probeType: ConcernHttpPollProbe
deployment: local
broker:
  url: local
  topic: DROOLS-InstanceOne
source:
  type: http-poll
  config:
    url: http://localhost:8080/status
    intervalMs: 5000
    responseFormat: json
    jsonPath: data.value
eventTemplate:
  name: PolledValue
  cepType: DROOLS
  senderId: \${probe.id}
  dataField: \${payload.value}
buffer:
  enabled: true
autoStart: false
`,
  },
];

/**
 * Prepara il YAML di un clone: nuovo id, path di ingest uguale all'id rinominato,
 * avvio automatico disattivato (il clone parte solo se lo si chiede).
 */
export function renameInYaml(text, oldId, newId) {
  const q = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  return text
    .replace(new RegExp(`^id:\\s*"?${q(oldId)}"?\\s*$`, 'm'), `id: "${newId}"`)
    .replace(new RegExp(`^(\\s+path:\\s*)"?${q(oldId)}"?\\s*$`, 'm'), `$1"${newId}"`)
    .replace(/^autoStart:\s*true\s*$/m, 'autoStart: false');
}
