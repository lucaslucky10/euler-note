// Small things every part uses: talking to the host, building elements, menus, dialogs, messages.
import { svg } from './icons.js';

export const $ = (s, root = document) => root.querySelector(s);

/** el('button.pill.on', { onclick, title }, ...children) */
export function el(spec, props, ...kids) {
  const [tag, ...cls] = spec.split('.');
  const e = document.createElement(tag || 'div');
  if (cls.length) e.className = cls.join(' ');
  if (tag === 'button') e.type = 'button';
  for (const k in props || {}) {
    const v = props[k];
    if (v == null || v === false) continue;
    if (k === 'html') e.innerHTML = v;
    else if (k === 'style' && typeof v === 'object') for (const s in v) s.startsWith('--') ? e.style.setProperty(s, v[s]) : (e.style[s] = v[s]);
    else if (k in e && k !== 'list') e[k] = v;
    else e.setAttribute(k, v === true ? '' : v);
  }
  for (const c of kids.flat()) if (c != null && c !== false) e.append(c);
  return e;
}

/** A button with an icon. tip is also its accessible name. */
export function iconBtn(icon, tip, onclick, cls = '') {
  const b = el('button.icon' + (cls ? '.' + cls : ''), { html: svg(icon), onclick, ariaLabel: tip });
  b.dataset.tip = tip;
  return b;
}

export async function api(path, body, opt = {}) {
  const isBlob = body instanceof Blob || body instanceof ArrayBuffer;
  const r = await fetch(path, {
    method: opt.method || (body === undefined ? 'GET' : 'POST'), credentials: 'same-origin', signal: opt.signal,
    body: body === undefined ? undefined : isBlob ? body : JSON.stringify(body),
    headers: body === undefined || isBlob ? undefined : { 'Content-Type': 'application/json' },
  });
  if (!r.ok) throw new Error(r.status === 404 ? '찾을 수 없어요.' : `요청을 처리하지 못했어요 (${r.status}).`);
  return opt.raw ? r : r.json();
}
/** api() that answers null and says why when it did not work */
export async function ask(path, body, opt) {
  try {
    const j = await api(path, body, opt);
    if (j.ok === false) { toast(j.msg || '하지 못했어요.', { bad: true }); return null; }
    return j;
  } catch (e) {
    if (e.name !== 'AbortError') toast(e instanceof TypeError ? '오일러 노트와 연결이 끊겼어요. 잠시 뒤 다시 해 주세요.' : e.message, { bad: true });
    return null;
  }
}
export const q = encodeURIComponent;

const saved = JSON.parse(localStorage.getItem('euler') || '{}');
export const prefs = {
  get: (k, d) => (k in saved ? saved[k] : d),
  set(k, v) { saved[k] = v; try { localStorage.setItem('euler', JSON.stringify(saved)); } catch { /* full */ } return v; },
};

export const clamp = (v, a, b) => (v < a ? a : v > b ? b : v);
// Two fingers on the touchpad come as a wheel with "Ctrl"; only a mouse wheel comes while the key itself is down.
let ctrl = false;
for (const t of ['keydown', 'keyup']) addEventListener(t, (e) => { ctrl = e.ctrlKey && !(t === 'keyup' && e.key === 'Control'); }, true);
addEventListener('blur', () => { ctrl = false; });
/** how many times larger a wheel event (with Ctrl) makes things */
export const wheelZoom = (e) => { const d = e.deltaMode ? e.deltaY * 30 : e.deltaY; return Math.exp(ctrl ? -clamp(d, -80, 80) * 0.0022 : -clamp(d, -120, 120) * 0.01); };
let seq = 0;
export const newId = () => Date.now().toString(36) + (seq++ % 1296).toString(36).padStart(2, '0') + Math.random().toString(36).slice(2, 7);
export const newZ = () => Date.now() + (seq++ % 1000) / 1000;

export function when(ms) {
  if (!ms) return '';
  const d = new Date(ms), n = new Date(), s = (n - d) / 1000;
  if (s < 60) return '방금';
  if (s < 3600) return `${Math.floor(s / 60)}분 전`;
  const hm = d.toLocaleTimeString('ko-KR', { hour: 'numeric', minute: '2-digit' });
  if (d.toDateString() === n.toDateString()) return hm;
  if (new Date(n - 864e5).toDateString() === d.toDateString()) return '어제 ' + hm;
  if (d.getFullYear() === n.getFullYear()) return `${d.getMonth() + 1}월 ${d.getDate()}일`;
  return `${d.getFullYear()}. ${d.getMonth() + 1}. ${d.getDate()}.`;
}
export const bytes = (n) => (n > 1048576 ? (n / 1048576).toFixed(n > 1e7 ? 0 : 1) + 'MB' : Math.max(1, Math.round(n / 1024)) + 'KB');

// ---- messages at the bottom ------------------------------------------------------------------------
let toastBox;
export function toast(msg, { bad = false, act = null, ms = 0 } = {}) {
  if (!toastBox) document.body.append((toastBox = el('div.toasts', { role: 'status' })));
  const t = el('div.toast' + (bad ? '.bad' : ''), null, el('span', null, msg));
  const close = () => { t.classList.add('out'); setTimeout(() => t.remove(), 220); };
  if (act) t.append(el('button', { onclick: () => { close(); act.run(); } }, act.label));
  while (toastBox.children.length > 2) toastBox.firstChild.remove();
  toastBox.append(t);
  const timer = setTimeout(close, ms || 2600 + msg.length * 45 + (act ? 2500 : 0));
  return () => { clearTimeout(timer); close(); };
}

// ---- menus -----------------------------------------------------------------------------------------
let openMenu = null;
export function closeMenu() { openMenu?.(); }
/** menu(at, items): at = element or {x, y}; items = { icon, label, run, key, danger, on, disabled } | '-' | { head } | { node } */
export function menu(at, items, { align = 'start', width } = {}) {
  closeMenu();
  const m = el('div.menu.pop', { role: 'menu', tabIndex: -1 });
  if (width) m.style.width = width + 'px';
  const back = document.activeElement;
  const close = () => {
    if (openMenu !== close) return;
    openMenu = null;
    document.removeEventListener('pointerdown', away, true);
    document.removeEventListener('keydown', keys, true);
    m.classList.add('out'); setTimeout(() => m.remove(), 130);
    at.classList?.remove('held');
  };
  for (const it of items) {
    if (!it) continue;
    if (it === '-') { m.append(el('div.sep')); continue; }
    if (it.head) { m.append(el('div.head', null, it.head)); continue; }
    if (it.node) { m.append(it.node); continue; }
    m.append(el('button.item' + (it.danger ? '.danger' : '') + (it.on ? '.on' : ''), { role: 'menuitem', disabled: it.disabled, onclick: () => { close(); it.run(); } },
      el('span.ic', { html: it.icon ? svg(it.icon, 18) : '' }), el('span.lb', null, it.label), it.key ? el('kbd', null, it.key) : null, it.on ? el('span.ck', { html: svg('CHECK', 16) }) : null));
  }
  const away = (e) => { if (!m.contains(e.target)) { close(); if (at.contains?.(e.target)) { e.preventDefault(); e.stopPropagation(); } } };
  const keys = (e) => {
    const its = [...m.querySelectorAll('.item:not(:disabled)')], i = its.indexOf(document.activeElement);
    if (e.key === 'Escape') { close(); back?.focus?.({ preventScroll: true }); } else if (e.key === 'ArrowDown') its[(i + 1) % its.length]?.focus();
    else if (e.key === 'ArrowUp') its[(i - 1 + its.length) % its.length]?.focus(); else return;
    e.preventDefault(); e.stopPropagation();
  };
  document.body.append(m);
  const r = at.getBoundingClientRect ? at.getBoundingClientRect() : { left: at.x, right: at.x, top: at.y, bottom: at.y };
  const w = m.offsetWidth, h = m.offsetHeight, W = innerWidth, H = innerHeight;
  let x = align === 'end' ? r.right - w : align === 'center' ? (r.left + r.right - w) / 2 : r.left, y = r.bottom + 6;
  if (y + h > H - 8) y = r.top - h - 6 > 8 ? r.top - h - 6 : Math.max(8, H - h - 8);
  x = clamp(x, 8, W - w - 8);
  m.style.left = x + 'px'; m.style.top = y + 'px';
  m.style.transformOrigin = `${clamp((r.left + r.right) / 2 - x, 0, w)}px ${y < r.top ? h : 0}px`;
  at.classList?.add('held');
  openMenu = close;
  setTimeout(() => document.addEventListener('pointerdown', away, true));
  document.addEventListener('keydown', keys, true);
  return close;
}

// ---- dialogs ---------------------------------------------------------------------------------------
/** dialog({ title, body, ok, cancel, danger, onOk, width }) -> close(). onOk may answer false to stay open. */
export function dialog({ title, body, ok = '확인', cancel = '취소', danger, onOk, width = 420, cls = '', onClose }) {
  closeMenu();
  const back = document.activeElement;
  const close = () => {
    if (!veil.isConnected) return;
    document.removeEventListener('keydown', keys, true);
    veil.classList.add('out'); setTimeout(() => veil.remove(), 180);
    back?.focus?.({ preventScroll: true }); onClose?.();
  };
  const go = async () => { if (okBtn) okBtn.disabled = true; const r = onOk ? await onOk() : true; if (okBtn) okBtn.disabled = false; if (r !== false) close(); };
  const okBtn = ok ? el('button.pill' + (danger ? '.danger' : '.primary'), { onclick: go }, ok) : null;
  const card = el('div.dialog' + (cls ? '.' + cls : ''), { role: 'dialog', ariaModal: 'true', ariaLabel: title, style: { width: width + 'px' } },
    title ? el('h2', null, title) : null, typeof body === 'string' ? el('p', null, body) : body,
    el('div.btns', null, cancel ? el('button.pill', { onclick: close }, cancel) : null, okBtn));
  const veil = el('div.veil', { onpointerdown: (e) => { if (e.target === veil) close(); } }, card);
  const keys = (e) => {
    if (veil !== [...document.querySelectorAll('.veil:not(.out)')].pop()) return;
    if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); close(); }
    else if (e.key === 'Enter' && !e.isComposing && !(e.target.tagName === 'TEXTAREA') && !(e.target.tagName === 'BUTTON') && okBtn) { e.preventDefault(); go(); }
    else if (e.key === 'Tab') {
      const f = [...card.querySelectorAll('button:not(:disabled),input,textarea,select,[tabindex="0"]')];
      const i = f.indexOf(document.activeElement);
      if (e.shiftKey ? i <= 0 : i === f.length - 1) { e.preventDefault(); f[e.shiftKey ? f.length - 1 : 0]?.focus(); }
    }
  };
  document.addEventListener('keydown', keys, true);
  document.body.append(veil);
  (card.querySelector('[autofocus],input:not([type=range]),textarea') || okBtn || card.querySelector('button'))?.focus();
  return close;
}
export function askName(title, value, onOk, ok = '저장') {
  const input = el('input.field', { value, spellcheck: false });
  dialog({ title, body: input, ok, onOk: () => { const v = input.value.trim(); return v ? onOk(v) : false; } });
  input.select();
}

// ---- tips (shown after resting on a button for a moment) ---------------------------------------------
let tipEl, tipTimer, tipFor;
document.addEventListener('pointerover', (e) => {
  const b = e.target.closest?.('[data-tip]');
  if (b === tipFor) return;
  clearTimeout(tipTimer); tipEl?.remove(); tipFor = b;
  if (!b || e.pointerType === 'touch') return;
  tipTimer = setTimeout(() => {
    if (!b.isConnected) return;
    tipEl = el('div.tip', null, ...b.dataset.tip.split('\t').map((t, i) => el(i ? 'kbd' : 'span', null, t)));
    document.body.append(tipEl);
    const r = b.getBoundingClientRect(), w = tipEl.offsetWidth, h = tipEl.offsetHeight;
    tipEl.style.left = clamp((r.left + r.right - w) / 2, 6, innerWidth - w - 6) + 'px';
    tipEl.style.top = (r.bottom + 8 + h > innerHeight ? r.top - h - 8 : r.bottom + 8) + 'px';
  }, 450);
});
document.addEventListener('pointerdown', () => { clearTimeout(tipTimer); tipEl?.remove(); }, true);

export class Emitter {
  constructor() { this._h = {}; }
  on(t, f) { (this._h[t] ||= []).push(f); return () => { this._h[t] = this._h[t].filter((x) => x !== f); }; }
  emit(t, ...a) { for (const f of this._h[t] || []) f(...a); }
}
