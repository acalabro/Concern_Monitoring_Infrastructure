import axios from 'axios';

// Chiamate a /api/probes. L'header JWT è già impostato da AuthContext.
const BASE = '/api/probes';
const enc = encodeURIComponent;
const asText = { responseType: 'text', transformResponse: (r) => r };
const yamlHeaders = { headers: { 'Content-Type': 'application/yaml' } };

export const probesApi = {
  list:        () => axios.get(BASE).then((r) => r.data),
  overview:    () => axios.get(`${BASE}/overview`).then((r) => r.data),
  get:         (id) => axios.get(`${BASE}/${enc(id)}`).then((r) => r.data),
  yaml:        (id) => axios.get(`${BASE}/${enc(id)}/yaml`, asText).then((r) => r.data),
  createYaml:  (text) => axios.post(BASE, text, yamlHeaders).then((r) => r.data),
  updateYaml:  (id, text) => axios.put(`${BASE}/${enc(id)}`, text, yamlHeaders).then((r) => r.data),
  update:      (id, def) => axios.put(`${BASE}/${enc(id)}`, def).then((r) => r.data),
  remove:      (id) => axios.delete(`${BASE}/${enc(id)}`),
  start:       (id) => axios.post(`${BASE}/${enc(id)}/start`).then((r) => r.data),
  stop:        (id) => axios.post(`${BASE}/${enc(id)}/stop`).then((r) => r.data),
  restart:     (id) => axios.post(`${BASE}/${enc(id)}/restart`).then((r) => r.data),
  testEvent:   (id, payload) => axios.post(`${BASE}/${enc(id)}/test-event`, payload ?? {},
                                  { validateStatus: (s) => s < 500 || s === 503 }).then((r) => r.data),
  events:      (id) => axios.get(`${BASE}/${enc(id)}/events`).then((r) => r.data),
  timeseries:  (id, range) => axios.get(`${BASE}/${enc(id)}/timeseries`, { params: { range } }).then((r) => r.data),
  violations:  (id) => axios.get(`${BASE}/${enc(id)}/violations`, { params: { limit: 50 } }).then((r) => r.data),
  buffer:      (id) => axios.get(`${BASE}/${enc(id)}/buffer`).then((r) => r.data),
  flush:       (id) => axios.post(`${BASE}/${enc(id)}/buffer/flush`).then((r) => r.data),
  discard:     (id) => axios.delete(`${BASE}/${enc(id)}/buffer`).then((r) => r.data),

  // Fase 3: catalogo, wizard, export
  sources:        () => axios.get(`${BASE}/sources`).then((r) => r.data),
  catalog:        () => axios.get(`${BASE}/catalog`).then((r) => r.data),
  instantiate:    (tid, body) => axios.post(`${BASE}/catalog/${enc(tid)}/instantiate`, body).then((r) => r.data),
  deleteTemplate: (tid) => axios.delete(`${BASE}/catalog/${enc(tid)}`),
  saveAsTemplate: (id, body) => axios.post(`${BASE}/${enc(id)}/save-as-template`, body).then((r) => r.data),
  create:         (def) => axios.post(BASE, def).then((r) => r.data),
  preview:        (body) => axios.post(`${BASE}/preview`, body).then((r) => r.data),
  exportChecks:   (id, params) => axios.get(`${BASE}/${enc(id)}/export/checks`, { params }).then((r) => r.data),
  exportDownload: (id, params) => axios.get(`${BASE}/${enc(id)}/export`, { params, responseType: 'blob' }),

  // Fase 4: flotta ed export di più probe
  fleet:              () => axios.get(`${BASE}/fleet`).then((r) => r.data),
  forgetFleet:        (id) => axios.delete(`${BASE}/fleet/${enc(id)}`),
  exportChecksMany:   (ids, params) => axios.get(`${BASE}/export/checks`, { params: { ...params, ids: ids.join(',') } }).then((r) => r.data),
  exportDownloadMany: (ids, params) => axios.get(`${BASE}/export`, { params: { ...params, ids: ids.join(',') }, responseType: 'blob' }),
};

/** API delle regole già esistenti nel monitor (scheda Rules). */
export const rulesApi = {
  validate: (ruleContent) => axios.post('/api/rules/validate', { ruleContent }).then((r) => r.data),
  upload:   (ruleName, ruleContent) => axios.post('/api/rules/upload', { ruleName, ruleContent }).then((r) => r.data),
};

/** Motori CEP: il nome sceglie insieme topic e cepType. */
export const CEP_ENGINES = [
  { key: 'drools', label: 'Drools · InstanceOne', topic: 'DROOLS-InstanceOne', cepType: 'DROOLS' },
  { key: 'esper',  label: 'Esper · InstanceTwo',  topic: 'ESPER-InstanceTwo',  cepType: 'ESPER' },
];

/** Salva un Blob come file, con il nome preso da Content-Disposition se c'è. */
export function saveBlob(response, fallbackName) {
  const cd = response.headers?.['content-disposition'] ?? '';
  const m = /filename="?([^"]+)"?/.exec(cd);
  const url = URL.createObjectURL(response.data);
  const a = document.createElement('a');
  a.href = url;
  a.download = m ? m[1] : fallbackName;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

/** Errore di una risposta blob (il corpo JSON arriva come Blob). */
export async function blobErrorMessage(err, fallback) {
  const data = err?.response?.data;
  if (data instanceof Blob) {
    try { return JSON.parse(await data.text()).error || fallback; } catch { return fallback; }
  }
  return errorMessage(err, fallback);
}

/** "Room temperature 2" → "room-temperature-2" */
export const slug = (s) => (s || '').toLowerCase().normalize('NFKD').replace(/[^\w\s.-]/g, '')
  .trim().replace(/[\s_]+/g, '-').replace(/-+/g, '-').slice(0, 60);

/** "room temperature" → "ConcernRoomTemperatureProbe" */
export const probeTypeFor = (s) => {
  const words = (s || '').replace(/[^A-Za-z0-9 ]/g, ' ').split(/\s+/).filter(Boolean);
  const base = words.map((w) => w[0].toUpperCase() + w.slice(1)).join('');
  return base ? `Concern${base.replace(/Probe$/, '')}Probe` : '';
};

/** Messaggio d'errore leggibile da una risposta axios. */
export function errorMessage(err, fallback = 'Request failed') {
  const data = err?.response?.data;
  if (data && typeof data === 'object' && data.error) return data.error;
  if (typeof data === 'string' && data.trim()) {
    try { return JSON.parse(data).error || data; } catch { return data; }
  }
  return err?.message || fallback;
}

/** "3 s ago", "5 min ago", … ; "—" se ts è 0. */
export function timeAgo(ts) {
  if (!ts) return '—';
  const s = Math.max(0, Math.round((Date.now() - ts) / 1000));
  if (s < 60) return `${s} s ago`;
  if (s < 3600) return `${Math.floor(s / 60)} min ago`;
  if (s < 86400) return `${Math.floor(s / 3600)} h ago`;
  return new Date(ts).toLocaleString('en-US');
}

/** Durata in forma breve: 42 s, 3 min, 2 h 5 min. */
export function duration(ms) {
  if (!ms || ms < 0) return '—';
  const s = Math.round(ms / 1000);
  if (s < 60) return `${s} s`;
  if (s < 3600) return `${Math.floor(s / 60)} min`;
  return `${Math.floor(s / 3600)} h ${Math.floor((s % 3600) / 60)} min`;
}

export const fmt = (n) => (n === null || n === undefined ? '—' : Number(n).toLocaleString('en-US'));
