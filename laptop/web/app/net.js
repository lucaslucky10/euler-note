// The live link with the host. Edits wait in a queue until the host has stored them, so nothing is lost
// when the link breaks for a moment -- and what waits longer than a moment is also written down, so it is still
// there when this window (or the laptop) goes before the host is back.
import { Emitter } from './util.js';

// Edits that wait, on the disk (IndexedDB with strict durability: localStorage reaches the disk only seconds later).
let base = null;
const store = (mode, f) => (base ||= new Promise((ok, no) => { const r = indexedDB.open('euler', 1); r.onupgradeneeded = () => r.result.createObjectStore('kept'); r.onsuccess = () => ok(r.result); r.onerror = () => no(r.error); })).then((db) => new Promise((ok, no) => { const t = db.transaction('kept', mode, { durability: 'strict' }), q = f(t.objectStore('kept')); t.oncomplete = () => ok(q?.result); t.onerror = t.onabort = () => no(t.error); }));

class Net extends Emitter {
  constructor() {
    super();
    this.up = false; this.n = 0; this.waiting = new Map(); this.docs = new Set(); this.tablet = { on: false };
    this.view = null; this.tries = 0;
    this.parked = [];                    // edits of documents that are not there (deleted meanwhile): tried again when they are back
    this.gone = new Map(); this.last = 0; this.v = 0;
  }
  /** what is not stored yet, on the disk */
  _keep() {
    this.v++; if (this._kt) return;
    this._kt = setTimeout(async () => {
      const v = this.v, l = [...this.parked, ...this.waiting.values()];
      if (l.length || this.kept) try { this.kept = l.length; await store('readwrite', (o) => (l.length ? o.put(JSON.stringify(l.map(({ rel, op, ts, old }) => ({ t: 'op', rel, op, ts, old })), (k, v) => (k[0] === '_' ? undefined : v)), 'ops') : o.delete('ops'))); } catch { /* it stays in memory */ }
      this._kt = 0; if (this.v !== v) this._keep();
    }, this.up ? 250 : 0);
  }
  async start() {                        // first what an earlier window could not hand over
    try { const l = JSON.parse((await store('readonly', (o) => o.get('ops'))) || '[]'); const now = [...this.waiting.values()]; this.waiting.clear(); for (const m of [...l.map((m) => ({ ...m, re: 1 })), ...now]) this.waiting.set(++this.n, m); this.kept = l.length; this.last = Math.max(0, ...l.map((m) => m.ts || 0)); } catch { /* nothing there */ }
    this.link();
  }
  link() {
    const ws = this.ws = new WebSocket(`ws://${location.host}/ws/app`);
    ws.onopen = () => {
      this.up = true; this.tries = 0;
      for (const rel of this.docs) this.send({ t: 'open', rel });
      this._unpark(); this._again();
      if (this.view) this.send(this.view);
      this.emit('up', true);
    };
    ws.onmessage = (e) => {
      const m = JSON.parse(e.data);
      if (m.t === 'ack') { this.waiting.delete(m.n); this._said = false; this._keep(); return; }
      if (m.t === 'tablet') this.tablet = m;
      if (m.t === 'error' && m.n != null) {
        const w = this.waiting.get(m.n), said = this._said; if (!w) return;
        if (m.again) {                  // cannot be stored just now: this one and all after it once more, in their order
          w.re = 1; this._rt ||= setTimeout(() => { this._rt = 0; this._again(); }, Math.min(10000, 1500 * (this._rn = (this._rn || 0) + 1)));
        } else { this.waiting.delete(m.n); this.parked = [...this.parked, { ...w, old: 1 }].slice(-3000); this._keep(); if (w.old) return; }
        this._said = true; if (said) return;
      } else if (m.t === 'error' && m.what === 'open') return;
      if (m.t === 'renamed') for (const w of this.waiting.values()) if (w.rel === m.rel) w.rel = m.to;
      this.emit(m.t, m);
    };
    ws.onclose = () => {
      for (const m of this.waiting.values()) m.re = 1;
      clearTimeout(this._rt); this._rt = 0;
      if (this.up) this.emit('up', false);
      this.up = false;
      setTimeout(() => this.link(), Math.min(4000, 250 * 2 ** this.tries++));
    };
  }
  send(m) { if (this.ws?.readyState === 1) this.ws.send(JSON.stringify(m)); }
  _again() { if (!this.waiting.size) this._rn = 0; for (const [n, m] of this.waiting) this.send({ ...m, n }); }
  _unpark(rel) {
    const back = this.parked.filter((m) => (!rel || m.rel === rel) && m.ts > Date.now() - 60 * 864e5); if (!back.length) return;
    this.parked = this.parked.filter((m) => rel && m.rel !== rel);
    const later = [...this.waiting.values()]; this.waiting.clear(); for (const m of [...back.map((m) => ({ ...m, re: 1 })), ...later]) this.waiting.set(++this.n, m);
  }
  /** When an edit was made: always later than the one before it, and what is put back (undo) in the second after it was erased -- erasing is remembered in seconds. */
  _time(op) {
    let t = Math.max(Date.now(), this.last + 1);
    if (op.op === 'add') for (const s of op.s) { const g = this.gone.get(s.id); if (g) t = Math.max(t, (Math.floor(g / 1000) + 1) * 1000); }
    if (op.op === 'del') { if (this.gone.size > 20000) this.gone.clear(); for (const i of op.ids) this.gone.set(i, t); }
    return (this.last = t);
  }
  op(rel, op) { const n = ++this.n, m = { t: 'op', rel, op, ts: this._time(op) }; this.waiting.set(n, m); if (!this.up) m.re = 1; if (!this._rt) this.send({ ...m, n }); this._keep(); }
  open(rel) { this.docs.add(rel); this.send({ t: 'open', rel }); if (this.up && this.parked.some((m) => m.rel === rel)) { this._unpark(rel); this._again(); } }
  close(rel) { this.docs.delete(rel); this.send({ t: 'close', rel }); }
  viewing(rel, page) { this.view = { t: 'view', rel, page }; this.send(this.view); }
}
export const net = new Net();
