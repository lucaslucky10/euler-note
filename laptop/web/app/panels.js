// What opens beside the pages: page list and contents, find. (problems: exam.js)
import { el, api, q, iconBtn, menu, dialog, toast, prefs, clamp } from './util.js';
import { svg } from './icons.js';
import { drawAll } from './view.js';

// ---- pages and contents --------------------------------------------------------------------------------
export class PagesPanel {
  constructor(ed) {
    this.ed = ed; this.tab = prefs.get('side.tab', 'pages');
    this.list = el('div.plist'); this.seg = el('div.seg.small', null, ...[['pages', '쪽'], ['toc', '목차']].map(([k, t]) => { const b = el('button', { onclick: () => { this.tab = prefs.set('side.tab', k); this.fill(); } }, t); b.dataset.k = k; return b; }));
    this.el = el('aside.pagespanel', null, el('div.ph', null, this.seg, iconBtn('PAGE_PLUS', '쪽 넣기', (e) => this._addMenu(e.currentTarget, this.ed.view.cur))), this.list);
    this.io = new IntersectionObserver((es) => { for (const e of es) if (e.isIntersecting) this._draw(e.target); else e.target._seen = false; }, { root: this.list, rootMargin: '300px' });
  }
  open(doc) {
    this.off?.forEach((f) => f()); this.doc = doc; if (!doc) { this.list.replaceChildren(); return; }
    this.off = [doc.on('pages', () => this.fill()), doc.on('all', () => this._dirty(null)), doc.on('ink', (d) => this._dirty(d))]; this.fill();
  }
  fill() {
    for (const b of this.seg.children) b.classList.toggle('on', b.dataset.k === this.tab); this.io.disconnect(); const d = this.doc; if (!d || !this.ed.sideOpen) { this.list.replaceChildren(); this.stale = true; return; } this.stale = false;
    if (this.tab === 'toc') {
      this.list.className = 'plist toc';
      this.list.replaceChildren(...(d.toc?.length ? d.toc.map(([lv, t, p]) => { const b = el('button', { title: t, style: { paddingLeft: 10 + (lv - 1) * 14 + 'px' }, onclick: () => this.ed.view.goto(p, 0, true) }, el('span', null, t), el('small', null, String(p + 1))); b.dataset.p = p; return b; }) : [el('p.none', null, '이 문서에는 목차가 없어요.')])); this.mark(this.ed.view.cur); return;
    }
    this.list.className = 'plist';
    this.list.replaceChildren(...d.sizes.map(([w, h], i) => {
      const c = el('canvas'), b = el('button.pg', { draggable: !d.hwp, ariaLabel: `${i + 1}쪽`, onclick: () => this.ed.view.goto(i, 0, false) }, el('span.sh', { style: { aspectRatio: `${w}/${h}` } }, c), el('small', null, String(i + 1))); b._i = i; b._c = c;
      b.oncontextmenu = (e) => { e.preventDefault(); this._menu({ x: e.clientX, y: e.clientY }, i); };
      b.ondragstart = (e) => { this.drag = i; e.dataTransfer.setData('text/x-page', String(i)); e.dataTransfer.effectAllowed = 'move'; b.classList.add('lift'); }; b.ondragend = () => { this.drag = null; b.classList.remove('lift'); this.list.querySelectorAll('.before,.after').forEach((x) => x.classList.remove('before', 'after')); };
      b.ondragover = (e) => { if (this.drag == null) return; e.preventDefault(); const r = b.getBoundingClientRect(), up = e.clientY < (r.top + r.bottom) / 2; b.classList.toggle('before', up); b.classList.toggle('after', !up); }; b.ondragleave = () => b.classList.remove('before', 'after');
      b.ondrop = (e) => { e.preventDefault(); const from = this.drag; if (from == null) return; let to = i + (b.classList.contains('after') ? 1 : 0); if (from < to) to--; if (to !== from) this.run({ op: 'move', at: from, to }, '쪽 순서를 바꿨어요.', to); };
      this.io.observe(b); return b;
    })); this.mark(this.ed.view.cur, true);
  }
  _dirty(d) { if (this.tab !== 'pages' || !this.ed.sideOpen) return; clearTimeout(this._t); this._p ||= new Set(); if (d) for (const p of d.keys()) this._p.add(p); else this._all = true; this._t = setTimeout(() => { for (const b of this.list.children) if (this._all || this._p.has(b._i)) { if (b._seen) this._draw(b, true); } this._p = new Set(); this._all = false; }, 500); }
  async _draw(b) {
    b._seen = true; const d = this.doc, i = b._i, [w] = d.sizes[i], W = 260, k = W / w, key = d.v;
    if (b._key !== key) { const r = await fetch(d.pageUrl(i, W)).catch(() => null); if (!r?.ok || !b._seen) return; b._bmp = await createImageBitmap(await r.blob()); b._key = key; }
    const c = b._c; c.width = b._bmp.width; c.height = b._bmp.height; const x = c.getContext('2d'); x.fillStyle = '#fff'; x.fillRect(0, 0, c.width, c.height); x.drawImage(b._bmp, 0, 0); x.setTransform(k, 0, 0, k, 0, 0); drawAll(x, d.page(i), null, (s) => d.imgUrl(s), () => {});
  }
  mark(n, jump) {
    if (!this.doc || !this.ed.sideOpen) return; let hit = null;
    if (this.tab === 'toc') { for (const b of this.list.children) { if (+b.dataset.p <= n) hit = b; b.classList.remove('on'); } } else { for (const b of this.list.children) b.classList.remove('on'); hit = this.list.children[n]; }
    if (hit) { hit.classList.add('on'); const r = hit.getBoundingClientRect(), L = this.list.getBoundingClientRect(); if (r.top < L.top || r.bottom > L.bottom) hit.scrollIntoView({ block: 'center', behavior: jump ? 'instant' : 'smooth' }); }
  }
  async run(body, msg, go) {
    const d = this.doc; try { const j = await d.editPages(body); if (j.rel !== d.rel) { toast('원본은 그대로 두고 사본을 만들어 바꿨어요.'); this.ed.openDoc(j.rel, { page: go }); return; } const off = d.on('pages', () => { off(); this.ed.view.goto(clamp(go ?? 0, 0, d.n - 1)); }); if (msg) toast(msg); } catch (e) { toast(e.message, { bad: true }); }
  }
  _addMenu(at, i) {
    if (this.doc?.hwp) { toast('한글 문서는 쪽을 바꿀 수 없어요. 서재에서 ‘PDF 노트로 복사’한 뒤에 할 수 있어요.', { bad: true }); return; }
    const add = (tpl) => this.run({ op: 'add', at: i + 1, tpl }, null, i + 1);
    menu(at, [{ head: `${i + 1}쪽 뒤에 넣기` }, { icon: 'PAGE_PLUS', label: this.doc.tpl ? '같은 종이' : '빈 쪽', run: () => add(null) }, { label: '줄 종이', run: () => add('lined:22.68') }, { label: '모눈 종이', run: () => add('grid:14.17') }, { label: '점 종이', run: () => add('dot:14.17') }, { label: '빈 종이', run: () => add('blank') }]);
  }
  _menu(at, i) {
    const h = this.doc.hwp; menu(at, [{ icon: 'PAGE_PLUS', label: '뒤에 쪽 넣기', disabled: h, run: () => this._addMenu(at, i) }, { icon: 'COPY', label: '쪽 복제', disabled: h, run: () => this.run({ op: 'dup', at: i }, '쪽을 복제했어요.', i + 1) }, '-', { label: '위로 옮기기', disabled: h || i === 0, run: () => this.run({ op: 'move', at: i, to: i - 1 }, null, i - 1) }, { label: '아래로 옮기기', disabled: h || i === this.doc.n - 1, run: () => this.run({ op: 'move', at: i, to: i + 1 }, null, i + 1) }, '-', { icon: 'ERASER', label: '이 쪽 필기 지우기', disabled: !this.doc.page(i).length, run: () => { this.doc.del(this.doc.page(i).slice()); toast('필기를 지웠어요.', { act: { label: '되돌리기', run: () => this.doc.undo() } }); } },
      { icon: 'TRASH', label: '쪽 삭제', danger: true, disabled: h || this.doc.n < 2, run: () => dialog({ title: `${i + 1}쪽을 지울까요?`, body: '이 쪽과 여기에 쓴 필기가 태블릿에서도 사라져요. 되돌릴 수 없어요.', ok: '지우기', danger: true, onOk: () => this.run({ op: 'del', at: i }, '쪽을 지웠어요.', Math.max(0, i - 1)) }) }]);
  }
}

// ---- find in the document --------------------------------------------------------------------------------
export class FindBar {
  constructor(ed) {
    this.ed = ed; this.input = el('input', { placeholder: '이 문서에서 찾기', spellcheck: false, ariaLabel: '이 문서에서 찾기', oninput: () => { clearTimeout(this._t); this._t = setTimeout(() => this.run(), 160); }, onkeydown: (e) => { e.stopPropagation(); if (e.key === 'Enter' && !e.isComposing) this.step(e.shiftKey ? -1 : 1); if (e.key === 'Escape') this.close(); } });
    this.n = el('small'); this.el = el('div.findbar.pop', { hidden: true }, el('span', { html: svg('SEARCH', 17) }), this.input, this.n, iconBtn('BACK', '앞으로', () => this.step(-1)), iconBtn('RIGHT', '다음', () => this.step(1)), iconBtn('CLOSE', '닫기', () => this.close()));
  }
  open(text) { this.el.hidden = false; if (text) this.input.value = text; this.input.focus(); this.input.select(); if (this.input.value) this.run(); }
  close() { this.el.hidden = true; this._q = null; const v = this.ed.view; v.hits = []; v.decorate(); v.scroll.focus({ preventScroll: true }); }
  async run() { const v = this.ed.view, t = this.input.value.trim(), d = v.doc; this._q = t; const j = t && d ? await api(`/api/d/find?rel=${q(d.rel)}&q=${q(t)}`).catch(() => null) : { hits: [] }; if (this._q !== t || v.doc !== d || !j) return; v.hits = j.hits; const i = j.hits.findIndex((h) => h[0] >= v.cur); v.hit = i < 0 ? 0 : i; this._show(); }
  step(k) { const v = this.ed.view; if (!v.hits.length) return; v.hit = (v.hit + k + v.hits.length) % v.hits.length; this._show(); }
  _show() { const v = this.ed.view, h = v.hits[v.hit]; this.n.textContent = v.hits.length ? `${v.hit + 1}/${v.hits.length}` : this.input.value ? '없음' : ''; v.decorate(); if (h) v.reveal(h[0], h.slice(1)); }
}
