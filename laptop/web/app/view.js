// The pages of a document with everything written on them, and the pen.
//
// Every page near the screen has one canvas: the PDF's picture, then covers, pictures, highlighter
// (multiplied) and ink. An edit redraws only the rectangle it touched. Very large pages (zoomed in) get a
// canvas for the visible part only. One more canvas lies over the view for what moves: the stroke being
// written (here or on the tablet), the laser, the lasso and what it holds.
import { el, clamp, newId, newZ, api, q, wheelZoom } from './util.js';
import { inkRuns } from '../shared/ink.js';
import { recognize, fitCurve, adjust, snapLine, scribbleTargets, isLine, isQuad } from './shapes.js';
import { boxOf, isInk, copyOf } from './doc.js';
import { net } from './net.js';

const UNDER = 560;          // px: the small picture that lies under every page, so nothing is ever white while the sharp one is made
const GAP = 14, PAD = 20, MAXPX = 9e6, HANDLE = 9, ROT_UP = 30;
const hypot = Math.hypot, abs = Math.abs, max = Math.max, min = Math.min;
const overlap = (a, b) => !(a[2] < b[0] || a[0] > b[2] || a[3] < b[1] || a[1] > b[3]);

// ---- drawing strokes ---------------------------------------------------------------------------------
const pics = new Map();          // url -> HTMLImageElement
function picture(url, ready) {
  let im = pics.get(url);
  if (!im) {
    im = new Image(); im._wait = []; im.src = url; pics.set(url, im);
    im.onload = () => { im._ok = true; im._wait.forEach((f) => f()); im._wait = []; };
    im.onerror = () => { pics.delete(url); };
    if (pics.size > 120) pics.delete(pics.keys().next().value);
  }
  if (!im._ok) im._wait?.push(ready);
  return im._ok ? im : null;
}

/** a picture that was just made here: shown at once, until its file has been read */
export function keepPicture(url, c) { c._ok = true; pics.set(url, c); const im = new Image(); im._wait = []; im.onload = () => { im._ok = true; pics.set(url, im); }; im.src = url; }

const grains = new Map();
/** the colour pencil: its colour with the paper showing through */
function grain(ctx, color, k) {
  let p = grains.get(color);
  if (!p) {
    const c = el('canvas', { width: 96, height: 96 }), g = c.getContext('2d'), d = g.createImageData(96, 96);
    const n = parseInt(color.slice(1), 16);
    let seed = 7;
    const rnd = () => (seed = (seed * 16807) % 2147483647) / 2147483647;
    for (let i = 0; i < d.data.length; i += 4) { d.data[i] = n >> 16; d.data[i + 1] = (n >> 8) & 255; d.data[i + 2] = n & 255; const r = rnd(); d.data[i + 3] = r < 0.16 ? 70 : 150 + 90 * rnd(); }
    g.putImageData(d, 0, 0);
    p = ctx.createPattern(c, 'repeat'); grains.set(color, p);
  }
  p.setTransform(new DOMMatrix([0.42, 0, 0, 0.42, 0, 0]));
  return p;
}

export function paths(s) {
  if (s._r && s._rn === s.pts.length) return s._r;
  s._rn = s.pts.length;
  if (s.tool === 'hl') {
    const p = new Path2D(); p.moveTo(s.pts[0], s.pts[1]);
    for (let i = 3; i < s.pts.length; i += 3) p.lineTo(s.pts[i], s.pts[i + 1]);
    if (s.pts.length === 3) p.lineTo(s.pts[0] + 0.01, s.pts[1]);
    return (s._r = [[s.w, p]]);
  }
  return (s._r = inkRuns(s.pts, s.w, s.tool).map(([w, xy]) => {
    const p = new Path2D(); p.moveTo(xy[0], xy[1]);
    for (let i = 2; i < xy.length; i += 2) p.lineTo(xy[i], xy[i + 1]);
    if (xy.length === 4 && xy[0] === xy[2] && xy[1] === xy[3]) p.lineTo(xy[0] + 0.01, xy[1]);
    return [w, p];
  }));
}
export function drawInk(ctx, s) {
  ctx.lineCap = ctx.lineJoin = 'round';
  if (s.tool === 'hl') { ctx.globalAlpha = 0.35; ctx.globalCompositeOperation = 'multiply'; }
  ctx.strokeStyle = s.tool === 'pencil' ? grain(ctx, s.c.slice(0, 7)) : s.c;
  if (s.d) {
    const w = s.w * 0.75;
    ctx.setLineDash([w * 2.6, w * 2.8]); ctx.lineWidth = w;
    ctx.beginPath(); ctx.moveTo(s.pts[0], s.pts[1]);
    for (let i = 3; i < s.pts.length; i += 3) ctx.lineTo(s.pts[i], s.pts[i + 1]);
    ctx.stroke(); ctx.setLineDash([]);
  } else for (const [w, p] of paths(s)) { ctx.lineWidth = w; ctx.stroke(p); }
  if (s.tool === 'hl') { ctx.globalAlpha = 1; ctx.globalCompositeOperation = 'source-over'; }
}
/** strokes of one page (in order) onto ctx, only those touching `box`; url(src) gives a picture's address */
export function drawAll(ctx, list, box, url, again, skip) {
  const see = box ? list.filter((s) => overlap(boxOf(s), box) && !skip?.has(s.id)) : list;
  for (const s of see) if (s.tool === 'cover') { const p = s.pts; ctx.fillStyle = '#fff'; ctx.fillRect(min(p[0], p[3]), min(p[1], p[4]), abs(p[3] - p[0]), abs(p[4] - p[1])); }
  for (const s of see) if (s.tool === 'img') {
    const p = s.pts, im = picture(url(s.src), again);
    if (im) ctx.drawImage(im, min(p[0], p[3]), min(p[1], p[4]), abs(p[3] - p[0]), abs(p[4] - p[1]));
    else { ctx.fillStyle = '#6070801f'; ctx.fillRect(p[0], p[1], p[3] - p[0], p[4] - p[1]); }
  }
  for (const s of see) if (s.tool === 'hl') drawInk(ctx, s);
  for (const s of see) if (s.tool !== 'hl' && isInk(s)) drawInk(ctx, s);
}

// ---- geometry ----------------------------------------------------------------------------------------
function ptSeg(px, py, ax, ay, bx, by) {
  const dx = bx - ax, dy = by - ay, l = dx * dx + dy * dy, t = l ? clamp(((px - ax) * dx + (py - ay) * dy) / l, 0, 1) : 0;
  return hypot(px - ax - t * dx, py - ay - t * dy);
}
function segSeg(ax, ay, bx, by, cx, cy, dx, dy) {
  const o = (px, py, qx, qy, rx, ry) => Math.sign((qx - px) * (ry - py) - (qy - py) * (rx - px));
  if (o(ax, ay, bx, by, cx, cy) !== o(ax, ay, bx, by, dx, dy) && o(cx, cy, dx, dy, ax, ay) !== o(cx, cy, dx, dy, bx, by)) return 0;
  return min(ptSeg(ax, ay, cx, cy, dx, dy), ptSeg(bx, by, cx, cy, dx, dy), ptSeg(cx, cy, ax, ay, bx, by), ptSeg(dx, dy, ax, ay, bx, by));
}
function inPoly(x, y, p) {
  let c = false;
  for (let i = 0, j = p.length - 2; i < p.length; j = i, i += 2) if ((p[i + 1] > y) !== (p[j + 1] > y) && x < ((p[j] - p[i]) * (y - p[i + 1])) / (p[j + 1] - p[i + 1]) + p[i]) c = !c;
  return c;
}

/** the line nearest to one of the places, within t */
function near(lines, at, t) { let b = null; for (const l of lines) for (const a of at) if (abs(l - a) < (b ? abs(b.d) : t)) b = { at: l, d: l - a }; return b; }

export class View {
  /** tools: the shared tool settings ({tool, pen, hl, pencil, eraser...}); on: callbacks */
  constructor(tools, on = {}) {
    this.tools = tools; this.on = on;
    this.doc = null; this.zoom = 1; this.P = new Map(); this.tops = []; this.cur = 0;
    this.sel = null; this.region = null; this.act = null; this.remote = new Map(); this.lasers = []; this.hits = []; this.textSel = null;
    this.hidden = new Set(); this.words = new Map(); this.low = new Map();
    this.space = el('div.space'); this.scroll = el('div.scroll', { tabIndex: 0 }, this.space);
    this.over = el('canvas.over'); this.bar = el('div.selbar.pop', { hidden: true });
    this.knob = el('div.pageno', null, '');
    this.ring = el('div.ring', { hidden: true });
    this.el = el('div.view', null, this.scroll, this.over, this.ring, this.knob, this.bar);
    this.octx = this.over.getContext('2d');
    this.scroll.addEventListener('scroll', () => this._scrolled(), { passive: true });
    this.scroll.addEventListener('wheel', (e) => this._wheel(e), { passive: false });
    for (const t of ['touchstart', 'touchmove', 'touchend', 'touchcancel']) this.scroll.addEventListener(t, (e) => this._pinch(e), { passive: false });
    const S = this.scroll;
    S.addEventListener('pointerdown', (e) => this._down(e));
    S.addEventListener('pointermove', (e) => this._move(e));
    S.addEventListener('pointerup', (e) => this._up(e));
    S.addEventListener('pointercancel', (e) => this._up(e, true));
    S.addEventListener('pointerleave', () => { this.ring.hidden = true; this.mouse = null; });
    S.addEventListener('dblclick', (e) => this._dbl(e));
    S.addEventListener('contextmenu', (e) => { e.preventDefault(); if (!this.act) this.on.menu?.(e, this.at(e.clientX, e.clientY)); });
    S.addEventListener('dragstart', (e) => e.preventDefault());
    new ResizeObserver(() => this._resized()).observe(this.el);
    matchMedia(`(resolution: ${devicePixelRatio}dppx)`).addEventListener('change', () => this._resized());
  }

  // ---- document ----
  open(doc, { page = 0, y = 0, zoom } = {}) {
    this.close();
    this.doc = doc; this.tops = []; this.cur = 0;             // (nothing of the pages that were here before)
    if (zoom) this.zoom = zoom;
    this.off = [
      doc.on('ink', (dirty, op, far) => this._ink(dirty, op, far)),
      doc.on('all', () => { this.clearSel(); this.redrawAll(); }), doc.on('pic', () => this.redrawAll()),
      doc.on('pages', () => { const c = min(this.cur, doc.n - 1); this.clearSel(); this._drop(); this.words.clear(); this._lowClear(); this.layout(); this.goto(c); }),
      doc.on('live', (m) => this._live(m)),
    ];
    this._resized(); this.goto(page, y, false);
  }
  close() {
    this.clearSel(); this.clearRegion(); this._clearText(); this.off?.forEach((f) => f()); this.off = null;
    this._drop(); this.hits = []; this.words.clear(); this._lowClear(); this.remote.clear(); this.doc = null; this.paint();
  }
  _drop() { for (const p of this.P.values()) this._unmount(p); this.P.clear(); this.space.replaceChildren(); }

  // ---- layout ----
  _resized() {
    const w = this.el.clientWidth, h = this.el.clientHeight, d = devicePixelRatio;
    if (!w || !h) return;
    const keep = this.doc && this.W && this.tops.length === this.doc.n ? this.lookingAt() : null;
    this.W = w; this.H = h; this.dpr = d;
    this.over.width = w * d; this.over.height = h * d;
    if (!this.doc) return;
    this.layout();
    if (keep) this.goto(keep.pg, keep.y, false);
    this.paint();
  }
  base() {
    const [w, h] = this.doc.sizes[0], W = this.scroll.clientWidth || this.W;
    return max(160, min(W - 2 * PAD, w > h ? max((this.H - 36) * (w / h), 700) : 860));
  }
  layout() {
    const b = this.base() * this.zoom, d = this.doc;
    this.pw = b; this.tops = []; let y = PAD;
    for (const [w, h] of d.sizes) { this.tops.push(y); y += (b * h) / w + GAP; }
    this.full = y - GAP + max(PAD, this.H * 0.3);
    const W = this.scroll.clientWidth || this.W;
    this.sw = max(W, b + 2 * PAD); this.left = (this.sw - b) / 2;
    this.space.style.width = this.sw + 'px'; this.space.style.height = this.full + 'px';
    for (const p of this.P.values()) this._place(p);
    this._visible();
  }
  scale(i) { return this.pw / this.doc.sizes[i][0]; }
  height(i) { const [w, h] = this.doc.sizes[i]; return (this.pw * h) / w; }
  _place(p) {
    const s = this.scale(p.i), st = p.el.style;
    st.left = this.left + 'px'; st.top = this.tops[p.i] + 'px'; st.width = this.pw + 'px'; st.height = this.height(p.i) + 'px';
    st.setProperty('--s', s);
  }
  pageAtY(y) {               // y in the scrolled space
    const t = this.tops; let a = 0, b = t.length - 1;
    while (a < b) { const m = (a + b + 1) >> 1; if (t[m] - GAP / 2 <= y) a = m; else b = m - 1; }
    return a;
  }
  /** a point on the screen -> { pg, x, y } in page points */
  at(cx, cy, pg) {
    const r = this.box || (this.box = this.scroll.getBoundingClientRect());
    const X = cx - r.left + this.scroll.scrollLeft, Y = cy - r.top + this.scroll.scrollTop;
    if (pg === undefined) pg = this.pageAtY(Y);
    const s = this.scale(pg);
    return { pg, x: (X - this.left) / s, y: (Y - this.tops[pg]) / s };
  }
  /** page point -> view pixel */
  px(pg, x, y) { const s = this.scale(pg); return [this.left + x * s - this.scroll.scrollLeft, this.tops[pg] + y * s - this.scroll.scrollTop]; }
  lookingAt() {
    const Y = this.scroll.scrollTop + this.H * 0.35, pg = this.pageAtY(Y);
    return { pg, y: max(0, (this.scroll.scrollTop - this.tops[pg]) / this.scale(pg)), mid: (Y - this.tops[pg]) / this.scale(pg) };
  }
  goto(pg, y = 0, smooth = false) {
    if (!this.doc) return;
    pg = clamp(pg, 0, this.doc.n - 1);
    this.scroll.scrollTo({ top: this.tops[pg] + y * this.scale(pg) - (y ? 0 : 10), behavior: smooth ? 'smooth' : 'instant' });
    this._scrolled();
  }
  /** brings a place (page points) into the middle of the view if it is not comfortably visible */
  reveal(pg, b) {
    const [, y0] = this.px(pg, b[0], b[1]), [, y1] = this.px(pg, b[2], b[3]);
    if (y0 > 50 && y1 < this.H - 50) return;
    const far = abs(y0) > this.H * 3;
    this.scroll.scrollTo({ top: this.tops[pg] + ((b[1] + b[3]) / 2) * this.scale(pg) - this.H * 0.4, behavior: far ? 'instant' : 'smooth' });
  }
  setZoom(z, cx, cy) {
    if (!this.doc) return;
    z = clamp(z, 0.3, 8);
    const r = this.scroll.getBoundingClientRect();
    cx ??= r.left + this.W / 2; cy ??= r.top + this.H / 2;
    const a = this.at(cx, cy);
    this.zoom = z; this._zt = performance.now(); this.layout();
    const s = this.scale(a.pg);
    this.scroll.scrollLeft = this.left + a.x * s - (cx - r.left);
    this.scroll.scrollTop = this.tops[a.pg] + a.y * s - (cy - r.top);
    this.on.zoom?.(z); this._settle(); this.paint();
  }
  fit() { this.setZoom((this.scroll.clientWidth - 2 * PAD) / this.base()); }

  _wheel(e) {
    if (!e.ctrlKey) return;
    e.preventDefault();
    this._zq = (this._zq || 1) * wheelZoom(e);
    this._zx = e.clientX; this._zy = e.clientY;
    this._zr ||= requestAnimationFrame(() => { this._zr = 0; const k = this._zq; this._zq = 1; this.setZoom(this.zoom * k, this._zx, this._zy); });
  }
  /** two fingers on the screen itself: the place between them stays between them (one finger scrolls by itself) */
  _pinch(e) {
    const t = e.touches; if (t.length !== 2 || !this.doc) { this._pz = null; return; }
    const d = Math.hypot(t[0].clientX - t[1].clientX, t[0].clientY - t[1].clientY), x = (t[0].clientX + t[1].clientX) / 2, y = (t[0].clientY + t[1].clientY) / 2;
    if (e.cancelable) e.preventDefault();
    if (!this._pz) { if (this.act) return; this._pz = { d, x, y }; return; }
    const q = this._pz; this._pw = { k: (this._pw?.k || 1) * (d / q.d), dx: (this._pw?.dx || 0) + q.x - x, dy: (this._pw?.dy || 0) + q.y - y, x, y }; this._pz = { d, x, y };
    this._pr ||= requestAnimationFrame(() => { this._pr = 0; const w = this._pw; this._pw = null; this.scroll.scrollLeft += w.dx; this.scroll.scrollTop += w.dy; this.setZoom(this.zoom * w.k, w.x, w.y); });
  }
  _scrolled() {
    this.box = null;
    if (!this.doc) return;
    this._visible();
    if (this.sel || this.region || this.remote.size || this.lasers.length || this.act) this.paint();
    if (this.sel || this.region) this._placeBar();
    this._settle();
    const c = this.lookingAt().pg;
    if (c !== this.cur) { this.cur = c; this.on.page?.(c); }
    this._no();
  }
  _no() {
    this.knob.textContent = `${this.cur + 1} / ${this.doc.n}`;
    this.knob.classList.add('on'); clearTimeout(this._kt); this._kt = setTimeout(() => this.knob.classList.remove('on'), 1100);
  }
  _visible() {
    const a = this.scroll.scrollTop, m = this.H * 0.7;
    const i0 = this.pageAtY(a - m), i1 = this.pageAtY(a + this.H + m);
    for (const [i, p] of this.P) if (i < i0 || i > i1) { this._unmount(p); this.P.delete(i); }
    for (let i = i0; i <= i1; i++) if (!this.P.has(i)) this._mount(i);
  }

  // ---- pages ----
  _mount(i) {
    const cv = el('canvas'), uc = el('canvas.under'), p = { i, el: el('div.page', null, uc, cv), cv, uc, ctx: cv.getContext('2d', { alpha: false }), k: 0, gen: 0 };
    cv.width = cv.height = 0;
    p.layer = el('div.layer'); p.el.append(p.layer);
    this.P.set(i, p); this._place(p); this.space.append(p.el);
    this._under(p);
    if (performance.now() - (this._zt || 0) > 150) this._setup(p);                     // (while zooming: once it rests)
    this._decorate(p);
  }
  // ---- the small picture under each page ----
  _lowClear() { for (const b of this.low.values()) b.then((m) => m?.close?.()); this.low.clear(); }
  /** the small picture of page i -> Promise<ImageBitmap>; the last 30 are kept */
  _low(i) {
    let b = this.low.get(i);
    if (b) { this.low.delete(i); this.low.set(i, b); return b; }
    const L = this.low; b = fetch(this.doc.pageUrl(i, UNDER)).then((r) => (r.ok ? r.blob() : Promise.reject())).then((x) => createImageBitmap(x)).then((m) => { b.m = m; return m; }).catch(() => { if (L.get(i) === b) L.delete(i); return null; });
    L.set(i, b);
    if (L.size > 30) for (const [k, o] of L) if (!this.P.has(k)) { L.delete(k); o.then((m) => m?.close?.()); break; }
    return b;
  }
  _under(p) {
    const b = this._low(p.i); p.low = b; if (b.m) { this._drawUnder(p); return; }
    b.then((m) => { if (m && this.P.get(p.i) === p) { this._drawUnder(p); if (!p.bmp) this._draw(p); } });
  }
  _drawUnder(p) {
    const m = p.low?.m; if (!m || !this.doc) return;
    if (p.uc.width !== m.width || p.uc.height !== m.height) { p.uc.width = m.width; p.uc.height = m.height; }
    const c = p.uc.getContext('2d', { alpha: false }), k = m.width / this.doc.sizes[p.i][0];
    c.setTransform(1, 0, 0, 1, 0, 0); c.drawImage(m, 0, 0); c.setTransform(k, 0, 0, k, 0, 0);
    drawAll(c, this.doc.page(p.i), null, (src) => this.doc.imgUrl(src), () => this._drawUnder(p)); p.uold = false;
  }
  _underSoon(p) { p.uold = true; clearTimeout(p.ut); p.ut = setTimeout(() => { if (p.uold && this.P.get(p.i) === p) this._drawUnder(p); }, 400); }
  /** the pages one will come to next */
  async _ahead() {
    const d = this.doc, n = (this._an = (this._an || 0) + 1);
    for (const o of [1, -1, 2, 3, -2, 4, 5, -3, 6]) { const i = this.cur + o; if (i < 0 || i >= d.n || this.low.has(i)) continue; await this._low(i); if (n !== this._an || this.doc !== d) return; }
  }
  _unmount(p) { p.gen++; clearTimeout(p.ut); p.uc.width = p.uc.height = 0; p.ctl?.abort(); p.bmp?.close?.(); p.bmp = null; p.cv.width = p.cv.height = 0; p.el.remove(); }
  _want(i) {                 // canvas pixels per point, and which part of the page
    const [w, h] = this.doc.sizes[i], k = this.scale(i) * this.dpr;
    if (w * h * k * k <= MAXPX) return { k, r: [0, 0, w, h], all: true };
    const s = this.scale(i), y0 = (this.scroll.scrollTop - this.tops[i]) / s, x0 = (this.scroll.scrollLeft - this.left) / s;
    const vw = this.W / s, vh = this.H / s, m = 0.3;
    const r = [clamp(x0 - vw * m, 0, w), clamp(y0 - vh * m, 0, h), clamp(x0 + vw * (1 + m), 0, w), clamp(y0 + vh * (1 + m), 0, h)].map((v) => Math.round(v * 10) / 10);
    return { k: min(k, Math.sqrt((MAXPX * 1.6) / max(1, (r[2] - r[0]) * (r[3] - r[1])))), r, all: false };
  }
  _setup(p) {
    const q = this._want(p.i);
    if (q.r[2] - q.r[0] < 1 || q.r[3] - q.r[1] < 1) return;
    if (p.k) {              // still good?
      const same = abs(p.k / q.k - 1) < 0.02;
      if (same && q.all === p.all && (q.all || this._covers(p))) return;
    }
    const [w, h] = this.doc.sizes[p.i];
    const cw = max(1, Math.round((q.r[2] - q.r[0]) * q.k)), ch = max(1, Math.round((q.r[3] - q.r[1]) * q.k));
    p.k = q.k; p.r = q.r; p.all = q.all; p.cv.width = cw; p.cv.height = ch;
    const st = p.cv.style;
    st.left = (q.r[0] / w) * 100 + '%'; st.top = (q.r[1] / h) * 100 + '%'; st.width = ((q.r[2] - q.r[0]) / w) * 100 + '%'; st.height = ((q.r[3] - q.r[1]) / h) * 100 + '%';
    this._draw(p);
    this._fetch(p);
  }
  _covers(p) {               // does the canvas of a large page still hold what is visible?
    const s = this.scale(p.i), [w, h] = this.doc.sizes[p.i];
    const v = [(this.scroll.scrollLeft - this.left) / s, (this.scroll.scrollTop - this.tops[p.i]) / s]; v.push(v[0] + this.W / s, v[1] + this.H / s);
    return max(0, v[0]) >= p.r[0] - 1 && max(0, v[1]) >= p.r[1] - 1 && min(w, v[2]) <= p.r[2] + 1 && min(h, v[3]) <= p.r[3] + 1;
  }
  async _fetch(p) {
    const gen = ++p.gen; p.ctl?.abort(); const ctl = (p.ctl = new AbortController());
    const w = Math.round(this.doc.sizes[p.i][0] * p.k), r = p.r;
    try {
      const resp = await fetch(this.doc.pageUrl(p.i, p.all ? min(4096, w) : min(16384, w), p.all ? null : r), { signal: ctl.signal });
      if (!resp.ok) throw new Error(resp.status);
      const b = await createImageBitmap(await resp.blob());
      if (gen !== p.gen) { b.close(); return; }
      p.bmp?.close?.(); p.bmp = b; p.br = r;
      this._draw(p); p.el.classList.add('ready');
    } catch (e) { if (e.name !== 'AbortError' && gen === p.gen) setTimeout(() => gen === p.gen && this._fetch(p), 1500); }
  }
  _draw(p, box) {
    const c = p.ctx, k = p.k; if (!k || !this.doc || this.P.get(p.i) !== p) return;
    c.setTransform(1, 0, 0, 1, 0, 0); c.save();
    let b = p.r;
    if (box) {
      const g = 1.5 / k;
      b = [max(p.r[0], box[0] - g), max(p.r[1], box[1] - g), min(p.r[2], box[2] + g), min(p.r[3], box[3] + g)];
      if (b[2] <= b[0] || b[3] <= b[1]) { c.restore(); return; }
      const x0 = Math.floor((b[0] - p.r[0]) * k), y0 = Math.floor((b[1] - p.r[1]) * k), x1 = Math.ceil((b[2] - p.r[0]) * k), y1 = Math.ceil((b[3] - p.r[1]) * k);
      c.beginPath(); c.rect(x0, y0, x1 - x0, y1 - y0); c.clip();
      b = [p.r[0] + x0 / k, p.r[1] + y0 / k, p.r[0] + x1 / k, p.r[1] + y1 / k];
    }
    c.fillStyle = '#fff'; c.fillRect(0, 0, p.cv.width, p.cv.height);
    c.setTransform(k, 0, 0, k, -p.r[0] * k, -p.r[1] * k);
    const lm = p.low?.m, [pw, ph] = this.doc.sizes[p.i];
    if (lm && (!p.bmp || p.br[0] > p.r[0] + 0.5 || p.br[1] > p.r[1] + 0.5 || p.br[2] < p.r[2] - 0.5 || p.br[3] < p.r[3] - 0.5)) c.drawImage(lm, 0, 0, pw, ph);
    if (p.bmp) { c.imageSmoothingQuality = 'high'; c.drawImage(p.bmp, p.br[0], p.br[1], p.br[2] - p.br[0], p.br[3] - p.br[1]); }
    drawAll(c, this.doc.page(p.i), b, (src) => this.doc.imgUrl(src), () => this._draw(p), this.hidden);
    c.restore();
  }
  redrawAll() { for (const p of this.P.values()) { this._draw(p); this._underSoon(p); } this.paint(); }
  _settle() {
    clearTimeout(this._st);
    this._st = setTimeout(() => {
      if (!this.doc) return; const m = this.scroll.scrollTop + this.H / 2, far = (p) => { const a = this.tops[p.i], b = a + this.height(p.i); return m < a ? a - m : m > b ? m - b : 0; };
      for (const p of [...this.P.values()].sort((a, b) => far(a) - far(b))) this._setup(p);               // what one looks at comes first
      clearTimeout(this._at); this._at = setTimeout(() => this.doc && this._ahead(), 350);
    }, 90);
  }
  _ink(dirty, op, far) {
    if (op.op === 'add') for (const s of op.s) this.remote.delete(s.id);
    if (far && this.sel) { const ids = op.ids || op.s.map((s) => s.id); if (ids.some((id) => this.sel.ids.has(id))) this.clearSel(); }
    for (const [pg, box] of dirty) { const p = this.P.get(pg); if (p) { this._draw(p, box); this._underSoon(p); } }
    this.paint();
  }

  // ---- what lies on a page besides its picture: search hits, problem buttons, chosen text ----
  decorate() { for (const p of this.P.values()) this._decorate(p); }
  _decorate(p) {
    const L = p.layer, at = (b, cls, props, ...k) => el('div.' + cls, { ...props, style: { left: `calc(var(--s)*${b[0]}px)`, top: `calc(var(--s)*${b[1]}px)`, width: `calc(var(--s)*${b[2] - b[0]}px)`, height: `calc(var(--s)*${b[3] - b[1]}px)` } }, ...k);
    L.replaceChildren();
    this.hits.forEach((h, n) => { if (h[0] === p.i) L.append(at(h.slice(1), 'hit' + (n === this.hit ? '.now' : ''))); });
    if (this.textSel) for (const b of this.textSel.boxes.filter((x) => x[0] === p.i)) L.append(at(b.slice(1), 'tsel'));
    if (this.spots) for (const e of this.spots) if (e.page === p.i) {
      const [w] = this.doc.sizes[p.i], x = e.box ? clamp(e.box[2], 40, w - 2) : w - 14, y = e.box ? e.box[1] : e.y;
      const b = el('button.spot' + (this.doc.marks[e.n] ? '.' + this.doc.marks[e.n] : ''), { onclick: () => this.on.spot?.(e.n), ariaLabel: `${e.n}번 정답과 해설`, style: { left: `calc(var(--s)*${x}px)`, top: `calc(var(--s)*${max(0, y)}px)` } }, this.doc.marks[e.n] === 'x' ? '✕' : this.doc.marks[e.n] === 'o' ? '○' : '✓');
      b.dataset.tip = `${e.n}번 정답·해설`; L.append(b);
    }
  }

  // ---- the moving layer ----
  paint() { this._pr ||= requestAnimationFrame(() => { this._pr = 0; this._paint(); }); }
  _onPage(c, pg) { const s = this.scale(pg), [x, y] = this.px(pg, 0, 0), d = this.dpr; c.setTransform(s * d, 0, 0, s * d, x * d, y * d); return s; }
  _paint() {
    const c = this.octx, d = this.dpr || 1;
    c.setTransform(1, 0, 0, 1, 0, 0);
    if (this._was) c.clearRect(0, 0, this.over.width, this.over.height);
    this._was = false;
    if (!this.doc) return;
    const A = this.act, now = performance.now();
    const clipPage = (pg) => { const [w, h] = this.doc.sizes[pg]; c.save(); this._onPage(c, pg); c.beginPath(); c.rect(0, 0, w, h); c.clip(); };
    for (const [id, r] of this.remote) {
      if (now - r.t > 8000) { this.remote.delete(id); continue; }
      if (r.s.tool === 'laser' || r.s.pts.length < 3) continue;
      this._was = true; clipPage(r.s.pg); drawInk(c, r.s); c.restore();
    }
    if (A?.t === 'draw' && A.s.pts.length) { this._was = true; clipPage(A.s.pg); drawInk(c, A.s); c.restore(); }
    // laser
    let glow = false;
    for (const l of this.lasers) {
      const a = l.end ? 1 - (now - l.end) / 900 : 1;
      if (a <= 0) continue;
      glow = true; this._was = true; c.save(); const s = this._onPage(c, l.pg);
      c.globalAlpha = a; c.lineCap = c.lineJoin = 'round'; c.beginPath(); c.moveTo(l.pts[0], l.pts[1]);
      for (let i = 2; i < l.pts.length; i += 2) c.lineTo(l.pts[i], l.pts[i + 1]);
      if (l.pts.length === 2) c.lineTo(l.pts[0] + 0.1, l.pts[1]);
      c.shadowColor = '#ff2d2d'; c.shadowBlur = 12 * d; c.strokeStyle = '#ff3b3b'; c.lineWidth = 4.5 / s; c.stroke();
      c.shadowBlur = 0; c.strokeStyle = '#fff'; c.lineWidth = 1.6 / s; c.stroke(); c.restore();
    }
    this.lasers = this.lasers.filter((l) => !l.end || now - l.end < 900);
    if (glow && this.lasers.some((l) => l.end)) this.paint();
    const acc = getComputedStyle(this.el).getPropertyValue('--accent') || '#2f6fed', vio = getComputedStyle(this.el).getPropertyValue('--violet') || '#7a5cfa';
    if (A?.t === 'lasso' && A.pts.length > 3) {
      this._was = true; c.save(); c.setTransform(d, 0, 0, d, 0, 0);
      c.beginPath(); for (let i = 0; i < A.pts.length; i += 2) { const [x, y] = this.px(A.pg, A.pts[i], A.pts[i + 1]); i ? c.lineTo(x, y) : c.moveTo(x, y); }
      c.closePath(); c.fillStyle = A.area ? '#7a5cfa14' : '#2f6fed12'; c.fill();
      c.setLineDash([5, 5]); c.lineDashOffset = -(now / 40) % 10; c.lineWidth = 1.6; c.strokeStyle = A.area ? vio : acc; c.stroke(); c.restore(); this.paint();
    }
    if (this.sel) this._paintSel(c, acc);
    if (this.region) {
      this._was = true; c.save(); c.setTransform(d, 0, 0, d, 0, 0);
      const R = this.region, [x0, y0] = this.px(R.pg, R.b[0], R.b[1]), [x1, y1] = this.px(R.pg, R.b[2], R.b[3]);
      c.fillStyle = '#7a5cfa12'; c.fillRect(x0, y0, x1 - x0, y1 - y0); c.setLineDash([6, 4]); c.lineWidth = 1.6; c.strokeStyle = vio; c.strokeRect(x0, y0, x1 - x0, y1 - y0);
      c.setLineDash([]); for (const [x, y] of [[x0, y0], [x1, y0], [x0, y1], [x1, y1]]) this._dot(c, x, y, vio);
      c.restore();
    }
  }
  _tag(c, t, x, y) { c.font = '600 13px "Malgun Gothic",sans-serif'; const w = c.measureText(t).width + 18; c.fillStyle = '#1b1c20dd'; c.beginPath(); c.roundRect(x - w / 2, y - 13, w, 26, 8); c.fill(); c.fillStyle = '#fff'; c.textAlign = 'center'; c.textBaseline = 'middle'; c.fillText(t, x, y + 1); }
  _dot(c, x, y, col, r = 5) { c.beginPath(); c.arc(x, y, r, 0, 7); c.fillStyle = '#fff'; c.fill(); c.lineWidth = 2; c.strokeStyle = col; c.stroke(); }
  _paintSel(c, acc) {
    const S = this.sel, A = this.act, d = this.dpr; this._was = true;
    if (S.moving) {
      c.save(); this._onPage(c, S.pg);
      if (S.preview) for (const s of S.preview) drawInk(c, s);
      else { c.globalAlpha = S.fade ?? 1; c.transform(...S.m); drawAll(c, S.list, null, (src) => this.doc.imgUrl(src), () => this.paint()); }
      c.restore();
    }
    const b = S.box;
    c.save(); c.setTransform(d, 0, 0, d, 0, 0); c.lineWidth = 1.5; c.strokeStyle = acc;
    if (S.line && !(S.moving && !S.preview)) {
      const p = (S.preview?.[0] || S.list[0]).pts;
      for (const i of [0, p.length - 3]) this._dot(c, ...this.px(S.pg, p[i], p[i + 1]), acc, 6);
      c.restore(); return;
    }
    const T = (x, y) => { const m = S.moving && !S.preview ? S.m : [1, 0, 0, 1, 0, 0]; return this.px(S.pg, m[0] * x + m[2] * y + m[4], m[1] * x + m[3] * y + m[5]); };
    const g = S.img ? 0 : 5 / this.scale(S.pg), C = [[b[0] - g, b[1] - g], [b[2] + g, b[1] - g], [b[2] + g, b[3] + g], [b[0] - g, b[3] + g]].map((p) => T(...p));
    if (S.pop) { c.restore(); return; }
    c.beginPath(); C.forEach((p, i) => (i ? c.lineTo(...p) : c.moveTo(...p))); c.closePath(); if (!S.img) c.setLineDash([5, 4]); c.stroke(); c.setLineDash([]);
    if (S.moving && S.img && (A?.gx || A?.gy)) {       // lined up with something: show with what
      const [w, h] = this.doc.sizes[S.pg]; c.save(); c.strokeStyle = '#ff3d81'; c.lineWidth = 1; c.beginPath(); if (A.gx) { c.moveTo(...this.px(S.pg, A.gx.at, 0)); c.lineTo(...this.px(S.pg, A.gx.at, h)); } if (A.gy) { c.moveTo(...this.px(S.pg, 0, A.gy.at)); c.lineTo(...this.px(S.pg, w, A.gy.at)); } c.stroke(); c.restore();
    }
    if (S.moving && S.img && (A?.t === 'size' || A?.t === 'pull')) { const cm = (v) => (v / 28.3465).toFixed(1); this._tag(c, `${cm((b[2] - b[0]) * S.m[0])} × ${cm((b[3] - b[1]) * S.m[3])} cm`, (C[0][0] + C[2][0]) / 2, (C[0][1] + C[2][1]) / 2); }
    if (!S.moving) {
      for (const p of C) this._dot(c, ...p, acc);
      if (S.img) this._sides([C[0][0], C[0][1], C[2][0], C[2][1]]).forEach((p, i) => { if (!p) return; const w = i % 2 ? 6 : 18, h = i % 2 ? 18 : 6; c.beginPath(); c.roundRect(p[0] - w / 2, p[1] - h / 2, w, h, 3); c.fillStyle = '#fff'; c.fill(); c.lineWidth = 1.5; c.stroke(); });
      if (S.turn) { const mx = (C[0][0] + C[1][0]) / 2, my = C[0][1]; c.beginPath(); c.moveTo(mx, my); c.lineTo(mx, my - ROT_UP + 6); c.stroke(); this._dot(c, mx, my - ROT_UP, acc, 6); }
      if (S.quad) { const p = S.list[0].pts; for (let i = 0; i < 4; i++) this._dot(c, ...this.px(S.pg, (p[3 * i] + p[3 * i + 3]) / 2, (p[3 * i + 1] + p[3 * i + 4]) / 2), acc, 4); }
    } else if (A?.t === 'turn') {
      const [x, y] = T((b[0] + b[2]) / 2, (b[1] + b[3]) / 2), deg = Math.round((A.ang * 180) / Math.PI), tx = `${deg}°`;
      c.font = '600 13px "Malgun Gothic",sans-serif'; const w = c.measureText(tx).width + 16; c.fillStyle = '#1b1c20dd'; c.beginPath(); c.roundRect(x - w / 2, y - 12, w, 24, 8); c.fill(); c.fillStyle = '#fff'; c.textAlign = 'center'; c.textBaseline = 'middle'; c.fillText(tx, x, y + 1);
    }
    c.restore();
  }

  // ---- the pen ----
  toolOf(e) {
    if (e.button === 1 || this.panKey) return 'hand';
    if (e.pointerType === 'pen' && (e.button === 5 || e.buttons & 32)) return 'eraser';
    return this.tools.tool;
  }
  _down(e) {
    if (!this.doc || this.act || e.button === 2 || e.target.closest('.spot')) return;
    if (e.pointerType === 'touch' && !this.tools.finger) return;                       // fingers scroll
    const r = this.scroll.getBoundingClientRect();
    if (e.clientX > r.left + this.scroll.clientWidth || e.clientY > r.top + this.scroll.clientHeight) return;    // the scroll bar
    this.box = null; this.on.focus?.();
    const t = this.toolOf(e), a = this.at(e.clientX, e.clientY);
    if (e.button === 1) e.preventDefault();
    this.scroll.focus({ preventScroll: true });
    try { this.scroll.setPointerCapture(e.pointerId); } catch { /* gone already */ }
    if (t === 'hand') { this.act = { t: 'pan', x: e.clientX, y: e.clientY, sx: this.scroll.scrollLeft, sy: this.scroll.scrollTop }; this.el.classList.add('panning'); return; }
    this._popEnd(); const was = !!this.sel?.img;
    if (this.sel && this._grab(e, a)) return;
    if (this.region && this._grabRegion(e, a)) return;
    this.clearSel(); this.clearRegion(); this._clearText();
    const [w, h] = this.doc.sizes[a.pg], inside = a.x >= -4 && a.y >= -4 && a.x <= w + 4 && a.y <= h + 4;
    if (t === 'select') { const p = this.pictureAt(a.pg, a.x, a.y); if (!p) return this._textDown(e, a); this.select(a.pg, [p.id]); this._grab(e, a); this.act.fresh = true; return; }
    if (!inside && t !== 'lasso' && t !== 'area' && t !== 'eraser') return;
    if (t === 'eraser') { this.act = { t: 'erase', mode: this.tools.eraser.mode, gone: new Map(), made: new Map(), pg: a.pg, x: a.x, y: a.y }; this._erase(a); return; }
    if (t === 'lasso' || t === 'area') { this.act = { t: 'lasso', area: t === 'area', pg: a.pg, pts: [a.x, a.y] }; return; }
    if (t === 'laser') { const l = { pg: a.pg, pts: [a.x, a.y], id: newId() }; this.lasers.push(l); this.act = { t: 'laser', l, sent: 0 }; this.paint(); return; }
    const cfg = this.tools[t];
    this.act = { t: 'draw', off: was, pen: e.pointerType === 'pen', sx: a.x, sy: a.y, ex: a.x, ey: a.y, still: [e.clientX, e.clientY], raw: 0, sent: 0, lt: e.timeStamp, p: 0.5,
      s: { id: newId(), pg: a.pg, tool: t, c: cfg.c, w: cfg.w, pts: [], z: newZ(), ...(cfg.dash && t === 'pen' ? { d: 1 } : {}) } };
    this._point(this.act, a.x, a.y, e); this._arm(); this.paint();
  }
  _press(A, e, d) {
    if (A.s.tool === 'hl') return 0.5;
    if (A.pen) return clamp(e.pressure || 0.02, 0.02, 1);
    const dt = max(1, e.timeStamp - A.lt), v = d / dt;                              // a mouse has no pressure: a quick line is a little thinner
    A.p += (clamp(0.66 - v * 0.22, 0.4, 0.66) - A.p) * 0.25;
    return A.p;
  }
  _point(A, x, y, e) {
    const pts = A.s.pts, d = hypot(x - A.ex, y - A.ey), k = this.scale(A.s.pg);
    if (pts.length && d * k < 0.35) return;
    const f = A.pen ? 0.8 : 0.52;                                                   // take the tremble out
    A.ex = x; A.ey = y; A.sx += (x - A.sx) * f; A.sy += (y - A.sy) * f;
    const p = this._press(A, e, d * k); A.lt = e.timeStamp;
    pts.push(+A.sx.toFixed(2), +A.sy.toFixed(2), +p.toFixed(3)); A.s._r = null; A.s._b = null;
  }
  _arm() {                   // resting the pen at the end of a stroke makes a clean shape of it
    clearTimeout(this._snap);
    const A = this.act;
    if (!A || A.t !== 'draw' || A.fit || this.tools.shapes === false) return;
    this._snap = setTimeout(() => {
      if (this.act !== A || A.s.pts.length < 9) return;
      const hl = A.s.tool === 'hl', fit = recognize(A.s.pts, [A.ex, A.ey]) || (hl ? null : fitCurve(A.s.pts, [A.ex, A.ey]));
      if (!fit || (hl && fit.kind !== 'line')) return;
      A.fit = fit; A.s.pts = fit.pts.slice(); A.s._r = A.s._b = null; A.sent = 0; this._stream(A, true); this.paint();
    }, 520);
  }
  _stream(A, all) {          // the stroke as it grows, for the tablet and the other view
    const n = A.s.pts.length; if (!all && n - A.sent < 3) return;
    const now = performance.now(); if (!all && now - (A.lastSent || 0) < 33) return;
    A.lastSent = now; const { id, pg, tool, c, w, d } = A.s;
    net.send({ t: 'live', rel: this.doc.rel, id, pg, tool, c, w, d, i: A.sent, pts: A.s.pts.slice(A.sent) }); A.sent = n;
  }
  _move(e) {
    const A = this.act;
    if (!A) { this._hover(e); return; }
    let evs = e.getCoalescedEvents?.(); if (!evs?.length) evs = [e];
    if (A.t === 'pan') { this.scroll.scrollLeft = A.sx - (e.clientX - A.x); this.scroll.scrollTop = A.sy - (e.clientY - A.y); return; }
    if (A.t === 'draw') {
      if (hypot(e.clientX - A.still[0], e.clientY - A.still[1]) > 3.5) { A.still = [e.clientX, e.clientY]; this._arm(); }
      if (A.fit) { const a = this.at(e.clientX, e.clientY, A.s.pg); A.s.pts = adjust(A.fit, a.x, a.y, 3 / this.scale(A.s.pg)).slice(); A.s._r = A.s._b = null; A.sent = 0; this._stream(A); this.paint(); return; }
      if (e.shiftKey && A.s.pts.length) {                                             // Shift: a straight line
        const a = this.at(e.clientX, e.clientY, A.s.pg), [x, y] = snapLine(A.s.pts[0], A.s.pts[1], a.x, a.y, 4);
        A.s.pts = [A.s.pts[0], A.s.pts[1], 0.5, x, y, 0.5]; A.s._r = A.s._b = null; A.line = true; A.sent = 0; this._stream(A); this.paint(); return;
      }
      for (const v of evs) { const a = this.at(v.clientX, v.clientY, A.s.pg); this._point(A, a.x, a.y, v); }
      this._stream(A); this.paint(); return;
    }
    if (A.t === 'erase') { this._ring(e); for (const v of evs) this._erase(this.at(v.clientX, v.clientY)); return; }
    const a = this.at(e.clientX, e.clientY, A.pg ?? A.l?.pg ?? this.sel?.pg);
    if (A.t === 'lasso') { for (const v of evs) { const b = this.at(v.clientX, v.clientY, A.pg); A.pts.push(b.x, b.y); } this.paint(); }
    else if (A.t === 'laser') {
      for (const v of evs) { const b = this.at(v.clientX, v.clientY, A.l.pg); A.l.pts.push(b.x, b.y); }
      const now = performance.now(); if (now - (A.lastSent || 0) > 33) { A.lastSent = now; net.send({ t: 'live', rel: this.doc.rel, id: A.l.id, pg: A.l.pg, tool: 'laser', c: '#ff3b3b', w: 2, i: A.sent, pts: thirds(A.l.pts, A.sent) }); A.sent = (A.l.pts.length / 2) * 3; }
      this.paint();
    } else if (A.t === 'text') this._textMove(a, e);
    else if (A.t === 'rmove') { const R = this.region, [w, h] = this.doc.sizes[R.pg], dx = clamp(a.x - A.x, -A.b[0], w - A.b[2]), dy = clamp(a.y - A.y, -A.b[1], h - A.b[3]); R.b = [A.b[0] + dx, A.b[1] + dy, A.b[2] + dx, A.b[3] + dy]; this.paint(); this._placeBar(); }
    else if (A.t === 'rsize') { const R = this.region, [w, h] = this.doc.sizes[R.pg]; R.b = [min(a.x, A.ox), min(a.y, A.oy), max(a.x, A.ox), max(a.y, A.oy)].map((v, i) => clamp(v, 0, i % 2 ? h : w)); this.paint(); this._placeBar(); }
    else this._selMove(A, a, e);
  }
  _up(e, cancel) {
    const A = this.act; if (!A) return;
    this.act = null; clearTimeout(this._snap); this.el.classList.remove('panning');
    if (A.t === 'draw') {       // (off: a tap beside the chosen picture only lets go of it)
      if (cancel || A.s.pts.length < 3 || (A.off && !A.fit && hypot(...[0, 1].map((i) => boxOf(A.s)[i + 2] - boxOf(A.s)[i])) * this.scale(A.s.pg) < 9)) { net.send({ t: 'live', rel: this.doc.rel, id: A.s.id, end: 1 }); this.paint(); return; }
      const s = A.s; s._r = s._b = null;
      if (!A.fit && !A.line) {
        const a = this.at(e.clientX, e.clientY, s.pg); s.pts.push(+a.x.toFixed(2), +a.y.toFixed(2), s.pts[s.pts.length - 1]);
        if (!A.pen && s.tool !== 'hl') taper(s.pts);
        s.pts = smooth(s.pts);
        if (s.tool === 'pen' && this.tools.scribble !== false) {
          const hit = scribbleTargets(s.pts, this.doc.page(s.pg), s.id);
          if (hit.length) { net.send({ t: 'live', rel: this.doc.rel, id: s.id, end: 1 }); this.doc.del(hit); this.paint(); return; }
        }
      }
      this.doc.add([s]); this.on.stroke?.(s); return;
    }
    if (A.t === 'erase') return this._eraseEnd(A);
    if (A.t === 'laser') { A.l.end = performance.now(); net.send({ t: 'live', rel: this.doc.rel, id: A.l.id, end: 1 }); this.paint(); return; }
    if (A.t === 'lasso') { if (!cancel) A.area ? this._regionEnd(A) : this._lassoEnd(A); this.paint(); return; }
    if (A.t === 'text') return this._textEnd(A);
    if (A.t === 'pan') return;
    if (A.t === 'rmove' || A.t === 'rsize') { this._placeBar(); return; }
    this._selEnd(A, cancel);
  }
  _live(m) {
    if (m.tool === 'laser' || this.lasers.some((l) => l.id === m.id)) {
      let l = this.lasers.find((x) => x.id === m.id);
      if (m.end) { if (l) l.end = performance.now(); } else {
        if (!l) this.lasers.push((l = { id: m.id, pg: m.pg, pts: [] }));
        for (let i = 0; i < m.pts.length; i += 3) l.pts.push(m.pts[i], m.pts[i + 1]);
        clearTimeout(l.to); l.to = setTimeout(() => { l.end ||= performance.now(); this.paint(); }, 3000);
      }
      this.paint(); return;
    }
    if (m.end) { this.remote.delete(m.id); this.paint(); return; }
    if (this.doc.strokes.has(m.id)) return;                    // (it was finished already)
    let r = this.remote.get(m.id);
    if (!r) this.remote.set(m.id, (r = { s: { id: m.id, pg: m.pg, tool: m.tool, c: m.c, w: m.w, d: m.d, pts: [] } }));
    r.s.pts.length = min(r.s.pts.length, m.i || 0); r.s.pts.push(...m.pts); r.s._r = null; r.t = performance.now();
    this.paint();
  }

  // ---- hovering ----
  _hover(e) {
    if (!this.doc) return;
    const t = this.toolOf(e); let cur = ''; this.mouse = [e.clientX, e.clientY];
    if (t === 'eraser') { this._ring(e); cur = 'none'; } else this.ring.hidden = true;
    if (this.sel || this.region) { const h = this._hit(e.clientX, e.clientY); if (h) cur = h.cur; }
    if (!cur && t === 'select') { const a = this.at(e.clientX, e.clientY); if (this.pictureAt(a.pg, a.x, a.y)) cur = 'move'; }
    if (!cur) cur = t === 'hand' ? 'grab' : t === 'select' ? 'text' : 'crosshair';
    if (this._cur !== cur) this.scroll.style.cursor = this._cur = cur;
  }
  _ring(e) {
    const r = this.el.getBoundingClientRect(), d = this.tools.eraser.r * 2;
    this.ring.hidden = false; this.ring.style.width = this.ring.style.height = d + 'px'; this.ring.style.transform = `translate(${e.clientX - r.left - d / 2}px,${e.clientY - r.top - d / 2}px)`;
  }

  // ---- erasing (live; one undo step for the whole swipe) ----
  _erase(a) {
    const A = this.act, d = this.doc;
    if (a.pg !== A.pg) { A.pg = a.pg; A.x = a.x; A.y = a.y; }
    const s = this.scale(a.pg), r = this.tools.eraser.r / s, { x: x0, y: y0 } = A, x1 = a.x, y1 = a.y; A.x = x1; A.y = y1;
    const sweep = [min(x0, x1) - r, min(y0, y1) - r, max(x0, x1) + r, max(y0, y1) + r];
    let dirty = null;
    const mark = (b) => { dirty = dirty ? [min(dirty[0], b[0]), min(dirty[1], b[1]), max(dirty[2], b[2]), max(dirty[3], b[3])] : b.slice(); };
    const drop = (st) => { if (!A.made.delete(st.id)) A.gone.set(st.id, st); d.strokes.delete(st.id); mark(boxOf(st)); };
    for (const st of d.page(a.pg).slice()) {
      if (!isInk(st) || !overlap(boxOf(st), sweep)) continue;
      const p = st.pts, n = p.length / 3, reach = r + st.w / 2;
      if (A.mode === 'stroke') {
        for (let k = 0; k < max(1, n - 1); k++) { const j = min(k + 1, n - 1); if (segSeg(p[3 * k], p[3 * k + 1], p[3 * j], p[3 * j + 1], x0, y0, x1, y1) < reach) { drop(st); break; } }
        continue;
      }
      const step = max(r / 3, 0.3), q = [];
      for (let k = 0; k < n; k++) {
        if (k) { const ax = p[3 * k - 3], ay = p[3 * k - 2], bx = p[3 * k], by = p[3 * k + 1], m = Math.floor(hypot(bx - ax, by - ay) / step); for (let j = 1; j < m; j++) { const t = j / m; q.push(ax + (bx - ax) * t, ay + (by - ay) * t, p[3 * k - 1] + (p[3 * k + 2] - p[3 * k - 1]) * t); } }
        q.push(p[3 * k], p[3 * k + 1], p[3 * k + 2]);
      }
      const keep = []; let any = false;
      for (let k = 0; k < q.length; k += 3) { const cut = ptSeg(q[k], q[k + 1], x0, y0, x1, y1) < reach; keep.push(!cut); any ||= cut; }
      if (!any) continue;
      drop(st); let piece = [];
      const flush = () => { if (piece.length >= 6) { const ns = copyOf({ ...st, pts: piece }, { id: newId() }); A.made.set(ns.id, ns); d.strokes.set(ns.id, ns); } piece = []; };
      keep.forEach((k, i) => { if (k) piece.push(+q[3 * i].toFixed(2), +q[3 * i + 1].toFixed(2), +q[3 * i + 2].toFixed(3)); else flush(); }); flush();
    }
    if (dirty) { d.pages[a.pg] = null; const P = this.P.get(a.pg); if (P) this._draw(P, dirty); d.emit('ink', new Map([[a.pg, dirty]]), { op: 'x', ids: [] }, false); }
  }
  _eraseEnd(A) {
    const del = [...A.gone.values()], add = [...A.made.values()], d = this.doc;
    if (!del.length && !add.length) return;
    for (const s of add) d.strokes.delete(s.id);
    for (const s of del) d.strokes.set(s.id, s);
    d.pages = [];
    d.edit([{ op: 'del', ids: del.map((s) => s.id) }, ...(add.length ? [{ op: 'add', s: add }] : [])], [...(add.length ? [{ op: 'del', ids: add.map((s) => s.id) }] : []), { op: 'add', s: del.map((s) => copyOf(s)) }]);
  }

  // ---- lasso ----
  _lassoEnd(A) {
    const s = this.scale(A.pg), P = A.pts, list = this.doc.page(A.pg), ids = [];
    let span = 0; for (let i = 2; i < P.length; i += 2) span = max(span, hypot(P[i] - P[0], P[i + 1] - P[1]));
    if (span * s < 8) { const h = this.strokeAt(A.pg, P[0], P[1]); if (h) ids.push(h.id); } else for (const st of list) {
      const p = st.pts;
      if (st.tool === 'cover') continue;
      if (st.tool === 'img') { const c = [[p[0], p[1]], [p[3], p[1]], [p[3], p[4]], [p[0], p[4]], [(p[0] + p[3]) / 2, (p[1] + p[4]) / 2]]; if (c.filter((q) => inPoly(q[0], q[1], P)).length >= 3) ids.push(st.id); continue; }
      const n = p.length / 3, step = max(1, Math.floor(n / 40)); let hit = 0, tot = 0;
      for (let i = 0; i < n; i += step) { tot++; if (inPoly(p[3 * i], p[3 * i + 1], P)) hit++; }
      if (tot && hit / tot >= 0.5) ids.push(st.id);
    }
    this.select(A.pg, ids);
  }
  strokeAt(pg, x, y, reach = 12) {
    let best = null, bd = reach / this.scale(pg);
    for (const st of this.doc.page(pg)) {
      if (st.tool === 'cover') continue;
      const b = boxOf(st); if (x < b[0] - bd || x > b[2] + bd || y < b[1] - bd || y > b[3] + bd) continue;
      if (st.tool === 'img') { if (!best || best.tool === 'img') best = st; continue; }
      const p = st.pts, n = p.length / 3;
      for (let k = 0; k < max(1, n - 1); k++) { const j = min(k + 1, n - 1), d = ptSeg(x, y, p[3 * k], p[3 * k + 1], p[3 * j], p[3 * j + 1]); if (d < bd) { bd = d; best = st; } }
    }
    return best;
  }
  select(pg, ids) {
    if (!ids.length) { this.clearSel(); return; }
    const list = ids.map((id) => this.doc.strokes.get(id)).filter(Boolean); if (!list.length) return;
    list.sort((a, b) => (a.z || 0) - (b.z || 0));
    let b = null; for (const s of list) { const q = boxOf(s); b = b ? [min(b[0], q[0]), min(b[1], q[1]), max(b[2], q[2]), max(b[3], q[3])] : q.slice(); }
    const one = list.length === 1 ? list[0] : null;
    this.sel = { pg, ids: new Set(ids), list, box: b, m: [1, 0, 0, 1, 0, 0], moving: false, line: !!one && isLine(one), quad: !!one && isQuad(one), turn: list.every(isInk), img: one?.tool === 'img' ? one : null };
    this.on.selected?.(this.sel); this._placeBar(); this.paint();
  }
  clearSel() {
    if (!this.sel) return;
    const pg = this.sel.pg, had = this.hidden.size; this.sel = null; this.hidden.clear(); this.bar.hidden = true;
    if (had) { const p = this.P.get(pg); if (p) this._draw(p); }
    this.on.selected?.(null); this.paint();
  }
  /** the box of the selection (or of the area tool) in view pixels */
  _selPx() {
    const S = this.sel || this.region, b = S.box || S.b, g = this.sel && !this.sel.img ? 5 : 0, [x0, y0] = this.px(S.pg, b[0], b[1]), [x1, y1] = this.px(S.pg, b[2], b[3]);
    return [x0 - g, y0 - g, x1 + g, y1 + g];
  }
  _placeBar() {
    const B = this.bar, S = this.sel || this.region; if (!S || this.act?.drag || !B.childElementCount) { B.hidden = true; return; }
    B.hidden = false;
    const b = this._selPx(), w = B.offsetWidth, h = B.offsetHeight, up = this.sel?.turn && !this.sel.line ? ROT_UP + 12 : 10;
    let y = b[1] - up - h; if (y < 6) y = b[3] + 12; if (y + h > this.H - 6) y = clamp(b[1] + 8, 6, this.H - h - 6);
    B.style.left = clamp((b[0] + b[2] - w) / 2, 6, max(6, this.W - w - 14)) + 'px'; B.style.top = y + 'px';
  }
  _hit(cx, cy) {
    const r = this.el.getBoundingClientRect(), x = cx - r.left, y = cy - r.top, S = this.sel, b = this._selPx(), near = (px, py, d = HANDLE) => hypot(x - px, y - py) <= d;
    if (S?.line) { const p = S.list[0].pts; for (const i of [0, p.length - 3]) if (near(...this.px(S.pg, p[i], p[i + 1]), 12)) return { k: 'end', i, cur: 'move' }; }
    else {
      const C = [[b[0], b[1]], [b[2], b[1]], [b[2], b[3]], [b[0], b[3]]];
      for (let i = 0; i < 4; i++) if (near(...C[i])) return { k: 'size', i, cur: i % 2 ? 'nesw-resize' : 'nwse-resize' };
      if (S?.img) for (let i = 0; i < 4; i++) if (this._sides(b)[i] && near(...this._sides(b)[i], 13)) return { k: 'pull', i, cur: i % 2 ? 'ew-resize' : 'ns-resize' };
      if (S?.turn && near((b[0] + b[2]) / 2, b[1] - ROT_UP, 12)) return { k: 'turn', cur: 'grab' };
      if (S?.quad) { const p = S.list[0].pts; for (let i = 0; i < 4; i++) if (near(...this.px(S.pg, (p[3 * i] + p[3 * i + 3]) / 2, (p[3 * i + 1] + p[3 * i + 4]) / 2), 8)) return { k: 'side', i, cur: 'move' }; }
    }
    return x > b[0] && x < b[2] && y > b[1] && y < b[3] ? { k: 'move', cur: 'move' } : null;
  }
  /** the four grips in the middle of a picture's sides (none where there is no room): top, right, bottom, left */
  _sides(b) { const w = b[2] - b[0] > 58, h = b[3] - b[1] > 58, x = (b[0] + b[2]) / 2, y = (b[1] + b[3]) / 2; return [w && [x, b[1]], h && [b[2], y], w && [x, b[3]], h && [b[0], y]]; }
  /** the topmost picture at a place of a page */
  pictureAt(pg, x, y) { const l = this.doc.page(pg); for (let i = l.length - 1; i >= 0; i--) if (l[i].tool === 'img') { const b = boxOf(l[i]); if (x >= b[0] && x <= b[2] && y >= b[1] && y <= b[3]) return l[i]; } return null; }
  _grab(e) {
    const h = this._hit(e.clientX, e.clientY); if (!h) return false;
    const S = this.sel, a = this.at(e.clientX, e.clientY, S.pg), b = S.box, cx = (b[0] + b[2]) / 2, cy = (b[1] + b[3]) / 2;
    this.act = { t: h.k, i: h.i, x: a.x, y: a.y, drag: true, started: false, cx, cy, ang: 0, copy: e.altKey };
    if (h.k === 'size') { const o = [[b[2], b[3]], [b[0], b[3]], [b[0], b[1]], [b[2], b[1]]][h.i]; Object.assign(this.act, { ox: o[0], oy: o[1], d0: max(1, hypot(a.x - o[0], a.y - o[1])) }); }
    this.bar.hidden = true;
    return true;
  }
  _selMove(A, a, e) {
    const S = this.sel; if (!S) return;
    if (!A.started) {
      if (hypot(a.x - A.x, a.y - A.y) * this.scale(S.pg) < 2) return;
      A.started = true; S.moving = true; A.snap = S.img && this._lines(S);
      if (!A.copy) { for (const id of S.ids) this.hidden.add(id); const p = this.P.get(S.pg); if (p) this._draw(p, S.box); }
    }
    if (A.t === 'move') { let dx = a.x - A.x, dy = a.y - A.y; if (e.shiftKey) abs(dx) > abs(dy) ? (dy = 0) : (dx = 0); if (A.snap && !e.ctrlKey) { const b = S.box, t = 6 / this.scale(S.pg); A.gx = near(A.snap.x, [b[0] + dx, (b[0] + b[2]) / 2 + dx, b[2] + dx], t); A.gy = near(A.snap.y, [b[1] + dy, (b[1] + b[3]) / 2 + dy, b[3] + dy], t); dx += A.gx?.d || 0; dy += A.gy?.d || 0; } else A.gx = A.gy = null; S.m = [1, 0, 0, 1, dx, dy]; }
    else if (A.t === 'size' && S.img && e.shiftKey) { const s = 10 / this.scale(S.pg), b = S.box, fx = max(s / (b[2] - b[0]), (a.x - A.ox) / (A.x - A.ox)), fy = max(s / (b[3] - b[1]), (a.y - A.oy) / (A.y - A.oy)); S.m = [fx, 0, 0, fy, A.ox * (1 - fx), A.oy * (1 - fy)]; }
    else if (A.t === 'pull') {           // one side of a picture
      const b = S.box, v = A.i % 2, o = A.i === 0 ? b[3] : A.i === 1 ? b[0] : A.i === 2 ? b[1] : b[2], l = v ? b[2] - b[0] : b[3] - b[1], d = (v ? a.x - A.x : a.y - A.y) * (A.i === 0 || A.i === 3 ? -1 : 1), f = max(10 / this.scale(S.pg), l + d) / l; S.m = v ? [f, 0, 0, 1, o * (1 - f), 0] : [1, 0, 0, f, 0, o * (1 - f)];
    } else if (A.t === 'size') { const f = clamp(hypot(a.x - A.ox, a.y - A.oy) / A.d0, 0.05, 20); S.m = [f, 0, 0, f, A.ox * (1 - f), A.oy * (1 - f)]; }
    else if (A.t === 'turn') {
      let t = Math.atan2(a.y - A.cy, a.x - A.cx) + Math.PI / 2; const st = Math.PI / 12, n = Math.round(t / st) * st; if (abs(t - n) < (e.shiftKey ? 9 : 0.035)) t = n;
      if (t > Math.PI) t -= 2 * Math.PI; A.ang = t; const c = Math.cos(t), s = Math.sin(t); S.m = [c, s, -s, c, A.cx - c * A.cx + s * A.cy, A.cy - s * A.cx - c * A.cy];
    } else if (A.t === 'end') {
      const o = S.list[0].pts, k = A.i ? 0 : 3, [x, y] = snapLine(o[k], o[k + 1], a.x, a.y, 3), p = o.slice(); p[A.i] = x; p[A.i + 1] = y; S.preview = [copyOf(S.list[0], { pts: p })];
    } else if (A.t === 'side') {
      const o = S.list[0].pts, i = 3 * A.i, j = i + 3, nx = -(o[j + 1] - o[i + 1]), ny = o[j] - o[i], l = hypot(nx, ny) || 1, d = ((a.x - A.x) * nx + (a.y - A.y) * ny) / l, p = o.slice();
      for (const k of [i, j]) { p[k] += (nx / l) * d; p[k + 1] += (ny / l) * d; } if (i === 0) { p[12] = p[0]; p[13] = p[1]; } if (j === 12) { p[0] = p[12]; p[1] = p[13]; }
      S.preview = [copyOf(S.list[0], { pts: p })];
    }
    this.paint();
  }
  /** what a moved picture lines up with: the page's middle, the other pictures' edges and middles */
  _lines(S) { const [w, h] = this.doc.sizes[S.pg], x = [w / 2], y = [h / 2]; for (const s of this.doc.page(S.pg)) if (s.tool === 'img' && !S.ids.has(s.id)) { const b = boxOf(s); x.push(b[0], (b[0] + b[2]) / 2, b[2]); y.push(b[1], (b[1] + b[3]) / 2, b[3]); } return { x, y }; }
  /** a picture that has just come: it settles into its place */
  _popIn() {
    const S = this.sel; if (!S || matchMedia('(prefers-reduced-motion: reduce)').matches) return; const t0 = performance.now(), b = S.box, x = (b[0] + b[2]) / 2, y = (b[1] + b[3]) / 2; S.moving = S.pop = true; for (const id of S.ids) this.hidden.add(id); const p = this.P.get(S.pg); if (p) this._draw(p, b);
    const f = () => { if (this.sel !== S || !S.pop) return; const k = min(1, (performance.now() - t0) / 190), q = 0.9 + 0.1 * (1 - (1 - k) ** 3); S.m = [q, 0, 0, q, x * (1 - q), y * (1 - q)]; S.fade = min(1, k * 2.2); if (k < 1) { this.paint(); requestAnimationFrame(f); } else this._popEnd(); }; f();
  }
  _popEnd() { const S = this.sel; if (!S?.pop) return; S.pop = S.moving = false; S.m = [1, 0, 0, 1, 0, 0]; S.fade = 1; this.hidden.clear(); const p = this.P.get(S.pg); if (p) this._draw(p, S.box); this.paint(); }
  _selEnd(A, cancel) {
    const S = this.sel; if (!S) return;
    const { m, preview, list, pg } = S; S.moving = false; S.preview = null; S.m = [1, 0, 0, 1, 0, 0]; this.hidden.clear();
    if (!A.started || cancel) { const p = this.P.get(pg); if (p) this._draw(p, S.box); this._placeBar(); this.paint(); if (!A.started && A.t === 'move' && !cancel && !A.fresh) this.on.tapSel?.(S); return; }
    const f = hypot(m[0], m[1]);
    const news = preview || list.map((s) => { const p = s.pts.slice(); for (let i = 0; i < p.length; i += 3) { const x = p[i], y = p[i + 1]; p[i] = +(m[0] * x + m[2] * y + m[4]).toFixed(2); p[i + 1] = +(m[1] * x + m[3] * y + m[5]).toFixed(2); } return copyOf(s, { pts: p, ...(isInk(s) ? { w: +(s.w * f).toFixed(3) } : {}), ...(A.copy ? { id: newId(), z: newZ() } : {}) }); });
    if (A.copy) this.doc.add(news); else this.doc.change(list, news);
    this.select(pg, news.map((s) => s.id));
  }
  // what the selection bar does
  restyle(o) {
    const S = this.sel; if (!S) return; const olds = S.list.filter(isInk); if (!olds.length) return;
    const news = olds.map((s) => copyOf(s, { ...(o.c ? { c: o.c } : {}), ...(o.f ? { w: clamp(+(s.w * o.f).toFixed(3), 0.2, 40) } : {}) }));
    this.doc.change(olds, news); this.select(S.pg, [...S.ids]);
  }
  remove() { if (this.sel) { const l = this.sel.list; this.clearSel(); this.doc.del(l); } }
  duplicate() { const S = this.sel; if (!S) return; const n = S.list.map((s) => copyOf(s, { id: newId(), z: newZ(), pts: s.pts.map((v, i) => (i % 3 === 2 ? v : v + 12)) })); this.doc.add(n); this.select(S.pg, n.map((s) => s.id)); }
  selectAll(pg = this.cur) { this.clearRegion(); this.select(pg, this.doc.page(pg).filter((s) => s.tool !== 'cover').map((s) => s.id)); }

  // ---- the area tool: a rectangle of the page as it looks ----
  _regionEnd(A) {
    const [w, h] = this.doc.sizes[A.pg], xs = A.pts.filter((_, i) => i % 2 === 0), ys = A.pts.filter((_, i) => i % 2);
    const b = [clamp(min(...xs), 0, w), clamp(min(...ys), 0, h), clamp(max(...xs), 0, w), clamp(max(...ys), 0, h)], s = this.scale(A.pg);
    if ((b[2] - b[0]) * s < 14 || (b[3] - b[1]) * s < 14) return;
    this.region = { pg: A.pg, b }; this.on.region?.(this.region); this._placeBar(); this.paint();
  }
  clearRegion() { if (this.region) { this.region = null; this.bar.hidden = true; this.on.region?.(null); this.paint(); } }
  _grabRegion(e) {
    const h = this._hit(e.clientX, e.clientY); if (!h) return false;
    const R = this.region, a = this.at(e.clientX, e.clientY, R.pg), b = R.b.slice();
    this.act = h.k === 'move' ? { t: 'rmove', x: a.x, y: a.y, b, pg: R.pg } : { t: 'rsize', pg: R.pg, ox: h.i === 0 || h.i === 3 ? b[2] : b[0], oy: h.i < 2 ? b[3] : b[1] };
    return true;
  }
  /** a part of a page as it looks (with ink) -> PNG data URL; no box: what is visible of the current page */
  async snapshot(pg, b, px = 1300) {
    if (pg === undefined) {
      pg = this.cur; const s = this.scale(pg), [w, h] = this.doc.sizes[pg], x = (this.scroll.scrollLeft - this.left) / s, y = (this.scroll.scrollTop - this.tops[pg]) / s;
      b = [clamp(x, 0, w), clamp(y, 0, h), clamp(x + this.W / s, 0, w), clamp(y + this.H / s, 0, h)]; if (b[3] - b[1] < 20) b = [0, 0, w, h];
    }
    const k = min(4, px / max(b[2] - b[0], b[3] - b[1]));
    const r = await fetch(this.doc.pageUrl(pg, Math.round(this.doc.sizes[pg][0] * k), b.map((v) => +v.toFixed(1)))), bmp = await createImageBitmap(await r.blob());
    const cv = el('canvas', { width: Math.round((b[2] - b[0]) * k), height: Math.round((b[3] - b[1]) * k) }), c = cv.getContext('2d');
    c.fillStyle = '#fff'; c.fillRect(0, 0, cv.width, cv.height); c.drawImage(bmp, 0, 0, cv.width, cv.height); c.setTransform(k, 0, 0, k, -b[0] * k, -b[1] * k);
    const list = this.doc.page(pg); await Promise.all(list.filter((s) => s.tool === 'img' && overlap(boxOf(s), b)).map((s) => new Promise((ok) => { if (picture(this.doc.imgUrl(s.src), ok)) ok(); setTimeout(ok, 3000); })));
    drawAll(c, list, b, (src) => this.doc.imgUrl(src), () => {});
    return cv.toDataURL('image/png');
  }

  // ---- putting things on the page ----
  spot() { const s0 = this.lookingAt().pg, s = this.scale(s0); return { pg: s0, x: max(0, (this.scroll.scrollLeft - this.left) / s) + 30 / s, y: max(0, (this.scroll.scrollTop - this.tops[s0]) / s) + 50 / s }; }
  visibleH() { return max(120, (this.H - 130) / this.scale(this.cur)); }
  visibleW() { const pg = this.cur, s = this.scale(pg); return clamp((min(this.W, this.pw) - 60) / s, 120, this.doc.sizes[pg][0] - 40); }
  /** strokes made elsewhere (block coordinates): where one looks, on the ruled lines, selected */
  place(strokes, base, anchor, rule) {
    if (!strokes.length) return;
    let x0 = 1e9, y0 = 1e9, x1 = -1e9, y1 = -1e9; for (const s of strokes) for (let i = 0; i < s.pts.length; i += 3) { x0 = min(x0, s.pts[i]); x1 = max(x1, s.pts[i]); y0 = min(y0, s.pts[i + 1]); y1 = max(y1, s.pts[i + 1]); }
    const at = anchor || this.spot(), [w, h] = this.doc.sizes[at.pg], ox = clamp(at.x, 4, max(4, w - (x1 - x0) - 4)); let oy = clamp(at.y, 4, max(4, h - (y1 - y0) - 4));
    if (rule?.p && base != null) { const b = base - y0, km = max(0, Math.floor((rule.y1 - rule.y0) / rule.p + 0.01)); let k = Math.round((oy + b - rule.y0) / rule.p); while (k > 0 && rule.y0 + k * rule.p - b + (y1 - y0) > h - 4) k--; while (k < km && rule.y0 + k * rule.p - b < 2) k++; oy = rule.y0 + clamp(k, 0, km) * rule.p - b - 0.8; }
    const out = strokes.map((s) => ({ id: newId(), pg: at.pg, tool: s.tool || 'pen', c: s.c, w: s.w, z: newZ(), pts: s.pts.map((v, i) => (i % 3 === 0 ? +(v + ox - x0).toFixed(2) : i % 3 === 1 ? +(v + oy - y0).toFixed(2) : v)) }));
    this.doc.add(out); this.select(at.pg, out.map((s) => s.id)); this.reveal(at.pg, this.sel.box);
  }
  placePicture(src, w, h, at) {
    if (!at && this.mouse) { const a = this.at(...this.mouse), z = this.doc.sizes[a.pg]; if (a.x > 0 && a.y > 0 && a.x < z[0] && a.y < z[1]) at = a; }     // where the mouse is
    if (!at) { const r = this.scroll.getBoundingClientRect(); at = this.at(r.left + this.W / 2, r.top + this.H / 2); }
    const [W, H] = this.doc.sizes[at.pg], k = min(1, (W - 20) / w, (H - 20) / h), pw = w * k, ph = h * k, x = clamp(at.x - pw / 2, 2, max(2, W - pw - 2)), y = clamp(at.y - ph / 2, 2, max(2, H - ph - 2));
    const s = { id: newId(), pg: at.pg, tool: 'img', c: '', w: 0, src, z: newZ(), pts: [x, y, 1, x + pw, y + ph, 1].map((v) => +v.toFixed(2)) };
    this.doc.add([s]); this.select(at.pg, [s.id]); this._popIn();
  }
  pasteStrokes(list, w, h) {
    const r = this.scroll.getBoundingClientRect(), at = this.at(r.left + this.W / 2, r.top + this.H / 2), [W, H] = this.doc.sizes[at.pg], ox = clamp(at.x - w / 2, 2, max(2, W - w - 2)), oy = clamp(at.y - h / 2, 2, max(2, H - h - 2));
    const out = list.map((s) => copyOf(s, { id: newId(), pg: at.pg, z: newZ(), pts: s.pts.map((v, i) => (i % 3 === 0 ? +(v + ox).toFixed(2) : i % 3 === 1 ? +(v + oy).toFixed(2) : v)) }));
    this.doc.add(out); this.select(at.pg, out.map((s) => s.id));
  }

  // ---- text of the PDF (the arrow tool) ----
  async _words(pg) {
    let w = this.words.get(pg);
    if (!w) { w = api(`/api/d/words?rel=${q(this.doc.rel)}&n=${pg}`).then((j) => j.w, () => []); this.words.set(pg, w); }
    return w;
  }
  _textDown(e, a) {
    const s = this.strokeAt(a.pg, a.x, a.y, 3);
    if (s?.tool === 'img') { this.select(a.pg, [s.id]); return; }
    const A = (this.act = { t: 'text', pg: a.pg, x: a.x, y: a.y, from: null }); this._words(a.pg).then((w) => { A.w = w; });
  }
  _near(w, x, y) { let b = -1, bd = 1e9; w.forEach((q, i) => { const dy = y < q[1] ? q[1] - y : y > q[3] ? y - q[3] : 0, dx = x < q[0] ? q[0] - x : x > q[2] ? x - q[2] : 0, d = dx + dy * 4; if (d < bd) { bd = d; b = i; } }); return b; }
  _textMove(a) {
    const A = this.act; if (!A.w?.length) return;
    A.from ??= this._near(A.w, A.x, A.y); const to = this._near(A.w, a.x, a.y); if (to === A.to) return; A.to = to; this._setText(A.pg, A.w, A.from, to);
  }
  _setText(pg, w, i, j) {
    if (i > j) [i, j] = [j, i]; const sel = w.slice(i, j + 1), boxes = []; let text = '', last = null;
    for (const q of sel) { const same = last && last[5] === q[5] && last[6] === q[6]; if (same) { const b = boxes[boxes.length - 1]; b[1] = min(b[1], q[0]); b[2] = min(b[2], q[1]); b[3] = max(b[3], q[2]); b[4] = max(b[4], q[3]); text += ' ' + q[4]; } else { boxes.push([pg, q[0], q[1], q[2], q[3]]); text += (last ? '\n' : '') + q[4]; } last = q; }
    this.textSel = { pg, boxes, text }; const p = this.P.get(pg); if (p) this._decorate(p);
  }
  _textEnd() { if (this.textSel) { const b = this.textSel.boxes, [x, y] = this.px(b[0][0], b[b.length - 1][3], b[b.length - 1][4]), r = this.el.getBoundingClientRect(); this.on.text?.(this.textSel, { x: r.left + x, y: r.top + y + 2 }); } }
  _clearText() { if (this.textSel) { this.textSel = null; this.decorate(); } }
  async _dbl(e) {
    if (this.sel?.img && this._hit(e.clientX, e.clientY)) { this.on.picture?.(this.sel.img); return; }
    if (this.tools.tool !== 'select' || !this.doc) return; const a = this.at(e.clientX, e.clientY), w = await this._words(a.pg), i = this._near(w, a.x, a.y);
    if (i >= 0 && a.x > w[i][0] - 4 && a.x < w[i][2] + 4 && a.y > w[i][1] - 4 && a.y < w[i][3] + 4) { this._setText(a.pg, w, i, i); this._textEnd(); }
  }
  markText(color) {          // the chosen text, highlighted
    const T = this.textSel; if (!T) return;
    this.doc.add(T.boxes.map((b) => ({ id: newId(), pg: b[0], tool: 'hl', c: color, w: +max(5, (b[4] - b[2]) * 0.86).toFixed(1), z: newZ(), pts: [b[1] + 1.5, (b[2] + b[4]) / 2, 0.5, b[3] - 1.5, (b[2] + b[4]) / 2, 0.5].map((v) => +v.toFixed(2)) })));
    this._clearText();
  }
}

const thirds = (p, from) => { const o = []; for (let i = (from / 3) * 2; i < p.length; i += 2) o.push(+p[i].toFixed(1), +p[i + 1].toFixed(1), 0.5); return o; };

/** a mouse line gets the soft ends of a pen line */
function taper(p) {
  const n = p.length / 3; if (n < 4) return; const L = 2.2; let d = 0;
  for (let i = 0; i < n; i++) { if (i) d += hypot(p[3 * i] - p[3 * i - 3], p[3 * i + 1] - p[3 * i - 2]); if (d > L) break; p[3 * i + 2] *= 0.62 + 0.38 * (d / L); }
  d = 0; for (let i = n - 1; i >= 0; i--) { if (i < n - 1) d += hypot(p[3 * i] - p[3 * i + 3], p[3 * i + 1] - p[3 * i + 4]); if (d > L) break; p[3 * i + 2] *= 0.4 + 0.6 * (d / L); }
}
/** gaps between samples filled along a smooth curve (Catmull-Rom) */
function smooth(p, step = 1.1) {
  const n = p.length / 3; if (n < 3) return p; const o = [], X = (i) => p[3 * clamp(i, 0, n - 1)], Y = (i) => p[3 * clamp(i, 0, n - 1) + 1];
  for (let i = 0; i < n - 1; i++) {
    const x1 = X(i), y1 = Y(i), x2 = X(i + 1), y2 = Y(i + 1), L = hypot(x2 - x1, y2 - y1); o.push(x1, y1, p[3 * i + 2]); if (L <= step * 1.5) continue;
    const k = min(30, Math.ceil(L / step)), x0 = X(i - 1), y0 = Y(i - 1), x3 = X(i + 2), y3 = Y(i + 2);
    for (let j = 1; j < k; j++) { const t = j / k, u = t * t, v = u * t; o.push(+(0.5 * (2 * x1 + (x2 - x0) * t + (2 * x0 - 5 * x1 + 4 * x2 - x3) * u + (3 * x1 - x0 - 3 * x2 + x3) * v)).toFixed(2), +(0.5 * (2 * y1 + (y2 - y0) * t + (2 * y0 - 5 * y1 + 4 * y2 - y3) * u + (3 * y1 - y0 - 3 * y2 + y3) * v)).toFixed(2), +(p[3 * i + 2] + (p[3 * i + 5] - p[3 * i + 2]) * t).toFixed(3)); }
  }
  o.push(p[3 * n - 3], p[3 * n - 2], p[3 * n - 1]); return o;
}
