// 모의고사: making a test out of PDFs, taking it against the clock, looking at what went wrong.
// What is kept where: host/mock.py.
import { el, api, ask, q, iconBtn, menu, dialog, toast, prefs, clamp } from './util.js';
import { svg } from './icons.js';

const CIRC = '①②③④⑤⑥⑦⑧⑨⑩';
export const kindOf = (a) => { a = (a || '').trim(); return !a ? 'essay' : /^[①-⑩](\s*[,，]?\s*[①-⑩])*$/.test(a) ? 'choice' : a.length <= 24 ? 'short' : 'essay'; };
const clock = (ms) => { const s = Math.max(0, Math.round(ms / 1000)), h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60, p = (v) => String(v).padStart(2, '0'); return (h ? h + ':' : '') + p(m) + ':' + p(s % 60); };
const mins = (ms) => { const m = Math.round(ms / 60000); return m < 1 ? '1분 안' : m < 60 ? m + '분' : `${Math.floor(m / 60)}시간 ${m % 60 ? (m % 60) + '분' : ''}`.trim(); };

export class ExamPanel {
  constructor(ed) {
    this.ed = ed; this.filter = 'all'; this.shown = {};
    this.head = el('div.ph'); this.body = el('div.ebody'); this.foot = el('div.efoot'); this.el = el('aside.rpanel.exam', null, this.head, this.body, this.foot);
    setInterval(() => this._tick(), 500);
  }
  get doc() { return this.ed.view.doc; }
  get P() { return this.doc?.exam || []; }
  get run() { return this.doc?.run; }
  get taking() { const r = this.run; return !!r && !r.done; }
  used() { const r = this.run; return r ? (r.u || 0) + (r.s ? Date.now() - r.s : 0) : 0; }
  set_(changes) { const d = this.doc, o = {}; for (const k in changes) o[`${k[0]}:${d.rel}${k.slice(1)}`] = changes[k]; d.takeMeta(Object.fromEntries(Object.entries(o).map(([k, v]) => [k, [v]]))); return ask('/api/d/meta', { set: o }); }
  list() { const d = this.doc, only = this.taking && this.run.only; return this.P.filter((p) => (only ? only.includes(p.n) : this.taking || this.filter === 'all' || (this.filter === 'x' ? d.marks[p.n] === 'x' : !d.marks[p.n]))); }

  // ---- which problem ----
  open() { const l = this.ed.view.lookingAt(); this.cur = this.P.includes(this.cur) ? this.cur : this.at(l.pg, l.mid); this.draw(); }
  at(pg, y) { const L = this.list().length ? this.list() : this.P, on = L.filter((p) => p.page === pg); return on.filter((p) => p.y <= y + 30).pop() || on[0] || L.filter((p) => p.page < pg).pop() || L[0]; }
  follow() { if (this.shown.sol || this.body.contains(document.activeElement)) return; const l = this.ed.view.lookingAt(), p = this.at(l.pg, l.mid); if (p && p !== this.cur && !(this.cur?.page === l.pg && p.page === l.pg)) { this.cur = p; this.shown = {}; this.draw(); } }
  go(p, scroll = true) { if (!p) return; this.cur = p; this.shown = {}; if (scroll) this.ed.view.goto(p.page, Math.max(0, p.y - 20), true); this.draw(); }
  step(d) { const L = this.list(), i = L.indexOf(this.cur); this.go(i < 0 ? L.find((p) => d > 0 ? p.n > (this.cur?.n || 0) : false) || L[0] : L[i + d]); }
  pick(n) { const p = this.P.find((x) => x.n === +n); if (!p) return; if (this.ed.right !== 'exam') this.ed.openRight('exam'); this.go(p, false); if (!this.taking) { this.shown = { ans: !!p.ans, sol: !!p.sol?.length }; this.draw(); } }

  // ---- the panel ----
  draw() {
    const d = this.doc, p = this.cur; if (!d || !p) return; const t = this.taking, L = this.list(), i = L.indexOf(p);
    this.el.classList.toggle('big', !!this.shown.sol); this.el.classList.toggle('taking', t);
    this.head.replaceChildren(iconBtn('BACK', '앞 문제', () => this.step(-1)), el('div.en', { title: p.title || '' }, el('h3', null, p.n + '번'), el('small', null, i < 0 ? '' : `${i + 1} / ${L.length}`)), iconBtn('RIGHT', '다음 문제', () => this.step(1)), el('div.grow'), t ? '' : iconBtn('MORE', '더 보기', (e) => this._more(e.currentTarget)), iconBtn('CLOSE', '닫기', () => this.ed.closeRight()));
    this.body.replaceChildren(...(t ? this._taking(p) : this._review(p)).filter(Boolean)); this._foot(); this._tick(true);
  }
  _foot() {
    const d = this.doc; if (this.taking) { const L = this.list(), n = L.filter((p) => d.given[p.n]).length; this.foot.replaceChildren(el('small', null, `답을 쓴 문제 ${n} / ${L.length}`), el('div.grow'), el('button.pill.primary', { onclick: () => this.submit() }, '제출하기')); return; }
    const x = this.P.filter((p) => d.marks[p.n] === 'x').length; this.foot.replaceChildren(x ? el('button.pill', { onclick: () => this.wrong() }, el('span', { html: svg('PAGES', 17) }), `오답노트 ${x}`) : '', el('div.grow'), el('button.pill.primary', { onclick: () => this.start() }, el('span', { html: svg('EXAM', 17) }), '시험 보기'));
  }
  _grid() {
    const d = this.doc, t = this.taking, L = this.list(); return el('div.nums', null, L.map((p) => { const g = d.given[p.n], b = el('button', { onclick: () => this.go(p), title: p.title || '' }, String(p.n)); b.className = (t ? (g ? 'given' : '') : d.marks[p.n] || '') + (p === this.cur ? ' cur' : ''); return b; }));
  }
  _taking(p) {
    const d = this.doc, r = this.run, k = kindOf(p.ans), g = d.given[p.n] || ''; this.timeEl = el('b.time'); this.barEl = el('i');
    const put = (v) => { this.set_({ ['Y#' + p.n]: v || null }); this.draw(); };
    const top = el('div.timer', null, this.timeEl, el('small', null, r.lim ? `${r.lim}분 시험` : '시간 제한 없음'), el('button.pill', { onclick: () => this.pause() }, r.s ? '멈추기' : '이어서 하기'), el('div.tbarline' + (r.lim ? '' : '.none'), null, this.barEl));
    let box; if (k === 'choice') { const most = Math.max(5, ...this.P.map((x) => Math.max(0, ...[...(x.ans || '')].map((c) => CIRC.indexOf(c) + 1)))), many = [...p.ans].filter((c) => CIRC.includes(c)).length > 1; box = el('div.omr', null, [...CIRC.slice(0, most)].map((c) => el('button' + (g.includes(c) ? '.on' : ''), { ariaLabel: c, onclick: () => { const on = g.includes(c), v = many ? [...CIRC].filter((x) => (x === c ? !on : g.includes(x))).join(',') : on ? '' : c; put(v); if (v && !many && prefs.get('exam.next', true)) setTimeout(() => this.taking && this.cur === p && this.step(1), 260); } }, String(CIRC.indexOf(c) + 1)))); }
    else { const inp = el('input.field', { value: g, placeholder: k === 'short' ? '답' : '답 (종이에 썼으면 비워 둬도 돼요)', spellcheck: false, autocomplete: 'off', onkeydown: (e) => { e.stopPropagation(); if (e.key === 'Enter' && !e.isComposing) { put(inp.value.trim()); this.step(1); } }, onchange: () => { this.set_({ ['Y#' + p.n]: inp.value.trim() || null }); this._foot(); } }); box = inp; }
    return [top, r.s ? el('div.ansbox', null, el('small', null, '내 답'), box) : el('p.paused', null, '멈춰 두었어요. 이어서 하기를 누르면 시간이 다시 가요.'), this._grid()];
  }
  _review(p) {
    const d = this.doc, m = d.marks[p.n], g = d.given[p.n], s = this.shown, out = [], o = this.P.filter((x) => d.marks[x.n] === 'o').length, x = this.P.filter((y) => d.marks[y.n] === 'x').length, N = this.P.length;
    const tog = (k, a, b, dis) => el('button.pill' + (s[k] ? '.on' : ''), { disabled: dis, onclick: () => { s[k] = !s[k]; this.draw(); } }, s[k] ? b : a);
    out.push(el('div.ebtn', null, tog('ans', '답 보기', '답 가리기', !p.ans), tog('sol', '해설 보기', '해설 닫기', !p.sol?.length), el('div.grow'), el('button.mk.o' + (m === 'o' ? '.on' : ''), { onclick: () => this.mark('o'), ariaLabel: '맞음' }, '○'), el('button.mk.x' + (m === 'x' ? '.on' : ''), { onclick: () => this.mark('x'), ariaLabel: '틀림' }, '✕')));
    if (g) out.push(el('div.mine' + (m ? '.' + m : ''), null, el('small', null, '내 답'), el('b', null, g)));
    if (s.ans) out.push(el('div.answer', null, el('small', null, '정답'), el('b', null, p.ans)));
    if (s.sol) out.push(el('div.solution', null, p.sol.filter((q) => q[3] - q[1] > 4).map(([pg, x0, y0, x1, y1]) => el('img', { alt: '해설', src: d.pageUrl(pg, Math.round(d.sizes[pg][0] * Math.min(3.4, 1400 / (x1 - x0))), [x0, y0, x1, y1]), style: { aspectRatio: `${x1 - x0}/${y1 - y0}` } }))));
    const last = Object.entries(d.tries).sort((a, b) => b[0] - a[0])[0]?.[1];
    out.push(el('div.score', null, el('div.sbar', null, el('i.o', { style: { flex: o || 0.001 } }), el('i.x', { style: { flex: x || 0.001 } }), el('i', { style: { flex: N - o - x || 0.001 } })), el('small', null, `맞음 ${o} · 틀림 ${x} · 남음 ${N - o - x}`, last ? ` · 지난 시험 ${mins(last.u)}` : '')));
    out.push(el('div.seg.small.flt', null, [['all', '전체'], ['x', '틀린 문제'], ['left', '남은 문제']].map(([k, t]) => el('button' + (this.filter === k ? '.on' : ''), { onclick: () => { this.filter = k; const L = this.list(); if (L.length && !L.includes(p)) this.go(L[0]); else this.draw(); } }, t))));
    out.push(this.list().length ? this._grid() : el('p.paused', null, this.filter === 'x' ? '틀린 문제가 없어요.' : '모두 풀었어요.')); return out;
  }
  _tick(now) {
    if (!this.taking || !this.timeEl) return; const r = this.run, u = this.used(), lim = (r.lim || 0) * 60000; if (!now && !r.s) return; this.timeEl.textContent = clock(lim ? lim - u : u); this.timeEl.classList.toggle('soon', !!lim && lim - u < 300000);
    this.barEl.style.width = lim ? clamp(100 - (u / lim) * 100, 0, 100) + '%' : 0; if (lim && u >= lim && r.s && !this._end) { this._end = true; toast('시간이 다 됐어요. 답안을 제출했어요.', { ms: 5000 }); this.submit(true).finally(() => { this._end = false; }); }
  }
  mark(m) { const n = this.cur.n; this.set_({ ['X#' + n]: this.doc.marks[n] === m ? null : m }); this.draw(); }

  // ---- taking it ----
  start() {
    const d = this.doc, x = this.P.filter((p) => d.marks[p.n] === 'x').length, left = this.P.filter((p) => !d.marks[p.n]).length; let what = this.filter === 'x' && x ? 'x' : this.filter === 'left' && left && left < this.P.length ? 'left' : 'all', lim = prefs.get('exam.lim', 50);
    const seg = (opts, get, set) => { const s = el('div.seg', null, opts.filter(Boolean).map(([k, t]) => el('button' + (get() === k ? '.on' : ''), { onclick: (e) => { set(k); for (const b of s.children) b.classList.toggle('on', b === e.currentTarget); } }, t))); return s; };
    const own = el('input.field.num', { type: 'number', min: 1, max: 600, value: lim || '', placeholder: '없음', ariaLabel: '제한 시간(분)', oninput: () => { lim = clamp(Math.round(+own.value) || 0, 0, 600); for (const b of ls.children) b.classList.toggle('on', +b.dataset.v === lim); } });
    const ls = el('div.seg', null, [[0, '없음'], [30, '30분'], [50, '50분'], [80, '80분'], [100, '100분']].map(([v, t]) => { const b = el('button' + (v === lim ? '.on' : ''), { onclick: () => { lim = v; own.value = v || ''; for (const o of ls.children) o.classList.toggle('on', o === b); } }, t); b.dataset.v = v; return b; }));
    dialog({ title: '시험 보기', width: 480, ok: '시작하기', body: el('div.form', null, el('label', null, '풀 문제'), seg([['all', `전체 ${this.P.length}`], x ? ['x', `틀린 것 ${x}`] : null, left && left < this.P.length ? ['left', `남은 것 ${left}`] : null], () => what, (k) => { what = k; }), el('label', null, '제한 시간'), el('div.lim', null, ls, own, el('span', null, '분')), el('p.muted', null, '시험을 보는 동안 정답과 해설은 가려져요. 객관식과 단답형은 제출하면 바로 채점돼요. 풀 문제의 지난 답과 ○✕ 표시는 지워져요.')),
      onOk: () => { prefs.set('exam.lim', lim); const L = this.P.filter((p) => what === 'all' || (what === 'x' ? d.marks[p.n] === 'x' : !d.marks[p.n])), ch = { E: { s: Date.now(), u: 0, lim, done: 0, only: what === 'all' ? null : L.map((p) => p.n) } }; for (const p of L) for (const k of 'XYN') if ((k === 'X' ? d.marks : k === 'Y' ? d.given : d.notes)[p.n] !== undefined) ch[`${k}#${p.n}`] = null; this.set_(ch); this.filter = 'all'; this.go(L[0]); } });
  }
  pause() { const r = this.run; this.set_({ E: r.s ? { ...r, s: 0, u: this.used() } : { ...r, s: Date.now() } }); this.draw(); }
  async submit(now) {
    const d = this.doc, L = this.list(), blank = L.filter((p) => !d.given[p.n] && kindOf(p.ans) !== 'essay').length; document.activeElement?.blur?.();
    const go = async () => { const j = await ask('/api/x/submit', { rel: d.rel }); if (!j || this.doc !== d) return; this.filter = 'all'; this.shown = {}; this.draw(); this._result(j); };
    if (now) return go(); dialog({ title: '답안을 제출할까요?', body: blank ? `아직 답을 쓰지 않은 문제가 ${blank}개 있어요.` : '제출하면 정답과 해설을 볼 수 있어요.', ok: '제출하기', cancel: '더 풀기', onOk: go });
  }
  _result(j) {
    const n = j.o + j.x, pct = n ? Math.round((j.o / n) * 100) : 0, L = j.left, d = this.doc;
    const close = dialog({ title: '채점 결과', width: 400, ok: '확인', cancel: null, body: el('div.result', null, n ? el('div.donut', { style: { '--p': pct } }, el('b', null, `${j.o}`), el('small', null, `/ ${n}`)) : null, el('p', null, `걸린 시간 ${mins(j.used)}`), L.length ? el('div.todo', null, el('p', null, `풀이를 보고 채점할 문제가 ${L.length}개 있어요.`), el('button.pill', { onclick: () => { close(); this.filter = 'left'; this.go(this.P.find((p) => L.includes(p.n))); } }, '해설 보며 채점하기')) : null, j.x ? el('button.pill', { onclick: () => { close(); this.filter = 'x'; this.go(this.P.find((p) => d.marks[p.n] === 'x')); } }, `틀린 ${j.x}문제 보기`) : null) });
  }
  async wrong() { const j = await ask('/api/x/wrong', { rel: this.doc.rel }); if (j) toast(`틀린 ${j.n}문제로 오답노트를 만들었어요.`, { ms: 6000, act: { label: '열기', run: () => this.ed.openDoc(j.rel) } }); }

  // ---- putting it right ----
  _more(at) {
    const d = this.doc;
    menu(at, [{ icon: 'PEN', label: `${this.cur.n}번 고치기`, run: () => this.edit(this.cur) }, { icon: 'PLUS', label: '빠진 문제 넣기', run: () => this.edit(null) }, '-', { icon: 'RESTORE', label: '답과 표시 모두 지우기', run: () => this.clear() }, { icon: 'CLOSE', label: '모의고사 풀기', run: () => dialog({ title: '모의고사를 풀까요?', body: '문제와 해설 연결만 없어져요. 문서와 필기는 그대로예요.', ok: '풀기', onOk: async () => { if (await ask('/api/x/forget', { rel: d.rel })) this.ed.closeRight(); } }) }], { align: 'end' });
  }
  clear() { const d = this.doc, ch = { E: null }; for (const [k, m] of [['X', d.marks], ['Y', d.given], ['N', d.notes]]) for (const n in m) ch[`${k}#${n}`] = null; dialog({ title: '답과 표시를 모두 지울까요?', body: '○✕ 표시와 쓴 답이 태블릿에서도 지워져요. 필기는 그대로예요.', ok: '지우기', danger: true, onOk: () => { this.set_(ch); this.draw(); } }); }
  edit(p) {
    const d = this.doc, n = el('input.field.num', { type: 'number', min: 1, value: p ? p.n : Math.max(...this.P.map((x) => x.n)) + 1, disabled: !!p }), a = el('input.field', { value: p?.ans || '', spellcheck: false, placeholder: '예: ③ 또는 12' });
    const pics = el('div.ocirc', null, [...CIRC.slice(0, 5)].map((c) => el('button', { onclick: () => { a.value = a.value.includes(c) ? a.value.replace(c, '') : /[①-⑩]/.test(a.value) ? a.value + ',' + c : c; } }, c)));
    const save = async (set, drop) => { const j = await ask('/api/x/fix', { rel: d.rel, set, drop }); return !!j; }, num = () => Math.round(+n.value) || 0;
    const area = (key, msg) => { const no = num(); close(); this.ed.pickArea(msg, async (R, more) => { const seg = R.b.map((v) => +v.toFixed(1)), was = key === 'sol' && more ? this.P.find((x) => x.n === no)?.sol || [] : []; if (await save({ [no]: key === 'sol' ? { sol: [...was, [R.pg, ...seg]], ans: a.value } : { page: R.pg, box: seg, ans: a.value } })) toast(`${no}번의 ${key === 'sol' ? '해설' : '문제'} 자리를 바꿨어요.`); }, key === 'sol'); };
    const close = dialog({ title: p ? `${p.n}번 고치기` : '빠진 문제 넣기', width: 440, ok: p ? '저장' : null, body: el('div.form', null, p ? null : el('label', null, '번호'), p ? null : n, el('label', null, '정답'), el('div.lim', null, a, pics), el('label', null, '자리'), el('div.lim', null, el('button.pill', { onclick: () => area('box', '문제를 둘러싸 주세요') }, p ? '문제 자리 다시 잡기' : '문제 자리 잡기'), p ? el('button.pill', { onclick: () => area('sol', '해설을 둘러싸 주세요') }, '해설 자리 잡기') : null), p ? el('button.txt.danger', { onclick: async () => { if (await save({}, [p.n])) close(); } }, '이 문제 빼기') : null), onOk: () => save({ [num()]: { ans: a.value.trim() } }) });
  }
}

/** Which PDFs, what was found in them, and the test is made. */
export async function makeExam({ rel, title, docs, openDoc }) {
  const st = { rel, sol: null, key: null }; let n = 0, got = null, gen = 0, pg = 0;
  const pair = await api('/api/x/partners?rel=' + q(rel)).catch(() => ({ list: [] })), L = pair.list || []; st.sol = L.find((x) => x.role === 'sol')?.rel || null; st.key = L.find((x) => x.role === 'key')?.rel || null;
  const all = docs.filter((d) => !d.hwp && d.rel !== rel), pickOf = (k, none) => { const s = el('select.field', { onchange: () => { st[k] = s.value || null; look(); } }, el('option', { value: '' }, none), L.length ? el('optgroup', { label: '짝으로 보이는 문서' }, L.map((x) => el('option', { value: x.rel }, x.title))) : null, el('optgroup', { label: '모든 문서' }, all.filter((d) => !L.some((x) => x.rel === d.rel)).map((d) => el('option', { value: d.rel }, d.title)))); s.value = st[k] || ''; return s; };
  const sum = el('div.found'), pic = el('img', { alt: '찾은 자리' }), no = el('small'), view = el('div.look', null, pic, el('div.lookbar', null, iconBtn('BACK', '앞 쪽', () => show(pg - 1)), no, iconBtn('RIGHT', '다음 쪽', () => show(pg + 1))));
  const show = async (i) => { if (!got || i < 0 || i >= got.pages) return; pg = i; no.textContent = `${i + 1} / ${got.pages}쪽`; const me = ++n, r = await api('/api/x/look', { ...st, n: i, w: 760 }, { raw: true }).catch(() => null); if (!r || me !== n) return; const u = URL.createObjectURL(await r.blob()); pic.onload = () => URL.revokeObjectURL(u); pic.src = u; };
  const look = async () => {
    const me = ++gen; got = null; view.classList.add('wait'); sum.replaceChildren(el('span.spin'), '문제를 찾는 중…'); const j = await api('/api/x/find', st).catch((e) => ({ ok: false, msg: e.message })); if (me !== gen) return; view.classList.remove('wait'); if (!j.ok) { sum.replaceChildren(el('p.bad', null, j.msg)); return; } got = j;
    const say = (k, t, l) => el('div' + (l && l.length ? '.some' : ''), null, el('b', null, String(k)), el('small', null, t)), some = (l) => l.slice(0, 12).join(', ') + (l.length > 12 ? ` 외 ${l.length - 12}개` : '');
    sum.replaceChildren(el('div.cnt', null, say(j.n, '문제'), say(j.solutions, '해설', j.no_solution), say(j.answers, '정답', j.no_answer)), ...[!j.n ? '문제 번호를 찾지 못했어요. 글자가 없는 스캔 PDF일 수 있어요.' : null, j.missing.length ? `번호가 빠졌어요: ${some(j.missing)}` : null, j.n && j.no_solution.length && j.solutions ? `해설이 없는 문제: ${some(j.no_solution)}` : null, j.n && !j.solutions ? '해설을 찾지 못했어요. 해설 PDF를 골라 주세요.' : null, j.n && j.no_answer.length > j.n / 2 && j.solutions ? '서술형이라 정답 글자는 비워 둬요. 해설을 보고 채점하거나, 만든 뒤 정답을 직접 적을 수 있어요.' : null].filter(Boolean).map((t) => el('p', null, t))); if (j.n) show(j.problems[0]?.page || 0);
  };
  dialog({ title: '모의고사로 만들기', width: 860, cls: 'making', ok: '만들기', body: el('div.maker', null, el('div.form', null, el('label', null, '문제'), el('div.me', null, title), el('label', null, '해설'), pickOf('sol', '이 PDF 안에 있음'), el('label', null, '빠른 정답'), pickOf('key', '없음'), sum), view), onOk: async () => { if (!got?.n) return false; const j = await ask('/api/x/make', st); if (!j) return false; toast(j.new ? '한 문서로 합쳐 모의고사를 만들었어요. 원래 문서는 그대로예요.' : '모의고사 모드를 켰어요.'); await openDoc(j.rel); setTimeout(() => window.euler.ed.openRight('exam'), 250); } });
  look();
}
