import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  AlertTriangle, BookOpen, BookmarkPlus, CheckCircle, ChevronDown, ChevronRight, Copy, Download, Edit3,
  List, Package, Play, Plus, Power, Radio, RefreshCw, RotateCcw, Square, Trash2, Upload, XCircle,
} from 'lucide-react';
import { probesApi, errorMessage, timeAgo, fmt } from './api';
import ProbeDetail from './ProbeDetail';
import ProbeEditor from './ProbeEditor';
import ProbeWizard from './ProbeWizard';
import ProbeCatalog from './ProbeCatalog';
import ExportDialog from './ExportDialog';
import ProbeFleet from './ProbeFleet';
import { STARTERS, renameInYaml } from './starters';
import './probes.css';

const FILTERS = [['all', 'All'], ['local', 'Run here'], ['edge', 'Export only']];

/**
 * Scheda Probe: gestione delle probe locali del Probe Manager integrato.
 * Lettura per tutti i ruoli; le azioni di scrittura sono visibili solo agli ADMIN
 * (il backend le rifiuta comunque con 403 agli altri ruoli).
 */
function ProbesManagement({ isAdmin = false }) {
  const [view, setView] = useState('list');                  // list | catalog | new | fleet
  const [probes, setProbes] = useState([]);
  const [overview, setOverview] = useState(null);
  const [loaded, setLoaded] = useState(false);
  const [loadError, setLoadError] = useState(null);
  const [message, setMessage] = useState(null);              // {type, text}
  const [filter, setFilter] = useState('all');
  const [selected, setSelected] = useState(() => new Set());
  const [expanded, setExpanded] = useState(null);
  const [busyIds, setBusyIds] = useState(() => new Set());
  const [editor, setEditor] = useState(null);                // {mode, probeId, title, initialText, originalText}
  const [starter, setStarter] = useState(STARTERS[0].key);
  const [newKey, setNewKey] = useState(0);
  const [newMode, setNewMode] = useState('guided');          // guided | yaml
  const [catalog, setCatalog] = useState([]);
  const [sources, setSources] = useState([]);
  const [wizardTemplate, setWizardTemplate] = useState(null);
  const [wizardKey, setWizardKey] = useState(0);
  const [exportProbes, setExportProbes] = useState(null);    // probe da esportare (una o più)

  const notify = useCallback((type, text) => {
    setMessage({ type, text });
    if (type === 'success') setTimeout(() => setMessage((m) => (m?.text === text ? null : m)), 4000);
  }, []);

  const load = useCallback(async () => {
    try {
      const [list, ov] = await Promise.all([probesApi.list(), probesApi.overview()]);
      setProbes(list);
      setOverview(ov);
      setLoadError(null);
      setSelected((sel) => new Set([...sel].filter((id) => list.some((p) => p.id === id))));
    } catch (e) {
      setLoadError(errorMessage(e, 'Probe Manager not reachable'));
    } finally {
      setLoaded(true);
    }
  }, []);

  useEffect(() => {
    load();
    const t = setInterval(load, 5000);
    return () => clearInterval(t);
  }, [load]);

  const loadCatalog = useCallback(async () => {
    try {
      const [c, src] = await Promise.all([probesApi.catalog(), probesApi.sources()]);
      setCatalog(c);
      setSources(src);
    } catch (e) {
      notify('error', `Catalog: ${errorMessage(e)}`);
    }
  }, [notify]);

  useEffect(() => { loadCatalog(); }, [loadCatalog]);

  const openWizard = (templateId = null) => {
    setWizardTemplate(templateId);
    setWizardKey((k) => k + 1);
    setNewMode('guided');
    setView('new');
  };

  const onWizardCreated = (status, { exportNow }) => {
    onSaved(status, 'created');
    if (exportNow) setExportProbes([status]);
  };

  const saveAsTemplate = async (p) => {
    const title = window.prompt(`Save ${p.id} as a template.\nTitle shown in the catalog:`, p.name ?? p.id);
    if (title === null) return;
    try {
      await probesApi.saveAsTemplate(p.id, { templateId: `${p.id}-template`, title });
      notify('success', `Template “${title}” added to the catalog (My templates)`);
      loadCatalog();
    } catch (e) { notify('error', errorMessage(e)); }
  };

  const deleteTemplate = async (t) => {
    if (!window.confirm(`Delete your template “${t.title}”? Probes created from it are not affected.`)) return;
    try {
      await probesApi.deleteTemplate(t.id);
      notify('success', `Template ${t.title} deleted`);
      loadCatalog();
    } catch (e) { notify('error', errorMessage(e)); }
  };

  const visible = useMemo(() => probes.filter((p) =>
    filter === 'all' || (filter === 'edge' ? p.deployment === 'edge' : p.deployment !== 'edge')), [probes, filter]);

  // ── azioni ──────────────────────────────────────────────────────────────

  const withBusy = async (ids, fn) => {
    setBusyIds((b) => new Set([...b, ...ids]));
    try { return await fn(); }
    finally { setBusyIds((b) => new Set([...b].filter((x) => !ids.includes(x)))); }
  };

  const runOne = (id, fn, okText) => withBusy([id], async () => {
    try {
      await fn();
      notify('success', okText);
    } catch (e) {
      notify('error', `${id}: ${errorMessage(e)}`);
    }
    await load();
  });

  const setAutoStart = async (id, enabled) => {
    const { definition } = await probesApi.get(id);
    return probesApi.update(id, { ...definition, autoStart: enabled });
  };

  const BULK = {
    start:     { label: 'Start',          fn: (id) => probesApi.start(id),      skipEdge: true },
    stop:      { label: 'Stop',           fn: (id) => probesApi.stop(id) },
    restart:   { label: 'Restart',        fn: (id) => probesApi.restart(id),    skipEdge: true },
    autoOn:    { label: 'Auto-start on',  fn: (id) => setAutoStart(id, true) },
    autoOff:   { label: 'Auto-start off', fn: (id) => setAutoStart(id, false) },
    remove:    { label: 'Delete',         fn: (id) => probesApi.remove(id) },
  };

  const runBulk = async (key) => {
    const op = BULK[key];
    let ids = [...selected];
    if (op.skipEdge) ids = ids.filter((id) => probes.find((p) => p.id === id)?.deployment !== 'edge');
    if (!ids.length) { notify('error', 'No selected probe can run here (export-only probes never start locally)'); return; }
    if (key === 'remove' && !window.confirm(`Delete ${ids.length} probe(s)?\n${ids.join(', ')}\n\nDefinitions and queued events are removed.`)) return;
    await withBusy(ids, async () => {
      const results = await Promise.allSettled(ids.map((id) => op.fn(id)));
      const failed = results.map((r, i) => (r.status === 'rejected' ? `${ids[i]}: ${errorMessage(r.reason)}` : null)).filter(Boolean);
      if (failed.length) notify('error', `${op.label}: ${failed.length} of ${ids.length} failed — ${failed.join('; ')}`);
      else notify('success', `${op.label}: ${ids.length} probe(s) done`);
    });
    if (key === 'remove') setSelected(new Set());
    await load();
  };

  const remove = (p) => {
    if (!window.confirm(`Delete probe "${p.id}"?\n\nThe YAML definition${p.bufferSize ? ` and ${p.bufferSize} queued events` : ''} will be removed.`)) return;
    runOne(p.id, () => probesApi.remove(p.id), `Probe ${p.id} deleted`);
    if (expanded === p.id) setExpanded(null);
  };

  const openEdit = async (p) => {
    try {
      const text = await probesApi.yaml(p.id);
      setEditor({ mode: 'edit', probeId: p.id, title: `Edit ${p.id}`, initialText: text, originalText: text });
    } catch (e) { notify('error', errorMessage(e)); }
  };

  const openClone = async (p) => {
    try {
      const text = await probesApi.yaml(p.id);
      let newId = `${p.id}-copy`;
      for (let n = 2; probes.some((x) => x.id === newId); n++) newId = `${p.id}-copy${n}`;
      setEditor({ mode: 'create', title: `Clone ${p.id}`, initialText: renameInYaml(text, p.id, newId) });
    } catch (e) { notify('error', errorMessage(e)); }
  };

  const downloadYaml = async (p) => {
    try {
      const text = await probesApi.yaml(p.id);
      const url = URL.createObjectURL(new Blob([text], { type: 'application/yaml' }));
      const a = document.createElement('a');
      a.href = url; a.download = `${p.id}.yaml`;
      document.body.appendChild(a); a.click(); a.remove();
      URL.revokeObjectURL(url);
    } catch (e) { notify('error', errorMessage(e)); }
  };

  const importYaml = (event) => {
    const file = event.target.files?.[0];
    event.target.value = '';
    if (!file) return;
    if (!/\.ya?ml$/i.test(file.name)) { notify('error', 'Choose a .yaml or .yml file'); return; }
    const reader = new FileReader();
    reader.onload = (e) => setEditor({ mode: 'create', title: `Import ${file.name}`, initialText: String(e.target.result) });
    reader.readAsText(file);
  };

  const onSaved = (status, how) => {
    setEditor(null);
    notify('success', `Probe ${status.id} ${how}${status.state === 'RUNNING' ? ' and started' : ' (not started)'}`);
    setView('list');
    setExpanded(status.id);
    load();
  };

  const toggleSelect = (id) => setSelected((s) => {
    const n = new Set(s);
    if (n.has(id)) n.delete(id); else n.add(id);
    return n;
  });
  const allSelected = visible.length > 0 && visible.every((p) => selected.has(p.id));
  const toggleAll = () => setSelected(allSelected ? new Set() : new Set(visible.map((p) => p.id)));

  // ── render ──────────────────────────────────────────────────────────────

  const running = probes.filter((p) => p.state === 'RUNNING').length;
  const local = probes.filter((p) => p.deployment !== 'edge').length;

  return (
    <div className="rules-management probes-management">
      <div className="rules-header">
        <div className="rules-tabs">
          <button className={view === 'list' ? 'active' : ''} onClick={() => setView('list')}>
            <List size={18} /> My probes ({probes.length})
          </button>
          <button className={view === 'catalog' ? 'active' : ''} onClick={() => { setView('catalog'); loadCatalog(); }}>
            <BookOpen size={18} /> Catalog
          </button>
          <button className={view === 'fleet' ? 'active' : ''} onClick={() => setView('fleet')}>
            <Radio size={18} /> Fleet
          </button>
          {isAdmin && (
            <button className={view === 'new' ? 'active' : ''} onClick={() => openWizard(null)}>
              <Plus size={18} /> New probe
            </button>
          )}
        </div>
        <div className="rules-actions">
          {isAdmin && (
            <label className="btn-upload">
              <Upload size={18} /><span>Import YAML</span>
              <input type="file" accept=".yaml,.yml" onChange={importYaml} style={{ display: 'none' }} />
            </label>
          )}
          <button onClick={load} className="btn-refresh-small" title="Refresh"><RefreshCw size={18} /></button>
        </div>
      </div>

      {overview?.monitoringRunning === false && (
        <div className="message-banner probes-warning">
          <AlertTriangle size={18} />
          <span>
            Monitoring is stopped: the embedded broker is down, so running probes keep their events in the offline
            buffer and deliver them when monitoring starts again.
          </span>
        </div>
      )}
      {loadError && (
        <div className="message-banner error"><XCircle size={18} /><span>{loadError}</span></div>
      )}
      {message && (
        <div className={`message-banner ${message.type} probes-toast`} role="status">
          {message.type === 'success' ? <CheckCircle size={18} /> : <XCircle size={18} />}
          <span>{message.text}</span>
          <button onClick={() => setMessage(null)}>×</button>
        </div>
      )}

      {view === 'fleet' && <ProbeFleet isAdmin={isAdmin} onNotify={notify} />}

      {view === 'catalog' && (
        <ProbeCatalog catalog={catalog} isAdmin={isAdmin} onUse={(t) => openWizard(t.id)} onDelete={deleteTemplate} />
      )}

      {view === 'new' && isAdmin && (
        <div className="probes-new">
          <div className="probes-card-head">
            <h3>New probe</h3>
            <div className="probes-pills small">
              <button className={newMode === 'guided' ? 'active' : ''} onClick={() => setNewMode('guided')}>Guided</button>
              <button className={newMode === 'yaml' ? 'active' : ''} onClick={() => setNewMode('yaml')}>YAML</button>
            </div>
          </div>
          {newMode === 'guided' ? (
            catalog.length || sources.length ? (
              <ProbeWizard
                key={wizardKey}
                catalog={catalog}
                sources={sources}
                initialTemplateId={wizardTemplate}
                existingIds={probes.map((p) => p.id)}
                onCancel={() => setView(wizardTemplate ? 'catalog' : 'list')}
                onCreated={onWizardCreated}
              />
            ) : <div className="no-data"><RefreshCw className="spinning" size={20} /> Loading the catalog…</div>
          ) : (
            <>
              <p className="view-description">
                Write the definition directly. It is saved under <code>{overview?.probesDir ?? 'config/probes'}</code> and
                does not start until you start it (or tick “Start after creating”).
              </p>
              <div className="probes-starters">
                {STARTERS.map((s) => (
                  <button key={s.key} className={`probes-starter ${starter === s.key ? 'active' : ''}`}
                          onClick={() => { setStarter(s.key); setNewKey((k) => k + 1); }}>
                    <strong>{s.title}</strong><span>{s.hint}</span>
                  </button>
                ))}
              </div>
              <ProbeEditor
                key={`${starter}-${newKey}`}
                mode="create"
                initialText={STARTERS.find((s) => s.key === starter).yaml}
                onCancel={() => setView('list')}
                onSaved={(s) => onSaved(s, 'created')}
              />
            </>
          )}
        </div>
      )}

      {view === 'list' && (
        <>
          <div className="probes-kpis">
            <Kpi label="Produced" value={fmt(overview?.producedCount)} />
            <Kpi label="Sent" value={fmt(overview?.sentCount)} tone="success" />
            <Kpi label="Failed attempts" value={fmt(overview?.failedCount)} tone={overview?.failedCount ? 'danger' : ''} />
            <Kpi label="In buffer" value={fmt(overview?.bufferSize)} tone={overview?.bufferSize ? 'warn' : ''} />
            <Kpi label="Running" value={`${running}/${local}`} sub={overview?.edge ? `+ ${overview.edge} export only` : null} />
            <Kpi label="Violations" value={fmt(overview?.violationCount)} tone={overview?.violationCount ? 'danger' : ''} />
            <Kpi label="Ingest :8282" value={overview?.ingest?.open ? 'open' : 'closed'}
                 sub={overview?.ingest?.lastError ?? null} tone={overview?.ingest?.lastError ? 'danger' : ''} />
          </div>

          <div className="probes-toolbar">
            <div className="probes-pills small">
              {FILTERS.map(([k, label]) => (
                <button key={k} className={filter === k ? 'active' : ''} onClick={() => setFilter(k)}>{label}</button>
              ))}
            </div>
            {isAdmin && selected.size > 0 && (
              <div className="probes-bulk">
                <span>{selected.size} selected</span>
                <button onClick={() => runBulk('start')}><Play size={15} /> Start</button>
                <button onClick={() => runBulk('stop')}><Square size={15} /> Stop</button>
                <button onClick={() => runBulk('restart')}><RotateCcw size={15} /> Restart</button>
                <button onClick={() => runBulk('autoOn')}><Power size={15} /> Auto-start on</button>
                <button onClick={() => runBulk('autoOff')}>Auto-start off</button>
                <button onClick={() => setExportProbes(probes.filter((p) => selected.has(p.id)))}><Package size={15} /> Export</button>
                <button className="probes-danger" onClick={() => runBulk('remove')}><Trash2 size={15} /> Delete</button>
              </div>
            )}
          </div>

          {!loaded ? (
            <div className="no-data"><RefreshCw className="spinning" size={20} /> Loading…</div>
          ) : visible.length === 0 ? (
            <div className="empty-state">
              <List size={48} />
              <p>{probes.length ? 'No probe matches this filter' : 'No probes defined yet'}</p>
              {isAdmin && !probes.length && <p className="empty-state-hint">Create one with “New probe” or import a YAML file</p>}
            </div>
          ) : (
            <div className={`probes-table ${isAdmin ? 'with-select' : ''}`}>
              <div className="probes-row probes-head">
                {isAdmin && <input type="checkbox" checked={allSelected} onChange={toggleAll} title="Select all" />}
                <span />
                <span>Probe</span><span>Type</span><span>State</span>
                <span className="num">Sent</span><span className="num">Buffer</span><span className="num">Violations</span>
                <span>Last event</span><span className="probes-actions-head">Actions</span>
              </div>
              {visible.map((p) => {
                const busy = busyIds.has(p.id);
                const open = expanded === p.id;
                const edge = p.deployment === 'edge';
                return (
                  <React.Fragment key={p.id}>
                    <div className={`probes-row ${open ? 'open' : ''}`} onClick={() => setExpanded(open ? null : p.id)}>
                      {isAdmin && (
                        <input type="checkbox" checked={selected.has(p.id)} onClick={(e) => e.stopPropagation()}
                               onChange={() => toggleSelect(p.id)} />
                      )}
                      <span className="probes-caret">{open ? <ChevronDown size={16} /> : <ChevronRight size={16} />}</span>
                      <span className="probes-id">
                        <strong>{p.id}</strong>
                        <span className="probes-sub">
                          {p.ingestEnabled ? `ingest /${p.ingestPath}` : ''}{p.ingestEnabled && p.sourceType ? ' · ' : ''}{p.sourceType ?? ''}
                        </span>
                      </span>
                      <span className="probes-type">{p.probeType}</span>
                      <span>
                        <StateBadge state={p.state} />
                        {edge && <span className="badge badge-inactive probes-tag">export only</span>}
                        {p.autoStart && <span className="badge probes-tag probes-auto" title="Starts with the monitor">auto</span>}
                        {p.bufferingSince > 0 && <span className="badge badge-warning probes-tag" title={p.lastError ?? ''}>buffering</span>}
                      </span>
                      <span className="num">{fmt(p.sentCount)}</span>
                      <span className={`num ${p.bufferSize ? 'warn' : ''}`}>{fmt(p.bufferSize)}</span>
                      <span className={`num ${p.violationCount ? 'danger' : ''}`}>{p.violationCount ?? '—'}</span>
                      <span className="probes-sub">{timeAgo(p.lastEventAt)}</span>
                      <span className="file-actions" onClick={(e) => e.stopPropagation()}>
                        {isAdmin && !edge && (p.state === 'RUNNING' ? (
                          <button className="btn-icon" title="Stop" disabled={busy}
                                  onClick={() => runOne(p.id, () => probesApi.stop(p.id), `Probe ${p.id} stopped`)}>
                            <Square size={16} />
                          </button>
                        ) : (
                          <button className="btn-icon probes-go" title="Start" disabled={busy}
                                  onClick={() => runOne(p.id, () => probesApi.start(p.id), `Probe ${p.id} started`)}>
                            {busy ? <RefreshCw size={16} className="spinning" /> : <Play size={16} />}
                          </button>
                        ))}
                        {isAdmin && !edge && (
                          <button className="btn-icon" title="Restart" disabled={busy}
                                  onClick={() => runOne(p.id, () => probesApi.restart(p.id), `Probe ${p.id} restarted`)}>
                            <RotateCcw size={16} />
                          </button>
                        )}
                        {isAdmin && (
                          <button className="btn-icon" title={p.autoStart ? 'Disable auto-start' : 'Start with the monitor'} disabled={busy}
                                  onClick={() => runOne(p.id, () => setAutoStart(p.id, !p.autoStart),
                                    `Auto-start ${p.autoStart ? 'disabled' : 'enabled'} for ${p.id}`)}>
                            <Power size={16} className={p.autoStart ? 'probes-on' : ''} />
                          </button>
                        )}
                        {isAdmin && <button className="btn-icon" title="Edit" onClick={() => openEdit(p)}><Edit3 size={16} /></button>}
                        {isAdmin && <button className="btn-icon" title="Clone" onClick={() => openClone(p)}><Copy size={16} /></button>}
                        {isAdmin && <button className="btn-icon" title="Export for an edge node" onClick={() => setExportProbes([p])}><Package size={16} /></button>}
                        {isAdmin && <button className="btn-icon" title="Save as template" onClick={() => saveAsTemplate(p)}><BookmarkPlus size={16} /></button>}
                        <button className="btn-icon" title="Download YAML" onClick={() => downloadYaml(p)}><Download size={16} /></button>
                        {isAdmin && (
                          <button className="btn-icon btn-danger" title="Delete" disabled={busy} onClick={() => remove(p)}>
                            <Trash2 size={16} />
                          </button>
                        )}
                      </span>
                    </div>
                    {open && (
                      <div className="probes-detail-row">
                        <ProbeDetail probe={p} isAdmin={isAdmin} onNotify={notify} onChanged={load} />
                      </div>
                    )}
                  </React.Fragment>
                );
              })}
            </div>
          )}
        </>
      )}

      {exportProbes && (
        <ExportDialog probes={exportProbes} onClose={() => setExportProbes(null)} onNotify={notify} />
      )}

      {editor && (
        <div className="modal-overlay" onClick={() => setEditor(null)}>
          <div className="modal-content probes-modal" onClick={(e) => e.stopPropagation()}>
            <div className="modal-header">
              <h3>{editor.title}</h3>
              <button onClick={() => setEditor(null)} className="modal-close">×</button>
            </div>
            <div className="modal-body">
              <ProbeEditor
                mode={editor.mode}
                probeId={editor.probeId}
                initialText={editor.initialText}
                originalText={editor.originalText}
                onCancel={() => setEditor(null)}
                onSaved={(s) => onSaved(s, editor.mode === 'edit' ? 'saved' : 'created')}
              />
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

function StateBadge({ state }) {
  const cls = { RUNNING: 'badge-success', ERROR: 'probes-badge-error', STOPPED: 'badge-inactive', CREATED: 'badge-inactive' }[state] ?? 'badge-inactive';
  return <span className={`badge ${cls}`}>{state}</span>;
}

function Kpi({ label, value, sub, tone = '' }) {
  return (
    <div className={`probes-kpi ${tone}`}>
      <div className="probes-kpi-label">{label}</div>
      <div className="probes-kpi-value">{value}</div>
      {sub && <div className="probes-kpi-sub">{sub}</div>}
    </div>
  );
}

export default ProbesManagement;
