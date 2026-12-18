// One picture of a page, large: cutting it to size, turning it, taking its background away, and brushing back
// what went with it. What comes out is a new picture file in the place of the old one (one step to undo).
import { el, api, clamp, toast, prefs, iconBtn, wheelZoom } from './util.js';
import { svg } from './icons.js';
import { copyOf } from './doc.js';
import { keepPicture } from './view.js';

const { min, max, round, abs, hypot } = Math;
const RATIOS = [['자유', 0], ['원래대로', -1], ['1:1', 1], ['4:3', 4 / 3], ['3:2', 3 / 2], ['16:9', 16 / 9]];
const canvas = (w, h) => el('canvas', { width: max(1, round(w)), height: max(1, round(h)) });
const copy = (c) => { const n = canvas(c.width, c.height); n.getContext('2d').drawImage(c, 0, 0); return n; };
export const load = async (url) => { const r = await fetch(url); if (!r.ok) throw new Error('그림을 찾을 수 없어요.'); const b = await createImageBitmap(await r.blob()), c = canvas(b.width, b.height); c.getContext('2d').drawImage(b, 0, 0); b.close(); return c; };
// PNGs are made in a worker: on the page itself the browser puts that off for up to a second after a key or a click.
let maker = null, jobs = 0;
export async function toPng(c) {
  if (!maker) { const u = URL.createObjectURL(new Blob([`onmessage = async ({ data: [n, b] }) => { try { const o = new OffscreenCanvas(b.width, b.height); o.getContext('2d').drawImage(b, 0, 0); b.close(); postMessage([n, await o.convertToBlob({ type: 'image/png' })]); } catch (e) { postMessage([n, null]); } }`], { type: 'text/javascript' })); maker = new Worker(u); }
  const n = ++jobs, b = await createImageBitmap(c), w = maker;
  const r = await new Promise((ok) => { const f = (e) => { if (e.data[0] === n) { end(); ok(e.data[1]); } }, bad = () => { end(); ok(null); }, end = () => { w.removeEventListener('message', f); w.removeEventListener('error', bad); }; w.addEventListener('message', f); w.addEventListener('error', bad); w.postMessage([n, b], [b]); });
  return r || new Promise((ok) => c.toBlob(ok, 'image/png'));
}

/** a canvas turned a quarter (clockwise) or mirrored */
export function turned(c, how) {
  const q = how === 'turn' || how === 'back', n = q ? canvas(c.height, c.width) : canvas(c.width, c.height), g = n.getContext('2d');
  if (how === 'turn') g.setTransform(0, 1, -1, 0, n.width, 0); else if (how === 'back') g.setTransform(0, -1, 1, 0, 0, n.height); else if (how === 'x') g.setTransform(-1, 0, 0, 1, n.width, 0); else g.setTransform(1, 0, 0, -1, 0, n.height);
  g.drawImage(c, 0, 0); return n;
}

// Which picture an edited one was made from (this window's memory; the file itself may have been swept away).
const origins = () => prefs.get('pic.from', {});
export const originOf = (src) => origins()[src];
export function came(src, from) { const o = origins(), f = o[from] || from; if (src === f) return; delete o[src]; o[src] = f; const k = Object.keys(o); for (const x of k.slice(0, max(0, k.length - 200))) delete o[x]; prefs.set('pic.from', o); }

/** where a picture stands after its file changed: f = size and middle of what is kept, in pixels of `w` x `h` */
export function placed(pts, w0, h0, turns, w, h, crop, page) {
  const sx = abs(pts[3] - pts[0]) / w0, sy = abs(pts[4] - pts[1]) / h0, ax = turns % 2 ? sy : sx, ay = turns % 2 ? sx : sy;
  let W = (crop[2] - crop[0]) * ax, H = (crop[3] - crop[1]) * ay; const k = min(1, (page[0] - 4) / W, (page[1] - 4) / H); W *= k; H *= k;
  const cx = (pts[0] + pts[3]) / 2 + ((crop[0] + crop[2]) / 2 - w / 2) * ax, cy = (pts[1] + pts[4]) / 2 + ((crop[1] + crop[3]) / 2 - h / 2) * ay;
  const x = clamp(cx - W / 2, min(2, pts[0]), max(2, page[0] - W - 2)), y = clamp(cy - H / 2, min(2, pts[1]), max(2, page[1] - H - 2));
  return [x, y, 1, x + W, y + H, 1].map((v) => +v.toFixed(2));
}

/** what there is of a picture that is not transparent -> [x0, y0, x1, y1] */
function bounds(c) {
  const k = min(1, 700 / max(c.width, c.height)), s = canvas(c.width * k, c.height * k), g = s.getContext('2d', { willReadFrequently: true }); g.drawImage(c, 0, 0, s.width, s.height);
  const d = g.getImageData(0, 0, s.width, s.height).data, W = s.width, H = s.height; let x0 = W, y0 = H, x1 = -1, y1 = -1;
  for (let y = 0, i = 3; y < H; y++) for (let x = 0; x < W; x++, i += 4) if (d[i] > 20) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y; }
  if (x1 < 0) return null; const p = 2 + max(W, H) * 0.008;
  return [(x0 - p) * c.width / W, (y0 - p) * c.height / H, (x1 + 1 + p) * c.width / W, (y1 + 1 + p) * c.height / H].map((v, i) => round(clamp(v, 0, i % 2 ? c.height : c.width)));
}

/** takes the colour at (x, y) away as far as it reaches without a break */
function wand(c, x, y, tol) {
  const W = c.width, H = c.height, g = c.getContext('2d', { willReadFrequently: true }), im = g.getImageData(0, 0, W, H), d = im.data; x = clamp(round(x), 0, W - 1); y = clamp(round(y), 0, H - 1);
  const o = (y * W + x) * 4; if (d[o + 3] < 10) return false;
  const [r, G, b] = [d[o], d[o + 1], d[o + 2]], far = (i) => (d[i + 3] < 10 ? 0 : hypot(d[i] - r, d[i + 1] - G, d[i + 2] - b)), seen = new Uint8Array(W * H), st = new Int32Array(W * H); let n = 0;
  st[n++] = y * W + x; seen[y * W + x] = 1;
  while (n) {
    const p = st[--n], px = p % W, f = far(p * 4);
    if (f > tol) { d[p * 4 + 3] = min(d[p * 4 + 3], 255 * clamp((f - tol) / 26, 0, 1)); continue; }              // the soft rim
    d[p * 4 + 3] = 0;
    if (px > 0 && !seen[p - 1]) { seen[p - 1] = 1; st[n++] = p - 1; } if (px < W - 1 && !seen[p + 1]) { seen[p + 1] = 1; st[n++] = p + 1; }
    if (p >= W && !seen[p - W]) { seen[p - W] = 1; st[n++] = p - W; } if (p < W * (H - 1) && !seen[p + W]) { seen[p + W] = 1; st[n++] = p + W; }
  }
  g.putImageData(im, 0, 0); return true;
}

/** opens the picture stroke s of a view; mode: 'crop' | 'bg' (then its background goes at once) */
export async function editPicture(v, s, mode = 'crop') {
  const doc = v.doc; let base; try { base = await load(doc.imgUrl(s.src)); } catch (e) { toast(e.message, { bad: true }); return; }
  const w0 = base.width, h0 = base.height, from = originOf(s.src);
  // now: base (before anything was taken away), work (what there is), crop, quarter turns
  let S = { base, work: base, crop: [0, 0, w0, h0], turns: 0, cut: false }; const past = [], ahead = [];
  let ratio = 0, tool = 'erase', size = prefs.get('pic.brush', 40), tol = 34, busy = null, act = null, Z = 1, ox = 0, oy = 0, fitted = true, mx = -1, my = -1, raf = 0, kind = 'auto', open = true;
  const keep = () => { past.push({ ...S, crop: S.crop.slice() }); if (past.length > 14) past.shift(); ahead.length = 0; };

  // ---- the window ----
  const cv = el('canvas'), g = cv.getContext('2d'), stage = el('div.pe-stage', { tabIndex: 0 }, cv), bar = el('div.pe-bar'), undoB = iconBtn('UNDO', '되돌리기\tCtrl Z', () => step(past, ahead)), redoB = iconBtn('REDO', '다시 하기\tCtrl Y', () => step(ahead, past));
  const seg = el('div.seg', null, [['crop', '자르기'], ['bg', '배경 지우기']].map(([m, t]) => { const b = el('button', { onclick: () => setMode(m) }, t); b.dataset.m = m; return b; })), okB = el('button.pill.primary', { onclick: () => done() }, '완료');
  const wait = el('div.pe-wait', { hidden: true }, el('i.spin'), el('span')), root = el('div.pe', { role: 'dialog', ariaModal: 'true', ariaLabel: '그림 편집' }, el('header', null, el('button.pill', { onclick: () => close() }, '취소'), undoB, redoB, el('div.grow'), seg, el('div.grow'), from ? el('button.pill', { onclick: original }, '원본으로') : null, okB), stage, bar, wait);
  const back = document.activeElement; document.body.append(root); const ro = new ResizeObserver(() => { const d = devicePixelRatio; cv.width = stage.clientWidth * d; cv.height = stage.clientHeight * d; if (fitted) fit(); paint(); }); ro.observe(stage);

  function fit() { const W = stage.clientWidth - 72, H = stage.clientHeight - 56; Z = min(W / S.work.width, H / S.work.height, 3); ox = (stage.clientWidth - S.work.width * Z) / 2; oy = (stage.clientHeight - S.work.height * Z) / 2; fitted = true; }
  const at = (e) => { const r = cv.getBoundingClientRect(); return [(e.clientX - r.left - ox) / Z, (e.clientY - r.top - oy) / Z]; };
  function paint() { raf ||= requestAnimationFrame(() => { raf = 0; draw(); }); }
  function draw() {
    const d = devicePixelRatio, { work, base: b, crop: c } = S, W = work.width, H = work.height; g.setTransform(1, 0, 0, 1, 0, 0); g.clearRect(0, 0, cv.width, cv.height); g.setTransform(d * Z, 0, 0, d * Z, d * ox, d * oy);
    g.save(); g.beginPath(); g.rect(0, 0, W, H); g.clip(); g.setTransform(d, 0, 0, d, 0, 0); g.fillStyle = checks(); g.fillRect(0, 0, stage.clientWidth, stage.clientHeight); g.restore();
    g.imageSmoothingEnabled = Z < 3; g.imageSmoothingQuality = 'high';
    if (mode === 'bg' && tool === 'restore') { g.globalAlpha = 0.28; g.drawImage(b, 0, 0); g.globalAlpha = 1; }
    g.drawImage(work, 0, 0);
    g.setTransform(d, 0, 0, d, d * ox, d * oy); const [x0, y0, x1, y1] = c.map((q) => q * Z), full = !c[0] && !c[1] && c[2] === W && c[3] === H;
    if (mode === 'crop' || !full) { g.fillStyle = mode === 'crop' ? '#0b0c10a8' : '#0b0c1070'; g.beginPath(); g.rect(-1, -1, W * Z + 2, H * Z + 2); g.rect(x0, y0, x1 - x0, y1 - y0); g.fill('evenodd'); }
    if (mode === 'crop') {
      g.strokeStyle = '#fff'; g.lineWidth = 1.5; g.strokeRect(x0, y0, x1 - x0, y1 - y0);
      if (act) { g.lineWidth = 1; g.strokeStyle = '#ffffff90'; g.beginPath(); for (const i of [1, 2]) { const x = x0 + (x1 - x0) * i / 3, y = y0 + (y1 - y0) * i / 3; g.moveTo(x, y0); g.lineTo(x, y1); g.moveTo(x0, y); g.lineTo(x1, y); } g.stroke(); }
      g.strokeStyle = '#fff'; g.lineWidth = 4; g.lineCap = 'round'; const L = min(22, (x1 - x0) / 3, (y1 - y0) / 3), mxx = (x0 + x1) / 2, myy = (y0 + y1) / 2; g.beginPath();
      for (const [x, y, a, b2] of [[x0, y0, 1, 1], [x1, y0, -1, 1], [x1, y1, -1, -1], [x0, y1, 1, -1]]) { g.moveTo(x + a * L, y); g.lineTo(x, y); g.lineTo(x, y + b2 * L); }
      for (const y of [y0, y1]) { g.moveTo(mxx - L / 2, y); g.lineTo(mxx + L / 2, y); } for (const x of [x0, x1]) { g.moveTo(x, myy - L / 2); g.lineTo(x, myy + L / 2); } g.stroke();
      const t = `${round(c[2] - c[0])} × ${round(c[3] - c[1])}`; if (act) { g.font = '600 12.5px "Malgun Gothic",sans-serif'; const w = g.measureText(t).width + 16; g.fillStyle = '#16171bd9'; g.beginPath(); g.roundRect(mxx - w / 2, myy - 13, w, 26, 8); g.fill(); g.fillStyle = '#fff'; g.textAlign = 'center'; g.textBaseline = 'middle'; g.fillText(t, mxx, myy + 1); }
    } else if (mx >= 0 && tool !== 'wand' && !act?.pan) { g.setTransform(d, 0, 0, d, 0, 0); g.beginPath(); g.arc(mx, my, size / 2, 0, 7); g.lineWidth = 3; g.strokeStyle = '#0006'; g.stroke(); g.lineWidth = 1.5; g.strokeStyle = '#fff'; g.stroke(); }
    undoB.disabled = !past.length; redoB.disabled = !ahead.length;
  }
  let pat = null; function checks() { if (!pat) { const c = canvas(20, 20), x = c.getContext('2d'); x.fillStyle = '#fff'; x.fillRect(0, 0, 20, 20); x.fillStyle = '#dfe2e8'; x.fillRect(0, 0, 10, 10); x.fillRect(10, 10, 10, 10); pat = g.createPattern(c, 'repeat'); } return pat; }

  // ---- what can be done ----
  function step(a, b) { if (busy || act || !a.length) return; b.push(S); const t = S.work; S = a.pop(); if (t.width !== S.work.width || t.height !== S.work.height) fit(); tools(); paint(); }
  function turn(how) { if (busy) return; keep(); const { base: b, work, crop: c } = S, W = work.width, H = work.height, nb = turned(b, how), nw = work === b ? nb : turned(work, how); S = { ...S, base: nb, work: nw, turns: S.turns + (how === 'turn' ? 1 : how === 'back' ? 3 : 0), crop: how === 'turn' ? [H - c[3], c[0], H - c[1], c[2]] : how === 'back' ? [c[1], W - c[2], c[3], W - c[0]] : how === 'x' ? [W - c[2], c[1], W - c[0], c[3]] : [c[0], H - c[3], c[2], H - c[1]] }; fit(); paint(); }
  function shape(r) {                   // the largest part of that shape in the middle of what is chosen
    ratio = r; tools(); const k = want(); if (!k) { paint(); return; } keep(); const c = S.crop, w = c[2] - c[0], h = c[3] - c[1], W = min(w, h * k), H = W / k, x = (c[0] + c[2]) / 2, y = (c[1] + c[3]) / 2; S.crop = [x - W / 2, y - H / 2, x + W / 2, y + H / 2]; paint();
  }
  const want = () => (ratio === -1 ? S.work.width / S.work.height : ratio);
  async function original() { if (busy) return; try { const c = await load(doc.imgUrl(from)); if (!open) return; keep(); S = { base: c, work: c, crop: [0, 0, c.width, c.height], turns: 0, cut: false }; fit(); tools(); paint(); } catch { toast('원본이 더는 남아 있지 않아요.', { bad: true }); } }
  async function remove(k = 'auto') {
    if (busy) return; busy = new AbortController(); kind = k; wait.hidden = false; wait.lastChild.textContent = '배경을 지우는 중…'; root.classList.add('busy'); tools();
    try {
      const r = await api('/api/img/matte?kind=' + k, await toPng(S.base), { signal: busy.signal, raw: true }); if (r.headers.get('content-type') !== 'image/png') throw new Error((await r.json()).msg);
      const b = await createImageBitmap(await r.blob()); if (!open) return; kind = r.headers.get('x-kind') || k; const n = canvas(S.base.width, S.base.height); n.getContext('2d').drawImage(b, 0, 0, n.width, n.height); b.close();
      keep(); const c = S.crop, full = S.cut || (!c[0] && !c[1] && c[2] === n.width && c[3] === n.height), box = bounds(n); if (!box) { past.pop(); toast('남는 것이 없어요. 다른 방식으로 해 보세요.', { bad: true }); return; }
      S = { ...S, work: n, crop: full ? box : c, cut: full }; ratio = 0;
    } catch (e) { if (e.name !== 'AbortError') toast(e instanceof TypeError ? '오일러 노트와 연결이 끊겼어요.' : e.message || '배경을 지우지 못했어요.', { bad: true }); } finally { busy = null; wait.hidden = true; root.classList.remove('busy'); if (open) { tools(); paint(); } }
  }
  function setMode(m) { if (busy) return; mode = m; mx = -1; tools(); paint(); }
  const bt = (ic, t, f, on) => el('button.pe-b' + (on ? '.on' : ''), { onclick: f, disabled: !!busy }, el('span', { html: svg(ic, 20) }), el('small', null, t));
  function tools() {
    for (const b of seg.children) b.classList.toggle('on', b.dataset.m === mode); okB.disabled = !!busy; stage.style.cursor = mode === 'bg' ? (tool === 'wand' ? 'crosshair' : 'none') : 'default';
    if (mode === 'crop') bar.replaceChildren(el('div.seg', null, RATIOS.map(([t, r]) => el('button' + (r === ratio ? '.on' : ''), { onclick: () => shape(r) }, t))), el('span.sep'), bt('ROT_L', '왼쪽으로', () => turn('back')), bt('ROT_R', '오른쪽으로', () => turn('turn')), bt('FLIP_X', '좌우 뒤집기', () => turn('x')), bt('FLIP_Y', '상하 뒤집기', () => turn('y')), el('span.sep'), bt('FULL', '전체로', () => { keep(); ratio = 0; S.crop = [0, 0, S.work.width, S.work.height]; S.cut = false; tools(); paint(); }));
    else {
      const r = el('input', { type: 'range', min: tool === 'wand' ? 6 : 8, max: tool === 'wand' ? 120 : 160, value: tool === 'wand' ? tol : size, ariaLabel: tool === 'wand' ? '비슷한 정도' : '붓 크기', oninput: () => { if (tool === 'wand') tol = +r.value; else { size = +r.value; prefs.set('pic.brush', size); } mx = stage.clientWidth / 2; my = stage.clientHeight / 2; paint(); } });
      bar.replaceChildren(el('small.pe-l', null, '자동'), el('div.seg', null, [['photo', '사진 속 사물'], ['paper', '종이 위 글씨·그림']].map(([k, t]) => el('button' + (k === kind ? '.on' : ''), { disabled: !!busy, onclick: () => remove(k) }, t))), el('span.sep'), bt('ERASER', '지우기', () => { tool = 'erase'; tools(); paint(); }, tool === 'erase'), bt('PEN', '되살리기', () => { tool = 'restore'; tools(); paint(); }, tool === 'restore'), bt('WAND', '같은 색', () => { tool = 'wand'; tools(); paint(); }, tool === 'wand'), el('label.line', null, el('span', null, tool === 'wand' ? '비슷한 정도' : '크기'), r));
    }
  }

  // ---- pointer ----
  const near = (e) => { const r = cv.getBoundingClientRect(), x = e.clientX - r.left - ox, y = e.clientY - r.top - oy, c = S.crop.map((q) => q * Z), t = 16, X = abs(x - c[0]) < t ? -1 : abs(x - c[2]) < t ? 1 : 0, Y = abs(y - c[1]) < t ? -1 : abs(y - c[3]) < t ? 1 : 0, inX = x > c[0] - t && x < c[2] + t, inY = y > c[1] - t && y < c[3] + t; return inX && inY && (X || Y) ? [X, Y] : x > c[0] && x < c[2] && y > c[1] && y < c[3] ? [0, 0] : null; };
  function brush(a, b) {
    const x = S.work.getContext('2d'); x.save(); x.lineCap = x.lineJoin = 'round'; x.lineWidth = size / Z; x.beginPath(); x.moveTo(...a); x.lineTo(b[0] + 0.01, b[1]);
    if (tool === 'erase') x.globalCompositeOperation = 'destination-out'; else { act.p ||= x.createPattern(S.base, 'no-repeat'); x.strokeStyle = act.p; } x.stroke(); x.restore();
  }
  stage.onpointerdown = (e) => {
    if (busy || (e.button && e.button !== 1)) return; e.preventDefault(); stage.focus({ preventScroll: true }); stage.setPointerCapture(e.pointerId); const p = at(e);
    if (e.button === 1 || space) { act = { pan: [e.clientX - ox, e.clientY - oy] }; stage.style.cursor = 'grabbing'; return; }
    if (mode === 'crop') { const h = near(e); if (!h) return; keep(); act = { h, p, c: S.crop.slice() }; S.cut = false; paint(); return; }
    if (tool === 'wand') { keep(); const n = copy(S.work); if (wand(n, p[0], p[1], tol)) S = { ...S, work: n }; else past.pop(); paint(); return; }
    keep(); S = { ...S, work: copy(S.work) }; act = { last: p }; brush(p, p); paint();
  };
  stage.onpointermove = (e) => {
    const r = cv.getBoundingClientRect(); mx = e.clientX - r.left; my = e.clientY - r.top;
    if (!act) { if (mode === 'crop') { const h = near(e); stage.style.cursor = !h ? 'default' : !h[0] && !h[1] ? 'move' : !h[0] ? 'ns-resize' : !h[1] ? 'ew-resize' : h[0] === h[1] ? 'nwse-resize' : 'nesw-resize'; } else paint(); return; }
    if (act.pan) { ox = e.clientX - act.pan[0]; oy = e.clientY - act.pan[1]; fitted = false; paint(); return; }
    if (mode === 'bg') { for (const m of e.getCoalescedEvents?.() || [e]) { const p = at(m); brush(act.last, p); act.last = p; } paint(); return; }
    const p = at(e), [hx, hy] = act.h, a = act.c, W = S.work.width, H = S.work.height, dx = p[0] - act.p[0], dy = p[1] - act.p[1], least = 12 / Z; let c = a.slice();
    if (!hx && !hy) { const x = clamp(dx, -a[0], W - a[2]), y = clamp(dy, -a[1], H - a[3]); c = [a[0] + x, a[1] + y, a[2] + x, a[3] + y]; }
    else {
      if (hx < 0) c[0] = clamp(a[0] + dx, 0, a[2] - least); if (hx > 0) c[2] = clamp(a[2] + dx, a[0] + least, W); if (hy < 0) c[1] = clamp(a[1] + dy, 0, a[3] - least); if (hy > 0) c[3] = clamp(a[3] + dy, a[1] + least, H);
      const k = want() || (e.shiftKey ? (a[2] - a[0]) / (a[3] - a[1]) : 0);
      if (k) {                          // the shape stays; the side across from the handle (or the middle line) stays put
        const fx = hx < 0 ? a[2] : hx > 0 ? a[0] : (a[0] + a[2]) / 2, fy = hy < 0 ? a[3] : hy > 0 ? a[1] : (a[1] + a[3]) / 2; let w = hx ? c[2] - c[0] : (c[3] - c[1]) * k; if (hx && hy) w = max(w, (c[3] - c[1]) * k);
        const roomX = hx < 0 ? fx : hx > 0 ? W - fx : 2 * min(fx, W - fx), roomY = hy < 0 ? fy : hy > 0 ? H - fy : 2 * min(fy, H - fy); w = min(w, roomX, roomY * k); const h = w / k, x0 = hx < 0 ? fx - w : hx > 0 ? fx : fx - w / 2, y0 = hy < 0 ? fy - h : hy > 0 ? fy : fy - h / 2; c = [x0, y0, x0 + w, y0 + h];
      }
    }
    S.crop = c; paint();
  };
  stage.onpointerup = stage.onpointercancel = () => { if (!act) return; const a = act; act = null; if (a.c && a.c.every((x, i) => x === S.crop[i])) past.pop(); tools(); paint(); };
  stage.onpointerleave = () => { if (!act) { mx = -1; paint(); } };
  stage.addEventListener('wheel', (e) => { e.preventDefault(); e.stopPropagation(); fitted = false; if (e.ctrlKey) { const r = cv.getBoundingClientRect(), x = e.clientX - r.left, y = e.clientY - r.top, n = clamp(Z * wheelZoom(e), 0.05, 24), k = n / Z; ox = x - (x - ox) * k; oy = y - (y - oy) * k; Z = n; } else { ox -= e.deltaX; oy -= e.deltaY; } paint(); }, { passive: false });
  stage.ondblclick = () => { if (mode === 'crop') { fit(); paint(); } };

  // ---- keys, the end ----
  let space = false;
  const keys = (e) => {
    const k = e.key.toLowerCase(), c = e.ctrlKey; e.stopPropagation(); if (e.type === 'keyup') { if (k === ' ') { space = false; tools(); } return; }
    if (k === ' ') { if (!space) { space = true; stage.style.cursor = 'grab'; } } else if (k === 'escape') close(); else if (k === 'enter') done(); else if (c && k === 'z') e.shiftKey ? step(ahead, past) : step(past, ahead); else if (c && k === 'y') step(ahead, past); else if (c && k === '0') { fit(); paint(); }
    else if (k === '[' || k === ']') { size = clamp(size * (k === '[' ? 0.85 : 1.18), 8, 160); tools(); paint(); } else if (k === 'tab') return; else if (mode === 'crop' && k.startsWith('arrow')) { const s = e.shiftKey ? 10 : 1, x = k === 'arrowleft' ? -s : k === 'arrowright' ? s : 0, y = k === 'arrowup' ? -s : k === 'arrowdown' ? s : 0, a = S.crop; if (a[0] + x >= 0 && a[2] + x <= S.work.width && a[1] + y >= 0 && a[3] + y <= S.work.height) { keep(); S.crop = [a[0] + x, a[1] + y, a[2] + x, a[3] + y]; paint(); } } else return;
    e.preventDefault();
  };
  addEventListener('keydown', keys, true); addEventListener('keyup', keys, true);
  function close() { if (!open) return; open = false; busy?.abort(); ro.disconnect(); cancelAnimationFrame(raf); raf = -1; removeEventListener('keydown', keys, true); removeEventListener('keyup', keys, true); root.classList.add('out'); setTimeout(() => root.remove(), 180); back?.focus?.({ preventScroll: true }); }
  async function done() {
    if (busy || !open) return; const { work, crop, turns } = S, c = crop.map(round), same = work === base && !c[0] && !c[1] && c[2] === w0 && c[3] === h0; if (same) { close(); return; }
    busy = new AbortController(); okB.disabled = true; const o = canvas(c[2] - c[0], c[3] - c[1]); o.getContext('2d').drawImage(work, -c[0], -c[1]);
    const j = await api('/api/img', await toPng(o), { signal: busy.signal }).catch((e) => (e.name === 'AbortError' ? null : { msg: '저장하지 못했어요. 다시 눌러 주세요.' })); busy = null; if (!open) return; okB.disabled = false; if (!j?.ok) { if (j) toast(j.msg || '저장하지 못했어요.', { bad: true }); return; }
    const now = doc.strokes.get(s.id); close(); if (!now) { toast('그 사이에 그림이 지워졌어요.', { bad: true }); return; }
    came(j.src, s.src); keepPicture(doc.imgUrl(j.src), o); doc.change([now], [copyOf(now, { src: j.src, pts: placed(now.pts, w0, h0, turns, work.width, work.height, c, doc.sizes[now.pg || 0]) })]); if (v.doc === doc) v.select(now.pg || 0, [s.id]);
  }
  tools(); stage.focus({ preventScroll: true }); if (mode === 'bg') remove('auto');
}
