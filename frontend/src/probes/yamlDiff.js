/**
 * Differenze riga per riga (LCS) tra due testi, per mostrare le modifiche a una definizione YAML
 * prima del salvataggio. Le definizioni sono piccole: O(n·m) è sufficiente.
 *
 * @returns {{type: 'same'|'add'|'del', text: string}[]}
 */
export function diffLines(before, after) {
  const a = (before ?? '').replace(/\r\n/g, '\n').split('\n');
  const b = (after ?? '').replace(/\r\n/g, '\n').split('\n');
  const n = a.length, m = b.length;
  const lcs = Array.from({ length: n + 1 }, () => new Int32Array(m + 1));
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      lcs[i][j] = a[i] === b[j] ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
    }
  }
  const out = [];
  let i = 0, j = 0;
  while (i < n && j < m) {
    if (a[i] === b[j]) { out.push({ type: 'same', text: a[i] }); i++; j++; }
    else if (lcs[i + 1][j] >= lcs[i][j + 1]) { out.push({ type: 'del', text: a[i++] }); }
    else { out.push({ type: 'add', text: b[j++] }); }
  }
  while (i < n) out.push({ type: 'del', text: a[i++] });
  while (j < m) out.push({ type: 'add', text: b[j++] });
  return out;
}

/** Riduce le righe invariate lontane dalle modifiche a un segnaposto "…". */
export function withContext(ops, context = 3) {
  const keep = ops.map(() => false);
  ops.forEach((op, k) => {
    if (op.type !== 'same') {
      for (let d = -context; d <= context; d++) if (ops[k + d]) keep[k + d] = true;
    }
  });
  const out = [];
  let skipped = 0;
  ops.forEach((op, k) => {
    if (keep[k]) {
      if (skipped) { out.push({ type: 'skip', text: `… ${skipped} unchanged line${skipped > 1 ? 's' : ''}` }); skipped = 0; }
      out.push(op);
    } else skipped++;
  });
  if (skipped) out.push({ type: 'skip', text: `… ${skipped} unchanged line${skipped > 1 ? 's' : ''}` });
  return out;
}

export const hasChanges = (ops) => ops.some((op) => op.type !== 'same');
