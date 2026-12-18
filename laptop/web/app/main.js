// The window: tabs of open documents above, the library or a document below.
import { el, api, ask, iconBtn, menu, dialog, toast, prefs, bytes } from './util.js';
import { svg } from './icons.js';
import { net } from './net.js';
import { Library } from './library.js';
import { Editor } from './editor.js';
import { connectBox } from './connect.js';

const root = document.documentElement;
const title = (rel) => rel.split('/').pop().replace(/\.(pdf|hwpx?)$/i, '');
let tabs = prefs.get('tabs', []), cur = null;                                   // open documents; cur = null: the library

const lib = new Library({ onOpen: open, onSettings: settings });
const ed = new Editor({ docs: () => lib.data.docs, settings, openDoc: open, onTablet: (rel) => lib.openTablet(rel), onTitle: (d) => { document.title = d ? `${d.title} - 오일러 노트` : '오일러 노트'; } });
const strip = el('div.strip', { role: 'tablist' }), home = el('button.home', { html: svg('HOME', 19) + '<b>서재</b>', onclick: () => show(null) });
const link = el('button.link', { onclick: () => lib._tabletCard() });
document.body.append(el('div.top', null, home, strip, el('div.drag'), link), el('div.stagebox', null, lib.el, ed.el));
ed.el.hidden = true;

function drawTabs() {
  home.classList.toggle('on', cur === null);
  strip.replaceChildren(...tabs.map((rel, i) => {
    const b = el('div.tab' + (rel === cur ? '.on' : ''), { role: 'tab', tabIndex: 0, title: title(rel), draggable: true, onclick: () => show(rel), onkeydown: (e) => { if (e.key === 'Enter') show(rel); }, onauxclick: (e) => { if (e.button === 1) shut(rel); } }, el('span', null, title(rel)), el('button', { html: svg('CLOSE', 14), ariaLabel: '탭 닫기', onclick: (e) => { e.stopPropagation(); shut(rel); } }));
    b.oncontextmenu = (e) => { e.preventDefault(); menu({ x: e.clientX, y: e.clientY }, [{ icon: 'SPLIT', label: '지금 문서 옆에 나란히', disabled: !cur || rel === cur, run: () => { if (ed.views.length > 1) ed._unsplit(); ed.split(rel); } }, '-', { icon: 'CLOSE', label: '닫기', key: 'Ctrl W', run: () => shut(rel) }, { label: '다른 탭 모두 닫기', disabled: tabs.length < 2, run: () => { tabs = [rel]; show(rel); } }]); };
    b.ondragstart = (e) => { e.dataTransfer.setData('text/x-tab', String(i)); e.dataTransfer.effectAllowed = 'move'; }; b.ondragover = (e) => { if (e.dataTransfer.types.includes('text/x-tab')) e.preventDefault(); };
    b.ondrop = (e) => { const f = +e.dataTransfer.getData('text/x-tab'); if (Number.isNaN(f)) return; e.preventDefault(); const [r] = tabs.splice(f, 1); tabs.splice(i, 0, r); save(); drawTabs(); };
    return b;
  }));
  strip.querySelector('.on')?.scrollIntoView({ block: 'nearest', inline: 'nearest' });
}
function save() { prefs.set('tabs', tabs); prefs.set('tab', cur); }
function open(rel, opt = {}) {
  const had = tabs.includes(rel);
  if (!had) { const i = tabs.indexOf(cur); tabs.splice(i < 0 ? tabs.length : i + 1, 0, rel); if (tabs.length > 12) tabs.splice(tabs.findIndex((t) => t !== rel && t !== cur), 1); }
  if (opt.tab === 'back') { save(); drawTabs(); return; }
  show(rel, opt);
}
let turn = 0;
async function show(rel, opt = {}) {
  const n = ++turn, was = cur; cur = rel; save(); drawTabs();
  if (rel === null) { ed.shut(); net.viewing(null, 0); ed.el.hidden = true; lib.el.hidden = false; document.title = '오일러 노트'; if (was !== null) { lib.el.animate([{ opacity: 0, transform: 'scale(.985)' }, { opacity: 1, transform: 'none' }], { duration: 180, easing: 'cubic-bezier(.2,.8,.3,1)' }); lib.load(); } return; }
  if (lib.el.hidden === false) { lib.el.hidden = true; ed.el.hidden = false; ed.el.animate([{ opacity: 0, transform: 'translateY(10px) scale(.99)' }, { opacity: 1, transform: 'none' }], { duration: 220, easing: 'cubic-bezier(.2,.8,.3,1)' }); }
  if (ed.view.doc?.rel === rel && !opt.find) { if (opt.page != null) ed.view.goto(opt.page); return; }
  try { const d = lib.doc(rel), off = d && !d.here ? toast('태블릿에서 문서를 받아 오는 중…', { ms: 120000 }) : null; try { await ed.open(rel, opt); } finally { off?.(); } } catch (e) {
    if (n !== turn) return; toast(e.message || '열지 못했어요.', { bad: true }); tabs = tabs.filter((t) => t !== rel); show(was && was !== rel && tabs.includes(was) ? was : null);
  }
}
function shut(rel) { const i = tabs.indexOf(rel); if (i < 0) return; tabs.splice(i, 1); if (rel === cur) show(tabs[i] ?? tabs[i - 1] ?? null); else { save(); drawTabs(); } }
ed.onGone = (rel) => { if (tabs.includes(rel)) { toast(`‘${title(rel)}’ 문서가 지워져서 닫았어요.`); shut(rel); } };
ed.onRenamed = (rel, to) => { tabs = tabs.map((t) => (t === rel ? to : t)); if (cur === rel) cur = to; save(); drawTabs(); ed.onTitle(ed.view.doc); };
net.on('gone', (m) => { if (m.rel !== cur && tabs.includes(m.rel)) shut(m.rel); });
net.on('renamed', (m) => { tabs = tabs.map((t) => (t === m.rel ? m.to : t)); if (cur === m.rel) cur = m.to; save(); drawTabs(); });
net.on('goto', (m) => open(m.rel, { page: m.page }));
net.on('toast', (m) => toast(m.msg, m.path ? { ms: 7000, act: { label: '폴더 열기', run: () => ask('/api/d/show', { path: m.path }) } } : {}));
net.on('error', (m) => toast(m.msg || '저장하지 못한 것이 있어요.', { bad: true }));

function state() {
  const on = net.up && net.tablet.on; link.className = 'link' + (on ? ' on' : net.up ? '' : ' off'); link.replaceChildren(el('i.dot'), net.up ? (on ? '태블릿 연결됨' : '태블릿 기다리는 중') : '다시 연결하는 중');
  link.dataset.tip = on ? '쓰는 즉시 태블릿과 맞춰져요' : '태블릿에서 오일러 노트를 열면 이어져요';
}
let wasOn = null;
net.on('tablet', (m) => { if (wasOn === false && m.on) toast('태블릿과 연결됐어요.', { ms: 1600 }); wasOn = m.on; state(); }); net.on('up', state); state();

// ---- settings ----
function theme(t) { prefs.set('theme', t); root.dataset.theme = t === 'auto' ? (matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light') : t; shell(); }
matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => { if (prefs.get('theme', 'auto') === 'auto') theme('auto'); });
function shell() { window.chrome?.webview?.postMessage({ theme: root.dataset.theme }); }
async function settings() {
  const [s, u] = await Promise.all([api('/api/d/settings'), api('/api/d/usage')].map((p) => p.catch(() => ({})))); const set = (o) => ask('/api/d/settings', o).then(() => window.chrome?.webview?.postMessage({ keep: o.keep }));
  const conn = connectBox();
  const tog = (label, sub, on, f) => el('label.set', null, el('span', null, el('b', null, label), el('small', null, sub)), el('span.sw', null, el('input', { type: 'checkbox', checked: on, onchange: (e) => f(e.target.checked) }), el('i')));
  const seg = el('div.seg', null, [['auto', '자동'], ['light', '밝게'], ['dark', '어둡게']].map(([k, t]) => el('button' + (prefs.get('theme', 'auto') === k ? '.on' : ''), { onclick: (e) => { theme(k); for (const b of seg.children) b.classList.toggle('on', b === e.target); } }, t)));
  const cache = el('small', null, `필기와 문서 ${bytes(u.notes || 0)} · 임시 파일 ${bytes(u.cache || 0)}`);
  dialog({ title: '설정', width: 520, cls: 'settings', cancel: null, ok: '닫기', body: el('div.sets', null, el('div.set', null, el('span', null, el('b', null, '화면 색'), el('small', null, '자동이면 Windows 설정을 따라가요')), seg),
    el('div.set.stack', null, el('b', null, '필기'), el('div.togs', null, ...[['shapes', '긋고 멈추면 도형으로', () => ed.tools.shapes, (v) => ed.setPen('shapes', v)], ['scribble', '지그재그로 지우기', () => ed.tools.scribble, (v) => ed.setPen('scribble', v)], ['finger', '손가락으로도 쓰기', () => ed.tools.finger, (v) => ed.setPen('finger', v)], ['night', '어두운 화면에서 종이도 어둡게', () => prefs.get('night', false), (v) => { prefs.set('night', v); root.classList.toggle('night', v); }]].map(([, t, g, f]) => el('label.sw', null, t, el('input', { type: 'checkbox', checked: g(), onchange: (e) => f(e.target.checked) }), el('i'))))),
    tog('창을 닫아도 동기화 계속하기', '끄면 창을 닫을 때 모두 꺼져서 노트북에 아무것도 남지 않아요', s.keep, (v) => set({ keep: v })), tog('새 파일을 태블릿으로 자동 보내기', '다운로드와 바탕화면에 새로 생긴 PDF를 태블릿에 넣어요', s.push_downloads, (v) => set({ push_downloads: v })),
    tog('필기를 원본 PDF에도 입히기', '태블릿이나 여기서 쓴 필기를 몇 초 뒤 원래 PDF 파일에 그려 넣어요. 다른 프로그램으로 열어도 보여요. 끄면 원래대로 돌려놓아요', s.ink_file !== false, (v) => set({ ink_file: v })),
    tog('같은 Wi-Fi로 태블릿 연결', '집처럼 믿을 수 있는 Wi-Fi에서만 켜세요. 같은 Wi-Fi에 있는 기기는 연결 키가 있어야 들어올 수 있어요', !!s.lan, (v) => set({ lan: v }).then(() => conn.refresh())),
    el('div.set.stack', null, el('b', null, '태블릿 연결'), conn),
    el('div.set', null, el('span', null, el('b', null, '저장 공간'), cache), el('button.pill', { onclick: () => ask('/api/d/show', { path: s.notes_dir, open: true }) }, '노트 폴더 열기'))) });
}

// two fingers on the touchpad (they come as Ctrl and the wheel) zoom the note and the library, never the window itself
addEventListener('wheel', (e) => { if (e.ctrlKey) e.preventDefault(); }, { passive: false });

// ---- keys, dropping files, pasting ----
function toggleFull() { if (window.chrome?.webview) { root.classList.toggle('full'); window.chrome.webview.postMessage({ full: root.classList.contains('full') }); } else if (document.fullscreenElement) document.exitFullscreen(); else root.requestFullscreen(); }
addEventListener('keydown', (e) => {
  const typing = /^(INPUT|TEXTAREA|SELECT)$/.test(e.target.tagName) && e.target.type !== 'range' && e.target.type !== 'checkbox', k = e.key.toLowerCase(), c = e.ctrlKey || e.metaKey;
  if (document.querySelector('.veil:not(.out)')) return; let done = true;
  if (k === 'f11') toggleFull(); else if (k === 'escape' && root.classList.contains('full') && !typing && !ed.view.sel) toggleFull();
  else if (c && k === 'w') { if (cur) shut(cur); } else if (c && k === 'tab') { const l = [null, ...tabs], i = l.indexOf(cur); show(l[(i + (e.shiftKey ? -1 : 1) + l.length) % l.length]); } else if (c && k === 'n') lib.newNote(); else if (c && k === 'o') lib.pickFiles();
  else if (c && (k === 'r' || k === 'p')) done = true; else if (k === 'f5') done = true;
  else if (typing) done = false; else if (cur !== null) done = ed.key(e); else if (c && k === 'f') lib.search.focus(); else if (c && k === 'a') lib.selectAll(); else if (k === 'delete' && lib.picked.size) lib.remove([...lib.picked]); else if (k === 'escape') lib._pick(null); else done = false;
  if (done) e.preventDefault();
});
addEventListener('keyup', (e) => ed.keyup(e));
addEventListener('paste', (e) => { if (cur === null || /^(INPUT|TEXTAREA)$/.test(e.target.tagName)) return; e.preventDefault(); const it = [...e.clipboardData.items], im = it.find((i) => i.type.startsWith('image/')); ed.paste(im?.getAsFile(), im ? '' : e.clipboardData.getData('text/plain')); });
const drop = el('div.dropzone', null, el('div', null, el('span', { html: svg('IMPORT', 40) }), el('b', null, '여기에 놓으세요'), el('small', null, 'PDF, 한글 파일, 그림'))); document.body.append(drop); let deep = 0;
const isFile = (e) => { const t = e.dataTransfer?.types; return !!t && t.includes('Files') && !t.includes('text/x-euler'); };      // (a card dragged by its picture has Files too)
addEventListener('dragenter', (e) => { if (isFile(e)) { deep++; drop.classList.add('on'); } }); addEventListener('dragleave', (e) => { if (isFile(e) && --deep <= 0) { deep = 0; drop.classList.remove('on'); } });
addEventListener('dragover', (e) => { if (isFile(e)) e.preventDefault(); });
addEventListener('drop', (e) => { if (!isFile(e)) return; e.preventDefault(); deep = 0; drop.classList.remove('on'); const f = [...e.dataTransfer.files]; if (cur !== null && f.length === 1 && f[0].type.startsWith('image/')) ed.putPicture(f[0], ed.view.at(e.clientX, e.clientY)); else lib.importFiles(f); });
addEventListener('beforeunload', () => ed.remember()); addEventListener('blur', () => { for (const v of ed.views) v.panKey = false; });
window.euler = { open, lib, ed, net, show };                                       // the shell hands files over: euler.file(path)
window.euler.bye = () => { ed.remember(); return net.waiting.size; };                      // (asked as the window closes: how much is not stored yet)
let toTablet = false;                                                                // (EulerNote.exe --tablet <file>: Explorer's "태블릿에서 열기")
window.euler.file = async (path) => { if (path === '--tablet') { toTablet = true; return; } const t = toTablet; toTablet = false; const j = await ask('/api/d/add', { path }); if (j) { open(j.rel); if (t) lib.openTablet(j.rel); } };

net.start(); drawTabs(); shell();
lib.onFirst = (D) => {                                                               // (documents that were deleted while the app was closed: their tabs go)
  const left = tabs.filter((t) => t === cur || D.some((d) => d.rel === t)); if (D.length && left.length < tabs.length) { tabs = left; save(); drawTabs(); }
};
lib.load();
{ const at = new URLSearchParams(location.search).get('open'), last = prefs.get('tab', null); if (at) open(at); else if (last && tabs.includes(last)) show(last); }
