// One open document: its pages, its handwriting, undo and redo. Views listen to it; the same document
// can be shown in two of them (split view).
import { api, Emitter, q } from './util.js';
import { net } from './net.js';

export const isInk = (s) => s.tool !== 'img' && s.tool !== 'cover';

export function boxOf(s) {
  if (s._b) return s._b;
  const p = s.pts;
  let x0 = Infinity, y0 = Infinity, x1 = -Infinity, y1 = -Infinity;
  for (let i = 0; i + 1 < p.length; i += 3) {
    if (p[i] < x0) x0 = p[i]; if (p[i] > x1) x1 = p[i];
    if (p[i + 1] < y0) y0 = p[i + 1]; if (p[i + 1] > y1) y1 = p[i + 1];
  }
  const h = isInk(s) ? (s.w || 1) / 2 + 0.4 : 0;
  return (s._b = [x0 - h, y0 - h, x1 + h, y1 + h]);
}
/** a stroke as it is stored: without what the views keep on it */
export const bare = (s) => { const o = {}; for (const k in s) if (k[0] !== '_') o[k] = s[k]; return o; };
export const copyOf = (s, more) => ({ ...bare(s), pts: s.pts.slice(), ...more });

const open = new Map();      // rel -> Doc

export class Doc extends Emitter {
  static async open(rel) {
    let d = open.get(rel);
    if (d) { d.uses++; await d.ready; return d; }
    const info = await api('/api/d/doc?rel=' + q(rel));
    if (!info.ok) throw new Error(info.msg);
    d = open.get(rel);
    if (d) { d.uses++; return d; }
    d = new Doc(info); open.set(rel, d);
    net.open(rel);
    await d.ready;
    return d;
  }
  constructor(info) {
    super();
    this.uses = 1; this.strokes = new Map(); this.pages = []; this.undoes = []; this.redoes = [];
    this.take(info);
    this.ready = new Promise((r) => { this._loaded = r; });
    setTimeout(() => this._loaded(), 4000);
  }
  take(i) {
    Object.assign(this, { rel: i.rel, title: i.title, sizes: i.pages, toc: i.toc, tpl: i.tpl, hwp: i.hwp, v: i.v, own: i.own, exam: i.exam, marks: i.marks || {}, given: i.given || {}, notes: i.notes || {}, run: i.run || null, tries: i.tries || {} });
  }
  /** shared marks of a test (host/mock.py): {"X:<rel>#3": ["o", when], ...} */
  takeMeta(m) {
    let hit = false; const T = { X: this.marks, Y: this.given, N: this.notes, H: this.tries };
    for (const k in m) {
      const v = m[k][0], i = k.lastIndexOf('#');
      if (k === 'E:' + this.rel) { this.run = v; hit = true; } else if (T[k[0]] && k.slice(2, i) === this.rel) { const t = T[k[0]], n = k.slice(i + 1); if (v == null) delete t[n]; else t[n] = v; hit = true; }
    }
    if (hit) this.emit('exam');
  }
  async takeExam() { const j = await api('/api/x/get?rel=' + q(this.rel)).catch(() => null); this.exam = j?.ok ? j.problems : null; if (j?.ok) Object.assign(this, { marks: j.marks, given: j.given, notes: j.notes, run: j.run, tries: j.tries }); this.emit('exam', true); }
  get n() { return this.sizes.length; }
  release() { if (--this.uses <= 0) { open.delete(this.rel); net.close(this.rel); } }

  pageUrl(n, w, clip) { return `/api/d/page?rel=${q(this.rel)}&n=${n}&w=${w}&v=${this.v}${clip ? '&c=' + clip.join(',') : ''}`; }
  imgUrl(src) { return `/api/d/img?rel=${q(this.rel)}&src=${src}`; }

  /** strokes of page n in drawing order */
  page(n) {
    let l = this.pages[n];
    if (!l) {
      l = [];
      for (const s of this.strokes.values()) if ((s.pg || 0) === n) l.push(s);
      l.sort((a, b) => (a.z || 0) - (b.z || 0));
      this.pages[n] = l;
    }
    return l;
  }
  load(list) {
    this.strokes = new Map(list.map((s) => [s.id, s])); this.pages = [];
    // (edits made here that the host has not stored yet stay on top of what it sends)
    for (const m of net.waiting.values()) if (m.rel === this.rel) this._apply(m.op);
    this.emit('all'); this._loaded();
  }
  /** -> Map page -> dirty box */
  _apply(op) {
    const dirty = new Map();
    const mark = (s) => {
      const b = boxOf(s), p = s.pg || 0, d = dirty.get(p);
      if (d) { d[0] = Math.min(d[0], b[0]); d[1] = Math.min(d[1], b[1]); d[2] = Math.max(d[2], b[2]); d[3] = Math.max(d[3], b[3]); } else dirty.set(p, b.slice());
      this.pages[p] = null;
    };
    if (op.op === 'add') for (const s of op.s) { const o = this.strokes.get(s.id); if (o) mark(o); this.strokes.set(s.id, s); mark(s); }
    else if (op.op === 'del') for (const id of op.ids) { const o = this.strokes.get(id); if (o) { this.strokes.delete(id); mark(o); } }
    else if (op.op === 'clear') for (const s of [...this.strokes.values()]) if (s.pg === op.pg) { this.strokes.delete(s.id); mark(s); }
    return dirty;
  }
  remote(op) { this.emit('ink', this._apply(op), op, true); }
  _send(op) { net.op(this.rel, op.op === 'add' ? { op: 'add', s: op.s.map(bare) } : op); }
  /** an edit made here: `ops` now, `back` undoes them */
  edit(ops, back, { silent = false } = {}) {
    for (const op of ops) { const d = this._apply(op); if (!silent) this.emit('ink', d, op, false); this._send(op); }
    this.undoes.push([ops, back]); if (this.undoes.length > 300) this.undoes.shift();
    this.redoes = []; this.emit('history');
  }
  add(list, o) { if (list.length) this.edit([{ op: 'add', s: list }], [{ op: 'del', ids: list.map((s) => s.id) }], o); }
  del(list) { if (list.length) this.edit([{ op: 'del', ids: list.map((s) => s.id) }], [{ op: 'add', s: list }]); }
  /** olds (as they were) become news (same ids) */
  change(olds, news) { if (news.length) this.edit([{ op: 'add', s: news }], [{ op: 'add', s: olds.map((s) => copyOf(s)) }]); }
  _step(from, to, k) {
    const e = from.pop(); if (!e) return null;
    const pages = new Set();
    for (const op of e[k]) { const o = op.op === 'add' ? { op: 'add', s: op.s.map((s) => copyOf(s)) } : op; const d = this._apply(o); for (const p of d.keys()) pages.add(p); this.emit('ink', d, o, false); this._send(o); }
    to.push(e); this.emit('history');
    return pages;
  }
  undo() { return this._step(this.undoes, this.redoes, 1); }
  redo() { return this._step(this.redoes, this.undoes, 0); }

  async reload() {
    const info = await api('/api/d/doc?rel=' + q(this.rel));
    if (!info.ok) return;
    this.take(info); this.pages = []; this.undoes = []; this.redoes = [];
    this.emit('pages'); this.emit('history');
    net.open(this.rel);                        // the ink again: it moved with its pages
  }
  async editPages(body) {
    const j = await api('/api/d/pages', { rel: this.rel, ...body });
    if (!j.ok) throw new Error(j.msg);
    return j;                                   // ("pdf" from the host makes every view load it again)
  }
}

net.on('notes', (m) => open.get(m.rel)?.load(m.strokes));
net.on('op', (m) => open.get(m.rel)?.remote(m.op));
net.on('live', (m) => open.get(m.rel)?.emit('live', m));
net.on('pdf', (m) => open.get(m.rel)?.reload());
net.on('meta', (m) => { for (const d of open.values()) d.takeMeta(m.m || {}); });
net.on('exam', (m) => open.get(m.rel)?.takeExam());
net.on('pic', (m) => open.get(m.rel)?.emit('pic'));            // a picture file that came after its notes
net.on('gone', (m) => open.get(m.rel)?.emit('gone'));
net.on('renamed', (m) => {
  const d = open.get(m.rel); if (!d) return;
  open.delete(m.rel); net.docs.delete(m.rel); d.rel = m.to; d.title = m.to.split('/').pop().replace(/\.(pdf|hwpx?)$/i, '');
  open.set(m.to, d); net.open(m.to); d.emit('renamed', m.to);
});
