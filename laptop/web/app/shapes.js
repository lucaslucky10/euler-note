// "Draw and hold": a rough line, triangle, rectangle, circle or ellipse becomes a clean one, any other
// large stroke a clean curve. Port of the tablet app's Shapes.kt and CurveFit.kt (same rules, same thresholds).
//
// Points are flat arrays [x, y, p, x, y, p, ...] in page points. A stroke is the notes' own object:
// { id, pg, tool, w, pts, ... } (tool "img" / "cover" = not ink).
//
// A fit is { kind, pts, base, box: [x0, y0, x1, y1], hold: [x, y], moved }:
//   kind  "line" | "triangle" | "rect" (also tilted) | "quad" | "circle" | "ellipse" | "curve"
//   pts   the clean stroke as it is now (adjust() replaces it); base = as it was made; every pressure is 0.5
//   hold  where the pen rested when the shape snapped; moved = the pen has left that place
// The highlighter only accepts kind "line" (and no fitCurve), as on the tablet.

const P = 0.5;
const { abs, max, min, hypot, atan2, cos, sin, acos, round, ceil, trunc, sign, PI } = Math;
const clamp = (v, lo, hi) => (v < lo ? lo : v > hi ? hi : v);
const deg = (r) => (r * 180) / PI;

/** rectStroke(x0, y0, x1, y1) -> pts of an upright rectangle (5 points, closed) */
export function rectStroke(x0, y0, x1, y1) { return [x0, y0, P, x1, y0, P, x1, y1, P, x0, y1, P, x0, y0, P]; }

/** ellipseStroke(x0, y0, x1, y1) -> pts of the ellipse inside that box (closed) */
export function ellipseStroke(x0, y0, x1, y1) {
  const cx = (x0 + x1) / 2, cy = (y0 + y1) / 2, rx = abs(x1 - x0) / 2, ry = abs(y1 - y0) / 2;
  const n = clamp(round((rx + ry) * 3), 72, 360);       // about one point per page unit, never fewer than 72
  const out = [];
  for (let i = 0; i <= n; i++) { const t = (i / n) * 2 * PI; out.push(cx + rx * cos(t), cy + ry * sin(t), P); }
  return out;
}

/** snapLine(ax, ay, bx, by, tol = 4) -> [x, y]: the end of a line from a, pulled onto horizontal / vertical /
 *  45 degrees when it is within `tol` degrees. (The straight-line pen uses 4, adjust() uses 3.) */
export function snapLine(ax, ay, bx, by, tol = 4) {
  const dx = bx - ax, dy = by - ay, l = hypot(dx, dy);
  if (l < 1) return [bx, by];
  const ang = atan2(dy, dx), step = PI / 4, near = round(ang / step) * step;
  if (abs(ang - near) > (tol * PI) / 180) return [bx, by];
  return [ax + l * cos(near), ay + l * sin(near)];
}

function boxOf(pts) {
  let x0 = Infinity, y0 = Infinity, x1 = -Infinity, y1 = -Infinity;
  for (let k = 0; k + 1 < pts.length; k += 3) {
    x0 = min(x0, pts[k]); x1 = max(x1, pts[k]); y0 = min(y0, pts[k + 1]); y1 = max(y1, pts[k + 1]);
  }
  return [x0, y0, x1, y1];
}

function makeFit(kind, pts, drawn, hold) {
  const n = drawn.length;
  return { kind, pts, base: pts, box: boxOf(pts), hold: hold ? [hold[0], hold[1]] : [drawn[n - 3], drawn[n - 2]], moved: false };
}

/** recognize(pts, hold?) -> fit | null. hold = [x, y] where the pen rests (default: the last point).
 *
 *  A line, a triangle, a rectangle (also a tilted one), another four-sided shape, a circle or an ellipse.
 *  Closed strokes: the loop is cut where its two ends meet (the ends may overshoot or stop a little short),
 *  its corners are found, a straight line is fitted to the writing between two corners and neighbouring
 *  lines are intersected, so rounded or wobbly corners still give exact ones. Whether it is a polygon or
 *  an ellipse is decided by which of the two fits the stroke better. */
export function recognize(pts, hold) {
  const r = recognizeShape(pts);
  return r && makeFit(r.kind, r.pts, pts, hold);
}

function recognizeShape(pts) {
  const n = trunc(pts.length / 3);
  if (n < 6) return null;
  let [x0, y0, x1, y1] = boxOf(pts);
  let len = 0;
  const cum = new Float64Array(n);
  for (let i = 1; i < n; i++) { len += hypot(pts[3 * i] - pts[3 * i - 3], pts[3 * i + 1] - pts[3 * i - 2]); cum[i] = len; }
  const diag = hypot(x1 - x0, y1 - y0);
  if (diag < 12) return null;
  const ax = pts[0], ay = pts[1], bx = pts[3 * n - 3], by = pts[3 * n - 2], chord = hypot(bx - ax, by - ay);
  if (chord > 0.85 * len) {
    let dev = 0;
    for (let i = 1; i < n - 1; i++) dev = max(dev, abs((bx - ax) * (ay - pts[3 * i + 1]) - (ax - pts[3 * i]) * (by - ay)) / chord);
    if (dev < max(1.5, chord * 0.06)) { const e = snapLine(ax, ay, bx, by); return { kind: 'line', pts: [ax, ay, P, e[0], e[1], P] }; }
  }
  if (len < 1.9 * max(x1 - x0, y1 - y0) || min(x1 - x0, y1 - y0) < 5) return null;
  // ---- where the loop closes: the nearest pair of (a point of the first fifth, a point of the last fifth)
  let bi = 0, bj = n - 1, best = Infinity;
  for (let i = 0; i < n && cum[i] <= 0.2 * len; i++) {
    for (let j = n - 1; j > i && cum[j] >= 0.8 * len; j--) {
      const d = hypot(pts[3 * i] - pts[3 * j], pts[3 * i + 1] - pts[3 * j + 1]) + 0.12 * (cum[i] + len - cum[j]);   // prefers cutting little off
      if (d < best) { best = d; bi = i; bj = j; }
    }
  }
  if (hypot(pts[3 * bi] - pts[3 * bj], pts[3 * bi + 1] - pts[3 * bj + 1]) > 0.22 * diag) return null;
  const q = resampleClosed(pts, bi, bj, 96), m = q.length / 2;
  x0 = Infinity; y0 = Infinity; x1 = -Infinity; y1 = -Infinity;
  for (let k = 0; k < m; k++) { x0 = min(x0, q[2 * k]); x1 = max(x1, q[2 * k]); y0 = min(y0, q[2 * k + 1]); y1 = max(y1, q[2 * k + 1]); }
  const w = x1 - x0, h = y1 - y0;
  if (w < 5 || h < 5) return null;
  const cx = (x0 + x1) / 2, cy = (y0 + y1) / 2, rx = w / 2, ry = h / 2;
  let eErr = 0;
  for (let k = 0; k < m; k++) eErr += abs(hypot((q[2 * k] - cx) / rx, (q[2 * k + 1] - cy) / ry) - 1);
  eErr /= m;
  const poly = polygon(q, hypot(w, h));
  let pErr = Infinity;
  if (poly) {
    let s = 0;
    const pc = poly.length / 2;
    for (let k = 0; k < m; k++) {
      let d = Infinity;
      for (let e = 0; e < pc; e++) {
        const f = (e + 1) % pc;
        d = min(d, segDist(q[2 * k], q[2 * k + 1], poly[2 * e], poly[2 * e + 1], poly[2 * f], poly[2 * f + 1]));
      }
      s += d;
    }
    pErr = s / m / ((rx + ry) / 2);
    if (pErr < 0.11 && pErr < eErr * 0.9) return tidy(poly);
  }
  if (eErr < 0.14) {
    if (abs(w - h) < 0.14 * max(w, h)) { const r = (w + h) / 4; return { kind: 'circle', pts: ellipseStroke(cx - r, cy - r, cx + r, cy + r) }; }
    return { kind: 'ellipse', pts: ellipseStroke(x0, y0, x1, y1) };
  }
  if (poly && pErr < 0.13) return tidy(poly);
  return null;
}

function segDist(px, py, ax, ay, bx, by) {
  const dx = bx - ax, dy = by - ay, l2 = dx * dx + dy * dy;
  if (l2 < 1e-9) return hypot(px - ax, py - ay);
  const t = clamp(((px - ax) * dx + (py - ay) * dy) / l2, 0, 1);
  return hypot(px - (ax + dx * t), py - (ay + dy * t));
}

/** Points a to b of pts as a closed loop of `count` evenly spaced points (x, y ...). */
function resampleClosed(pts, a, b, count) {
  const k = b - a + 1;
  const xs = new Float64Array(k + 1), ys = new Float64Array(k + 1);
  for (let i = 0; i < k; i++) { xs[i] = pts[3 * (a + i)]; ys[i] = pts[3 * (a + i) + 1]; }
  xs[k] = xs[0]; ys[k] = ys[0];
  let total = 0;
  for (let i = 0; i < k; i++) total += hypot(xs[i + 1] - xs[i], ys[i + 1] - ys[i]);
  const out = new Float64Array(count * 2), step = total / count;
  let seg = 0, segStart = 0, segLen = hypot(xs[1] - xs[0], ys[1] - ys[0]);
  for (let c = 0; c < count; c++) {
    const t = c * step;
    while (seg < k - 1 && segStart + segLen < t) { segStart += segLen; seg++; segLen = hypot(xs[seg + 1] - xs[seg], ys[seg + 1] - ys[seg]); }
    const f = segLen < 1e-6 ? 0 : clamp((t - segStart) / segLen, 0, 1);
    out[2 * c] = xs[seg] + (xs[seg + 1] - xs[seg]) * f; out[2 * c + 1] = ys[seg] + (ys[seg + 1] - ys[seg]) * f;
  }
  return out;
}

/** The 3 or 4 corners of the closed loop q (x, y ...), or null when it has another number of them. */
function polygon(q, diag) {
  const m = q.length / 2, wrap = (i) => ((i % m) + m) % m;
  const X = (i) => q[2 * wrap(i)], Y = (i) => q[2 * wrap(i) + 1];
  let mx = 0, my = 0;
  for (let i = 0; i < m; i++) { mx += X(i); my += Y(i); }
  mx /= m; my /= m;
  let i0 = 0, far = -1;
  for (let i = 0; i < m; i++) { const d = hypot(X(i) - mx, Y(i) - my); if (d > far) { far = d; i0 = i; } }
  let i1 = i0; far = -1;
  for (let i = 0; i < m; i++) { const d = hypot(X(i) - X(i0), Y(i) - Y(i0)); if (d > far) { far = d; i1 = i; } }
  const keep = new Uint8Array(m); keep[i0] = 1; keep[i1] = 1;
  const eps = 0.05 * diag;
  const stack = [[i0, i1 > i0 ? i1 : i1 + m], [i1, i0 > i1 ? i0 : i0 + m]];
  while (stack.length) {
    const [a, b] = stack.pop();
    if (b - a < 2) continue;
    const ax = X(a), ay = Y(a), bx = X(b), by = Y(b);
    let worst = -1, wi = -1;
    for (let i = a + 1; i < b; i++) { const d = segDist(X(i), Y(i), ax, ay, bx, by); if (d > worst) { worst = d; wi = i; } }
    if (worst > eps) { keep[wrap(wi)] = 1; stack.push([a, wi], [wi, b]); }
  }
  const idx = [];
  for (let i = 0; i < m; i++) if (keep[i]) idx.push(i);
  const angleAt = (k) => {      // interior angle at corner k, degrees
    const c = idx.length, p = idx[(k + c - 1) % c], o = idx[k], nx = idx[(k + 1) % c];
    const ux = X(p) - X(o), uy = Y(p) - Y(o), vx = X(nx) - X(o), vy = Y(nx) - Y(o);
    const den = hypot(ux, uy) * hypot(vx, vy);
    return den < 1e-6 ? 180 : deg(acos(clamp((ux * vx + uy * vy) / den, -1, 1)));
  };
  // corners that are not corners: two close together (a rounded corner), or one on a nearly straight side
  while (idx.length > 3) {
    const c = idx.length;
    let se = -1, sl = Infinity;
    for (let k = 0; k < c; k++) { const a = idx[k], b = idx[(k + 1) % c], l = hypot(X(a) - X(b), Y(a) - Y(b)); if (l < sl) { sl = l; se = k; } }
    if (sl < 0.14 * diag) { idx.splice(angleAt(se) > angleAt((se + 1) % c) ? se : (se + 1) % c, 1); continue; }
    let wk = -1, wa = 0;
    for (let k = 0; k < c; k++) { const a = angleAt(k); if (a > wa) { wa = a; wk = k; } }
    if (wa > 150 || (c > 4 && wa > 128)) { idx.splice(wk, 1); continue; }
    break;
  }
  const c = idx.length;
  if (c !== 3 && c !== 4) return null;
  for (let k = 0; k < c; k++) { const a = angleAt(k); if (a > 163 || a < 12) return null; }
  // a line through the writing of each side (its middle part, away from the corners)
  const lx = [], ly = [], dx = [], dy = [];
  for (let k = 0; k < c; k++) {
    const a = idx[k]; let b = idx[(k + 1) % c]; if (b <= a) b += m;
    const trim = max(1, trunc((b - a) * 0.18));
    let from = a + trim, to = b - trim;
    if (to - from < 1) { from = a; to = b; }
    let sx = 0, sy = 0; const cnt = to - from + 1;
    for (let i = from; i <= to; i++) { sx += X(i); sy += Y(i); }
    sx /= cnt; sy /= cnt;
    let sxx = 0, sxy = 0, syy = 0;
    for (let i = from; i <= to; i++) { const ex = X(i) - sx, ey = Y(i) - sy; sxx += ex * ex; sxy += ex * ey; syy += ey * ey; }
    const th = 0.5 * atan2(2 * sxy, sxx - syy);
    lx[k] = sx; ly[k] = sy; dx[k] = cos(th); dy[k] = sin(th);
  }
  const out = [];
  for (let k = 0; k < c; k++) {
    const p = (k + c - 1) % c;                      // corner k = side p meets side k
    const cr = dx[p] * dy[k] - dy[p] * dx[k];
    let vx = X(idx[k]), vy = Y(idx[k]);
    if (abs(cr) > 0.2) {
      const t = ((lx[k] - lx[p]) * dy[k] - (ly[k] - ly[p]) * dx[k]) / cr;
      const ix = lx[p] + dx[p] * t, iy = ly[p] + dy[p] * t;
      if (hypot(ix - vx, iy - vy) < 0.2 * diag) { vx = ix; vy = iy; }
    }
    out.push(vx, vy);
  }
  return out;
}

/** Corners -> the stroke of a neat shape: right angles and level / upright sides where the drawing nearly had them. */
function tidy(v) {
  const c = v.length / 2;
  /** how far the direction a is from level (0) or upright (90), as -45..45 */
  const off90 = (a) => { let d = a % 90; if (d > 45) d -= 90; if (d < -45) d += 90; return d; };
  if (c === 4) {
    const ang = [0, 1, 2, 3].map((k) => deg(atan2(v[2 * ((k + 1) % 4) + 1] - v[2 * k + 1], v[2 * ((k + 1) % 4)] - v[2 * k])));
    const par = (a, b) => { let d = abs(a - b) % 180; if (d > 90) d = 180 - d; return d; };      // 0 = parallel, 90 = at right angles
    if (par(ang[0], ang[2]) < 18 && par(ang[1], ang[3]) < 18 && abs(par(ang[0], ang[1]) - 90) < 20) {
      // a rectangle: its tilt = the mean of what the four sides say
      const t0 = off90(ang[0]); let tilt = 0;
      for (let k = 0; k < 4; k++) { let t = off90(ang[k]); if (t - t0 > 45) t -= 90; if (t0 - t > 45) t += 90; tilt += t; }
      tilt /= 4;
      const mx = (v[0] + v[2] + v[4] + v[6]) / 4, my = (v[1] + v[3] + v[5] + v[7]) / 4;
      let la = (hypot(v[2] - v[0], v[3] - v[1]) + hypot(v[6] - v[4], v[7] - v[5])) / 2;      // sides 0 and 2
      let lb = (hypot(v[4] - v[2], v[5] - v[3]) + hypot(v[0] - v[6], v[1] - v[7])) / 2;      // sides 1 and 3
      if (abs(la - lb) < 0.08 * max(la, lb)) { la = (la + lb) / 2; lb = la; }                // nearly a square: a square
      if (abs(tilt) < 9) {
        const lev = ((ang[0] % 180) + 180) % 180;
        const wide = lev < 45 || lev > 135;                                                  // side 0 runs left-right
        const hw = (wide ? la : lb) / 2, hh = (wide ? lb : la) / 2;
        return { kind: 'rect', pts: rectStroke(mx - hw, my - hh, mx + hw, my + hh) };
      }
      const a0 = (ang[0] * PI) / 180, a1 = (ang[1] * PI) / 180;
      // side 0's direction, with side 1 exactly at right angles on the side it really is
      const ux = cos(a0), uy = sin(a0);
      let px = -uy, py = ux;
      if (px * cos(a1) + py * sin(a1) < 0) { px = -px; py = -py; }
      const ha = la / 2, hb = lb / 2, out = [];
      for (const [s, t] of [[-1, -1], [1, -1], [1, 1], [-1, 1], [-1, -1]]) out.push(mx + ux * ha * s + px * hb * t, my + uy * ha * s + py * hb * t, P);
      return { kind: 'rect', pts: out };
    }
  }
  // any other shape: sides that are nearly level or upright become exactly so
  const p = v.slice();
  for (let k = 0; k < c; k++) {
    const f = (k + 1) % c;
    const lev = ((deg(atan2(p[2 * f + 1] - p[2 * k + 1], p[2 * f] - p[2 * k])) % 180) + 180) % 180;
    if (lev < 7 || lev > 173) { const y = (p[2 * k + 1] + p[2 * f + 1]) / 2; p[2 * k + 1] = y; p[2 * f + 1] = y; }
    else if (abs(lev - 90) < 7) { const x = (p[2 * k] + p[2 * f]) / 2; p[2 * k] = x; p[2 * f] = x; }
  }
  if (c === 3) {
    // a triangle standing on a level (or upright) side with its tip nearly over the middle: exactly over the middle
    for (let k = 0; k < 3; k++) {
      const f = (k + 1) % 3, t = (k + 2) % 3;
      const l = hypot(p[2 * f] - p[2 * k], p[2 * f + 1] - p[2 * k + 1]);
      if (p[2 * k + 1] === p[2 * f + 1] && abs(p[2 * t] - (p[2 * k] + p[2 * f]) / 2) < 0.08 * l) { p[2 * t] = (p[2 * k] + p[2 * f]) / 2; break; }
      if (p[2 * k] === p[2 * f] && abs(p[2 * t + 1] - (p[2 * k + 1] + p[2 * f + 1]) / 2) < 0.08 * l) { p[2 * t + 1] = (p[2 * k + 1] + p[2 * f + 1]) / 2; break; }
    }
  }
  const out = [];
  for (let k = 0; k <= c; k++) out.push(p[2 * (k % c)], p[2 * (k % c) + 1], P);
  return { kind: c === 3 ? 'triangle' : 'quad', pts: out };
}

/** adjust(fit, x, y, slack = 3) -> pts. The pen is still down at (x, y) on a fitted shape: a line turns and
 *  stretches with the pen, a closed shape grows and shrinks around its centre, a curve stays as it is.
 *  Changes fit.pts (and fit.moved) and returns it. slack = how far the pen may tremble before anything
 *  moves, in page points: 3 screen px, so pass 3 / (screen px per page point). */
export function adjust(fit, x, y, slack = 3) {
  if (!fit.moved && hypot(x - fit.hold[0], y - fit.hold[1]) < slack) return fit.pts;
  fit.moved = true;
  if (fit.kind === 'curve') return fit.pts;
  if (fit.kind === 'line') {
    const ax = fit.pts[0], ay = fit.pts[1], e = snapLine(ax, ay, x, y, 3);
    if (hypot(e[0] - ax, e[1] - ay) >= 4) fit.pts = [ax, ay, P, e[0], e[1], P];
    return fit.pts;
  }
  const cx = (fit.box[0] + fit.box[2]) / 2, cy = (fit.box[1] + fit.box[3]) / 2;
  const k = clamp(hypot(x - cx, y - cy) / max(2, hypot(fit.hold[0] - cx, fit.hold[1] - cy)), 0.15, 12);
  fit.pts = fit.base.map((v, i) => (i % 3 === 0 ? cx + (v - cx) * k : i % 3 === 1 ? cy + (v - cy) * k : v));
  return fit.pts;
}

// ---- strokes ----

const isInk = (s) => s.tool !== 'img' && s.tool !== 'cover';

/** strokeBox(stroke) -> [x0, y0, x1, y1] including half the pen width */
export function strokeBox(s) {
  const b = boxOf(s.pts), hw = isInk(s) ? s.w / 2 : 0;
  return [b[0] - hw, b[1] - hw, b[2] + hw, b[3] + hw];
}

/** isShape(stroke) -> bool: a clean shape (made here): every point has the shape pressure 0.5 */
export function isShape(s) {
  if (!isInk(s) || s.pts.length < 6) return false;
  for (let k = 2; k < s.pts.length; k += 3) if (s.pts[k] !== P) return false;
  return true;
}

/** isLine(stroke) -> bool: a clean straight line (its two ends can be dragged) */
export function isLine(s) { return trunc(s.pts.length / 3) === 2 && isShape(s); }

/** isQuad(stroke) -> bool: a clean closed four-cornered shape, also turned (its sides can be dragged) */
export function isQuad(s) {
  const p = s.pts;
  return trunc(p.length / 3) === 5 && isShape(s) && abs(p[0] - p[12]) < 0.01 && abs(p[1] - p[13]) < 0.01;
}

/** scribbleTargets(pts, strokes, selfId?) -> strokes[]: a zigzag scribbled over writing gives the strokes it
 *  covers (they get erased); [] when pts is not such a scribble. strokes = those of the same page. */
export function scribbleTargets(pts, strokes, selfId = null) {
  const n = trunc(pts.length / 3);
  if (n < 14) return [];
  const [x0, y0, x1, y1] = boxOf(pts);
  let len = 0, turns = 0, dir = 0, run = 0;
  for (let i = 1; i < n; i++) {
    const dx = pts[3 * i] - pts[3 * i - 3];
    len += hypot(dx, pts[3 * i + 1] - pts[3 * i - 2]); run += dx;
    if (abs(run) > 2.2) { const d = sign(run); if (dir !== 0 && d !== dir) turns++; dir = d; run = 0; }
  }
  const w = x1 - x0, h = y1 - y0;
  if (turns < 4 || w < 7 || len < 2.6 * hypot(w, h) || h > w * 1.6) return [];
  const out = [];
  for (const o of strokes) {
    if (o.id === selfId || !isInk(o)) continue;
    const b = strokeBox(o);
    if (b[2] < x0 || b[0] > x1 || b[3] < y0 || b[1] > y1) continue;
    const m = trunc(o.pts.length / 3), step = max(1, trunc(m / 30));
    let inb = 0, tot = 0;
    for (let k = 0; k < m; k += step) {
      const x = o.pts[3 * k], y = o.pts[3 * k + 1];
      tot++;
      if (x >= x0 - 2 && x <= x1 + 2 && y >= y0 - 2 && y <= y1 + 2) inb++;
    }
    if (tot > 0 && inb / tot >= 0.5) out.push(o);
  }
  return out;
}

/** equalsSign(a, b) -> [x0, y0, x1, y1] | null: are these two pen strokes an "=" sign? Its box. */
export function equalsSign(a, b) {
  if (a.pg !== b.pg || a.tool !== 'pen' || b.tool !== 'pen') return null;
  const p = strokeBox(a), q = strokeBox(b);
  const wa = p[2] - p[0], wb = q[2] - q[0], ha = p[3] - p[1], hb = q[3] - q[1];
  if (wa < 4 || wb < 4 || ha > 0.42 * wa + a.w || hb > 0.42 * wb + b.w) return null;          // two flat dashes
  if (wa / wb < 0.45 || wa / wb > 2.2) return null;
  const over = min(p[2], q[2]) - max(p[0], q[0]);
  if (over < 0.5 * min(wa, wb)) return null;
  const gap = abs((p[1] + p[3]) / 2 - (q[1] + q[3]) / 2), wm = max(wa, wb);
  if (gap < max(1.5, 0.12 * wm) || gap > 1.1 * wm) return null;
  // each really is one stroke going across (not a zigzag)
  for (const [s, w] of [[a, wa], [b, wb]]) {
    let l = 0;
    for (let k = 3; k < s.pts.length; k += 3) l += hypot(s.pts[k] - s.pts[k - 3], s.pts[k + 1] - s.pts[k - 2]);
    if (l > 1.5 * w + 2) return null;
  }
  return [min(p[0], q[0]), min(p[1], q[1]), max(p[2], q[2]), max(p[3], q[3])];
}

// ---- curves (CurveFit.kt) ----

/** fitCurve(pts, hold?) -> fit (kind "curve") | null when it is too small.
 *
 *  A hand-drawn arc, wave or S becomes a clean curve through the same places. The stroke is cut at its sharp
 *  corners (they stay corners), and a chain of cubic Bezier curves that join without a kink is fitted to each
 *  part by least squares (Schneider's "fitting digitized curves"). Few curves follow the stroke, so the
 *  wobble of the hand has nothing to hold on to. */
export function fitCurve(pts, hold) {
  const n0 = trunc(pts.length / 3);
  if (n0 < 6) return null;
  const [x0, y0, x1, y1] = boxOf(pts);
  let len = 0;
  for (let i = 1; i < n0; i++) len += hypot(pts[3 * i] - pts[3 * i - 3], pts[3 * i + 1] - pts[3 * i - 2]);
  const diag = hypot(x1 - x0, y1 - y0);
  if (diag < 16 || len < 20) return null;
  // evenly spaced points along the stroke (the pen's uneven speed and the densest tremble are gone)
  const m = clamp(trunc(len / max(0.8, diag * 0.012)), 24, 400);
  const xs = new Float64Array(m), ys = new Float64Array(m);
  const step = len / (m - 1);
  let seg = 0, segStart = 0, segLen = hypot(pts[3] - pts[0], pts[4] - pts[1]);
  for (let c = 0; c < m; c++) {
    const t = c * step;
    while (seg < n0 - 2 && segStart + segLen < t) { segStart += segLen; seg++; segLen = hypot(pts[3 * seg + 3] - pts[3 * seg], pts[3 * seg + 4] - pts[3 * seg + 1]); }
    const f = segLen < 1e-6 ? 0 : clamp((t - segStart) / segLen, 0, 1);
    xs[c] = pts[3 * seg] + (pts[3 * seg + 3] - pts[3 * seg]) * f; ys[c] = pts[3 * seg + 1] + (pts[3 * seg + 4] - pts[3 * seg + 1]) * f;
  }
  xs[m - 1] = pts[3 * n0 - 3]; ys[m - 1] = pts[3 * n0 - 2];
  // sharp corners: where the direction over a short stretch before and after differs by more than 70 degrees
  // (a real corner also shows over twice the stretch; a wobble of the hand does not)
  const w = max(2, trunc(m / 28));
  const turnAt = (i, k) => {
    const p = max(0, i - k), q = min(m - 1, i + k);
    const ux = xs[i] - xs[p], uy = ys[i] - ys[p], vx = xs[q] - xs[i], vy = ys[q] - ys[i];
    const l = hypot(ux, uy) * hypot(vx, vy);
    return l > 1e-6 ? deg(acos(clamp((ux * vx + uy * vy) / l, -1, 1))) : 0;
  };
  const turn = new Float64Array(m);
  for (let i = w; i < m - w; i++) turn[i] = min(turnAt(i, w), turnAt(i, 2 * w) + 15);
  const cuts = [0];
  for (let i = w; i < m - w;) {
    if (turn[i] > 70) {
      let b = i, j = i;
      while (j < m - w && turn[j] > 45) { if (turn[j] > turn[b]) b = j; j++; }
      if (b - cuts[cuts.length - 1] >= 3 && m - 1 - b >= 3) cuts.push(b);
      i = j + w;
    } else i++;
  }
  cuts.push(m - 1);
  const tol = max(1, diag * 0.03), bez = [];
  for (let c = 0; c < cuts.length - 1; c++) {
    const a = cuts[c], b = cuts[c + 1];
    if (b - a < 1) continue;
    cubic(xs, ys, a, b, dirOf(xs, ys, a, min(b, a + w)), dirOf(xs, ys, b, max(a, b - w)), tol * tol, 0, bez);
  }
  if (!bez.length) return null;
  const out = [bez[0][0], bez[0][1], P];
  for (const q of bez) {
    const l = hypot(q[2] - q[0], q[3] - q[1]) + hypot(q[4] - q[2], q[5] - q[3]) + hypot(q[6] - q[4], q[7] - q[5]);
    const k = clamp(ceil(l), 6, 200);
    for (let s = 1; s <= k; s++) out.push(bez3(q, 0, s / k), bez3(q, 1, s / k), P);
  }
  return makeFit('curve', out, pts, hold);
}

function dirOf(xs, ys, from, to) {
  const dx = xs[to] - xs[from], dy = ys[to] - ys[from], l = hypot(dx, dy);
  return l < 1e-6 ? [1, 0] : [dx / l, dy / l];
}

/** the x (o = 0) or y (o = 1) of the Bezier curve q at t */
function bez3(q, o, t) { const u = 1 - t; return u * u * u * q[o] + 3 * u * u * t * q[2 + o] + 3 * u * t * t * q[4 + o] + t * t * t * q[6 + o]; }

/** Fits points a..b with the end directions t1 (leaving a) and t2 (leaving b, backwards); adds the curves to out. */
function cubic(xs, ys, a, b, t1, t2, err, depth, out) {
  const n = b - a + 1;
  if (n === 2) {
    const d = hypot(xs[b] - xs[a], ys[b] - ys[a]) / 3;
    out.push([xs[a], ys[a], xs[a] + t1[0] * d, ys[a] + t1[1] * d, xs[b] + t2[0] * d, ys[b] + t2[1] * d, xs[b], ys[b]]);
    return;
  }
  // where each point sits along the curve, to begin with: by the length of the path up to it
  let u = new Float64Array(n);
  for (let k = 1; k < n; k++) u[k] = u[k - 1] + hypot(xs[a + k] - xs[a + k - 1], ys[a + k] - ys[a + k - 1]);
  const total = u[n - 1];
  if (total < 1e-6) return;
  for (let k = 1; k < n; k++) u[k] /= total;
  let q = generate(xs, ys, a, b, u, t1, t2);
  let worst = worstPoint(xs, ys, a, b, q, u);
  if (worst[0] < err) { out.push(q); return; }
  if (worst[0] < err * 25) {
    for (let it = 0; it < 5; it++) {
      const prev = q;
      u = u.map((t, k) => newton(prev, xs[a + k], ys[a + k], t));
      q = generate(xs, ys, a, b, u, t1, t2);
      worst = worstPoint(xs, ys, a, b, q, u);
      if (worst[0] < err) { out.push(q); return; }
    }
  }
  if (depth >= 4 || n < 5) { out.push(q); return; }
  // split at the worst point; both halves leave it in opposite directions, so there is no kink
  const sp = clamp(worst[1], a + 1, b - 1);
  const cx = xs[sp - 1] - xs[sp + 1], cy = ys[sp - 1] - ys[sp + 1], cl = max(1e-6, hypot(cx, cy));
  const tc = [cx / cl, cy / cl];
  cubic(xs, ys, a, sp, t1, tc, err, depth + 1, out);
  cubic(xs, ys, sp, b, [-tc[0], -tc[1]], t2, err, depth + 1, out);
}

function generate(xs, ys, a, b, u, t1, t2) {
  const n = b - a + 1, p0x = xs[a], p0y = ys[a], p3x = xs[b], p3y = ys[b];
  let c00 = 0, c01 = 0, c11 = 0, x0 = 0, x1 = 0;
  for (let k = 0; k < n; k++) {
    const t = u[k], s = 1 - t;
    const b0 = s * s * s, b1 = 3 * s * s * t, b2 = 3 * s * t * t, b3 = t * t * t;
    const a1x = t1[0] * b1, a1y = t1[1] * b1, a2x = t2[0] * b2, a2y = t2[1] * b2;
    c00 += a1x * a1x + a1y * a1y; c01 += a1x * a2x + a1y * a2y; c11 += a2x * a2x + a2y * a2y;
    const tx = xs[a + k] - (p0x * (b0 + b1) + p3x * (b2 + b3)), ty = ys[a + k] - (p0y * (b0 + b1) + p3y * (b2 + b3));
    x0 += a1x * tx + a1y * ty; x1 += a2x * tx + a2y * ty;
  }
  const det = c00 * c11 - c01 * c01;
  let al = 0, ar = 0;
  if (abs(det) > 1e-9) { al = (x0 * c11 - x1 * c01) / det; ar = (c00 * x1 - c01 * x0) / det; }
  const seg = hypot(p3x - p0x, p3y - p0y);
  // (handles that point backwards or are far longer than the piece: a plain third of the chord instead)
  if (al < 1e-3 * seg || ar < 1e-3 * seg || al > 3 * seg + 1 || ar > 3 * seg + 1) { al = seg / 3; ar = seg / 3; }
  return [p0x, p0y, p0x + t1[0] * al, p0y + t1[1] * al, p3x + t2[0] * ar, p3y + t2[1] * ar, p3x, p3y];
}

/** [the largest squared distance of a point from the curve, which point] */
function worstPoint(xs, ys, a, b, q, u) {
  let worst = 0, at = trunc((a + b) / 2);
  for (let k = 1; k < b - a; k++) {
    const dx = bez3(q, 0, u[k]) - xs[a + k], dy = bez3(q, 1, u[k]) - ys[a + k], d = dx * dx + dy * dy;
    if (d >= worst) { worst = d; at = a + k; }
  }
  return [worst, at];
}

/** A better place along the curve for the point (px, py) that was put at t (one Newton step). */
function newton(q, px, py, t) {
  const s = 1 - t, x = bez3(q, 0, t) - px, y = bez3(q, 1, t) - py;
  const d1x = 3 * (s * s * (q[2] - q[0]) + 2 * s * t * (q[4] - q[2]) + t * t * (q[6] - q[4]));
  const d1y = 3 * (s * s * (q[3] - q[1]) + 2 * s * t * (q[5] - q[3]) + t * t * (q[7] - q[5]));
  const d2x = 6 * (s * (q[4] - 2 * q[2] + q[0]) + t * (q[6] - 2 * q[4] + q[2]));
  const d2y = 6 * (s * (q[5] - 2 * q[3] + q[1]) + t * (q[7] - 2 * q[5] + q[3]));
  const den = d1x * d1x + d1y * d1y + x * d2x + y * d2y;
  return abs(den) < 1e-9 ? t : clamp(t - (x * d1x + y * d1y) / den, 0, 1);
}
