import React, { useCallback, useEffect, useState } from 'react';
import { AlertTriangle, Radio, Trash2, Wifi, WifiOff } from 'lucide-react';
import { probesApi, errorMessage, timeAgo, duration, fmt } from './api';

const STATE_CLASS = { active: 'badge-success', silent: 'badge-warning', offline: 'probes-badge-error' };

/**
 * Flotta: probe viste arrivare al broker dall'Observer JMS (header concernProbe*), comprese quelle
 * esportate sui nodi edge, più i mittenti senza header (probe Java legacy) raggruppati per senderID.
 */
function ProbeFleet({ isAdmin, onNotify }) {
  const [data, setData] = useState(null);
  const [error, setError] = useState(null);
  const [showLocal, setShowLocal] = useState(false);

  const load = useCallback(async () => {
    try {
      setData(await probesApi.fleet());
      setError(null);
    } catch (e) {
      setError(errorMessage(e));
    }
  }, []);

  useEffect(() => {
    load();
    const t = setInterval(load, 5000);
    return () => clearInterval(t);
  }, [load]);

  const forget = async (p) => {
    if (!window.confirm(`Remove ${p.probeId} (${p.node}) from the fleet view?\nIt reappears with its next event.`)) return;
    try {
      await probesApi.forgetFleet(p.probeId);
      onNotify?.('success', `${p.probeId} removed from the fleet view`);
      load();
    } catch (e) { onNotify?.('error', errorMessage(e)); }
  };

  if (error) return <div className="message-banner error"><AlertTriangle size={18} /><span>{error}</span></div>;
  if (!data) return <div className="no-data">Loading…</div>;

  const probes = data.probes.filter((p) => showLocal || !p.managedHere);
  const hiddenLocal = data.probes.length - data.probes.filter((p) => !p.managedHere).length;
  const counts = data.probes.filter((p) => !p.managedHere).reduce((m, p) => ({ ...m, [p.state]: (m[p.state] || 0) + 1 }), {});
  const nodes = new Set(data.probes.filter((p) => !p.managedHere).map((p) => p.node));

  return (
    <div className="probes-fleet">
      <div className={`message-banner ${data.connected ? 'probes-info' : 'probes-warning'}`}>
        {data.connected ? <Wifi size={18} /> : <WifiOff size={18} />}
        <span>
          {data.connected
            ? <>Observer subscribed to <code>{data.topics.join(', ')}</code> on <code>{data.brokerUrl}</code>. A probe is <em>silent</em> after
                three times its usual interval without events and <em>offline</em> after {duration(data.offlineAfterSeconds * 1000)}.</>
            : <>Observer not connected to <code>{data.brokerUrl}</code>{data.lastError ? ` (${data.lastError})` : ''}: start monitoring
                to see the fleet. It retries every 10 s.</>}
        </span>
      </div>

      <div className="probes-kpis">
        <div className="probes-kpi"><div className="probes-kpi-label">Remote probes</div><div className="probes-kpi-value">{data.probes.length - hiddenLocal}</div></div>
        <div className="probes-kpi"><div className="probes-kpi-label">Nodes</div><div className="probes-kpi-value">{nodes.size}</div></div>
        <div className="probes-kpi success"><div className="probes-kpi-label">Active</div><div className="probes-kpi-value">{counts.active || 0}</div></div>
        <div className={`probes-kpi ${counts.silent ? 'warn' : ''}`}><div className="probes-kpi-label">Silent</div><div className="probes-kpi-value">{counts.silent || 0}</div></div>
        <div className={`probes-kpi ${counts.offline ? 'danger' : ''}`}><div className="probes-kpi-label">Offline</div><div className="probes-kpi-value">{counts.offline || 0}</div></div>
        <div className="probes-kpi"><div className="probes-kpi-label">Unmanaged senders</div><div className="probes-kpi-value">{data.unmanaged.length}</div></div>
      </div>

      <div className="probes-toolbar">
        <h3 className="probes-cat">Probes seen on the broker</h3>
        <label className="probes-check">
          <input type="checkbox" checked={showLocal} onChange={(e) => setShowLocal(e.target.checked)} />
          Include probes running in this monitor ({hiddenLocal})
        </label>
      </div>
      {probes.length ? (
        <div className="probes-table-wrap">
          <table className="probes-mini-table probes-fleet-table">
            <thead>
              <tr><th>Probe</th><th>Node</th><th>Type</th><th>State</th><th>Last event</th>
                <th className="num">Events/min</th><th className="num">Usual interval</th><th className="num">Total</th><th>Topic</th>{isAdmin && <th />}</tr>
            </thead>
            <tbody>
              {probes.map((p) => (
                <tr key={p.probeId}>
                  <td><strong className="mono">{p.probeId}</strong>
                    {p.managedHere ? <span className="badge probes-auto probes-tag">here</span>
                      : p.known ? <span className="badge badge-inactive probes-tag" title="Defined in this Probe Manager">exported</span> : null}</td>
                  <td className="mono">{p.node ?? '—'}</td>
                  <td className="mono">{p.probeType ?? '—'}</td>
                  <td><span className={`badge ${STATE_CLASS[p.state] ?? 'badge-inactive'}`}>{p.state}</span></td>
                  <td>{timeAgo(p.lastSeen)}</td>
                  <td className="num">{fmt(p.eventsLastMinute)}</td>
                  <td className="num">{p.count > 1 ? (p.avgIntervalMs < 1000 ? '< 1 s' : duration(p.avgIntervalMs)) : '—'}</td>
                  <td className="num">{fmt(p.count)}</td>
                  <td className="mono">{p.topic}</td>
                  {isAdmin && (
                    <td>{!p.managedHere && (
                      <button className="btn-icon btn-danger" title="Remove from the fleet view" onClick={() => forget(p)}><Trash2 size={14} /></button>
                    )}</td>
                  )}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : (
        <div className="empty-state">
          <Radio size={40} />
          <p>No remote probe seen yet</p>
          <p className="empty-state-hint">Export a probe (Docker or JAR) and start it on a node: it appears here with its first event.</p>
        </div>
      )}

      <h3 className="probes-cat">Unmanaged senders (no probe headers)</h3>
      {data.unmanaged.length ? (
        <div className="probes-table-wrap">
          <table className="probes-mini-table probes-fleet-table">
            <thead><tr><th>senderID</th><th>Event class</th><th>Event names</th><th>State</th><th>Last event</th><th className="num">Events/min</th><th className="num">Total</th></tr></thead>
            <tbody>
              {data.unmanaged.map((u) => (
                <tr key={u.senderID}>
                  <td className="mono">{u.senderID}</td>
                  <td className="mono">{u.eventClass ?? '—'}</td>
                  <td>{u.eventNames.join(', ') || '—'}</td>
                  <td><span className={`badge ${STATE_CLASS[u.state] ?? 'badge-inactive'}`}>{u.state}</span></td>
                  <td>{timeAgo(u.lastSeen)}</td>
                  <td className="num">{fmt(u.eventsLastMinute)}</td>
                  <td className="num">{fmt(u.count)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : <p className="probes-muted">None: every event on the observed topics carries probe headers.</p>}
    </div>
  );
}

export default ProbeFleet;
