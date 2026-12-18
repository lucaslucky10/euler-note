// A document on the screen: the tools above, one or two views of pages, what opens beside them.
import { el, ask, q, iconBtn, menu, closeMenu, dialog, toast, prefs, clamp } from './util.js';
import { svg } from './icons.js';
import { Doc, copyOf, isInk } from './doc.js';
import { View, keepPicture } from './view.js';
import { net } from './net.js';
import { PagesPanel, FindBar } from './panels.js';
import { ExamPanel, makeExam } from './exam.js';
import { COLORS, exportPdf } from './library.js';
import { editPicture, turned, load, toPng, came, originOf, placed } from './picture.js';

const DEF = { pen: { c: '#111111', w: 1, pal: ['#111111', '#1f4fd8', '#e03131', '#2b8a3e'], lo: 0.3, hi: 5, st: 0.1 }, hl: { c: '#ffd43b', w: 10, pal: ['#ffd43b', '#8ce99a', '#faa2c1', '#74c0fc'], lo: 4, hi: 24, st: 1 }, pencil: { c: '#e03131', w: 1.8, pal: ['#333333', '#1f4fd8', '#e03131', '#2b8a3e'], lo: 0.6, hi: 6, st: 0.1 } };
const NAMES = { select: ['CURSOR', '선택', 'V'], pen: ['PEN', '펜', 'P'], hl: ['HL', '형광펜', 'H'], pencil: ['PENCIL', '색연필', 'C'], eraser: ['ERASER', '지우개', 'E'], lasso: ['LASSO', '올가미', 'L'], area: ['AREA', '영역 고르기', 'A'], laser: ['LASER', '레이저 포인터', 'G'] };
const ETC = { mode: 'stroke', r: 11 };

export class Editor {
  constructor(o) {            // { docs, settings, onTitle, openDoc, onTablet, onExam }
    Object.assign(this, o);
    const t = prefs.get('tools', {}); this.tools = { tool: NAMES[t.tool] ? t.tool : 'pen', eraser: { ...ETC, ...t.eraser }, shapes: t.shapes !== false, scribble: t.scribble !== false, finger: !!t.finger };
    for (const k in DEF) { const s = t[k] || {}; this.tools[k] = { c: s.c || DEF[k].c, w: s.w || DEF[k].w, pal: s.pal || DEF[k].pal.slice(), dash: !!s.dash }; }
    this.views = []; this.cache = new Map();
    this.stage = el('div.stage'); this.find = new FindBar(this); this.sideOpen = prefs.get('side', false);
    this._tools(); this.view = this._view(); this.views = [this.view]; this.stage.append(this.view.el, this.find.el);
    this.pages = new PagesPanel(this); this.exam = new ExamPanel(this); this.right = null; this.rbox = el('div.rbox');
    this.main = el('div.work', null, this.pages.el, this.stage, this.rbox); this.el = el('section.editor', null, this.bar, this.main); this.el.classList.toggle('withside', this.sideOpen); this.setTool(this.tools.tool);
    net.on('follow', (m) => this._follow(m));
  }
  _save() { const { tool, eraser, shapes, scribble, finger, pen, hl, pencil } = this.tools; prefs.set('tools', { tool, eraser, shapes, scribble, finger, pen, hl, pencil }); }
  setPen(k, v) { this.tools[k] = v; this._save(); }
  _view() {
    const v = new View(this.tools, { focus: () => this._focus(v), page: (n) => { if (v !== this.view) return; this.pages.mark(n); this._viewing(); if (this.right === 'exam') this.exam.follow(); }, zoom: (z) => { if (v === this.view) this.zoomB.textContent = Math.round(z * 100) + '%'; }, selected: (S) => { if (S) this._selBar(v); }, region: (R) => { if (R) this.picking ? this._pickBar(v) : this._regionBar(v); }, text: (t, at) => this._textMenu(v, t, at), menu: (e, a) => this._pageMenu(v, e, a), picture: (s) => editPicture(v, s, 'crop'), spot: (n) => this.exam.pick(n) });
    return v;
  }
  _focus(v) { if (v === this.view) return; this.view = v; for (const w of this.views) w.el.classList.toggle('active', w === v); this._docChanged(); }

  // ---- the tool bar ----
  _tools() {
    this.tb = {}; const T = el('div.tools', { role: 'toolbar', ariaLabel: '필기 도구' });
    for (const k of ['select', 'pen', 'hl', 'pencil', 'eraser', 'lasso', 'area', 'laser']) { const [ic, name, key] = NAMES[k], b = el('button.tool', { html: svg(ic, 21) + '<i></i>', ariaLabel: name, onclick: () => { if (this.tools.tool === k && this.tools[k] && k !== 'select') this._toolCard(k, b); else this.setTool(k); } }); b.dataset.tip = `${name}\t${key}`; b.oncontextmenu = (e) => { e.preventDefault(); this.setTool(k); if (this.tools[k]) this._toolCard(k, b); }; this.tb[k] = b; T.append(b); if (k === 'select' || k === 'pencil' || k === 'eraser') T.append(el('span.sep')); }
    this.pal = el('div.pal'); this.undoB = iconBtn('UNDO', '되돌리기\tCtrl Z', () => this.undo()); this.redoB = iconBtn('REDO', '다시 하기\tCtrl Y', () => this.redo()); this.zoomB = el('button.zoom', { onclick: (e) => menu(e.currentTarget, [[0.5, '50%'], [1, '100%'], [1.5, '150%'], [2, '200%']].map(([z, l]) => ({ label: l, run: () => this.view.setZoom(z) })).concat(['-', { icon: 'FIT', label: '폭에 맞추기', key: 'Ctrl 0', run: () => this.view.fit() }]), { align: 'center' }) }, '100%'); this.zoomB.dataset.tip = '확대 비율';
    this.sideB = iconBtn('PAGES', '쪽과 목차\tF4', () => this.toggleSide()); this.examB = iconBtn('EXAM', '모의고사\tCtrl M', () => this.toggleRight('exam'));
    this.bar = el('header.tbar', null, el('div.l', null, this.sideB, iconBtn('SEARCH', '찾기\tCtrl F', () => this.find.open())), el('div.c', null, this.undoB, this.redoB, el('span.sep'), T, el('span.sep'), this.pal), el('div.r', null, this.zoomB, iconBtn('PLUS', '넣기', (e) => this._insert(e.currentTarget)), this.examB, iconBtn('MORE', '더 보기', (e) => this._more(e.currentTarget))));
  }
  setTool(k) { closeMenu(); this.tools.tool = k; for (const t in this.tb) { this.tb[t].classList.toggle('on', t === k); if (this.tools[t]?.c) this.tb[t].style.setProperty('--c', this.tools[t].c); } if (k !== 'lasso' && k !== 'select') for (const v of this.views) v.clearSel(); if (k !== 'area') { this.picking = null; for (const v of this.views) v.clearRegion(); } for (const v of this.views) { v._cur = null; v.ring.hidden = true; v.scroll.style.cursor = k === 'select' ? 'text' : k === 'eraser' ? 'none' : 'crosshair'; } this._palette(); this._save(); }
  _palette() {
    const k = this.tools.tool, T = this.tools[k], P = this.pal; P.replaceChildren(); P.classList.toggle('none2', !T); if (!T) return;
    if (k === 'eraser') { P.append(el('div.seg.small', null, [['stroke', '획'], ['part', '부분']].map(([m, t]) => el('button' + (T.mode === m ? '.on' : ''), { onclick: () => { T.mode = m; this._palette(); this._save(); } }, t))), ...[6, 11, 20, 34].map((r) => { const b = el('button.wd' + (T.r === r ? '.on' : ''), { ariaLabel: `지우개 크기 ${r}`, onclick: () => { T.r = r; this._palette(); this._save(); } }, el('i', { style: { width: 5 + r * 0.42 + 'px', height: 5 + r * 0.42 + 'px' } })); return b; })); return; }
    P.append(...T.pal.map((c, i) => { const b = el('button.col' + (c.toLowerCase() === T.c.toLowerCase() ? '.on' : ''), { style: { '--c': c }, ariaLabel: `색 ${c}`, onclick: () => { if (T.c === c) this._toolCard(k, b, i); else { T.c = c; this.setTool(k); } } }); b.oncontextmenu = (e) => { e.preventDefault(); T.c = c; this.setTool(k); this._toolCard(k, this.pal.children[i], i); }; return b; }), el('button.wide', { onclick: (e) => this._toolCard(k, e.currentTarget), ariaLabel: '굵기' }, el('i', { style: { height: clamp(T.w * (k === 'hl' ? 0.7 : 2), 1.5, 14) + 'px', background: T.c, opacity: k === 'hl' ? 0.55 : 1 } }), el('small', null, T.w.toFixed(k === 'hl' ? 0 : 1))));
  }
  _toolCard(k, at, slot) {
    const T = this.tools[k]; if (k === 'eraser') { const r = el('input', { type: 'range', min: 4, max: 44, value: T.r, oninput: () => { T.r = +r.value; this._palette(); this._save(); } }); menu(at, [{ node: el('div.tcard', null, el('label.line', null, el('span', null, '크기'), r)) }, { label: '획 전체 지우기', on: T.mode === 'stroke', run: () => { T.mode = 'stroke'; this._palette(); this._save(); } }, { label: '닿은 부분만 지우기', on: T.mode === 'part', run: () => { T.mode = 'part'; this._palette(); this._save(); } }, '-', { icon: 'TRASH', label: '이 쪽 필기 모두 지우기', danger: true, run: () => { const d = this.view.doc, l = d.page(this.view.cur).slice(); if (!l.length) return; d.del(l); toast('이 쪽의 필기를 지웠어요.', { act: { label: '되돌리기', run: () => d.undo() } }); } }], { align: 'center', width: 240 }); return; }
    const D = DEF[k]; slot ??= Math.max(0, T.pal.indexOf(T.c)); const pv = el('canvas', { width: 480, height: 96 }), show = () => { const c = pv.getContext('2d'); c.clearRect(0, 0, 480, 96); c.lineCap = 'round'; c.lineJoin = 'round'; c.strokeStyle = T.c; c.globalAlpha = k === 'hl' ? 0.45 : 1; c.lineWidth = T.w * 2.6; if (T.dash) c.setLineDash([T.w * 6, T.w * 7]); else c.setLineDash([]); c.beginPath(); for (let i = 0; i <= 60; i++) { const x = 40 + i * 6.7, y = 48 + Math.sin(i / 60 * Math.PI * 2.4) * 20; i ? c.lineTo(x, y) : c.moveTo(x, y); } c.stroke(); };
    const val = el('b', null, T.w.toFixed(1)), r = el('input', { type: 'range', min: D.lo, max: D.hi, step: D.st, value: T.w, ariaLabel: '굵기', oninput: () => { T.w = +r.value; val.textContent = T.w.toFixed(k === 'hl' ? 0 : 1); show(); this._palette(); this._save(); } }); const set = (c) => { T.pal[slot] = c; T.c = c; for (const b of sw.children) b.classList.toggle('on', b.dataset.c === c.toLowerCase()); show(); this._palette(); for (const t in this.tb) if (this.tools[t]?.c) this.tb[t].style.setProperty('--c', this.tools[t].c); this._save(); };
    const all = [...new Set([...DEF[k].pal, ...COLORS.map((c) => c.toLowerCase())])].slice(0, 27), sw = el('div.swatches', null, all.map((c) => { const b = el('button' + (c === T.c.toLowerCase() ? '.on' : ''), { style: { background: c }, ariaLabel: c, onclick: () => set(c) }); b.dataset.c = c; return b; }), el('label.any', { title: '다른 색', style: {} }, el('input', { type: 'color', value: T.c, oninput: (e) => set(e.target.value) })));
    const tog = (key, label) => el('label.sw', null, label, el('input', { type: 'checkbox', checked: T[key], onchange: (e) => { T[key] = e.target.checked; show(); this._save(); } }), el('i')); show();
    menu(at, [{ node: el('div.tcard', null, pv, el('label.line', null, el('span', null, '굵기'), r, val), sw, k === 'pen' ? tog('dash', '점선') : null) }], { align: 'center', width: 268 });
  }
  _more(at) {
    const d = this.view.doc; if (!d) return;
    menu(at, [{ icon: 'TABLET', label: '태블릿에서 열기', run: () => this.onTablet(d.rel) }, { icon: 'SPLIT', label: this.views.length > 1 ? '화면 나누기 끝내기' : '화면 나누기', run: () => this.split() },
      d.exam?.length || d.hwp ? null : { icon: 'EXAM', label: '모의고사로 만들기', run: () => this.makeExam() }, { icon: 'EXPORT', label: 'PDF로 내보내기', run: () => exportPdf(d.rel) }, { icon: 'SETTINGS', label: '설정', run: () => this.settings() }], { align: 'end' });
  }
  _insert(at) { const d = this.view.doc; if (d) menu(at, [{ icon: 'PICTURE', label: '그림', run: () => this.pickPicture() }, { icon: 'GRAPH', label: '그래프', run: () => this.graph() }, { icon: 'PAGE_PLUS', label: '쪽', disabled: d.hwp, run: () => this.pages._addMenu(at, this.view.cur) }], { align: 'end' }); }

  // ---- documents and views ----
  async open(rel, opt = {}) {
    const v = opt.view || this.view, n = (v._open = (v._open || 0) + 1); v.el.classList.add('loading');
    try { const d = await Doc.open(rel); if (n !== v._open) { d.release(); return null; } const old = v.doc, offs = v._offs; this._remember(v); offs?.forEach((f) => f()); const at = this.cache.get(rel) || prefs.get('pos:' + rel) || {}; v.open(d, { page: opt.page ?? at.page ?? 0, y: opt.page != null ? 0 : at.y || 0, zoom: at.zoom || 1 }); v.el.classList.remove('loading'); this.zoomB.textContent = Math.round(v.zoom * 100) + '%'; old?.release(); v._offs = [d.on('history', () => this._hist()), d.on('pages', () => this._docChanged()), d.on('all', () => this._hist()), d.on('exam', (all) => this._examChanged(d, all)), d.on('gone', () => this.onGone?.(d.rel)), d.on('renamed', (to) => this.onRenamed?.(rel, to))]; if (v === this.view) this._docChanged(); if (opt.find) this.find.open(opt.find); v.scroll.focus({ preventScroll: true }); return d; } catch (e) { v.el.classList.remove('loading'); throw e; }
  }
  _remember(v) { if (!v?.doc || !v.W) return; const l = v.lookingAt(), s = { page: l.pg, y: Math.round(l.y), zoom: +v.zoom.toFixed(3) }; this.cache.set(v.doc.rel, s); prefs.set('pos:' + v.doc.rel, s); }
  remember() { for (const v of this.views) this._remember(v); }
  shut() { for (const v of this.views) { this._remember(v); const d = v.doc; v._offs?.forEach((f) => f()); v.close(); d?.release(); } if (this.views.length > 1) this._unsplit(); this.pages.open(null); }
  _docChanged() { const d = this.view.doc; this._hist(); this.pages.open(d); this.examB.hidden = !d?.exam?.length; this.view.spots = this._spots(d); this.view.decorate(); if (this.right === 'exam') { if (d?.exam?.length) this.exam.open(); else this.closeRight(); } this.onTitle?.(d); this._viewing(); }
  _spots(d) { return d?.exam?.length && !(d.run && !d.run.done) ? d.exam : null; }
  _examChanged(d, all) { if (this.view.doc !== d) return; this.examB.hidden = !d.exam?.length; this.view.spots = this._spots(d); this.view.decorate(); if (this.right === 'exam') { if (!d.exam?.length) this.closeRight(); else if (all) { this.exam.cur = d.exam.find((p) => p.n === this.exam.cur?.n); this.exam.open(); } else if (!this.exam.body.contains(document.activeElement) || document.activeElement.tagName !== 'INPUT') this.exam.draw(); } }
  _viewing() { const d = this.view.doc; if (!d) return; clearTimeout(this._vt); this._vt = setTimeout(() => { if (this.view.doc) net.viewing(this.view.doc.rel, this.view.cur); }, 250); }
  _hist() { const d = this.view.doc; this.undoB.disabled = !d?.undoes.length; this.redoB.disabled = !d?.redoes.length; }
  undo() { const v = this.view, p = v.doc?.undo(); v.clearSel(); this._far(p); } redo() { const v = this.view, p = v.doc?.redo(); v.clearSel(); this._far(p); }
  _far(p) { if (!p?.size) return; const a = this.view, n = [...p][0], y0 = a.tops[n] - a.scroll.scrollTop, y1 = y0 + a.height(n); if (y1 < 0 || y0 > a.H) a.goto(n, 0, true); }
  split(rel) {
    if (this.views.length > 1) { this._unsplit(); return; } const a = this.view, b = this._view(), bar = el('div.gut'); this.views = [a, b]; this.stage.append(bar, b.el); this.stage.classList.add('two'); a.el.style.flex = b.el.style.flex = '1 1 50%'; bar.onpointerdown = (e) => { bar.setPointerCapture(e.pointerId); const r = this.stage.getBoundingClientRect(); bar.onpointermove = (m) => { const f = clamp((m.clientX - r.left) / r.width, 0.22, 0.78); a.el.style.flex = `1 1 ${f * 100}%`; b.el.style.flex = `1 1 ${(1 - f) * 100}%`; }; bar.onpointerup = () => { bar.onpointermove = null; }; }; a.el.classList.add('active'); this.gut = bar; this.open(rel || a.doc.rel, { view: b, page: a.cur }).catch((e) => toast(e.message, { bad: true }));
  }
  _unsplit() { const b = this.views.find((v) => v !== this.views[0]), keep = this.views[0]; this._remember(b); const d = b.doc; b._offs?.forEach((f) => f()); b.close(); d?.release(); b.el.remove(); this.gut.remove(); this.stage.classList.remove('two'); keep.el.style.flex = ''; keep.el.classList.remove('active'); this.views = [keep]; this.view = keep; this._docChanged(); }
  _follow(m) { if (!this.following || !m?.rel) return; if (this.view.doc?.rel === m.rel) this.view.goto(m.page, 0, true); else this.openDoc(m.rel, { page: m.page }); }
  makeExam() { const d = this.view.doc; makeExam({ rel: d.rel, title: d.title, docs: this.docs(), openDoc: this.openDoc }); }
  /** The next thing drawn around on the page is handed to f (page, box); more: it may be one of several pieces. */
  pickArea(msg, f, more) { const was = this.tools.tool; this.setTool('area'); this.picking = { f, more, end: () => { this.picking = null; this.view.clearRegion(); this.setTool(was); } }; toast(msg, { ms: 6000 }); }
  _pickBar(v) { const P = this.picking, b = (t, c, f) => el('button.tx' + c, { onclick: f }, t), go = (m) => { const R = v.region; P.end(); P.f(R, m); }; v.bar.replaceChildren(b('이 자리로', '.go', () => go(false)), P.more ? b('이어 붙이기', '', () => go(true)) : '', b('취소', '', () => P.end())); }

  toggleSide(on = !this.sideOpen) { this.sideOpen = prefs.set('side', on); this.el.classList.toggle('withside', on); this.sideB.classList.toggle('on', on); if (on) this.pages.fill(); }
  toggleRight(k) { if (this.right === k) this.closeRight(); else this.openRight(k); }
  openRight(k) { if (this.right !== k) { this.right = k; this.rbox.replaceChildren(this[k].el); this.el.classList.add('rt'); } this.examB.classList.toggle('on', k === 'exam'); this.exam.open(); }
  closeRight() { this.right = null; this.el.classList.remove('rt'); this.examB.classList.remove('on'); setTimeout(() => { if (!this.right) this.rbox.replaceChildren(); }, 240); }

  // ---- what can be done with what is selected ----
  _selBar(v) {
    const S = v.sel, B = v.bar, ink = S.list.some(isInk), bt = (ic, tip, f, c) => iconBtn(ic, tip, f, c); B.replaceChildren();
    if (ink) B.append(el('span.dots', null, ['#111111', '#1f4fd8', '#e03131', '#2b8a3e'].map((c) => el('button', { style: { '--c': c }, ariaLabel: '색 바꾸기 ' + c, onclick: () => v.restyle({ c }) }))), el('button.tx', { onclick: () => v.restyle({ f: 1 / 1.25 }), ariaLabel: '가늘게' }, '−'), el('button.tx', { onclick: () => v.restyle({ f: 1.25 }), ariaLabel: '굵게' }, '+'), el('span.sep'));
    if (S.img) { const m = iconBtn('MORE', '더 보기', () => this._picMenu(v, S.img, m)), tx = (ic, t, f) => el('button.tx', { onclick: f }, el('span', { html: svg(ic, 18) }), t); B.append(tx('CROP', '자르기', () => editPicture(v, S.img, 'crop')), tx('WAND', '배경 지우기', () => editPicture(v, S.img, 'bg')), bt('ROT_R', '오른쪽으로 돌리기', () => this._picTurn(v, S.img, 'turn')), m, el('span.sep')); }
    B.append(bt('COPY', '복사\tCtrl C', () => this.copy()), bt('CUT', '잘라내기\tCtrl X', () => { this.copy(); v.remove(); }), bt('PLUS', '복제\tCtrl D', () => v.duplicate())); B.append(bt('TRASH', '삭제\tDel', () => v.remove(), 'danger'));
  }
  _regionBar(v) {
    const b = (t, ic, f) => el('button.tx', { onclick: f }, el('span', { html: svg(ic, 16) }), t), R = () => v.region;
    v.bar.replaceChildren(b('글자 복사', 'COPY', () => this._regionText(v)), b('떼어내기', 'PICTURE', () => this._lift(v)), iconBtn('ERASER', '흰색으로 덮기', () => { const r = R(); v.doc.add([{ id: idNow(), pg: r.pg, tool: 'cover', c: '#ffffff', w: 0, z: Date.now(), pts: [r.b[0], r.b[1], 1, r.b[2], r.b[3], 1] }]); v.clearRegion(); }));
  }
  async _regionText(v) { const R = v.region, w = (await v._words(R.pg)).filter((q) => (q[0] + q[2]) / 2 > R.b[0] && (q[0] + q[2]) / 2 < R.b[2] && (q[1] + q[3]) / 2 > R.b[1] && (q[1] + q[3]) / 2 < R.b[3]); if (w.length) { let t = '', l = null; for (const q of w) { t += (l ? (l[5] === q[5] && l[6] === q[6] ? ' ' : '\n') : '') + q[4]; l = q; } await navigator.clipboard.writeText(t); toast('글자를 복사했어요.'); return; } toast('이 자리에는 복사할 수 있는 글자가 없어요.'); }
  async _lift(v) { const R = v.region, d = v.doc, j = await ask(`/api/lift?rel=${q(d.rel)}&n=${R.pg}&c=${R.b.map((x) => x.toFixed(1)).join(',')}`, {}); if (!j || v.doc !== d) return; const z = Date.now(), p = [R.b[0], R.b[1], 1, R.b[2], R.b[3], 1], cov = { id: idNow(), pg: R.pg, tool: 'cover', c: '#ffffff', w: 0, z, pts: p.slice() }, pic = { id: idNow(), pg: R.pg, tool: 'img', c: '', w: 0, src: j.src, z: z + 1, pts: p.slice() }; d.add([cov, pic]); v.clearRegion(); this.setTool('lasso'); v.select(pic.pg, [pic.id]); }
  // ---- a picture on the page ----
  async _picTurn(v, s, how) {           // turned a quarter or mirrored, at once
    const d = v.doc; if (this._turning) return; this._turning = true;
    try {
      const c = await load(d.imgUrl(s.src)), n = turned(c, how), j = await ask('/api/img', await toPng(n)), now = d.strokes.get(s.id); if (!j || !now) return; came(j.src, s.src); keepPicture(d.imgUrl(j.src), n);
      d.change([now], [copyOf(now, { src: j.src, pts: placed(now.pts, c.width, c.height, how === 'turn' ? 1 : how === 'back' ? 3 : 0, n.width, n.height, [0, 0, n.width, n.height], d.sizes[now.pg || 0]) })]); if (v.doc === d) v.select(now.pg || 0, [s.id]);
    } catch (e) { toast(e.message, { bad: true }); } finally { this._turning = false; }
  }
  async _picSet(v, s, how) {
    const d = v.doc, l = d.page(s.pg || 0).filter((x) => x.tool === 'img' && x.id !== s.id), p = s.pts; let m = null;
    if (how === 'front') m = { z: Math.max(Date.now(), ...l.map((x) => (x.z || 0) + 1)) }; else if (how === 'back') m = { z: Math.min(s.z || 0, ...l.map((x) => x.z || 0)) - 1 };
    else try {
      const src = how === 'origin' ? originOf(s.src) : s.src, c = await load(d.imgUrl(src)), [W, H] = d.sizes[s.pg || 0], k = Math.min(1, (W - 4) / (p[3] - p[0]), (H - 4) / (((p[3] - p[0]) * c.height) / c.width)), w = (p[3] - p[0]) * k, h = (w * c.height) / c.width, x = clamp((p[0] + p[3]) / 2 - w / 2, 2, Math.max(2, W - w - 2)), y = clamp((p[1] + p[4]) / 2 - h / 2, 2, Math.max(2, H - h - 2));
      m = { src, pts: [x, y, 1, x + w, y + h, 1].map((q) => +q.toFixed(2)) };
    } catch { toast('원본이 더는 남아 있지 않아요.', { bad: true }); return; }
    if (!d.strokes.has(s.id)) return; d.change([s], [copyOf(s, m)]); if (v.doc === d) v.select(s.pg || 0, [s.id]);
  }
  _picMenu(v, s, at, all) {
    const t = (icon, label, how) => ({ icon, label, run: () => this._picTurn(v, s, how) }), o = (icon, label, how) => ({ icon, label, run: () => this._picSet(v, s, how) }), many = v.doc.page(s.pg || 0).some((x) => x.tool === 'img' && x.id !== s.id);
    menu(at, [...(all ? [{ icon: 'CROP', label: '자르기', run: () => editPicture(v, s, 'crop') }, { icon: 'WAND', label: '배경 지우기', run: () => editPicture(v, s, 'bg') }, t('ROT_R', '오른쪽으로 돌리기', 'turn')] : []), t('ROT_L', '왼쪽으로 돌리기', 'back'), t('FLIP_X', '좌우 뒤집기', 'x'), t('FLIP_Y', '상하 뒤집기', 'y'), '-', many && o('FRONT', '맨 앞으로', 'front'), many && o('COPY', '맨 뒤로', 'back'), o('FIT', '원래 비율로', 'ratio'), originOf(s.src) && o('RESTORE', '원본 그림으로', 'origin'),
      ...(all ? ['-', { icon: 'COPY', label: '복사', key: 'Ctrl C', run: () => this.copy() }, { icon: 'CUT', label: '잘라내기', key: 'Ctrl X', run: () => { this.copy(); v.remove(); } }, { icon: 'TRASH', label: '삭제', key: 'Del', danger: true, run: () => v.remove() }] : [])], all ? {} : { align: 'end' });
  }
  _textMenu(v, t, at) { menu(at, [{ node: el('div.hlrow', null, this.tools.hl.pal.map((c) => el('button', { style: { '--c': c }, ariaLabel: '형광펜 ' + c, onclick: () => { v.markText(c); closeMenu(); } }))) }, { icon: 'COPY', label: '복사', key: 'Ctrl C', run: () => this.copyText() }]); }
  copyText() { const t = this.view.textSel?.text; if (t) { navigator.clipboard.writeText(t); toast('복사했어요.'); } }
  _pageMenu(v, e, a) {
    this._focus(v); if (!v.doc) return; let s = v.strokeAt(a.pg, a.x, a.y); const p = v.sel?.img && v._hit(e.clientX, e.clientY) ? v.sel.img : !v.sel && s?.tool === 'img' ? s : null;
    if (p) { if (!v.sel) v.select(a.pg, [p.id]); this._picMenu(v, p, { x: e.clientX, y: e.clientY }, true); return; }
    menu({ x: e.clientX, y: e.clientY }, [s && !v.sel && { icon: 'LASSO', label: s.tool === 'img' ? '그림 고르기' : '이 획 고르기', run: () => { if (s.tool !== 'img') this.setTool('lasso'); v.select(a.pg, [s.id]); } }, v.sel && { icon: 'COPY', label: '복사', key: 'Ctrl C', run: () => this.copy() }, { icon: 'PASTE', label: '붙여 넣기', key: 'Ctrl V', run: () => this.pasteMenu() }, { icon: 'SELECT_ALL', label: '이 쪽 필기 모두 고르기', key: 'Ctrl A', run: () => { this.setTool('lasso'); v.selectAll(a.pg); } }, '-', { icon: 'PICTURE', label: '그림 넣기', run: () => this.pickPicture(a) }, !v.doc.hwp && { icon: 'PAGE_PLUS', label: '뒤에 쪽 넣기', run: () => this.pages._addMenu({ x: e.clientX, y: e.clientY }, a.pg) }]);
  }

  // ---- copy and paste ----
  copy() {
    const v = this.view, S = v.sel; if (!S) { this.copyText(); return; } const b = S.box, data = { w: b[2] - b[0], h: b[3] - b[1], rel: v.doc.rel, s: S.list.map((s) => copyOf(s, { pts: s.pts.map((x, i) => (i % 3 === 0 ? x - b[0] : i % 3 === 1 ? x - b[1] : x)) })) }; this.clip = data; try { localStorage.setItem('euler.clip', JSON.stringify(data)); } catch { /* too large: kept in this window only */ }
    this.clipSize = null;
    v.snapshot(S.pg, [b[0] - 4, b[1] - 4, b[2] + 4, b[3] + 4], 1600).then(async (u) => { const blob = await (await fetch(u)).blob(), im = await createImageBitmap(blob); this.clipSize = im.width + 'x' + im.height; await navigator.clipboard.write([new ClipboardItem({ 'image/png': blob })]); }).catch(() => {}); toast('복사했어요.', { ms: 1200 });
  }
  /** What was copied last wins: strokes copied here also leave their picture on the clipboard, so a picture
   *  of another size (or a text) there came from somewhere else. */
  async paste(image, text) {
    const v = this.view; if (!v.doc) return; const own = this.clip || JSON.parse(localStorage.getItem('euler.clip') || 'null');
    if (image) { const im = await createImageBitmap(image).catch(() => null); if (im && (!own || im.width + 'x' + im.height !== this.clipSize)) return this.putPicture(image); }
    else if (text?.trim()) { toast('글자는 붙여 넣을 수 없어요. 필기나 그림을 복사해 주세요.'); return; }
    if (!own) return; if (own.s.some((s) => s.tool !== 'img')) this.setTool('lasso'); for (const s of own.s) if (s.tool === 'img') await this._carry(own.rel, v.doc.rel, s.src); v.pasteStrokes(own.s, own.w, own.h);
  }
  async pasteMenu() { let im = null, t = ''; try { for (const i of await navigator.clipboard.read()) { if (i.types.includes('image/png')) im = await i.getType('image/png'); else if (i.types.includes('text/plain')) t = await (await i.getType('text/plain')).text(); } } catch { /* not allowed: what was copied here */ } this.paste(im, t); }
  async _carry(from, to, src) { if (from === to) return; const b = await fetch(`/api/d/img?rel=${q(from)}&src=${src}`).then((r) => r.blob()).catch(() => null); if (b) await fetch('/api/img', { method: 'POST', body: b }); }
  pickPicture(at) { const f = el('input', { type: 'file', accept: 'image/*' }); f.onchange = () => f.files[0] && this.putPicture(f.files[0], at); f.click(); }
  async putPicture(file, at) {
    const v = this.view; let bmp; try { bmp = await createImageBitmap(file); } catch { toast('이 그림은 열 수 없어요.', { bad: true }); return; } const k = Math.min(1, 2400 / Math.max(bmp.width, bmp.height)), c = el('canvas', { width: Math.round(bmp.width * k), height: Math.round(bmp.height * k) }); c.getContext('2d').drawImage(bmp, 0, 0, c.width, c.height); const j = await ask('/api/img', await toPng(c)); if (!j || !v.doc) return; const w = Math.min(bmp.width * 0.5, v.visibleW() * 0.7, (v.visibleH() * 0.7 * bmp.width) / bmp.height); keepPicture(v.doc.imgUrl(j.src), c); v.placePicture(j.src, w, (w * bmp.height) / bmp.width, at);
  }

  // ---- graph ----
  async graph(initial) { const { openGraph } = await import('./graph.js'), v = this.view; this.gr = openGraph({ parent: this.stage, dark: document.documentElement.dataset.theme === 'dark', initial, visibleWidthPt: v.visibleW(), onClose: () => { this.gr = null; }, onInsert: async (blob, w, h) => { const j = await ask('/api/img', blob); if (j) { this.setTool('lasso'); v.placePicture(j.src, w, h); } } }); }

  // ---- keys ----
  key(e) {
    const v = this.view, k = e.key.toLowerCase(), c = e.ctrlKey || e.metaKey; if (!v.doc) return false;
    if (c) { const f = { z: () => (e.shiftKey ? this.redo() : this.undo()), y: () => this.redo(), f: () => this.find.open(), c: () => { if (!v.sel && !v.textSel) return false; this.copy(); }, x: () => { if (!v.sel) return false; this.copy(); v.remove(); }, d: () => v.duplicate(), a: () => { this.setTool('lasso'); v.selectAll(); }, s: () => exportPdf(v.doc.rel), m: () => (v.doc.exam?.length ? this.toggleRight('exam') : v.doc.hwp ? false : this.makeExam()), '\\': () => this.split(), 0: () => v.fit(), '=': () => v.setZoom(v.zoom * 1.2), '+': () => v.setZoom(v.zoom * 1.2), '-': () => v.setZoom(v.zoom / 1.2) }[k]; return f ? f() !== false : false; }
    if (e.altKey) return false; const T = { v: 'select', p: 'pen', h: 'hl', c: 'pencil', e: 'eraser', l: 'lasso', a: 'area', g: 'laser', ㅍ: 'select', ㅔ: 'pen', ㅗ: 'hl', ㅊ: 'pencil', ㄷ: 'eraser', ㅣ: 'lasso', ㅁ: 'area', ㅎ: 'laser' }[k]; if (T) { this.setTool(T); return true; }
    if (/^[1-4]$/.test(k) && this.tools[this.tools.tool]?.pal) { const t = this.tools[this.tools.tool]; t.c = t.pal[k - 1]; this.setTool(this.tools.tool); return true; }
    if (k === ' ') { if (!v.panKey) { v.panKey = true; v.scroll.style.cursor = v._cur = 'grab'; } return true; }
    const S = v.scroll, page = v.H * 0.88, mv = { pagedown: () => S.scrollBy({ top: page, behavior: 'smooth' }), pageup: () => S.scrollBy({ top: -page, behavior: 'smooth' }), home: () => v.goto(0), end: () => v.goto(v.doc.n - 1), f4: () => this.toggleSide(), arrowright: () => v.goto(v.cur + 1, 0, true), arrowleft: () => v.goto(v.cur - 1, 0, true), delete: () => (v.sel ? v.remove() : false), backspace: () => (v.sel ? v.remove() : false) }[k];
    if (v.sel && k.startsWith('arrow')) { const s = e.shiftKey ? 10 : 1, dx = k === 'arrowleft' ? -s : k === 'arrowright' ? s : 0, dy = k === 'arrowup' ? -s : k === 'arrowdown' ? s : 0, n = v.sel.list.map((o) => copyOf(o, { pts: o.pts.map((x, i) => (i % 3 === 0 ? x + dx : i % 3 === 1 ? x + dy : x)) })); v.doc.change(v.sel.list, n); v.select(v.sel.pg, n.map((o) => o.id)); return true; }
    if (mv) return mv() !== false;
    if (k === 'escape') { if (this.gr) this.gr.close(); else if (v.sel || v.region || v.textSel) { v.clearSel(); v.clearRegion(); v._clearText(); } else if (!this.find.el.hidden) this.find.close(); else if (this.right) this.closeRight(); else return false; return true; }
    return false;
  }
  keyup(e) { if (e.key === ' ') for (const v of this.views) { v.panKey = false; v._cur = null; } }
}
const idNow = () => Date.now().toString(36) + Math.random().toString(36).slice(2, 8);
