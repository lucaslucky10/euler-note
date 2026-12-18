// Ink geometry shared by the screen client (local echo) and the PDF app.
// Must stay in sync with host/pdfstore.py (pressure_width, ink_runs) so exported PDFs
// look exactly like the screen.

export function pressureWidth(base, p, tool) {
  if (tool === 'hl') return base;
  p = Math.min(1, Math.max(0, p));
  if (tool === 'pencil') return base * (0.5 + 0.5 * p);   // colored pencil (tablet app)
  return base * (0.3 + 0.7 * Math.pow(p, 0.8));
}

// Colored pencil away from the tablet: drawn solid, a little lighter (the tablet adds the paper grain).
// Same as pencil_rgb in host/pdfstore.py.
export function pencilColor(hex) {
  const h = String(hex || '#000000').replace('#', '');
  const ch = (i) => Math.round(parseInt(h.slice(i, i + 2), 16) + (255 - parseInt(h.slice(i, i + 2), 16)) * 0.22);
  return `rgb(${ch(0)},${ch(2)},${ch(4)})`;
}

// pts: flat [x, y, p, x, y, p, ...]. Returns [[width, [x0, y0, x1, y1, ...]], ...]
export function inkRuns(pts, base, tool) {
  const n = Math.floor(pts.length / 3);
  if (n === 0) return [];
  const ws = new Array(n);
  for (let i = 0; i < n; i++) ws[i] = pressureWidth(base, pts[3 * i + 2], tool);
  if (n === 1) return [[ws[0], [pts[0], pts[1], pts[0], pts[1]]]];
  const step = Math.max(base * 0.08, 0.05);
  const runs = [];
  let curW = null, cur = null;
  for (let i = 0; i < n - 1; i++) {
    let w = Math.round(((ws[i] + ws[i + 1]) / 2) / step) * step;
    if (w < step) w = step;
    if (w !== curW) {
      if (cur) runs.push([curW, cur]);
      curW = w; cur = [pts[3 * i], pts[3 * i + 1]];
    }
    cur.push(pts[3 * (i + 1)], pts[3 * (i + 1) + 1]);
  }
  runs.push([curW, cur]);
  return runs;
}

export function strokePath(ctx, runs) {
  for (const [w, xy] of runs) {
    ctx.lineWidth = w;
    ctx.beginPath();
    ctx.moveTo(xy[0], xy[1]);
    for (let i = 2; i < xy.length; i += 2) ctx.lineTo(xy[i], xy[i + 1]);
    ctx.stroke();
  }
}

// Draw a whole stroke {tool, c, w, pts} in the current transform.
export function drawStroke(ctx, s) {
  ctx.save();
  ctx.lineCap = 'round';
  ctx.lineJoin = 'round';
  ctx.strokeStyle = s.tool === 'pencil' ? pencilColor(s.c) : s.c;
  if (s.tool === 'hl') {
    ctx.globalAlpha = 0.35;
    ctx.globalCompositeOperation = 'multiply';
  }
  strokePath(ctx, s._runs || (s._runs = inkRuns(s.pts, s.w, s.tool)));
  ctx.restore();
}

// Draw only the newest segment of a live stroke (opaque pens), for minimum latency.
export function drawSegment(ctx, s, i) {
  const p = s.pts;
  const a = 3 * (i - 1), b = 3 * i;
  const w = (pressureWidth(s.w, p[a + 2], s.tool) + pressureWidth(s.w, p[b + 2], s.tool)) / 2;
  ctx.lineCap = 'round';
  ctx.strokeStyle = s.c;
  ctx.lineWidth = w;
  ctx.beginPath();
  ctx.moveTo(p[a], p[a + 1]);
  ctx.lineTo(p[b], p[b + 1]);
  ctx.stroke();
}

// Fill wide gaps between samples with points on a smooth curve (Catmull-Rom), so a stroke whose
// samples arrived sparsely (pen through the laptop screen over Wi-Fi) is round, not angular.
// pts = [x, y, p, ...] in page points; gaps longer than maxGap get points about every `step`.
export function fillGaps(pts, maxGap = 2.0, step = 1.2) {
  const n = pts.length / 3;
  if (n < 3) return pts;
  const out = [];
  const X = (i) => pts[3 * Math.min(n - 1, Math.max(0, i))];
  const Y = (i) => pts[3 * Math.min(n - 1, Math.max(0, i)) + 1];
  for (let i = 0; i < n - 1; i++) {
    const x1 = X(i), y1 = Y(i), x2 = X(i + 1), y2 = Y(i + 1);
    out.push(x1, y1, pts[3 * i + 2]);
    const L = Math.hypot(x2 - x1, y2 - y1);
    if (L <= maxGap) continue;
    const k = Math.min(40, Math.ceil(L / step));
    const x0 = X(i - 1), y0 = Y(i - 1), x3 = X(i + 2), y3 = Y(i + 2);
    const p1 = pts[3 * i + 2], p2 = pts[3 * i + 5];
    for (let j = 1; j < k; j++) {
      const t = j / k, t2 = t * t, t3 = t2 * t;
      const x = 0.5 * (2 * x1 + (x2 - x0) * t + (2 * x0 - 5 * x1 + 4 * x2 - x3) * t2 + (3 * x1 - x0 - 3 * x2 + x3) * t3);
      const y = 0.5 * (2 * y1 + (y2 - y0) * t + (2 * y0 - 5 * y1 + 4 * y2 - y3) * t2 + (3 * y1 - y0 - 3 * y2 + y3) * t3);
      out.push(Math.round(x * 100) / 100, Math.round(y * 100) / 100, Math.round((p1 + (p2 - p1) * t) * 1000) / 1000);
    }
  }
  out.push(pts[3 * n - 3], pts[3 * n - 2], pts[3 * n - 1]);
  return out;
}
