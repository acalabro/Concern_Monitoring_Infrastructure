import React from 'react';

/** Campo di form generato da uno ParamSpec (schema di un template o di una sorgente). */
export function ParamField({ spec, value, onChange, error }) {
  const id = `param-${spec.name}`;
  const label = spec.label || spec.name;
  const hint = [spec.description, spec.unit && `unit: ${spec.unit}`,
    spec.min != null && `min ${spec.min}`, spec.max != null && `max ${spec.max}`].filter(Boolean).join(' · ');
  let input;
  switch (spec.type) {
    case 'boolean':
      input = (
        <label className="probes-check">
          <input id={id} type="checkbox" checked={!!value} onChange={(e) => onChange(e.target.checked)} />
          {label}
        </label>
      );
      break;
    case 'enum':
      input = (
        <select id={id} className="rule-input" value={value ?? ''} onChange={(e) => onChange(e.target.value)}>
          {!spec.required && <option value="">—</option>}
          {(spec.options || []).map((o) => <option key={o} value={o}>{o}</option>)}
        </select>
      );
      break;
    case 'integer':
    case 'number':
      input = (
        <input id={id} className="rule-input" type="number" value={value ?? ''}
               step={spec.type === 'integer' ? 1 : 'any'} min={spec.min ?? undefined} max={spec.max ?? undefined}
               onChange={(e) => onChange(e.target.value === '' ? '' : Number(e.target.value))} />
      );
      break;
    case 'map':
      input = (
        <textarea id={id} className="rule-input mono" rows={3} placeholder='{"Header": "value"}'
                  value={typeof value === 'string' ? value : value ? JSON.stringify(value) : ''}
                  onChange={(e) => onChange(e.target.value)} />
      );
      break;
    default:
      input = (
        <input id={id} className={`rule-input ${['path', 'url'].includes(spec.type) ? 'mono' : ''}`}
               type={spec.type === 'secret' ? 'password' : 'text'} value={value ?? ''}
               autoComplete={spec.type === 'secret' ? 'new-password' : 'off'}
               onChange={(e) => onChange(e.target.value)} />
      );
  }
  return (
    <div className={`probes-field ${error ? 'invalid' : ''}`}>
      {spec.type !== 'boolean' && <label htmlFor={id}>{label}{spec.required && <span className="probes-req"> *</span>}</label>}
      {input}
      {error ? <small className="probes-error-text">{error}</small> : hint && <small>{hint}</small>}
    </div>
  );
}

/** Valori iniziali dai default dello schema. */
export const defaultsOf = (specs) => Object.fromEntries((specs || []).map((s) => [s.name, s.defaultValue ?? (s.type === 'boolean' ? false : '')]));

/** Errori lato client (obbligatori, min/max, JSON delle mappe); il server rivalida. */
export function validateParams(specs, values) {
  const errors = {};
  for (const s of specs || []) {
    const v = values[s.name];
    const empty = v === undefined || v === null || v === '';
    if (s.required && empty) { errors[s.name] = 'Required'; continue; }
    if (empty) continue;
    if ((s.type === 'integer' || s.type === 'number') && Number.isNaN(Number(v))) errors[s.name] = 'Must be a number';
    else if (s.type === 'integer' && !Number.isInteger(Number(v))) errors[s.name] = 'Must be an integer';
    else if (s.min != null && Number(v) < s.min) errors[s.name] = `Must be ≥ ${s.min}`;
    else if (s.max != null && Number(v) > s.max) errors[s.name] = `Must be ≤ ${s.max}`;
    if (s.type === 'map' && typeof v === 'string') {
      try { const o = JSON.parse(v); if (typeof o !== 'object' || Array.isArray(o)) throw new Error(); }
      catch { errors[s.name] = 'Must be a JSON object'; }
    }
  }
  return errors;
}

/** Converte i valori del form per l'invio (mappe da testo JSON, campi vuoti omessi). */
export function cleanParams(specs, values) {
  const out = {};
  for (const s of specs || []) {
    let v = values[s.name];
    if (v === '' || v === undefined || v === null) continue;
    if (s.type === 'map' && typeof v === 'string') v = JSON.parse(v);
    out[s.name] = v;
  }
  return out;
}
