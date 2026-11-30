import React, { useMemo } from 'react';
import { ArrowRight, Package, Trash2 } from 'lucide-react';

/**
 * Catalogo: template di serie e utente raggruppati per categoria. "Use" apre il wizard
 * al passo 2 con i parametri del template precompilati.
 */
function ProbeCatalog({ catalog, isAdmin, onUse, onDelete }) {
  const groups = useMemo(() => {
    const m = new Map();
    catalog.forEach((t) => { if (!m.has(t.category)) m.set(t.category, []); m.get(t.category).push(t); });
    return [...m.entries()];
  }, [catalog]);

  if (!catalog.length) return <div className="no-data">The template catalog is empty</div>;

  return (
    <div className="probes-catalog">
      {groups.map(([cat, items]) => (
        <section key={cat}>
          <h3 className="probes-cat">{cat}</h3>
          <div className="probes-card-grid">
            {items.map((t) => (
              <div key={t.id} className="probes-tpl-card">
                <div className="probes-tpl-head">
                  <strong>{t.title}</strong>
                  <span className="probes-tpl-badges">
                    {t.origin === 'user' && <span className="badge probes-auto">mine</span>}
                    {t.exportable
                      ? <span className="badge badge-success" title="Runs on the edge runtime"><Package size={11} /> exportable</span>
                      : <span className="badge badge-inactive" title="Runs only inside a Concern for now">local only</span>}
                  </span>
                </div>
                <p>{t.description}</p>
                <div className="probes-tpl-foot">
                  <span className="mono">{t.sourceType ?? (t.ingest ? 'http ingest' : '—')}</span>
                  <span className="probes-muted">v{t.version} · {t.params.length} param{t.params.length === 1 ? '' : 's'}</span>
                  <span className="probes-spacer" />
                  {isAdmin && t.origin === 'user' && (
                    <button className="btn-icon btn-danger" title="Delete template" onClick={() => onDelete(t)}><Trash2 size={15} /></button>
                  )}
                  {isAdmin && (
                    <button className="btn-secondary probes-use" onClick={() => onUse(t)}>Use <ArrowRight size={15} /></button>
                  )}
                </div>
              </div>
            ))}
          </div>
        </section>
      ))}
    </div>
  );
}

export default ProbeCatalog;
