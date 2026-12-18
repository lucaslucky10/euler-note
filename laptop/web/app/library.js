// The library: every document of this laptop and the tablet, folders, favourites, search, trash.
import { $, el, api, ask, q, iconBtn, menu, dialog, askName, toast, when, bytes, prefs, clamp, wheelZoom } from './util.js';
import { makeExam } from './exam.js';
import { svg, GLYPHS } from './icons.js';
import { net } from './net.js';
import { connectBox } from './connect.js';

export const COLORS = ['#F08A7B', '#F2A65A', '#F2C94C', '#7BC8A4', '#6FA8F5', '#A99BDD', '#E5484D', '#F76B15', '#E8B004', '#30A46C', '#2F6FED', '#7A5CFA', '#E58FB1', '#C98B6B', '#8FBF5A', '#3CB4C4', '#5B6ACB', '#B061C9', '#8A4B5C', '#6B4F3A', '#3F6B4F', '#2E5E73', '#3B3F52', '#1F2023'];
const MM = 72 / 25.4;
// a folder without a colour of its own gets the same one as on the tablet (Folders.colorOf: Java's hashCode)
const DEFAULTS = ['#6FA8F5', '#F2C94C', '#7BC8A4', '#E58FB1', '#A99BDD', '#F08A7B'];
const folderColor = (p) => { let h = 0; for (let i = 0; i < p.length; i++) h = (Math.imul(h, 31) + p.charCodeAt(i)) | 0; return DEFAULTS[(h & 0x7fffffff) % DEFAULTS.length]; };
const KINDS = [['lined', '줄'], ['grid', '모눈'], ['dot', '점'], ['cornell', '코넬'], ['blank', '빈 종이']];

const shade = (hex, f) => '#' + [1, 3, 5].map((i) => clamp(Math.round(parseInt(hex.slice(i, i + 2), 16) * f), 0, 255).toString(16).padStart(2, '0')).join('');
export function folderArt(f, w = 92) {
  const c = f.color || folderColor(f.path || ''), g = f.path === '노트북' && !f.glyph ? 'laptop' : f.glyph;
  const inner = g && GLYPHS[g] ? `<g transform="translate(37 36) scale(1.1)" fill="none" stroke="#fff" stroke-opacity=".92" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">${svg(GLYPHS[g]).replace(/^<svg[^>]*>|<\/svg>$/g, '')}</g>` : '';
  return `<svg viewBox="0 0 100 80" width="${w}" height="${w * 0.8}" aria-hidden="true"><path stroke="none" d="M6 16a8 8 0 0 1 8-8h22c3 0 5 1 7 3l4 5h39a8 8 0 0 1 8 8v42a8 8 0 0 1-8 8H14a8 8 0 0 1-8-8z" fill="${shade(c, 0.82)}"/><rect stroke="none" class="fp" x="13" y="20" width="74" height="40" rx="5" fill="#fff"/><g class="ff"><path stroke="none" d="M6 30a8 8 0 0 1 8-8h72a8 8 0 0 1 8 8v36a8 8 0 0 1-8 8H14a8 8 0 0 1-8-8z" fill="${c}"/>${inner}</g></svg>`;
}

/** the paper of a notebook page, drawn small */
export function paperSvg(kind, p) {
  const W = 595, H = 420, l = []; const ln = (x0, y0, x1, y1, c, w) => l.push(`<path d="M${x0} ${y0}L${x1} ${y1}" stroke="${c}" stroke-width="${w}"/>`);
  if (kind === 'lined') for (let y = 90; y < H; y += p) ln(40, y, W - 40, y, '#99abc7', 0.9);
  if (kind === 'grid') { for (let x = p; x < W - 1; x += p) ln(x, 0, x, H, '#b2bfd4', 0.8); for (let y = p; y < H; y += p) ln(0, y, W, y, '#b2bfd4', 0.8); }
  if (kind === 'dot') for (let y = p; y < H; y += p) l.push(`<path d="M${p} ${y}H${W}" stroke="#8c98b0" stroke-width="2.2" stroke-linecap="round" stroke-dasharray="0 ${p}"/>`);
  if (kind === 'cornell') { for (let y = 80 + p; y < H; y += p) ln(40, y, W - 40, y, '#99abc7', 0.9); ln(40, 80, W - 40, 80, '#7085a8', 1.6); ln(170, 80, 170, H, '#7085a8', 1.6); }
  return `<svg viewBox="0 0 ${W} ${H}" preserveAspectRatio="xMidYMin slice">${l.join('')}</svg>`;
}

export class Library {
  constructor({ onOpen, onSettings }) {
    this.onOpen = onOpen; this.data = { docs: [], folders: [], tablet: {}, trash: 0 };
    this.at = prefs.get('lib.at', { k: 'all' }); this.mode = prefs.get('lib.mode', 'grid'); this.sort = prefs.get('lib.sort', 'mt');
    this.picked = new Set(); this.query = '';
    this.search = el('input', { type: 'search', placeholder: '제목과 내용 검색', spellcheck: false, ariaLabel: '제목과 내용 검색', oninput: () => this._search() });
    this.nav = el('nav.nav'); this.foot = el('div.foot');
    this.side = el('aside.side', null, el('label.find', { html: svg('SEARCH', 17) }, this.search), this.nav, this.foot);
    this.head = el('header.lhead'); this.body = el('div.lbody');
    this.el = el('section.library', null, this.side, el('div.lmain', null, this.head, this.body));
    this.foot.append((this.tab = el('button.tabstate', { onclick: () => this._tabletCard() })), iconBtn('SETTINGS', '설정', onSettings));
    this.body.addEventListener('contextmenu', (e) => { if (!e.target.closest('.card,.folder,.row')) { e.preventDefault(); menu({ x: e.clientX, y: e.clientY }, [{ icon: 'NOTE_PLUS', label: '새 노트', run: () => this.newNote() }, { icon: 'FOLDER_PLUS', label: '새 폴더', run: () => this.newFolder() }, { icon: 'IMPORT', label: '파일 가져오기', run: () => this.pickFiles() }]); } });
    this.imgs = new Map(); this._tiles(prefs.get('lib.tile', 158));
    this.body.addEventListener('pointerdown', (e) => this._band(e));
    this.body.addEventListener('wheel', (e) => { if (!e.ctrlKey || this.mode !== 'grid') return; e.preventDefault(); this._tiles(this.tile * wheelZoom(e) ** 0.8); }, { passive: false });
    // what is dragged is let go inside a folder that was opened on the way
    const files = (e) => { const t = e.dataTransfer?.types; if (this._drag && t?.includes('Files') && !t.includes('text/x-euler')) this._dragEnd(); };      // (something from outside: no drag of ours is going on. Ours has Files too when it began on a picture)
    document.addEventListener('dragenter', files, true); document.addEventListener('drop', files, true);
    this.body.addEventListener('dragover', (e) => { if (this._drag && this.at.k === 'folder' && this._fits(this.at.path)) { e.preventDefault(); this.body.classList.add('drop'); } });
    this.body.addEventListener('dragleave', (e) => { if (!this.body.contains(e.relatedTarget)) this.body.classList.remove('drop'); });
    this.body.addEventListener('drop', (e) => { this.body.classList.remove('drop'); if (this._drag && this.at.k === 'folder' && this._fits(this.at.path)) { e.preventDefault(); e.stopPropagation(); this._put(this.at.path); } });
    document.addEventListener('dragend', () => this._dragEnd()); document.addEventListener('drop', () => setTimeout(() => this._dragEnd()));
    net.on('lib', () => this.load()); net.on('tablet', () => this._state()); net.on('up', () => { this._state(); if (net.up) this.load(); });
    this._state();
  }
  async load() {
    const n = (this._n = (this._n || 0) + 1), j = await api('/api/d/library').catch(() => null);
    if (!j || n !== this._n) return; this.data = j; if (!this.loaded) this.onFirst?.(j.docs); this.loaded = true;
    for (const r of this.picked) if (!j.docs.some((d) => d.rel === r)) this.picked.delete(r);
    if (this.at.k === 'folder' && !j.folders.some((f) => f.path === this.at.path)) this.at = { k: 'all' };
    this.render();
  }
  doc(rel) { return this.data.docs.find((d) => d.rel === rel); }
  go(at) { this.at = at; prefs.set('lib.at', at); this.picked.clear(); if (this.query) { this.search.value = ''; this.query = ''; } this.body.scrollTop = 0; this.render(true); }

  _state() {
    const t = net.tablet, on = net.up && t.on;
    this.tab.className = 'tabstate' + (on ? ' on' : '');
    this.tab.replaceChildren(el('i.dot'), el('span', null, el('b', null, '태블릿'), el('small', null, !net.up ? '다시 연결하는 중' : on ? (t.usb ? '연결됨 · USB' : '연결됨 · 무선') : t.seen ? `마지막 동기화 ${when(t.seen)}` : '연결 안 됨')));
  }
  _tabletCard() {
    const t = net.tablet, ed = window.euler.ed;
    dialog({ title: t.on ? '태블릿과 연결되어 있어요' : '태블릿이 연결되어 있지 않아요', cancel: null, ok: '확인', width: t.on ? 400 : 500,
      body: el('div.prose', null, t.on ? el('p', null, '쓰는 즉시 서로에게 보여요. 문서를 여러 개 열어도 모두 맞춰집니다.') : el('p', null, '태블릿에서 오일러 노트를 열면 자동으로 이어져요. 그동안 노트북에서 쓴 것은 여기에 안전하게 저장되고, 이어지는 순간 태블릿으로 넘어갑니다.'),
        el('p', null, 'USB 케이블, 같은 Wi-Fi, Tailscale 중 되는 길로 알아서 연결합니다.'), t.seen && !t.on ? el('p.muted', null, `마지막 연결: ${when(t.seen)}`) : null, t.on ? null : connectBox(), el('label.set.flw', null, el('span', null, el('b', null, '태블릿 화면 따라가기'), el('small', null, '태블릿에서 문서를 열거나 쪽을 넘기면 노트북도 같이 움직여요')), el('span.sw', null, el('input', { type: 'checkbox', checked: !!ed.following, onchange: (e) => { ed.following = e.target.checked; if (ed.following && t.view) ed._follow(t.view); } }), el('i')))) });
  }

  /** how wide the pictures are (two fingers on the touchpad, or Ctrl and the wheel, over the library) */
  _tiles(w) { this.tile = clamp(w, 96, 300); this.body.style.setProperty('--tile', Math.round(this.tile) + 'px'); clearTimeout(this._tt); this._tt = setTimeout(() => prefs.set('lib.tile', Math.round(this.tile)), 400); }
  /** a frame drawn over the empty part chooses what it touches */
  _band(e) {
    if (e.button || e.target.closest('.card,.row,.folder,button,input,.results') || e.clientX > this.body.getBoundingClientRect().left + this.body.clientWidth) return;
    const keep = e.ctrlKey || e.shiftKey ? new Set(this.picked) : new Set(); if (!keep.size) this._pick(null);
    if (e.pointerType === 'touch' || !this.body.querySelector('[data-rel]')) return;
    const B = this.body, r = B.getBoundingClientRect(), x0 = e.clientX - r.left, y0 = e.clientY - r.top + B.scrollTop; let box = null, x = e.clientX, y = e.clientY, raf = 0;
    const draw = () => {
      raf = 0; const d = y < r.top + 40 ? y - r.top - 40 : y > r.bottom - 40 ? y - r.bottom + 40 : 0; if (box && d) { B.scrollTop += clamp(d, -40, 40) * 0.4; raf = requestAnimationFrame(draw); }
      const x1 = clamp(x - r.left, 0, B.clientWidth), y1 = clamp(y - r.top + B.scrollTop, 0, B.scrollHeight), L = Math.min(x0, x1), T = Math.min(y0, y1), W = Math.abs(x1 - x0), H = Math.abs(y1 - y0);
      if (!box) { if (W + H < 8) return; box = el('div.band'); B.append(box); }
      box.style.cssText = `left:${L}px;top:${T}px;width:${W}px;height:${H}px`;
      const now = new Set(keep); for (const c of B.querySelectorAll('[data-rel]')) { const q = c.getBoundingClientRect(), l = q.left - r.left, t = q.top - r.top + B.scrollTop; if (l < L + W && l + q.width > L && t < T + H && t + q.height > T) now.add(c.dataset.rel); }
      if (now.size !== this.picked.size || [...now].some((k) => !this.picked.has(k))) { this.picked = now; this._marks(); }
    };
    const mv = (v) => { x = v.clientX; y = v.clientY; raf ||= requestAnimationFrame(draw); }, up = () => { cancelAnimationFrame(raf); box?.remove(); removeEventListener('pointermove', mv); removeEventListener('pointerup', up); removeEventListener('pointercancel', up); };
    addEventListener('pointermove', mv); addEventListener('pointerup', up); addEventListener('pointercancel', up); e.preventDefault();
  }
  /** where everything is now (asked before a change, so what stays can slide to its new place) */
  _places() { const m = new Map(), B = this.body, r = B.getBoundingClientRect(); for (const c of B.querySelectorAll('[data-key]')) { const q = c.getBoundingClientRect(); if (q.bottom > r.top - 200 && q.top < r.bottom + 200) m.set(c.dataset.key, q); } return m; }
  _slide(was) {
    if (!was.size) return; const r = this.body.getBoundingClientRect(), now = [];
    for (const c of this.body.querySelectorAll('[data-key]')) { const q = c.getBoundingClientRect(); if (q.bottom > r.top - 200 && q.top < r.bottom + 200) now.push([c, q, was.get(c.dataset.key)]); }
    for (const [c, q, o] of now) {
      if (!o) { c.animate([{ opacity: 0, transform: 'scale(.9)' }, {}], { duration: 220, easing: 'cubic-bezier(.2,0,0,1)' }); continue; }
      const dx = o.left - q.left, dy = o.top - q.top; if (Math.abs(dx) + Math.abs(dy) > 1) c.animate([{ transform: `translate(${dx}px,${dy}px)` }, {}], { duration: 240, easing: 'cubic-bezier(.2,0,0,1)' });
    }
  }

  // ---- what is shown ----
  _title() { const a = this.at; return this.query ? `‘${this.query}’ 검색 결과` : a.k === 'folder' ? a.path.split('/').pop() : { all: '문서', exam: '모의고사', star: '즐겨찾기', recent: '최근 문서', pc: '노트북 파일', trash: '휴지통' }[a.k]; }
  _docs() {
    const a = this.at, D = this.data.docs; let l;
    if (a.k === 'star') l = D.filter((d) => d.star); else if (a.k === 'exam') l = D.filter((d) => d.exam); else if (a.k === 'recent') return [...D].sort((x, y) => y.mt - x.mt).slice(0, 60);
    else if (a.k === 'folder') l = D.filter((d) => d.folder === a.path); else l = D.filter((d) => !d.folder);
    return [...l].sort(this.sort === 'name' ? (x, y) => x.title.localeCompare(y.title, 'ko', { numeric: true }) : (x, y) => y.mt - x.mt);
  }
  _folders() {
    const a = this.at, F = this.data.folders;
    if (a.k === 'star') return F.filter((f) => f.star);
    if (a.k === 'all') return F.filter((f) => !f.path.includes('/')); if (a.k === 'folder') return F.filter((f) => f.path.startsWith(a.path + '/') && !f.path.slice(a.path.length + 1).includes('/'));
    return [];
  }
  render(fresh) {
    this._nav(); const pos = this.body.scrollTop, as = JSON.stringify([this.at, this.mode, this.query]), was = !fresh && this._as === as ? this._places() : new Map(); this._as = as;
    const A = this.at.k, H = this.head, crumbs = el('div.crumbs');
    if (this.at.k === 'folder' && !this.query) { const parts = this.at.path.split('/'); crumbs.append(el('button', { onclick: () => this.go({ k: 'all' }) }, '문서')); parts.slice(0, -1).forEach((p, i) => crumbs.append(el('i', { html: svg('RIGHT', 14) }), el('button', { onclick: () => this.go({ k: 'folder', path: parts.slice(0, i + 1).join('/') }) }, p))); crumbs.append(el('i', { html: svg('RIGHT', 14) })); }
    H.replaceChildren(el('div.ttl', null, crumbs, el('h1', null, this._title())), el('div.grow'));
    if (A === 'trash' && !this.query) H.append(el('button.pill', { disabled: !this.data.trash, onclick: () => dialog({ title: '휴지통을 비울까요?', body: '휴지통의 문서와 필기가 노트북에서 완전히 지워져요. 되돌릴 수 없어요.', ok: '비우기', danger: true, onOk: async () => { await ask('/api/d/purge', {}); this.render(); } }) }, '휴지통 비우기'));
    else {
      H.append(iconBtn('DOWN', '정렬', (e) => menu(e.currentTarget, [{ label: '최근에 고친 순서', on: this.sort === 'mt', run: () => { this.sort = prefs.set('lib.sort', 'mt'); this.render(); } }, { label: '이름 순서', on: this.sort === 'name', run: () => { this.sort = prefs.set('lib.sort', 'name'); this.render(); } }], { align: 'end' })),
        iconBtn(this.mode === 'grid' ? 'LIST' : 'GRID', this.mode === 'grid' ? '목록으로 보기' : '바둑판으로 보기', () => { this.mode = prefs.set('lib.mode', this.mode === 'grid' ? 'list' : 'grid'); this.render(true); }),
        iconBtn('FOLDER_PLUS', '새 폴더', () => this.newFolder()), el('button.pill', { onclick: () => this.pickFiles() }, el('span', { html: svg('IMPORT', 17) }), '가져오기'), el('button.pill.primary', { onclick: () => this.newNote() }, el('span', { html: svg('PLUS', 17) }), '새 노트'));
    }
    if (this.query) return this._results();
    if (A === 'trash') return this._trash(); if (A === 'pc') return this._pc();
    const folders = this._folders(), docs = this._docs();
    const box = el(`div.${this.mode === 'grid' ? 'grid' : 'list'}${fresh || !this._once ? '.in' : ''}`); this._once = true;
    const kids = [];
    if (folders.length) kids.push(el('div.folders', null, folders.map((f) => this._folder(f))));
    box.append(...docs.map((d, i) => (this.mode === 'grid' ? this._card(d, i) : this._row(d, i)))); kids.push(box);
    if (!docs.length && !folders.length) kids.splice(0, 9, this.loaded === undefined ? el('div.empty') : el('div.empty', null, el('div.art', { html: svg(A === 'star' ? 'STAR' : 'NOTE_PLUS', 44) }), el('h3', null, A === 'star' ? '즐겨찾기가 비어 있어요' : '아직 문서가 없어요'), el('p', null, A === 'star' ? '자주 여는 문서의 별을 누르면 여기에 모여요.' : 'PDF나 한글 파일을 끌어다 놓거나 새 노트를 만들어 보세요.')));
    this.body.replaceChildren(...kids); this.body.scrollTop = fresh ? 0 : pos; this._pickBar(); this._slide(was);
  }
  _nav() {
    const it = (icon, label, at, n) => el('button.nv' + (!this.query && this.at.k === at.k && this.at.path === at.path ? '.on' : ''), { onclick: () => this.go(at) }, el('span', { html: svg(icon, 19) }), el('b', null, label), n ? el('small', null, String(n)) : null);
    const D = this.data, tree = D.folders.map((f) => {
      const b = el('button.nv.fd' + (!this.query && this.at.path === f.path ? '.on' : ''), { onclick: () => this.go({ k: 'folder', path: f.path }), style: { paddingLeft: 12 + f.path.split('/').length * 14 - 14 + 'px' }, oncontextmenu: (e) => { e.preventDefault(); this._folderMenu({ x: e.clientX, y: e.clientY }, f); } }, el('span', { html: folderArt({ ...f, glyph: '' }, 21) }), el('b', null, f.path.split('/').pop()), el('small', null, String(D.docs.filter((d) => d.folder === f.path).length || '')));
      this._dropOn(b, f.path); return b;
    });
    const all = it('HOME', '문서', { k: 'all' }, D.docs.length); this._dropOn(all, ''); const star = it('STAR', '즐겨찾기', { k: 'star' }); this._dropOn(star, null);
    this.nav.replaceChildren(all, it('CLOCK', '최근', { k: 'recent' }), star, D.docs.some((d) => d.exam) ? it('EXAM', '모의고사', { k: 'exam' }, D.docs.filter((d) => d.exam).length) : '', el('div.lab', null, '폴더'), ...tree, el('div.lab', null, '더 보기'), it('LAPTOP', '노트북 파일', { k: 'pc' }), it('TRASH', '휴지통', { k: 'trash' }, D.trash));
  }
  _thumb(d) {
    if (!d.here) return el('div.thumb.cloud', { html: svg('CLOUD', 34) + '<small>태블릿에 있음</small>' });
    // (the picture is kept between drawings, and the one before it stays until a newer one is there: nothing blinks)
    const old = this.imgs.get(d.rel); if (old && old.mt === d.mt) return el('div.thumb', null, old.im);
    const im = el('img', { loading: 'lazy', decoding: 'async', alt: '', draggable: false, src: `/api/d/thumb?rel=${q(d.rel)}&v=${d.mt}` }), box = el('div.thumb', null, im);
    if (old?.im.classList.contains('ok')) { old.im.classList.add('under'); box.prepend(old.im); }
    if (this.imgs.size > 600) this.imgs.clear(); this.imgs.set(d.rel, { mt: d.mt, im });
    im.onload = () => { im.classList.add('ok'); setTimeout(() => old?.im.remove(), 260); }; im.onerror = () => { this.imgs.delete(d.rel); im.replaceWith(el('span.noimg', { html: svg('DOC', 34) })); };
    return box;
  }
  _wire(e, d) {
    e.dataset.rel = d.rel; e.dataset.key = 'd:' + d.rel; e.draggable = true;
    e.onclick = (v) => { if (v.target.closest('.st,.mo')) return; if (v.ctrlKey || v.shiftKey || (this.picked.size && v.target.closest('.ckb'))) { this._pick(d.rel, v.shiftKey); return; } if (this.picked.size) { this._pick(d.rel); return; } this.onOpen(d.rel, { from: e, tab: 'front' }); };
    e.onauxclick = (v) => { if (v.button === 1) this.onOpen(d.rel, { tab: 'back' }); };
    e.onkeydown = (v) => { if (v.key === 'Enter') this.onOpen(d.rel); if (v.key === 'Delete') this.remove([d.rel]); if (v.key === 'F2') this.rename(d); };
    e.oncontextmenu = (v) => { v.preventDefault(); this._docMenu({ x: v.clientX, y: v.clientY }, d); };
    e.ondragstart = (v) => { if (!this.picked.has(d.rel)) this._pick(null); const l = this.picked.size ? [...this.picked] : [d.rel]; this._dragStart(v, { rels: l, from: e }, l.length); };
    return e;
  }
  _badges(d) { return [d.hwp ? el('span.bd.hwp', null, 'HWP') : null, d.exam ? el('span.bd.ex' + (d.run ? '.run' : ''), null, d.run ? '시험 중' : d.o + d.x ? `${d.o}/${d.o + d.x}` : `${d.exam}문제`) : null]; }
  _star(d) { const b = el('button.st' + (d.star ? '.on' : ''), { html: svg('STAR', 17), ariaLabel: d.star ? '즐겨찾기 풀기' : '즐겨찾기', onclick: () => { d.star = !d.star; b.classList.toggle('on', d.star); this.meta({ ['S:d:' + d.rel]: d.star ? 1 : null }); } }); return b; }
  _card(d, i) {
    const c = el('div.card' + (this.picked.has(d.rel) ? '.sel' : ''), { tabIndex: 0, role: 'button', ariaLabel: d.title, style: { '--i': Math.min(i, 24) } }, el('div.pic', null, this._thumb(d), el('span.ckb', { html: svg('CHECK', 14) }), this._badges(d), this._star(d)), el('div.nm', { title: d.title }, d.title), el('div.dt', null, when(d.mt)));
    c.append(el('button.mo', { html: svg('MORE', 18), ariaLabel: '더 보기', onclick: (e) => this._docMenu(e.currentTarget, d) })); return this._wire(c, d);
  }
  _row(d, i) {
    return this._wire(el('div.row' + (this.picked.has(d.rel) ? '.sel' : ''), { tabIndex: 0, role: 'button', ariaLabel: d.title, style: { '--i': Math.min(i, 24) } }, el('span.ckb', { html: svg('CHECK', 14) }), this._thumb(d), el('div.nm', null, d.title, this._badges(d)), el('div.wh', null, d.folder && this.at.k !== 'folder' ? d.folder : ''), el('div.sz', null, bytes(d.size)), el('div.dt', null, when(d.mt)), this._star(d), el('button.mo', { html: svg('MORE', 18), ariaLabel: '더 보기', onclick: (e) => this._docMenu(e.currentTarget, d) })), d);
  }
  _folder(f) {
    const n = this.data.docs.filter((d) => d.folder === f.path).length + this.data.folders.filter((x) => x.path.startsWith(f.path + '/')).length;
    const b = el('button.folder', { onclick: () => this.go({ k: 'folder', path: f.path }), oncontextmenu: (e) => { e.preventDefault(); this._folderMenu({ x: e.clientX, y: e.clientY }, f); } }, el('span.fa', { html: folderArt(f, 62) }), el('span.ft', null, el('b', null, f.path.split('/').pop()), el('small', null, `${n}개`)), f.star ? el('span.fs', { html: svg('STAR', 15) }) : null);
    b.dataset.key = 'f:' + f.path; if (f.path !== '노트북') { b.draggable = true; b.ondragstart = (v) => this._dragStart(v, { dir: f, from: b }, 1); }
    this._dropOn(b, f.path); return b;
  }

  // ---- dragging: documents (or a folder) onto a folder, "문서", "즐겨찾기" ----
  _dragStart(v, what, n) {
    this._drag = what; v.dataTransfer.setData('text/x-euler', '1'); v.dataTransfer.effectAllowed = 'move';
    const pic = what.dir ? el('span', { html: folderArt(what.dir, 84) }) : el('div.dstack', null, ...what.rels.slice(0, 3).reverse().map((r) => { const c = [...this.body.querySelectorAll('[data-rel]')].find((x) => x.dataset.rel === r), t = c?.querySelector('.thumb')?.cloneNode(true) || el('div.thumb'); return t; }));
    const g = el('div.dragging', null, pic, n > 1 ? el('b', null, String(n)) : null); document.body.append(g); v.dataTransfer.setDragImage(g, 52, 60); setTimeout(() => g.remove(), 60);
    const set = new Set(what.rels); setTimeout(() => { for (const c of this.body.querySelectorAll('[data-key]')) c.classList.toggle('ghost', what.dir ? c === what.from : set.has(c.dataset.rel)); });
  }
  _dragEnd() { if (!this._drag) return; this._drag = null; clearTimeout(this._ot); this.body.classList.remove('drop'); for (const c of this.el.querySelectorAll('.ghost,.drop')) c.classList.remove('ghost', 'drop'); }
  /** can anything of what is dragged go there? (null = favourites) */
  _fits(path) {
    const g = this._drag; if (!g) return false;
    if (g.dir) { const f = g.dir.path; return path === null || (path !== f && !path.startsWith(f + '/') && path.split('/')[0] !== '노트북' && path !== (f.includes('/') ? f.slice(0, f.lastIndexOf('/')) : '')); }
    return path === null || g.rels.some((r) => (this.doc(r)?.folder || '') !== path);
  }
  _put(path) {
    const g = this._drag; if (!g) return;
    if (path === null) { this.meta(g.dir ? { ['S:f:' + g.dir.path]: 1 } : Object.fromEntries(g.rels.map((r) => ['S:d:' + r, 1]))); this._pick(null); toast('즐겨찾기에 넣었어요.'); }
    else if (g.dir) this.moveFolder(g.dir, path); else this.move(g.rels, path);
    this._dragEnd();                            // (the dragged card can be gone by now, and its dragend with it)
  }
  _dropOn(b, path) {
    const off = () => { b.classList.remove('drop'); clearTimeout(this._ot); };
    b.ondragover = (e) => {
      if (!this._drag || !this._fits(path)) return; e.preventDefault(); e.stopPropagation(); if (b.classList.contains('drop')) return;
      b.classList.add('drop'); clearTimeout(this._ot);
      // held there for a moment, it opens
      if (path) this._ot = setTimeout(() => { if (this._drag && b.classList.contains('drop')) { const k = this.picked; this.picked = new Set(); this.go({ k: 'folder', path }); this.picked = k; } }, 800);
    };
    b.ondragleave = (e) => { if (!b.contains(e.relatedTarget)) off(); };
    b.ondrop = (e) => { const ok = this._drag && this._fits(path); off(); if (ok) { e.preventDefault(); e.stopPropagation(); this._put(path); } };
  }

  // ---- choosing several ----
  _pick(rel, range) {
    if (rel === null) this.picked.clear(); else if (range && this._last) { const l = this._docs().map((d) => d.rel), a = l.indexOf(this._last), b = l.indexOf(rel); if (a >= 0 && b >= 0) for (let i = Math.min(a, b); i <= Math.max(a, b); i++) this.picked.add(l[i]); } else this.picked.has(rel) ? this.picked.delete(rel) : this.picked.add(rel);
    this._last = rel; this._marks();
  }
  _marks() { for (const c of this.body.querySelectorAll('[data-rel]')) c.classList.toggle('sel', this.picked.has(c.dataset.rel)); this._pickBar(); }
  _pickBar() {
    this.body.classList.toggle('picking', !!this.picked.size); if (this.pbar && this.picked.size) { this.pbar.firstChild.textContent = `${this.picked.size}개 선택`; return; }
    this.pbar?.remove(); this.pbar = null; if (!this.picked.size) return; const l = () => [...this.picked];
    this.pbar = el('div.pickbar.pop', null, el('b', null, `${this.picked.size}개 선택`), el('button.pill', { onclick: (e) => this._moveMenu(e.currentTarget, l()) }, '옮기기'), el('button.pill', { onclick: () => { this.meta(Object.fromEntries(l().map((r) => ['S:d:' + r, 1]))); this._pick(null); } }, '즐겨찾기'), el('button.pill.danger', { onclick: () => this.remove(l()) }, '삭제'), iconBtn('CLOSE', '선택 취소', () => this._pick(null))); this.el.append(this.pbar);
  }
  selectAll() { for (const d of this._docs()) this.picked.add(d.rel); this.render(); }

  // ---- actions ----
  meta(set) { return ask('/api/d/meta', { set }); }
  async move(rels, path) {
    const l = rels.filter((r) => (this.doc(r)?.folder || '') !== path), was = Object.fromEntries(l.map((r) => ['M:' + r, this.doc(r)?.folder || ''])); if (!l.length) { this._pick(null); return; }
    if (await this.meta(Object.fromEntries(l.map((r) => ['M:' + r, path])))) { this._pick(null); toast((l.length > 1 ? `${l.length}개를 ` : '') + (path ? `‘${path.split('/').pop()}’ 폴더로 옮겼어요.` : '폴더 밖으로 옮겼어요.'), { act: { label: '되돌리기', run: () => this.meta(was) } }); }
  }
  /** what changes when a folder (with the ones in it) gets another path; to = null: it goes, its documents come out one step */
  _remake(f, to) {
    const s = {}, up = f.path.includes('/') ? f.path.slice(0, f.path.lastIndexOf('/')) : '';
    for (const x of this.data.folders.filter((x) => x.path === f.path || x.path.startsWith(f.path + '/'))) { const n = to === null ? null : to + x.path.slice(f.path.length); s['F:' + x.path] = null; if (n) { s['F:' + n] = 1; if (x.color) s['C:' + n] = x.color; if (x.glyph) s['G:' + n] = x.glyph; if (x.star) s['S:f:' + n] = 1; } for (const k of ['C:', 'G:', 'S:f:']) s[k + x.path] = null; for (const d of this.data.docs) if (d.folder === x.path) s['M:' + d.rel] = n || up; }
    return s;
  }
  async moveFolder(f, into) {
    const name = f.path.split('/').pop(), to = into ? into + '/' + name : name; if (to === f.path) return;
    if (this.data.folders.some((x) => x.path === to)) { toast('그곳에는 같은 이름의 폴더가 있어요.', { bad: true }); return; }
    if (await this.meta(this._remake(f, to))) toast(into ? `‘${name}’ 폴더를 ‘${into.split('/').pop()}’ 안으로 옮겼어요.` : `‘${name}’ 폴더를 밖으로 꺼냈어요.`, { act: { label: '되돌리기', run: () => { const g = this.data.folders.find((x) => x.path === to); if (g) this.meta(this._remake(g, f.path)); } } });
  }
  _moveMenu(at, rels) { menu(at, [{ head: '어디로 옮길까요?' }, { icon: 'HOME', label: '문서 (폴더 밖)', run: () => this.move(rels, '') }, ...this.data.folders.map((f) => ({ icon: 'FOLDER', label: ' '.repeat((f.path.split('/').length - 1) * 2) + f.path.split('/').pop(), run: () => this.move(rels, f.path) })), '-', { icon: 'FOLDER_PLUS', label: '새 폴더에 넣기', run: () => this.newFolder(rels) }]); }
  _docMenu(at, d) {
    menu(at, [{ icon: 'DOC', label: '새 탭으로 열기', run: () => this.onOpen(d.rel, { tab: 'back' }) }, { icon: 'TABLET', label: '태블릿에서 열기', run: () => this.openTablet(d.rel) }, '-', { icon: 'STAR', label: d.star ? '즐겨찾기 풀기' : '즐겨찾기', run: () => this.meta({ ['S:d:' + d.rel]: d.star ? null : 1 }) }, { icon: 'FOLDER_MOVE', label: '폴더로 옮기기', run: () => this._moveMenu(at, [d.rel]) },
      !d.own && { icon: 'EDIT', label: '이름 바꾸기', key: 'F2', run: () => this.rename(d) }, '-', d.here && { icon: 'EXPORT', label: 'PDF로 내보내기', run: () => exportPdf(d.rel) }, d.hwp && d.here && { icon: 'DOC', label: 'PDF 노트로 복사', run: async () => { const j = await ask('/api/d/to-pdf', { rel: d.rel }); if (j) toast('PDF 노트로 만들었어요.', { act: { label: '열기', run: () => this.onOpen(j.rel) } }); } }, !d.hwp && !d.exam && { icon: 'EXAM', label: '모의고사로 만들기', run: () => makeExam({ rel: d.rel, title: d.title, docs: this.data.docs, openDoc: this.onOpen }) }, d.here && { icon: 'FOLDER', label: '파일 위치 열기', run: () => ask('/api/d/show', { rel: d.rel }) }, '-', { icon: 'TRASH', label: d.own ? '목록에서 빼기' : '휴지통으로', danger: true, key: 'Del', run: () => this.remove([d.rel]) }]);
  }
  _folderMenu(at, f) {
    if (f.path === '노트북') return;
    const name = f.path.split('/').pop(), remake = (to) => this._remake(f, to);
    const sw = el('div.swatches', null, COLORS.map((c) => el('button' + (c === (f.color || folderColor(f.path)) ? '.on' : ''), { style: { background: c }, ariaLabel: c, onclick: () => { this.meta({ ['C:' + f.path]: c }); closeAll(); } }))), gl = el('div.glyphs', null, el('button' + (!f.glyph ? '.on' : ''), { onclick: () => { this.meta({ ['G:' + f.path]: null }); closeAll(); }, ariaLabel: '그림 없음' }, '–'), Object.keys(GLYPHS).filter((g) => g !== 'laptop').map((g) => el('button' + (g === f.glyph ? '.on' : ''), { html: svg(GLYPHS[g], 18), ariaLabel: g, onclick: () => { this.meta({ ['G:' + f.path]: g }); closeAll(); } })));
    const closeAll = menu(at, [{ node: sw }, { node: gl }, '-', { icon: 'STAR', label: f.star ? '즐겨찾기 풀기' : '즐겨찾기', run: () => this.meta({ ['S:f:' + f.path]: f.star ? null : 1 }) }, { icon: 'EDIT', label: '이름 바꾸기', run: () => askName('폴더 이름', name, (v) => { v = v.replace(/\//g, ' ').trim(); const to = (f.path.includes('/') ? f.path.slice(0, f.path.lastIndexOf('/') + 1) : '') + v; if (to === f.path) return true; if (this.data.folders.some((x) => x.path === to)) { toast('같은 이름의 폴더가 있어요.', { bad: true }); return false; } this.meta(remake(to)); if (this.at.path?.startsWith(f.path)) this.at = { k: 'folder', path: to + this.at.path.slice(f.path.length) }; return true; }) }, { icon: 'FOLDER_PLUS', label: '안에 새 폴더', run: () => this.newFolder(null, f.path) }, '-', { icon: 'TRASH', label: '폴더 없애기', danger: true, run: () => dialog({ title: `‘${name}’ 폴더를 없앨까요?`, body: '안에 있는 문서는 지워지지 않고 한 단계 밖으로 나와요.', ok: '없애기', danger: true, onOk: () => { this.meta(remake(null)); } }) }], { width: 262 });
  }
  newFolder(rels, parent) {
    parent ??= this.at.k === 'folder' && this.at.path !== '노트북' && !rels ? this.at.path : '';
    askName('새 폴더', '', (v) => { const p = (parent ? parent + '/' : '') + v.replace(/\//g, ' ').trim(); if (this.data.folders.some((f) => f.path === p)) { toast('같은 이름의 폴더가 있어요.', { bad: true }); return false; } const s = { ['F:' + p]: 1, ['C:' + p]: COLORS[this.data.folders.length % 6] }; for (const r of rels || []) s['M:' + r] = p; this.meta(s); return true; }, '만들기');
  }
  rename(d) { if (d.own) return; askName('이름 바꾸기', d.title, async (v) => { if (v === d.title) return true; return !!(await ask('/api/d/rename', { rel: d.rel, name: v })); }); }
  remove(rels) {
    const ds = rels.map((r) => this.doc(r)).filter(Boolean); if (!ds.length) return; const own = ds.every((d) => d.own);
    dialog({ title: ds.length > 1 ? `문서 ${ds.length}개를 ${own ? '목록에서 뺄까요' : '휴지통으로 옮길까요'}?` : own ? '목록에서 뺄까요?' : '휴지통으로 옮길까요?', body: own ? '노트북에 있는 원본 파일은 그대로 남고, 오일러 노트 목록에서만 빠져요.' : `${ds.length > 1 ? '' : `‘${ds[0].title}’ · `}태블릿에서도 함께 휴지통으로 가요. 필기와 함께 되살릴 수 있어요.`, ok: own ? '빼기' : '휴지통으로', danger: true, onOk: () => { this._remove(ds.map((d) => d.rel), own); return true; } });
  }
  async _remove(rels, own) {
    const set = new Set(rels), at = Date.now(), keep = {}; for (const r of rels) { const d = this.doc(r); if (d?.folder) keep['M:' + r] = d.folder; if (d?.star) keep['S:d:' + r] = 1; }
    const out = [...this.body.querySelectorAll('[data-rel]')].filter((c) => set.has(c.dataset.rel)), end = out.map((c, i) => c.animate([{}, { opacity: 0, transform: 'scale(.72)' }], { duration: 170, delay: Math.min(i * 18, 160), easing: 'cubic-bezier(.4,0,1,1)', fill: 'forwards' }));
    this.picked.clear(); this._pickBar(); await Promise.all(end.map((a) => a.finished.catch(() => 0)));
    const r = await ask('/api/d/delete', { rels }); if (!r) { for (const a of end) a.cancel(); return; }
    const n = rels.length > 1 ? `${rels.length}개를 ` : ''; if (own) { toast(n + '목록에서 뺐어요.'); return; }
    toast(n + '휴지통으로 옮겼어요.', { act: { label: '되돌리기', run: async () => {
      const j = await api('/api/d/trash').catch(() => null), got = new Set(); let bad = 0, back = {};
      for (const r of rels) { const t = (j?.items || []).find((t) => t.rel === r && t.at > at - 3000 && !got.has(t.id)); if (!t) { bad++; continue; } got.add(t.id); const o = await ask('/api/d/restore', { id: t.id }); if (!o) { bad++; continue; } for (const k of ['M:', 'S:d:']) if (keep[k + r]) back[k + o.rel] = keep[k + r]; }
      if (Object.keys(back).length) await this.meta(back); toast(bad ? `${bad}개는 되살리지 못했어요.` : '되살렸어요.', { bad: !!bad });
    } } });
  }
  async openTablet(rel) { const j = await ask('/api/d/open-tablet', { rel }); if (j) toast({ sent: '태블릿에서 열었어요.', woke: '태블릿을 깨워서 여는 중이에요.', kept: '태블릿에서 오일러 노트를 열면 이 문서가 바로 떠요.' }[j.state]); }
  pickFiles() { const f = el('input', { type: 'file', multiple: true, accept: '.pdf,.hwp,.hwpx,.png,.jpg,.jpeg,.webp' }); f.onchange = () => this.importFiles(f.files); f.click(); }
  async importFiles(files) {
    const ok = [...files].filter((f) => /\.(pdf|hwpx?|png|jpe?g|webp)$/i.test(f.name)); if (!ok.length) { toast('PDF, 한글(HWP·HWPX), 그림 파일만 넣을 수 있어요.', { bad: true }); return; }
    const folder = this.at.k === 'folder' && this.at.path !== '노트북' ? '&folder=' + q(this.at.path) : ''; const done = []; const off = toast(ok.length > 1 ? `${ok.length}개를 가져오는 중…` : `‘${ok[0].name}’ 가져오는 중…`, { ms: 120000 });
    for (const f of ok) { const j = await ask(`/api/d/import?name=${q(f.name)}${folder}`, f); if (j) done.push(j.rel); } off();
    if (done.length === 1) this.onOpen(done[0]); else if (done.length) toast(`${done.length}개를 가져왔어요.`);
  }
  newNote() {
    let kind = prefs.get('new.kind', 'lined'); const mm = prefs.get('new.mm', {}), pitch = () => mm[kind] || (kind === 'grid' || kind === 'dot' ? 5 : 8);
    const pv = el('div.paper'), name = el('input.field', { placeholder: '이름 (비워 두면 날짜로)', spellcheck: false, ariaLabel: '이름' }), range = el('input', { type: 'range', step: 0.5, ariaLabel: '간격' }), val = el('b'), kinds = el('div.seg'), line = el('label.line', null, el('span', null, '간격'), range, val);
    const draw = () => { const sq = kind === 'grid' || kind === 'dot'; range.min = sq ? 2.5 : 5; range.max = sq ? 10 : 12; range.value = pitch(); val.textContent = pitch() + 'mm'; line.style.visibility = kind === 'blank' ? 'hidden' : ''; pv.innerHTML = paperSvg(kind, pitch() * MM); for (const b of kinds.children) b.classList.toggle('on', b.dataset.k === kind); };
    kinds.append(...KINDS.map(([k, t]) => { const b = el('button', { onclick: () => { kind = k; draw(); } }, t); b.dataset.k = k; return b; })); range.oninput = () => { mm[kind] = +range.value; draw(); }; draw();
    dialog({ title: '새 노트', width: 460, body: el('div.newnote', null, pv, kinds, line, name), ok: '만들기', onOk: async () => { prefs.set('new.kind', kind); prefs.set('new.mm', mm); const j = await ask('/api/d/new', { tpl: kind === 'blank' ? 'blank' : `${kind}:${(pitch() * MM).toFixed(2)}`, name: name.value.trim() || null, folder: this.at.k === 'folder' && this.at.path !== '노트북' ? this.at.path : null }); if (!j) return false; this.onOpen(j.rel); return true; } });
  }

  // ---- search, laptop files, trash ----
  _search() { clearTimeout(this._qt); const v = this.search.value.trim(); this._qt = setTimeout(() => { if (v === this.query) return; this.query = v; this.render(true); }, 180); }
  async _results() {
    const v = this.query, low = v.toLowerCase().split(/\s+/).filter(Boolean), flat = (s) => s.normalize('NFKC').toLowerCase().replace(/\s+/g, ''), hit = this.data.docs.filter((d) => { const t = flat(d.title); return low.every((w) => t.includes(flat(w))); });
    const box = el('div.results'); const sec = (t, kids) => kids.length && box.append(el('h4', null, t), ...kids); const list = (ds) => [el('div.list', null, ds.map((d, i) => this._row(d, i)))];
    sec('제목', hit.length ? list(hit) : []); const wait = el('div.wait', null, el('i.spin'), '내용에서 찾는 중…'); box.append(wait); this.body.replaceChildren(box);
    this._sctl?.abort(); const ctl = (this._sctl = new AbortController()), j = await api('/api/d/search?q=' + q(v), undefined, { signal: ctl.signal }).catch(() => null); if (this.query !== v || ctl.signal.aborted) return; wait.remove(); if (!j) return;
    const mark = (t) => { const i = t.toLowerCase().indexOf(low[0]); return i < 0 ? [t] : [t.slice(0, i), el('mark', null, t.slice(i, i + low[0].length)), t.slice(i + low[0].length)]; };
    sec('내용', j.text.map((r) => el('button.tx', { onclick: () => this.onOpen(r.rel, { page: r.page, find: v }) }, el('b', null, r.title, el('small', null, `${r.page + 1}쪽`)), el('p', null, '…', ...mark(r.text), '…')))); sec('노트북의 다른 파일', j.files.map((f) => this._file(f)));
    if (box.childElementCount === 0) box.append(el('div.empty', null, el('div.art', { html: svg('SEARCH', 44) }), el('h3', null, '찾지 못했어요'), el('p', null, '낱말을 줄이거나 다르게 적어 보세요.')));
  }
  _file(f) { const hwp = /\.hwpx?$/i.test(f.name); return el('button.file', { onclick: async () => { const j = await ask('/api/d/add', { id: f.id }); if (j) this.onOpen(j.rel); } }, el('span.ty' + (hwp ? '.hwp' : ''), null, hwp ? 'HWP' : 'PDF'), el('b', null, f.name), el('small', null, f.folder), el('small.r', null, [f.size ? bytes(f.size) : '', f.mtime ? when(f.mtime * 1000) : ''].filter(Boolean).join(' · '))); }
  async _pc() {
    this.body.replaceChildren(el('div.wait', null, el('i.spin'), '파일을 찾는 중…')); const j = await api('/api/d/recent').catch(() => null); if (this.at.k !== 'pc' || this.query) return;
    this.body.replaceChildren(el('p.hint', null, '바탕화면과 다운로드에 최근 들어온 PDF·한글 파일이에요. 누르면 원본을 그대로 두고 그 위에 필기해요. 더 예전 파일은 왼쪽 위 검색으로 찾을 수 있어요.'), el('div.results', null, (j?.files || []).map((f) => this._file(f))));
  }
  async _trash() {
    const j = await api('/api/d/trash').catch(() => null); if (this.at.k !== 'trash' || this.query) return; const it = j?.items || [];
    this.body.replaceChildren(it.length ? el('div.results', null, it.map((t) => el('div.file', null, el('span.ty', null, 'PDF'), el('b', null, t.title), el('small', null, when(t.at) + '에 지움'), el('button.pill', { onclick: async () => { const r = await ask('/api/d/restore', { id: t.id }); if (r) { toast('되살렸어요.', { act: { label: '열기', run: () => this.onOpen(r.rel) } }); this._trash(); } } }, '되살리기'), iconBtn('TRASH', '완전히 지우기', () => dialog({ title: '완전히 지울까요?', body: `‘${t.title}’ 문서와 필기가 노트북에서 완전히 지워져요. 되돌릴 수 없어요.`, ok: '지우기', danger: true, onOk: async () => { await ask('/api/d/purge', { id: t.id }); this._trash(); } }))))) : el('div.empty', null, el('div.art', { html: svg('TRASH', 44) }), el('h3', null, '휴지통이 비어 있어요'), el('p', null, '지운 문서는 여기에 모여요.')));
  }
}
export async function exportPdf(rel) {
  const off = toast('필기를 넣은 PDF를 만드는 중…', { ms: 60000 }), j = await ask('/api/d/export', { rel }); off();
  if (j) toast(`다운로드에 저장했어요: ${j.name}`, { act: { label: '폴더 열기', run: () => ask('/api/d/show', { path: j.path }) }, ms: 7000 });
}
