import React, { useMemo, useState } from 'react';
import { CheckCircle, GitCompare, RefreshCw, Save, XCircle } from 'lucide-react';
import { probesApi, errorMessage } from './api';
import { diffLines, hasChanges, withContext } from './yamlDiff';

/**
 * Editor YAML di una definizione di probe.
 *  - mode "edit": mostra le differenze rispetto all'originale prima di salvare (PUT).
 *  - mode "create" (nuova, clonata, importata): crea con POST; opzionalmente avvia subito.
 * Una probe creata non parte da sola: va avviata (o spuntando "Start after creating").
 */
function ProbeEditor({ mode, probeId, title, initialText, originalText, onCancel, onSaved }) {
  const [text, setText] = useState(initialText ?? '');
  const [step, setStep] = useState('edit');          // edit | review
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState(null);
  const [startAfter, setStartAfter] = useState(false);

  const ops = useMemo(() => (mode === 'edit' ? diffLines(originalText, text) : []), [mode, originalText, text]);
  const changed = mode !== 'edit' || hasChanges(ops);

  const save = async () => {
    setSaving(true);
    setError(null);
    try {
      let status;
      if (mode === 'edit') {
        status = await probesApi.updateYaml(probeId, text);
      } else {
        status = await probesApi.createYaml(text);
        if (startAfter && status?.deployment !== 'edge') status = await probesApi.start(status.id);
      }
      onSaved(status);
    } catch (err) {
      setError(errorMessage(err, 'Save failed'));
      setStep('edit');
    } finally {
      setSaving(false);
    }
  };

  return (
    <div className="probes-editor">
      {title && <h3>{title}</h3>}
      {error && (
        <div className="message-banner error">
          <XCircle size={18} /><span>{error}</span>
          <button onClick={() => setError(null)}>×</button>
        </div>
      )}

      {step === 'edit' ? (
        <textarea
          className="rule-textarea probes-yaml"
          rows={22}
          value={text}
          spellCheck={false}
          onChange={(e) => setText(e.target.value)}
        />
      ) : (
        <div className="probes-diff">
          {withContext(ops).map((op, i) => (
            <div key={i} className={`probes-diff-line ${op.type}`}>
              <span className="probes-diff-sign">{op.type === 'add' ? '+' : op.type === 'del' ? '−' : ' '}</span>
              {op.text || ' '}
            </div>
          ))}
        </div>
      )}

      <div className="editor-actions">
        {mode !== 'edit' && (
          <label className="probes-check">
            <input type="checkbox" checked={startAfter} onChange={(e) => setStartAfter(e.target.checked)} />
            Start after creating
          </label>
        )}
        <span className="probes-spacer" />
        <button className="btn-secondary" onClick={step === 'review' ? () => setStep('edit') : onCancel} disabled={saving}>
          {step === 'review' ? 'Back to editor' : 'Cancel'}
        </button>
        {mode === 'edit' && step === 'edit' ? (
          <button className="btn-primary" onClick={() => setStep('review')} disabled={!changed}>
            <GitCompare size={18} /> {changed ? 'Review changes' : 'No changes'}
          </button>
        ) : (
          <button className="btn-primary" onClick={save} disabled={saving || !text.trim()}>
            {saving ? <><RefreshCw size={18} className="spinning" /> Saving…</>
              : mode === 'edit' ? <><CheckCircle size={18} /> Save changes</>
              : <><Save size={18} /> Create probe</>}
          </button>
        )}
      </div>
      {mode === 'edit' && step === 'review' && (
        <p className="view-description">If the probe is running it is restarted with the new definition; counters and log are kept.</p>
      )}
    </div>
  );
}

export default ProbeEditor;
