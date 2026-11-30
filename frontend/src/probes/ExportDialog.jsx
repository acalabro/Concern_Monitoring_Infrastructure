import React, { useEffect, useState } from 'react';
import { AlertTriangle, CheckCircle, Download, FileText, RefreshCw, XCircle } from 'lucide-react';
import { probesApi, errorMessage, blobErrorMessage, saveBlob } from './api';

const FORMATS = [
  ['docker', 'Docker', 'Dockerfile + docker-compose, for nodes with Docker'],
  ['jar', 'JAR + systemd', 'Edge jar, run.sh and a systemd unit (Java 21 on the node)'],
  ['yaml', 'YAML only', 'probe.yaml for another Concern or an installed runtime'],
];

/**
 * Dialogo di export: formato, broker raggiungibile dal nodo (sostituisce "local"),
 * credenziali in .env o vuote, contenuto del pacchetto e verifiche prima del download.
 */
function ExportDialog({ probes, onClose, onNotify }) {
  const ids = probes.map((p) => p.id);
  const multi = ids.length > 1;
  const probe = probes[0];
  const anyLocal = probes.some((p) => p.brokerUrl === 'local');
  const [format, setFormat] = useState('docker');
  const [brokerUrl, setBrokerUrl] = useState('');
  const [includeSecrets, setIncludeSecrets] = useState(false);
  const [checks, setChecks] = useState(null);
  const [loading, setLoading] = useState(false);
  const [downloading, setDownloading] = useState(false);
  const [error, setError] = useState(null);
  const [showYaml, setShowYaml] = useState(false);

  // Verifiche ricalcolate a ogni cambio di opzioni (broker con un piccolo ritardo).
  useEffect(() => {
    let cancelled = false;
    const t = setTimeout(async () => {
      setLoading(true);
      try {
        const r = await probesApi.exportChecksMany(ids, { format, brokerUrl: brokerUrl || undefined, includeSecrets });
        if (cancelled) return;
        setChecks(r);
        setError(null);
        if (!brokerUrl && r.defaultBrokerUrl && anyLocal) setBrokerUrl(r.defaultBrokerUrl);
      } catch (e) {
        if (!cancelled) setError(errorMessage(e));
      } finally {
        if (!cancelled) setLoading(false);
      }
    }, 300);
    return () => { cancelled = true; clearTimeout(t); };
  }, [ids.join(','), format, brokerUrl, includeSecrets]); // eslint-disable-line react-hooks/exhaustive-deps

  const download = async () => {
    setDownloading(true);
    try {
      const res = await probesApi.exportDownloadMany(ids, { format, brokerUrl: brokerUrl || undefined, includeSecrets });
      saveBlob(res, format === 'yaml' ? `${probe.id}.yaml` : `concern-probe-${probe.id}.zip`);
      onNotify?.('success', `Export of ${ids.join(', ')} downloaded (${format})`);
      onClose();
    } catch (e) {
      setError(await blobErrorMessage(e, 'Export failed'));
    } finally {
      setDownloading(false);
    }
  };

  const icon = (level) => level === 'ok' ? <CheckCircle size={16} className="probes-ok" />
    : level === 'warn' ? <AlertTriangle size={16} className="probes-warn" /> : <XCircle size={16} className="probes-err" />;

  return (
    <div className="modal-overlay" onClick={onClose}>
      <div className="modal-content probes-modal" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header">
          <h3>Export {multi ? `${ids.length} probes` : probe.id}</h3>
          <button onClick={onClose} className="modal-close">×</button>
        </div>
        <div className="modal-body probes-export">
          {error && <div className="message-banner error"><XCircle size={18} /><span>{error}</span></div>}

          <div className="probes-field">
            <label>Format</label>
            <div className="probes-radio-row">
              {FORMATS.map(([k, label, hint]) => (
                <label key={k} className={`probes-radio ${format === k ? 'active' : ''} ${multi && k === 'yaml' ? 'disabled' : ''}`}>
                  <input type="radio" name="fmt" checked={format === k} disabled={multi && k === 'yaml'} onChange={() => setFormat(k)} />
                  <span><strong>{label}</strong><small>{hint}</small></span>
                </label>
              ))}
            </div>
          </div>

          <div className="probes-field">
            <label>Broker reachable from the node</label>
            <input className="rule-input mono" value={brokerUrl} placeholder={checks?.defaultBrokerUrl}
                   onChange={(e) => setBrokerUrl(e.target.value)} />
            <small>{anyLocal
              ? 'Replaces “local” (the monitor’s embedded broker). Written as BROKER_URL in .env too.'
              : `Already set in the probe${multi ? 's' : ''}; written as BROKER_URL in .env.`}
              {multi && ' All probes of a package share the broker.'}</small>
          </div>

          <div className="probes-field">
            <label>Credentials</label>
            <div className="probes-radio-row">
              <label className={`probes-radio ${!includeSecrets ? 'active' : ''}`}>
                <input type="radio" checked={!includeSecrets} onChange={() => setIncludeSecrets(false)} />
                <span><strong>Leave empty</strong><small>passwords and tokens are filled in on the node</small></span>
              </label>
              <label className={`probes-radio ${includeSecrets ? 'active' : ''}`}>
                <input type="radio" checked={includeSecrets} onChange={() => setIncludeSecrets(true)} />
                <span><strong>Include values in .env</strong><small>never in probe.yaml</small></span>
              </label>
            </div>
          </div>

          <div className="probes-export-grid">
            <div>
              <h4>Package content</h4>
              {checks ? (
                <ul className="probes-files">
                  {checks.rootDir && <li className="mono">{checks.rootDir}</li>}
                  {checks.files.map((f) => <li key={f} className={`mono ${checks.rootDir ? 'nested' : ''}`}><FileText size={13} /> {f}</li>)}
                </ul>
              ) : <div className="probes-muted">…</div>}
              {checks?.envVars?.length > 0 && (
                <p className="probes-muted">Secrets as ${'{env.*}'}: {checks.envVars.join(', ')}</p>
              )}
              {checks?.probeYaml && (
                <button className="probes-link" onClick={() => setShowYaml((v) => !v)}>
                  {showYaml ? 'Hide' : 'Show'} probe.yaml
                </button>
              )}
            </div>
            <div>
              <h4>Checks before download {loading && <RefreshCw size={14} className="spinning" />}</h4>
              <ul className="probes-checks">
                {checks?.checks.map((c, i) => <li key={i} className={c.level}>{icon(c.level)}<span>{c.message}</span></li>)}
              </ul>
            </div>
          </div>
          {showYaml && checks?.probeYaml && <pre className="code-viewer probes-export-yaml">{checks.probeYaml}</pre>}
        </div>
        <div className="modal-footer">
          <button className="btn-secondary" onClick={onClose}>Cancel</button>
          <button className="btn-primary" onClick={download} disabled={downloading || loading || !checks?.ok}>
            {downloading ? <RefreshCw size={18} className="spinning" /> : <Download size={18} />}
            {format === 'yaml' ? ' Download YAML' : ' Download ZIP'}
          </button>
        </div>
      </div>
    </div>
  );
}

export default ExportDialog;
