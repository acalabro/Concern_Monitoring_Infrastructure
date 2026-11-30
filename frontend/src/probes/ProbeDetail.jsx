import React, { useCallback, useEffect, useState } from 'react';
import {
  Area, AreaChart, CartesianGrid, Legend, ResponsiveContainer, Tooltip, XAxis, YAxis,
} from 'recharts';
import { ArrowRight, Database, Send, Trash2, Upload, Zap } from 'lucide-react';
import { probesApi, errorMessage, timeAgo, duration, fmt } from './api';

const RANGES = ['5m', '15m', '1h'];
const TABS = [
  ['events', 'Recent events'],
  ['log', 'Log'],
  ['yaml', 'YAML'],
  ['buffer', 'Buffer'],
  ['violations', 'Violations'],
];

/**
 * Dettaglio di una probe: throughput campionato lato server, catena end-to-end
 * (prodotti → buffer → broker → violazioni) e sotto-viste. Si aggiorna ogni 5 s.
 */
function ProbeDetail({ probe, isAdmin, onNotify, onChanged }) {
  const id = probe.id;
  const [range, setRange] = useState('15m');
  const [tab, setTab] = useState('events');
  const [series, setSeries] = useState([]);
  const [activity, setActivity] = useState({ events: [], log: [] });
  const [buffer, setBuffer] = useState(null);
  const [violations, setViolations] = useState(null);
  const [yaml, setYaml] = useState('');
  const [testPayload, setTestPayload] = useState('{"value": 42}');
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    const [ts, ev, buf, vio] = await Promise.allSettled([
      probesApi.timeseries(id, range),
      probesApi.events(id),
      probesApi.buffer(id),
      probesApi.violations(id),
    ]);
    if (ts.status === 'fulfilled') {
      setSeries(ts.value.samples.map((s) => ({
        ...s, time: new Date(s.ts).toLocaleTimeString('en-GB', { hour: '2-digit', minute: '2-digit', second: '2-digit' }),
      })));
    }
    if (ev.status === 'fulfilled') setActivity(ev.value);
    if (buf.status === 'fulfilled') setBuffer(buf.value);
    if (vio.status === 'fulfilled') setViolations(vio.value);
  }, [id, range]);

  useEffect(() => {
    load();
    const t = setInterval(load, 5000);
    return () => clearInterval(t);
  }, [load]);

  useEffect(() => {
    if (tab === 'yaml') probesApi.yaml(id).then(setYaml).catch((e) => setYaml(`# ${errorMessage(e)}`));
  }, [tab, id, probe.state]);

  const act = async (fn, okMsg) => {
    setBusy(true);
    try {
      const r = await fn();
      onNotify?.('success', typeof okMsg === 'function' ? okMsg(r) : okMsg);
      await load();
      onChanged?.();
    } catch (e) {
      onNotify?.('error', errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  const sendTest = () => {
    let payload;
    try {
      payload = testPayload.trim() ? JSON.parse(testPayload) : {};
      if (typeof payload !== 'object' || Array.isArray(payload)) throw new Error();
    } catch {
      onNotify?.('error', 'Test payload must be a JSON object');
      return;
    }
    act(() => probesApi.testEvent(id, payload), (r) =>
      r.status === 'failed' ? `Test event failed: ${r.error}` : `Test event ${r.status}`);
  };

  const edge = probe.deployment === 'edge';
  const violationsLabel = probe.violationCount ?? '—';

  return (
    <div className="probes-detail">
      <div className="probes-detail-top">
        {/* Throughput */}
        <div className="chart-card probes-chart">
          <div className="probes-card-head">
            <h3>Throughput</h3>
            <div className="probes-pills small">
              {RANGES.map((r) => (
                <button key={r} className={range === r ? 'active' : ''} onClick={() => setRange(r)}>{r}</button>
              ))}
            </div>
          </div>
          <div className="probes-muted">events per 5 s sample, computed on the server</div>
          {series.length > 1 ? (
            <ResponsiveContainer width="100%" height={200}>
              <AreaChart data={series} margin={{ top: 10, right: 10, left: -20, bottom: 0 }}>
                <CartesianGrid strokeDasharray="3 3" stroke="rgba(148,163,184,0.15)" />
                <XAxis dataKey="time" tick={{ fontSize: 11, fill: '#94a3b8' }} minTickGap={40} />
                <YAxis allowDecimals={false} tick={{ fontSize: 11, fill: '#94a3b8' }} />
                <Tooltip contentStyle={{ background: '#1e293b', border: '1px solid #334155' }} />
                <Legend />
                <Area type="monotone" dataKey="sent" name="sent" stroke="#10b981" fill="#10b981" fillOpacity={0.25} isAnimationActive={false} />
                <Area type="monotone" dataKey="buffered" name="buffered" stroke="#f59e0b" fill="#f59e0b" fillOpacity={0.25} isAnimationActive={false} />
                <Area type="monotone" dataKey="failed" name="failed" stroke="#ef4444" fill="#ef4444" fillOpacity={0.2} isAnimationActive={false} />
              </AreaChart>
            </ResponsiveContainer>
          ) : <div className="no-data">Collecting samples (one every 5 s)…</div>}
        </div>

        {/* Catena end-to-end */}
        <div className="chart-card probes-chain-card">
          <h3>End-to-end chain</h3>
          <div className="probes-chain">
            <ChainStep icon={<Zap size={16} />} label="Produced" value={fmt(probe.producedCount)} />
            <ArrowRight size={16} className="probes-chain-arrow" />
            <ChainStep icon={<Database size={16} />} label="In buffer" value={fmt(probe.bufferSize)}
                       sub={`${fmt(probe.bufferedCount)} total`} tone={probe.bufferSize > 0 ? 'warn' : ''} />
            <ArrowRight size={16} className="probes-chain-arrow" />
            <ChainStep icon={<Send size={16} />} label="Broker" value={fmt(probe.arrivedCount ?? probe.sentCount)}
                       sub={probe.arrivedCount != null
                         ? `seen by the observer · ${fmt(probe.sentCount)} sent`
                         : `${fmt(probe.sentCount)} sent${probe.failedCount ? ` · ${fmt(probe.failedCount)} failed attempts` : ''}`} />
            <ArrowRight size={16} className="probes-chain-arrow" />
            <ChainStep icon={<Zap size={16} />} label="Violations" value={violationsLabel}
                       sub={probe.lastViolationAt ? timeAgo(probe.lastViolationAt) : null}
                       tone={probe.violationCount > 0 ? 'danger' : ''} />
          </div>
          <dl className="probes-facts">
            <dt>senderID</dt><dd className="mono">{probe.senderId ?? 'from payload'}</dd>
            <dt>Broker</dt><dd className="mono">{probe.effectiveBrokerUrl} · {probe.topic}</dd>
            <dt>Ingest</dt><dd className="mono">{probe.ingestEnabled ? `:8282/ingest/${probe.ingestPath}` : '—'}</dd>
            <dt>Source</dt><dd className="mono">{probe.sourceType ?? '—'}</dd>
            <dt>Last event</dt><dd>{timeAgo(probe.lastEventAt)}</dd>
            {probe.lastError && (<><dt>Last error</dt><dd className="probes-error-text">{probe.lastError}</dd></>)}
          </dl>
          {isAdmin && !edge && (
            <div className="probes-test">
              <input className="rule-input mono" value={testPayload} onChange={(e) => setTestPayload(e.target.value)}
                     title="JSON payload of the test event" />
              <button className="btn-secondary" onClick={sendTest} disabled={busy}>
                <Send size={16} /> Send test event
              </button>
            </div>
          )}
        </div>
      </div>

      <div className="probes-pills">
        {TABS.map(([k, label]) => (
          <button key={k} className={tab === k ? 'active' : ''} onClick={() => setTab(k)}>
            {label}
            {k === 'buffer' && buffer?.size > 0 && <span className="probes-count warn">{buffer.size}</span>}
            {k === 'violations' && probe.violationCount > 0 && <span className="probes-count danger">{probe.violationCount}</span>}
          </button>
        ))}
      </div>

      {tab === 'events' && (
        activity.events.length ? (
          <div className="probes-table-wrap">
            <table className="probes-mini-table">
              <thead><tr><th>Time</th><th>Outcome</th><th>Source</th><th>Name</th><th>senderID</th><th>data</th><th>payload</th></tr></thead>
              <tbody>
                {activity.events.map((e, i) => (
                  <tr key={i}>
                    <td>{new Date(e.ts).toLocaleTimeString('en-GB')}</td>
                    <td><span className={`probes-outcome ${e.outcome}`}>{e.outcome}</span></td>
                    <td>{e.source}</td>
                    <td>{e.name}</td>
                    <td className="mono">{e.senderID}</td>
                    <td className="mono">{e.data}</td>
                    <td className="mono probes-ellipsis" title={e.property}>{payloadOf(e.property)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : <div className="no-data">No events produced yet (last 50 are kept)</div>
      )}

      {tab === 'log' && (
        activity.log.length ? (
          <div className="probes-log">
            {activity.log.map((l, i) => (
              <div key={i} className={`probes-log-line ${l.level}`}>
                <span className="probes-log-ts">{new Date(l.ts).toLocaleString('en-GB')}</span>
                <span className="probes-log-level">{l.level}</span>
                <span>{l.message}</span>
              </div>
            ))}
          </div>
        ) : <div className="no-data">Log is empty</div>
      )}

      {tab === 'yaml' && <pre className="code-viewer">{yaml}</pre>}

      {tab === 'buffer' && buffer && (
        <div className="probes-buffer">
          <div className="probes-kv-grid">
            <KV label="Queued now" value={fmt(buffer.size)} />
            <KV label="Oldest queued" value={buffer.size ? duration(buffer.oldestAgeMs) : '—'} />
            <KV label="Buffering since" value={buffer.bufferingSince ? timeAgo(buffer.bufferingSince) : 'not buffering'} />
            <KV label="Buffered (total)" value={fmt(buffer.bufferedTotal)} />
            <KV label="Flushed (total)" value={fmt(buffer.flushedTotal)} />
            <KV label="Discarded (total)" value={fmt(buffer.droppedTotal)} />
            <KV label="Limits" value={buffer.enabled ? `${buffer.maxSizeMB} MB · ${buffer.maxAgeHours} h` : 'buffer disabled'} />
          </div>
          {isAdmin && (
            <div className="editor-actions">
              <button className="btn-secondary" disabled={busy || !buffer.size}
                      onClick={() => act(() => probesApi.flush(id), (r) =>
                        r.error ? `Flushed ${r.flushed}, still ${r.size} queued: ${r.error}` : `Flushed ${r.flushed} events`)}>
                <Upload size={16} /> Flush to broker
              </button>
              <button className="btn-secondary probes-danger" disabled={busy || !buffer.size}
                      onClick={() => window.confirm(`Discard ${buffer.size} queued events of ${id}? They will not reach the monitor.`)
                        && act(() => probesApi.discard(id), (r) => `Discarded ${r.discarded} events`)}>
                <Trash2 size={16} /> Discard
              </button>
            </div>
          )}
        </div>
      )}

      {tab === 'violations' && violations && (
        !violations.available ? <div className="no-data">{violations.reason}</div>
          : violations.violations.length ? (
            <div className="violations-list">
              {violations.violations.map((v) => (
                <div key={v.id} className="violation-item">
                  <div className="violation-header">
                    <strong>{v.rule}</strong>
                    <span className="timestamp">{new Date(v.timestamp).toLocaleString('en-US')}</span>
                  </div>
                  <div className="violation-body"><div className="violation-message">{v.message}</div></div>
                </div>
              ))}
            </div>
          ) : <div className="no-data">No violations attributed to senderID “{violations.senderId}”</div>
      )}
    </div>
  );
}

function ChainStep({ icon, label, value, sub, tone = '' }) {
  return (
    <div className={`probes-chain-step ${tone}`}>
      <div className="probes-chain-label">{icon} {label}</div>
      <div className="probes-chain-value">{value}</div>
      {sub && <div className="probes-chain-sub">{sub}</div>}
    </div>
  );
}

function KV({ label, value }) {
  return (
    <div className="probes-kv">
      <div className="probes-kv-label">{label}</div>
      <div className="probes-kv-value">{value}</div>
    </div>
  );
}

function payloadOf(property) {
  try { return JSON.stringify(JSON.parse(property).payload); } catch { return property; }
}

export default ProbeDetail;
