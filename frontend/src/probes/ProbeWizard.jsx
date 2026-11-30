import React, { useEffect, useMemo, useState } from 'react';
import {
  ArrowLeft, ArrowRight, Check, CheckCircle, FlaskConical, Package, Play, RefreshCw, Save, XCircle,
} from 'lucide-react';
import {
  probesApi, rulesApi, errorMessage, slug, probeTypeFor, CEP_ENGINES,
} from './api';
import { ParamField, defaultsOf, validateParams, cleanParams } from './ParamField';

const STEPS = ['Template', 'Source', 'Event', 'Destination'];
const SCRATCH = { id: '__scratch__', title: 'Start from scratch', description: 'Pick a source type and set its parameters' };
const INGEST_ONLY = 'ingest';
const OPERATORS = ['>', '>=', '<', '<=', '==', '!='];

/**
 * Wizard "Nuova probe" in 4 passi:
 *  1. Template dal catalogo (o da zero), nome → id e probeType proposti
 *  2. Sorgente: form dallo schema dei parametri
 *  3. Evento: "Try" esegue la sorgente una volta senza pubblicare; si sceglie il dataField
 *     cliccando un campo del payload, il senderID e il motore CEP; scheletro di regola
 *     validabile e salvabile nella scheda Rules
 *  4. Destinazione: "Run here" (local) o "Export only" (edge)
 */
function ProbeWizard({ catalog, sources, initialTemplateId, existingIds, onCancel, onCreated }) {
  const [step, setStep] = useState(initialTemplateId ? 1 : 0);
  const [templateId, setTemplateId] = useState(initialTemplateId ?? null);
  const [name, setName] = useState('');
  const [id, setId] = useState('');
  const [idTouched, setIdTouched] = useState(false);
  const [probeType, setProbeType] = useState('');
  const [typeTouched, setTypeTouched] = useState(false);
  const [values, setValues] = useState({});
  const [errors, setErrors] = useState({});
  const [scratchType, setScratchType] = useState('synthetic');
  const [def, setDef] = useState(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);

  // passo 3
  const [preview, setPreview] = useState(null);
  const [sample, setSample] = useState('{\n  "value": 42\n}');
  const [dataField, setDataField] = useState('');
  const [senderMode, setSenderMode] = useState('probe');
  const [senderCustom, setSenderCustom] = useState('');
  const [engine, setEngine] = useState('drools');
  const [rule, setRule] = useState(null);           // {field, operator, threshold, name, fileName, drl}
  const [ruleMsg, setRuleMsg] = useState(null);     // {type, text, errors?}

  // passo 4
  const [deployment, setDeployment] = useState('local');
  const [autoStart, setAutoStart] = useState(false);
  const [startNow, setStartNow] = useState(true);

  const template = useMemo(() => catalog.find((t) => t.id === templateId), [catalog, templateId]);
  const scratch = templateId === SCRATCH.id;
  const scratchAdapter = sources.find((s) => s.type === scratchType);
  const specs = scratch
    ? (scratchType === INGEST_ONLY
      ? [{ name: 'path', type: 'string', required: true, label: 'Ingest path', description: 'POST :8282/ingest/<path>' },
         { name: 'authToken', type: 'secret', label: 'Bearer token', description: 'Empty = open endpoint' }]
      : scratchAdapter?.params ?? [])
    : template?.params ?? [];
  const hasSource = scratch ? scratchType !== INGEST_ONLY : !!template?.sourceType;
  const exportable = scratch ? !!scratchAdapter?.edgeSupported && scratchType !== INGEST_ONLY : !!template?.exportable;

  // Valori iniziali quando cambia template o tipo di sorgente
  useEffect(() => {
    setValues(defaultsOf(specs));
    setErrors({});
    if (template && !name) setName(template.title);
  }, [templateId, scratchType]); // eslint-disable-line react-hooks/exhaustive-deps

  // id e probeType proposti dal nome finché non vengono modificati a mano
  useEffect(() => {
    if (!idTouched) setId(slug(name));
    // Con il nome proposto dal template si tiene il probeType del template (le regole esistenti lo usano).
    if (!typeTouched) setProbeType(template && name === template.title && template.probe?.probeType
      ? template.probe.probeType : probeTypeFor(name) || (template?.probe?.probeType ?? ''));
  }, [name]); // eslint-disable-line react-hooks/exhaustive-deps

  const idError = !id ? 'Required'
    : !/^[A-Za-z0-9][A-Za-z0-9._-]*$/.test(id) ? 'Letters, digits, “.”, “_”, “-”'
    : existingIds.includes(id) ? 'Already used by another probe' : null;

  // ── passi ────────────────────────────────────────────────────────────────

  const toSource = () => {
    if (idError || !probeType.trim()) { setError(idError ? `Probe id: ${idError}` : 'Probe type is required'); return; }
    setError(null);
    setStep(1);
  };

  const toEvent = async () => {
    const errs = validateParams(specs, values);
    setErrors(errs);
    if (Object.keys(errs).length) return;
    setBusy(true);
    setError(null);
    try {
      let d;
      if (scratch) {
        const params = cleanParams(specs, values);
        d = {
          id, name, probeType,
          broker: { url: 'local', topic: 'DROOLS-InstanceOne' },
          eventTemplate: { name: `${probeType.replace(/^Concern|Probe$/g, '') || 'Probe'}Event`, cepType: 'DROOLS', senderId: '${probe.id}', dataField: '${payload.value}' },
          buffer: { enabled: true },
        };
        if (scratchType === INGEST_ONLY) {
          d.ingest = { enabled: true, path: params.path, authToken: params.authToken, payloadMode: 'passthrough' };
        } else {
          d.source = { type: scratchType, config: params };
        }
      } else {
        d = await probesApi.instantiate(templateId, { params: cleanParams(specs, values), id, name, probeType, dryRun: true });
      }
      setDef(d);
      setDataField(d.eventTemplate?.dataField ?? '');
      const st = d.eventTemplate?.senderId ?? '${probe.id}';
      setSenderMode(st === '${probe.id}' ? 'probe' : st === '${node}' ? 'node' : 'custom');
      setSenderCustom(st);
      setEngine((d.eventTemplate?.cepType ?? 'DROOLS').toUpperCase() === 'ESPER' ? 'esper' : 'drools');
      setPreview(null);
      setRule(null);
      setRuleMsg(null);
      setStep(2);
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  /** Definizione con le scelte del passo 3 e 4 applicate. */
  const currentDef = (overrides = {}) => {
    const eng = CEP_ENGINES.find((x) => x.key === engine);
    const sender = senderMode === 'probe' ? '${probe.id}' : senderMode === 'node' ? '${node}' : senderCustom;
    return {
      ...def,
      id, name, probeType,
      deployment,
      autoStart: deployment === 'local' ? autoStart : false,
      broker: { ...(def?.broker ?? {}), url: def?.broker?.url ?? 'local', topic: eng.topic },
      eventTemplate: { ...(def?.eventTemplate ?? {}), dataField: dataField || undefined, senderId: sender || '${probe.id}', cepType: eng.cepType },
      ...overrides,
    };
  };

  const samplePayload = () => {
    if (hasSource) return undefined;
    const o = JSON.parse(sample);
    if (typeof o !== 'object' || Array.isArray(o)) throw new Error('Sample payload must be a JSON object');
    return o;
  };

  const tryIt = async (ruleOverride) => {
    setBusy(true);
    setError(null);
    try {
      const body = { definition: currentDef(), rule: ruleOverride ?? (rule ? { field: rule.field, operator: rule.operator, threshold: Number(rule.threshold) } : undefined) };
      // Per rigenerare la regola non si riesegue la sorgente: si riusa il payload già letto.
      if (ruleOverride && preview) body.samplePayload = preview.rawPayload;
      else body.samplePayload = samplePayload();
      const r = await probesApi.preview(body);
      setPreview(r);
      setRule({ ...r.rule });
      setRuleMsg(null);
    } catch (e) {
      setError(e instanceof SyntaxError ? 'Sample payload is not valid JSON' : errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  // Rigenera l'anteprima quando cambiano dataField, senderID o motore (se c'è già un risultato)
  useEffect(() => {
    if (!preview) return;
    const t = setTimeout(() => tryIt(rule ? { field: rule.field, operator: rule.operator, threshold: Number(rule.threshold) } : undefined), 400);
    return () => clearTimeout(t);
  }, [dataField, senderMode, senderCustom, engine]); // eslint-disable-line react-hooks/exhaustive-deps

  const regenerateRule = (patch) => {
    const next = { ...rule, ...patch };
    setRule(next);
    if (next.threshold === '' || Number.isNaN(Number(next.threshold))) return;
    tryIt({ field: next.field, operator: next.operator, threshold: Number(next.threshold) });
  };

  const validateRule = async () => {
    setRuleMsg({ type: 'info', text: 'Validating…' });
    try {
      const r = await rulesApi.validate(rule.drl);
      setRuleMsg(r.valid ? { type: 'success', text: 'Rule is valid' } : { type: 'error', text: 'Validation errors', errors: r.errors });
    } catch (e) {
      setRuleMsg({ type: 'error', text: errorMessage(e) });
    }
  };

  const saveRule = async () => {
    if (!window.confirm(`Save rule "${rule.name}" as ${rule.fileName}.drl in the Rules tab?` +
      '\nIf monitoring is running it is also loaded into the CEP engine.')) return;
    try {
      const r = await rulesApi.upload(rule.fileName, rule.drl);
      setRuleMsg({ type: 'success', text: `Saved as ${r.ruleName ?? rule.fileName}.drl${r.loadedDynamically ? ' and loaded into the engine' : ''}` });
    } catch (e) {
      setRuleMsg({ type: 'error', text: errorMessage(e) });
    }
  };

  const create = async () => {
    setBusy(true);
    setError(null);
    try {
      let st = await probesApi.create(currentDef());
      if (deployment === 'local' && startNow) st = await probesApi.start(st.id);
      onCreated(st, { exportNow: deployment === 'edge' });
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  // ── render ──────────────────────────────────────────────────────────────

  const categories = useMemo(() => {
    const m = new Map();
    catalog.forEach((t) => { if (!m.has(t.category)) m.set(t.category, []); m.get(t.category).push(t); });
    return [...m.entries()];
  }, [catalog]);

  return (
    <div className="probes-wizard">
      <ol className="probes-steps">
        {STEPS.map((s, i) => (
          <li key={s} className={i === step ? 'current' : i < step ? 'done' : ''}>
            <span className="probes-step-num">{i < step ? <Check size={13} /> : i + 1}</span>{s}
          </li>
        ))}
      </ol>

      {(template || scratch) && step > 0 && (
        <div className="probes-chips">
          <span className="probes-chip">Template: {scratch ? 'from scratch' : template.title}</span>
          <span className="probes-chip mono">{id}</span>
          <span className="probes-chip">{hasSource ? (scratch ? scratchType : template.sourceType) : 'HTTP ingest'}</span>
          {!exportable && <span className="probes-chip muted">not exportable to the edge yet</span>}
        </div>
      )}

      {error && (
        <div className="message-banner error"><XCircle size={18} /><span>{error}</span>
          <button onClick={() => setError(null)}>×</button></div>
      )}

      {/* ── 1. Template ── */}
      {step === 0 && (
        <div className="probes-wizard-body">
          <div className="probes-tpl-pick">
            {categories.map(([cat, items]) => (
              <div key={cat}>
                <div className="probes-cat">{cat}</div>
                <div className="probes-tpl-grid">
                  {items.map((t) => (
                    <button key={t.id} className={`probes-starter ${templateId === t.id ? 'active' : ''}`}
                            onClick={() => { setTemplateId(t.id); if (!idTouched && !name) setName(t.title); }}>
                      <strong>{t.title}</strong><span>{t.description}</span>
                    </button>
                  ))}
                </div>
              </div>
            ))}
            <div>
              <div className="probes-cat">Other</div>
              <div className="probes-tpl-grid">
                <button className={`probes-starter ${scratch ? 'active' : ''}`} onClick={() => setTemplateId(SCRATCH.id)}>
                  <strong>{SCRATCH.title}</strong><span>{SCRATCH.description}</span>
                </button>
              </div>
            </div>
          </div>
          <div className="probes-form-row">
            <div className="probes-field">
              <label>Name</label>
              <input className="rule-input" value={name} onChange={(e) => setName(e.target.value)} placeholder="Room temperature" />
            </div>
            <div className={`probes-field ${idError && id ? 'invalid' : ''}`}>
              <label>Probe id</label>
              <input className="rule-input mono" value={id} onChange={(e) => { setIdTouched(true); setId(e.target.value); }} />
              <small className={idError && id ? 'probes-error-text' : ''}>{idError && id ? idError : 'File name and default senderID'}</small>
            </div>
            <div className="probes-field">
              <label>Probe type</label>
              <input className="rule-input mono" value={probeType} onChange={(e) => { setTypeTouched(true); setProbeType(e.target.value); }} />
              <small>Goes into property.probeType; rules filter on it</small>
            </div>
          </div>
          <div className="editor-actions">
            <span className="probes-spacer" />
            <button className="btn-secondary" onClick={onCancel}>Cancel</button>
            <button className="btn-primary" onClick={toSource} disabled={!templateId}>Next <ArrowRight size={16} /></button>
          </div>
        </div>
      )}

      {/* ── 2. Source ── */}
      {step === 1 && (
        <div className="probes-wizard-body">
          {scratch && (
            <div className="probes-field">
              <label>Source type</label>
              <select className="rule-input" value={scratchType} onChange={(e) => setScratchType(e.target.value)}>
                {sources.map((s) => <option key={s.type} value={s.type}>{s.type} — {s.description}</option>)}
                <option value={INGEST_ONLY}>HTTP ingest only — external senders push events</option>
              </select>
            </div>
          )}
          {!scratch && template?.description && <p className="view-description">{template.description}</p>}
          <div className="probes-param-grid">
            {specs.length ? specs.map((s) => (
              <ParamField key={s.name} spec={s} value={values[s.name]} error={errors[s.name]}
                          onChange={(v) => setValues((x) => ({ ...x, [s.name]: v }))} />
            )) : <div className="probes-muted">This source has no parameters.</div>}
          </div>
          <div className="editor-actions">
            {!initialTemplateId || step > 1
              ? <button className="btn-secondary" onClick={() => setStep(0)}><ArrowLeft size={16} /> Back</button>
              : <button className="btn-secondary" onClick={() => setStep(0)}><ArrowLeft size={16} /> Change template</button>}
            <span className="probes-spacer" />
            <button className="btn-secondary" onClick={onCancel}>Cancel</button>
            <button className="btn-primary" onClick={toEvent} disabled={busy}>
              {busy ? <RefreshCw size={16} className="spinning" /> : null} Next <ArrowRight size={16} />
            </button>
          </div>
        </div>
      )}

      {/* ── 3. Event ── */}
      {step === 2 && def && (
        <div className="probes-wizard-body">
          <div className="probes-event-grid">
            <div className="chart-card">
              <div className="probes-card-head">
                <h3>{hasSource ? 'Test payload' : 'Sample payload'}</h3>
                <button className="btn-secondary" onClick={() => tryIt()} disabled={busy}>
                  {busy ? <RefreshCw size={15} className="spinning" /> : <FlaskConical size={15} />} Try
                </button>
              </div>
              {!hasSource && (
                <textarea className="rule-input mono" rows={5} value={sample} onChange={(e) => setSample(e.target.value)} />
              )}
              {preview ? (
                <>
                  <table className="probes-mini-table probes-fields">
                    <tbody>
                      {preview.fields.map((f) => {
                        const ph = `\${${f.path}}`;
                        return (
                          <tr key={f.path} className={dataField === ph ? 'chosen' : ''}>
                            <td className="mono">{f.path.replace(/^payload\./, '')}</td>
                            <td className="mono probes-ellipsis" title={String(f.value)}>{String(f.value)}</td>
                            <td><button className="probes-link" onClick={() => setDataField(ph)}>{dataField === ph ? '= data' : '→ data'}</button></td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                  <p className="probes-muted">{preview.notes.join(' · ')}</p>
                </>
              ) : <p className="probes-muted">{hasSource ? 'Runs the source once; nothing is published.' : 'Edit the sample and press Try; nothing is published.'}</p>}
            </div>

            <div className="chart-card">
              <h3>ConcernBaseEvent</h3>
              {preview ? (
                <dl className="probes-facts">
                  <dt>name</dt><dd className="mono">{preview.event.name}</dd>
                  <dt>senderID</dt><dd className="mono">{preview.event.senderID}</dd>
                  <dt>data</dt><dd className="mono">{preview.event.data}</dd>
                  <dt>cepType</dt><dd className="mono">{preview.event.cepType}</dd>
                  <dt>topic</dt><dd className="mono">{preview.topic}</dd>
                  <dt>property</dt><dd className="mono probes-prop">{JSON.stringify(preview.property)}</dd>
                </dl>
              ) : <div className="no-data">Press Try</div>}
            </div>

            <div className="chart-card">
              <h3>Example rule</h3>
              {rule ? (
                <>
                  <div className="probes-rule-ctrl">
                    <select className="rule-input mono" value={rule.field} onChange={(e) => regenerateRule({ field: e.target.value })}>
                      {preview.fields.filter((f) => f.type === 'number').map((f) => <option key={f.path} value={f.path}>{f.path}</option>)}
                      {!preview.fields.some((f) => f.path === rule.field) && <option value={rule.field}>{rule.field}</option>}
                    </select>
                    <select className="rule-input" value={rule.operator} onChange={(e) => regenerateRule({ operator: e.target.value })}>
                      {OPERATORS.map((o) => <option key={o}>{o}</option>)}
                    </select>
                    <input className="rule-input" type="number" step="any" value={rule.threshold}
                           onChange={(e) => setRule((r) => ({ ...r, threshold: e.target.value }))}
                           onBlur={(e) => regenerateRule({ threshold: e.target.value })} />
                  </div>
                  <pre className="code-viewer probes-drl">{rule.drl}</pre>
                  {ruleMsg && (
                    <div className={`probes-rule-msg ${ruleMsg.type}`}>
                      {ruleMsg.text}
                      {ruleMsg.errors && <ul>{ruleMsg.errors.map((x, i) => <li key={i}>{x}</li>)}</ul>}
                    </div>
                  )}
                  <div className="editor-actions">
                    <button className="btn-secondary" onClick={validateRule}><CheckCircle size={15} /> Validate</button>
                    <button className="btn-secondary" onClick={saveRule}><Save size={15} /> Save to Rules</button>
                  </div>
                </>
              ) : <div className="no-data">Generated after Try</div>}
            </div>
          </div>

          <div className="probes-form-row">
            <div className="probes-field">
              <label>Data field</label>
              <input className="rule-input mono" value={dataField} onChange={(e) => setDataField(e.target.value)} placeholder="${payload.value}" />
              <small>ConcernBaseEvent.data; empty = whole payload as JSON</small>
            </div>
            <div className="probes-field">
              <label>senderID</label>
              <select className="rule-input" value={senderMode} onChange={(e) => setSenderMode(e.target.value)}>
                <option value="probe">Probe id ({id}) — violations per probe</option>
                <option value="node">Node id — violations per node</option>
                <option value="custom">Custom expression</option>
              </select>
              {senderMode === 'custom' && (
                <input className="rule-input mono" value={senderCustom} onChange={(e) => setSenderCustom(e.target.value)} />
              )}
            </div>
            <div className="probes-field">
              <label>CEP engine</label>
              <select className="rule-input" value={engine} onChange={(e) => setEngine(e.target.value)}>
                {CEP_ENGINES.map((x) => <option key={x.key} value={x.key}>{x.label}</option>)}
              </select>
              <small>Sets topic and cepType together</small>
            </div>
          </div>

          <div className="editor-actions">
            <button className="btn-secondary" onClick={() => setStep(1)}><ArrowLeft size={16} /> Back</button>
            <span className="probes-spacer" />
            <button className="btn-secondary" onClick={onCancel}>Cancel</button>
            <button className="btn-primary" onClick={() => setStep(3)}>Next <ArrowRight size={16} /></button>
          </div>
        </div>
      )}

      {/* ── 4. Destination ── */}
      {step === 3 && (
        <div className="probes-wizard-body">
          <div className="probes-radio-row">
            <label className={`probes-radio big ${deployment === 'local' ? 'active' : ''}`}>
              <input type="radio" checked={deployment === 'local'} onChange={() => setDeployment('local')} />
              <span><strong><Play size={15} /> Run here</strong>
                <small>Runs in this monitor and publishes to the embedded broker (“local”).</small></span>
            </label>
            <label className={`probes-radio big ${deployment === 'edge' ? 'active' : ''} ${!exportable ? 'disabled' : ''}`}>
              <input type="radio" disabled={!exportable} checked={deployment === 'edge'} onChange={() => setDeployment('edge')} />
              <span><strong><Package size={15} /> Export only</strong>
                <small>{exportable
                  ? 'Saved but never started here: preview and export to an edge node (Docker or JAR).'
                  : 'Not available: this source cannot run on the edge runtime yet.'}</small></span>
            </label>
          </div>
          {deployment === 'local' && (
            <div className="probes-form-row">
              <label className="probes-check"><input type="checkbox" checked={startNow} onChange={(e) => setStartNow(e.target.checked)} /> Start now</label>
              <label className="probes-check"><input type="checkbox" checked={autoStart} onChange={(e) => setAutoStart(e.target.checked)} /> Start automatically with the monitor</label>
            </div>
          )}
          {deployment === 'edge' && (
            <p className="view-description">After saving, the export dialog opens: there you set the broker address reachable from the node.</p>
          )}
          <div className="editor-actions">
            <button className="btn-secondary" onClick={() => setStep(2)}><ArrowLeft size={16} /> Back</button>
            <span className="probes-spacer" />
            <button className="btn-secondary" onClick={onCancel}>Cancel</button>
            <button className="btn-primary" onClick={create} disabled={busy}>
              {busy ? <RefreshCw size={16} className="spinning" /> : <Save size={16} />}
              {deployment === 'edge' ? ' Save and export' : ' Create probe'}
            </button>
          </div>
        </div>
      )}
    </div>
  );
}

export default ProbeWizard;
