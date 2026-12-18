// The graph tool: type functions of x, look at the graph, put it on the page as a picture.
// Port of the tablet app's GraphPanel.kt. Everything is worked out here (expr.js).
//
//   openGraph({ parent, dark, initial, onInsert, onClose, visibleWidthPt }) -> { el, close() }
//     parent          element the panel is appended to (it must be positioned: the panel is position:absolute)
//     dark            true = dark fallback colours where the page does not define the CSS variables
//     initial         functions to start with (string or string[]); otherwise the ones typed last time
//     onInsert        (blob, widthPt, heightPt): a PNG, 1400 px wide, and its size on the page in points
//     onClose         () when the panel goes away (also right before onInsert)
//     visibleWidthPt  how much of the page's width is in sight, in points (number or () => number; default 400):
//                     the picture gets 62 % of it, 150 to 380 pt, as on the tablet
// One panel at a time: opening again without `initial` returns the open one.
// Keydown, wheel and copy / paste stay inside the panel.

import { parse, points, formatNum } from './expr.js';

const COLORS = ['#1565C0', '#D32F2F', '#2E7D32', '#EF6C00', '#6A1B9A', '#00838F'];
const AXIS = '#2A2D34', MAJOR = '#D3D7DE', MINOR = '#ECEEF2', LABEL = '#5B616B';
const SANS = '"Segoe UI", "Malgun Gothic", system-ui, sans-serif', SERIF = 'Cambria, "Times New Roman", serif';
const MAX_FNS = 6, STORE = 'graphFns';
const KEYS = ['x', '^', '²', '√', 'π', 'e', '(', ')', '|', '/', 'sin', 'cos', 'tan', 'ln', 'log', 'abs'];
const KIND = { zero: 'x절편', yint: 'y절편', max: '극대', min: '극소', cross: '교점' };
const { abs, max, min, floor, ceil, log10 } = Math;
const clamp = (v, lo, hi) => (v < lo ? lo : v > hi ? hi : v);
const pair = (p) => `(${formatNum(p.x)}, ${formatNum(p.y)})`;

/** A coordinate plane with function graphs on a canvas, drawn exactly (grid, axes, smooth curves), with the
 *  points worth knowing marked. Drag to move, wheel or pinch to zoom, double click to go back. */
class Plane {
  constructor(canvas, onPoints) {
    this.canvas = canvas; this.onPoints = onPoints;
    this.fns = []; this.pts = []; this.picked = null;
    this.show = { zeros: true, turns: true, cross: true };
    this.cx = 0; this.cy = 0;          // the point of the plane in the middle of the view
    this.k = 0;                        // CSS pixels per unit
    this.w = 0; this.h = 0; this.ratio = 1;
    this.ro = new ResizeObserver(([e]) => {
      const px = e.devicePixelContentBoxSize?.[0];
      this.resize(e.contentRect.width, e.contentRect.height, px?.inlineSize, px?.blockSize);
    });
    try { this.ro.observe(canvas, { box: 'device-pixel-content-box' }); } catch { this.ro.observe(canvas); }
    this.listen();
  }

  destroy() { this.ro.disconnect(); clearTimeout(this.timer); cancelAnimationFrame(this.raf); this.raf = -1; }

  resize(w, h, pw, ph) {
    if (w < 1 || h < 1) return;
    this.w = w; this.h = h;
    this.canvas.width = pw || Math.round(w * devicePixelRatio); this.canvas.height = ph || Math.round(h * devicePixelRatio);
    this.ratio = this.canvas.width / w;
    if (this.k === 0) this.reset(); else this.recalc();
    this.paint(this.canvas.getContext('2d'), this.canvas.width, this.canvas.height, this.ratio);      // (no blank frame)
  }

  reset() { this.cx = 0; this.cy = 0; this.k = min(this.w, this.h) / 12; this.recalc(); }

  setFns(fns) { this.fns = fns; this.recalc(); }

  wx(px) { return this.cx + (px - this.w / 2) / this.k; }
  wy(py) { return this.cy - (py - this.h / 2) / this.k; }

  recalcSoon() { clearTimeout(this.timer); this.timer = setTimeout(() => this.recalc(), 140); this.draw(); }

  recalc() {
    clearTimeout(this.timer); this.timer = 0;
    if (this.k > 0) {
      this.pts = points(this.fns, this.wx(0), this.wx(this.w));
      const old = this.picked;
      this.picked = old && (this.pts.find((p) => p.kind === old.kind && p.fn === old.fn && abs(p.x - old.x) < 1e-6) || null);
    }
    this.onPoints();
    this.draw();
  }

  shown(p) { return p.kind === 'zero' || p.kind === 'yint' ? this.show.zeros : p.kind === 'cross' ? this.show.cross : this.show.turns; }

  draw() {
    if (this.raf || this.w === 0) return;
    this.raf = requestAnimationFrame(() => { this.raf = 0; this.paint(this.canvas.getContext('2d'), this.canvas.width, this.canvas.height, this.ratio); });
  }

  /** Draws the plane w x h pixels large, d pixels to one CSS pixel (the view itself, or a picture for the note). */
  paint(c, w, h, d) {
    const k = this.k * d, { cx, cy } = this;
    if (!(k > 0)) return;
    const sx = (x) => (x - cx) * k + w / 2, sy = (y) => h / 2 - (y - cy) * k, wx = (px) => cx + (px - w / 2) / k;
    const line = (a, b, e, f) => { c.beginPath(); c.moveTo(a, b); c.lineTo(e, f); c.stroke(); };
    const tri = (...p) => { c.beginPath(); c.moveTo(p[0], p[1]); c.lineTo(p[2], p[3]); c.lineTo(p[4], p[5]); c.fill(); };
    const halo = (s, x, y) => { c.strokeStyle = '#fff'; c.lineWidth = 3 * d; c.strokeText(s, x, y); c.fillText(s, x, y); };
    c.setTransform(1, 0, 0, 1, 0, 0);
    c.lineCap = 'butt'; c.lineJoin = 'round'; c.textBaseline = 'alphabetic';
    c.fillStyle = '#fff'; c.fillRect(0, 0, w, h);
    const x0 = wx(0), x1 = wx(w), y0 = cy - h / 2 / k, y1 = cy + h / 2 / k;
    // the grid step: 1, 2 or 5 times a power of ten, lines about 78 CSS pixels apart
    const raw = 78 / this.k, e10 = 10 ** floor(log10(raw)), lead = raw / e10;
    const st = (lead < 1.5 ? 1 : lead < 3.5 ? 2 : lead < 7.5 ? 5 : 10) * e10;
    const sub = lead >= 1.5 && lead < 3.5 ? st / 4 : st / 5;
    const each = (lo, hi, step, f) => { for (let i = ceil(lo / step), n = 0; i * step <= hi && n < 2000; i++, n++) f(i * step, i); };
    // fine grid, then the main grid
    for (const [step, col, wd] of [[sub, MINOR, max(1, 0.8 * d)], [st, MAJOR, 1.2 * d]]) {
      c.strokeStyle = col; c.lineWidth = wd;
      each(x0, x1, step, (v) => line(sx(v), 0, sx(v), h));
      each(y0, y1, step, (v) => line(0, sy(v), w, sy(v)));
    }
    // axes with arrow heads
    const ax = sx(0), ay = sy(0), seeX = ay >= 0 && ay <= h, seeY = ax >= 0 && ax <= w, ar = 7 * d;
    c.strokeStyle = AXIS; c.fillStyle = AXIS; c.lineWidth = 1.6 * d;
    if (seeX) { line(0, ay, w - ar, ay); tri(w, ay, w - ar * 1.5, ay - ar * 0.55, w - ar * 1.5, ay + ar * 0.55); }
    if (seeY) { line(ax, ar, ax, h); tri(ax, 0, ax - ar * 0.55, ar * 1.5, ax + ar * 0.55, ar * 1.5); }
    // numbers along the axes (they stay at the edge when an axis is out of sight)
    c.font = `${11.5 * d}px ${SANS}`; c.fillStyle = LABEL;
    const ly = clamp(ay + 15 * d, 14 * d, h - 5 * d), lx = clamp(ax, 4 * d, w - 4 * d);
    c.textAlign = 'center';
    each(x0, x1, st, (v, i) => { const X = sx(v); if (i && X > 14 * d && X < w - 14 * d) halo(formatNum(v), X, ly); });
    c.textAlign = ax < 0 ? 'left' : 'right';
    each(y0, y1, st, (v, i) => { const Y = sy(v); if (i && Y > 16 * d && Y < h - 8 * d) halo(formatNum(v), ax < 0 ? lx + 2 * d : lx - 6 * d, Y + 4 * d); });
    c.textAlign = 'right';
    if (seeX && seeY) halo('0', ax - 6 * d, ay + 15 * d);
    c.font = `italic ${14 * d}px ${SERIF}`; c.fillStyle = AXIS;
    if (seeX) c.fillText('x', w - 6 * d, ay - 9 * d);
    c.textAlign = 'left';
    if (seeY) c.fillText('y', ax + 9 * d, 15 * d);

    // curves
    c.lineCap = 'round'; c.lineWidth = 2.6 * d;
    const stepPx = 0.75;
    this.fns.forEach((f, i) => {
      if (!f) return;
      c.strokeStyle = COLORS[i % COLORS.length];
      c.beginPath();
      let pen = false, py = 0, pY = 0;
      for (let X = -2; X <= w + 2; X += stepPx) {
        const y = f.at(wx(X));
        if (!Number.isFinite(y)) { pen = false; continue; }
        const Y = clamp(sy(y), -4 * h, 5 * h), leap = abs(Y - pY);
        let jump = !pen;
        // a leap across the screen between two neighbouring pixels is a break (1/x, tan x), not a line
        if (pen && (leap > h * 0.6 || (leap > 24 * d && (Y < 0 || Y > h || pY < 0 || pY > h)))) {
          const ym = f.at(wx(X - stepPx / 2)), room = abs(y - py) * 0.01;
          jump = !Number.isFinite(ym) || ym < min(py, y) - room || ym > max(py, y) + room || leap > h * 2.5;
        }
        if (jump) c.moveTo(X, Y); else c.lineTo(X, Y);
        pen = true; py = y; pY = Y;
      }
      c.stroke();
    });

    // marked points
    const taken = [], said = new Set();
    c.font = `${12 * d}px ${SANS}`; c.textAlign = 'left';
    const order = this.pts.filter((p) => this.shown(p)).sort((a, b) => (b === this.picked) - (a === this.picked));
    for (const q of order) {
      const X = sx(q.x), Y = sy(q.y), on = q === this.picked;
      if (X < -8 * d || X > w + 8 * d || Y < -8 * d || Y > h + 8 * d) continue;
      const col = q.kind === 'cross' ? AXIS : COLORS[q.fn % COLORS.length], r = (on ? 6.5 : 4.6) * d;
      for (const [rr, fill] of [[r + 1.8 * d, '#fff'], [r, col]]) { c.fillStyle = fill; c.beginPath(); c.arc(X, Y, rr, 0, 2 * Math.PI); c.fill(); }
      const label = pair(q), tw = c.measureText(label).width, bw = tw + 10 * d, bh = 19 * d, left = X - 16 * d - tw, up = Y - 24 * d;
      if (said.has(label)) continue;      // (a zero that is also the lowest point: one label is enough)
      // try four places around the point; the first free one gets the label
      for (const [l, t] of [[X + 8 * d, up], [X + 8 * d, Y + 8 * d], [left, up], [left, Y + 8 * d]]) {
        if (l < 2 * d || l + bw > w - 2 * d || t < 2 * d || t + bh > h - 2 * d) continue;
        if (!on && taken.some(([a, b, e, g]) => a < l + bw && l < e && b < t + bh && t < g)) continue;
        taken.push([l, t, l + bw, t + bh]); said.add(label);
        c.beginPath(); c.roundRect(l, t, bw, bh, 6 * d);
        c.fillStyle = 'rgba(255,255,255,.95)'; c.fill();
        c.strokeStyle = on ? col : 'rgba(0,0,0,.2)'; c.lineWidth = d; c.stroke();
        c.fillStyle = on ? col : AXIS; c.fillText(label, l + 5 * d, t + bh - 5.5 * d);
        break;
      }
    }
  }

  /** The plane as it is on screen now, as a picture `pw` pixels wide. */
  picture(pw) {
    const b = document.createElement('canvas');
    b.width = pw; b.height = max(1, floor((pw * this.h) / this.w));
    this.paint(b.getContext('2d'), b.width, b.height, pw / this.w);
    return b;
  }

  // ---- moving about ----
  zoomAt(x, y, f) {
    const fx = this.wx(x), fy = this.wy(y);
    this.k = clamp(this.k * f, 1e-4, 1e7);
    // the point under the pointer stays under the pointer
    this.cx = fx - (x - this.w / 2) / this.k; this.cy = fy + (y - this.h / 2) / this.k;
    this.recalcSoon();
  }

  pick(x, y) {
    let best = null, bd = 26 * 26;
    for (const p of this.pts) {
      if (!this.shown(p)) continue;
      const a = (p.x - this.cx) * this.k + this.w / 2 - x, b = this.h / 2 - (p.y - this.cy) * this.k - y;
      if (a * a + b * b < bd) { bd = a * a + b * b; best = p; }
    }
    this.picked = best; this.onPoints(); this.draw();
  }

  listen() {
    const cv = this.canvas, down = new Map();
    let moved = false;
    cv.addEventListener('pointerdown', (e) => {
      if (e.button !== 0) return;
      cv.setPointerCapture(e.pointerId);
      moved = down.size > 0;
      down.set(e.pointerId, { x: e.offsetX, y: e.offsetY, sx: e.offsetX, sy: e.offsetY });
    });
    cv.addEventListener('pointermove', (e) => {
      const p = down.get(e.pointerId);
      if (!p) return;
      const x = e.offsetX, y = e.offsetY;
      if (!moved && Math.hypot(x - p.sx, y - p.sy) < 4) return;
      if (!moved) { moved = true; cv.classList.add('gr-drag'); }
      const other = [...down.entries()].find(([id]) => id !== e.pointerId)?.[1];
      if (other) {
        // two fingers: the middle moves the plane, the distance zooms it
        this.cx -= (x - p.x) / 2 / this.k; this.cy += (y - p.y) / 2 / this.k;
        this.zoomAt((x + other.x) / 2, (y + other.y) / 2, max(1, Math.hypot(x - other.x, y - other.y)) / max(1, Math.hypot(p.x - other.x, p.y - other.y)));
      } else { this.cx -= (x - p.x) / this.k; this.cy += (y - p.y) / this.k; this.recalcSoon(); }
      p.x = x; p.y = y;
    });
    const end = (e) => {
      const p = down.get(e.pointerId);
      if (!p) return;
      down.delete(e.pointerId);
      if (!down.size) cv.classList.remove('gr-drag');
      if (e.type === 'pointerup' && !moved) this.pick(p.sx, p.sy);
    };
    cv.addEventListener('pointerup', end);
    cv.addEventListener('pointercancel', end);
    cv.addEventListener('lostpointercapture', end);
    cv.addEventListener('dblclick', () => this.reset());
    cv.addEventListener('wheel', (e) => {
      e.preventDefault();
      const dy = e.deltaY * (e.deltaMode === 1 ? 33 : e.deltaMode === 2 ? 300 : 1);
      this.zoomAt(e.offsetX, e.offsetY, Math.exp(-clamp(dy, -240, 240) * (e.ctrlKey ? 0.01 : 0.0018)));
    }, { passive: false });
  }
}

// ---- the panel ----

const CSS = `
.gr-panel{--gr-card:var(--card,#fff);--gr-card2:var(--card2,#f1f2f6);--gr-line:var(--line,#e4e5eb);--gr-text:var(--text,#1b1c20);--gr-muted:var(--muted,#868a94);
--gr-accent:var(--accent,#2f6fed);--gr-soft:var(--accent-soft,rgba(47,111,237,.12));--gr-danger:#e5484d;--gr-r:var(--radius,14px);
position:absolute;top:0;right:0;bottom:0;z-index:40;width:min(520px,100%);box-sizing:border-box;display:flex;flex-direction:column;gap:10px;padding:14px 18px 16px;
overflow:hidden auto;overscroll-behavior:contain;outline:none;background:var(--gr-card);color:var(--gr-text);border-left:1px solid var(--gr-line);
border-radius:16px 0 0 16px;box-shadow:var(--shadow,0 12px 40px rgba(0,0,0,.16));font:14px/1.5 ${SANS};color-scheme:light;
transition:opacity 200ms ease,transform 200ms ease}
.gr-panel.gr-dark{--gr-card:var(--card,#202126);--gr-card2:var(--card2,#2a2b31);--gr-line:var(--line,#2c2d33);--gr-text:var(--text,#f2f3f5);--gr-muted:var(--muted,#9ba1ac);
--gr-accent:var(--accent,#4c93ff);--gr-soft:var(--accent-soft,rgba(76,147,255,.22));--gr-danger:#ff6b6b;color-scheme:dark}
.gr-panel.gr-off{opacity:0;transform:translateX(20px)}
.gr-panel>*{flex:none}
.gr-panel button{font:inherit;color:inherit;border:0;margin:0;background:none;cursor:pointer;transition:background-color 160ms ease,color 160ms ease,opacity 160ms ease,filter 160ms ease}
.gr-panel button:focus-visible,.gr-plane:focus-visible{outline:2px solid var(--gr-accent);outline-offset:2px}
.gr-head{display:flex;align-items:center;justify-content:space-between}
.gr-title{margin:0;font-size:19px;font-weight:600;line-height:1.4}
.gr-x{display:grid;place-items:center;width:34px;height:34px;padding:0;border-radius:50%;flex:none}
.gr-x:hover{background:var(--gr-card2)}
.gr-x svg{width:18px;height:18px;fill:none;stroke:currentColor;stroke-width:1.8;stroke-linecap:round}
.gr-rows{display:flex;flex-direction:column;gap:6px}
.gr-row{display:flex;align-items:center;gap:8px}
.gr-row .gr-x{opacity:.5;margin-left:-4px}
.gr-row .gr-x:hover,.gr-row .gr-x:focus-visible{opacity:1}
.gr-dot{width:12px;height:12px;border-radius:50%;flex:none;margin-left:4px}
.gr-y{font:italic 16px ${SERIF};color:var(--gr-muted);white-space:nowrap}
.gr-in{flex:1;min-width:0;box-sizing:border-box;height:38px;padding:0 13px;font:15px ${SANS};color:var(--gr-text);background:var(--gr-card2);border:1px solid transparent;
border-radius:var(--gr-r);outline:none;transition:border-color 160ms ease,box-shadow 160ms ease}
.gr-in::placeholder{color:var(--gr-muted);opacity:.85}
.gr-in:focus{border-color:var(--gr-accent);box-shadow:0 0 0 3px var(--gr-soft)}
.gr-in.gr-bad{border-color:var(--gr-danger)}
.gr-keys{display:flex;flex-wrap:wrap;gap:5px}
.gr-panel .gr-key{min-width:34px;height:32px;padding:0 9px;border-radius:10px;background:var(--gr-card2);line-height:1}
.gr-key:hover{filter:brightness(.95)}
.gr-dark .gr-key:hover{filter:brightness(1.18)}
.gr-sym{font-family:${SERIF};font-size:16px}
.gr-it{font-style:italic}
.gr-panel .gr-add{height:32px;padding:0 13px;margin-left:auto;border-radius:10px;background:var(--gr-soft);color:var(--gr-accent);font-weight:600}
.gr-add:hover,.gr-put:hover{filter:brightness(1.07)}
.gr-panel>.gr-frame{position:relative;flex:1 0 220px;border:1px solid var(--gr-line);border-radius:var(--gr-r);overflow:hidden;background:#fff}
.gr-plane{position:absolute;inset:0;width:100%;height:100%;display:block;cursor:grab;touch-action:none;outline-offset:-3px!important}
.gr-plane.gr-drag{cursor:grabbing}
.gr-chips{display:flex;flex-wrap:wrap;align-items:center;gap:6px}
.gr-panel .gr-chip{height:32px;padding:0 13px;border-radius:16px;font-size:13px;font-weight:600;color:var(--gr-muted);background:var(--gr-card2)}
.gr-panel .gr-chip[aria-pressed=true]{color:var(--gr-accent);background:var(--gr-soft)}
.gr-panel .gr-reset{height:32px;padding:0 10px;margin-left:auto;border-radius:16px;font-size:13px;color:var(--gr-muted)}
.gr-reset:hover{background:var(--gr-card2)}
.gr-info{height:62px;overflow:auto;font-size:13px;line-height:1.6;white-space:pre-wrap;overflow-wrap:anywhere;user-select:text;-webkit-user-select:text}
.gr-panel .gr-put{height:44px;border-radius:var(--gr-r);background:var(--gr-accent);color:#fff;font-size:15px;font-weight:600}
.gr-say{position:absolute;left:50%;bottom:72px;transform:translateX(-50%);max-width:calc(100% - 48px);box-sizing:border-box;padding:9px 15px;border-radius:12px;background:#2b2d33;color:#fff;
font-size:13px;opacity:0;pointer-events:none;transition:opacity 180ms ease}
.gr-say.gr-on{opacity:1}
@media (max-width:400px){.gr-panel{padding:12px 12px 14px;border-radius:0}}
@media (prefers-reduced-motion:reduce){.gr-panel,.gr-panel *{transition:none!important}}
`;

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  if (tag === 'button') e.type = 'button';
  return e;
}

function closeButton(label, onClick) {
  const b = el('button', 'gr-x');
  b.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M18 6L6 18"/></svg>';
  b.setAttribute('aria-label', label); b.title = label;
  b.addEventListener('click', onClick);
  return b;
}

function lastTyped() {
  try { const a = JSON.parse(localStorage.getItem(STORE) || '[]'); return Array.isArray(a) ? a.filter((s) => typeof s === 'string') : []; } catch { return []; }
}

let open = null;

export function openGraph({ parent, dark = false, initial = null, onInsert, onClose, visibleWidthPt = 400 }) {
  const given = typeof initial === 'string' ? [initial] : initial?.length ? initial : null;
  if (open) { if (!given) { open.el.focus(); return open; } open.close(); }
  if (!document.getElementById('gr-style')) { const s = el('style'); s.id = 'gr-style'; s.textContent = CSS; document.head.append(s); }

  const panel = el('section', `gr-panel gr-off${dark ? ' gr-dark' : ''}`);
  panel.tabIndex = -1; panel.setAttribute('role', 'dialog'); panel.setAttribute('aria-label', '그래프');
  const fields = [];            // { row, dot, input, error }
  let lastFocus = null, closed = false, busy = false, sayTimer = 0;

  const say = el('div', 'gr-say');
  say.setAttribute('role', 'status');
  const toast = (t) => { say.textContent = t; say.classList.add('gr-on'); clearTimeout(sayTimer); sayTimer = setTimeout(() => say.classList.remove('gr-on'), 2600); };

  // title
  const head = el('div', 'gr-head');
  head.append(el('h2', 'gr-title', '그래프'), closeButton('닫기', () => close()));

  // the functions
  const rows = el('div', 'gr-rows');
  function addRow(value) {
    const f = { row: el('div', 'gr-row'), dot: el('span', 'gr-dot'), input: el('input', 'gr-in'), error: null };
    f.input.type = 'text'; f.input.value = value; f.input.spellcheck = false; f.input.autocomplete = 'off';
    f.input.placeholder = 'x에 대한 식  (예: x^2 - 3x + 2,  2sin(x),  1/x)';
    f.input.setAttribute('aria-label', 'x에 대한 식');
    f.input.addEventListener('input', update);
    f.input.addEventListener('focus', () => { lastFocus = f; });
    f.input.addEventListener('keydown', (e) => { if (e.key === 'Enter' && !e.isComposing) { e.preventDefault(); enter(f); } });
    f.row.append(f.dot, el('span', 'gr-y', 'y ='), f.input, closeButton('식 지우기', () => {
      if (fields.length === 1) f.input.value = '';
      else { fields.splice(fields.indexOf(f), 1); f.row.remove(); if (lastFocus === f) lastFocus = null; recolor(); }
      update();
      (lastFocus || fields[fields.length - 1]).input.focus();
    }));
    fields.push(f); rows.append(f.row); recolor();
    return f;
  }
  const recolor = () => fields.forEach((f, i) => { f.dot.style.background = COLORS[i]; });
  function addEmpty() {
    if (fields.length >= MAX_FNS) { toast('함수는 여섯 개까지 그릴 수 있어요.'); return; }
    addRow('').input.focus(); update();
  }
  /** Enter: this function is done, on to the next one (an empty row that is there already, or a new one) */
  function enter(f) {
    if (f.error) { toast(f.error); return; }
    if (!f.input.value.trim()) return;
    const free = fields.find((o) => !o.input.value.trim());
    if (free) free.input.focus(); else addEmpty();
  }

  // keys that a keyboard does not have at hand
  const keys = el('div', 'gr-keys');
  for (const key of KEYS) {
    const b = el('button', key.length > 1 ? 'gr-key' : `gr-key gr-sym${key === 'x' || key === 'e' ? ' gr-it' : ''}`, key);
    b.addEventListener('pointerdown', (e) => e.preventDefault());      // the input keeps its focus and cursor
    b.addEventListener('click', () => {
      const { input } = lastFocus || fields[fields.length - 1];
      input.focus();
      input.setRangeText(key.length > 1 || key === '√' ? `${key}(` : key, input.selectionStart, input.selectionEnd, 'end');
      update();
    });
    keys.append(b);
  }
  const add = el('button', 'gr-add', '+ 함수');
  add.addEventListener('click', addEmpty);
  keys.append(add);

  // the plane
  const frame = el('div', 'gr-frame'), canvas = el('canvas', 'gr-plane');
  canvas.tabIndex = 0; canvas.setAttribute('role', 'img'); canvas.setAttribute('aria-label', '그래프');
  frame.append(canvas);
  const plane = new Plane(canvas, () => describe());

  // what to mark
  const chips = el('div', 'gr-chips');
  for (const [label, key] of [['절편', 'zeros'], ['최대·최소', 'turns'], ['교점', 'cross']]) {
    const b = el('button', 'gr-chip', label);
    b.setAttribute('aria-pressed', 'true');
    b.addEventListener('click', () => { plane.show[key] = !plane.show[key]; b.setAttribute('aria-pressed', plane.show[key]); plane.draw(); describe(); });
    chips.append(b);
  }
  const reset = el('button', 'gr-reset', '처음 크기로');
  reset.addEventListener('click', () => plane.reset());
  chips.append(reset);

  const info = el('div', 'gr-info');
  const put = el('button', 'gr-put', '노트에 넣기');
  put.addEventListener('click', insert);

  function update() {
    const fns = fields.map((f) => {
      let fn = null;
      f.error = null;
      if (f.input.value.trim()) { try { fn = parse(f.input.value); } catch (e) { f.error = e.message; } }
      f.input.classList.toggle('gr-bad', !!f.error);
      f.input.setAttribute('aria-invalid', !!f.error);
      return fn;
    });
    plane.setFns(fns);      // (marks the points and calls describe)
  }

  function describe() {
    const out = [], { pts, fns, show, picked } = plane;
    if (picked) out.push(`고른 점: ${KIND[picked.kind]} ${pair(picked)}`);
    fields.forEach((f, i) => { if (f.error) out.push(`${i + 1}번 식: ${f.error}`); });
    const many = fns.filter(Boolean).length > 1;
    fns.forEach((f, i) => {
      if (!f) return;
      const parts = [], of = (kind) => pts.filter((p) => p.kind === kind && p.fn === i);
      if (show.zeros) {
        parts.push(`x절편 ${of('zero').map((p) => formatNum(p.x)).join(', ') || '없음(보이는 범위)'}`);
        const y0 = f.at(0);
        parts.push(`y절편 ${Number.isFinite(y0) ? formatNum(y0) : '없음'}`);
      }
      if (show.turns) for (const kind of ['max', 'min']) { const t = of(kind).map(pair).join(',  '); if (t) parts.push(`${KIND[kind]} ${t}`); }
      if (parts.length) out.push((many ? `${'①②③④⑤⑥'[i]} ` : '') + parts.join('   ·   '));
    });
    if (show.cross) { const t = pts.filter((p) => p.kind === 'cross').map(pair).join(',  '); if (t) out.push(`교점 ${t}`); }
    info.textContent = out.join('\n') || '식을 적으면 그래프가 그려져요. 끌어서 옮기고 휠로 크기를 바꿔요.';
  }

  function insert() {
    if (busy) return;
    if (!plane.fns.some(Boolean)) { toast('그릴 식이 없어요.'); return; }
    if (!plane.w) return;
    busy = true;
    plane.recalc();      // (the marks may still lag behind a drag)
    const bmp = plane.picture(1400);
    bmp.toBlob((blob) => {
      busy = false;
      if (closed) return;
      if (!blob) { toast('그림을 저장하지 못했어요.'); return; }
      const seen = typeof visibleWidthPt === 'function' ? visibleWidthPt() : visibleWidthPt;
      const w = clamp(seen * 0.62, 150, 380);
      close();
      onInsert?.(blob, w, (w * bmp.height) / bmp.width);
    }, 'image/png');
  }

  function close() {
    if (closed) return;
    closed = true; open = null;
    try { localStorage.setItem(STORE, JSON.stringify(fields.map((f) => f.input.value))); } catch { /* not kept */ }
    plane.destroy(); clearTimeout(sayTimer);
    panel.inert = true;      // (also lets go of the focus)
    panel.classList.add('gr-off');
    setTimeout(() => panel.remove(), matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 220);
    onClose?.();
  }

  // what is typed or turned in here is not for the page
  panel.addEventListener('keydown', (e) => {
    e.stopPropagation();
    if (e.key === 'Escape' && !e.isComposing) { e.preventDefault(); close(); }
  });
  for (const t of ['copy', 'cut', 'paste', 'wheel']) panel.addEventListener(t, (e) => e.stopPropagation(), { passive: true });

  panel.append(head, rows, keys, frame, chips, info, put, say);
  const start = given || lastTyped();
  for (const s of (start.length ? start : ['x^2 - 2x - 3']).slice(0, MAX_FNS)) addRow(s);
  parent.append(panel);
  update();
  void panel.offsetWidth;      // (so that it slides in)
  panel.classList.remove('gr-off');
  panel.focus({ preventScroll: true });
  open = { el: panel, close };
  return open;
}
