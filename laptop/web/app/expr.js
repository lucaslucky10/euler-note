// A function of x typed as text ("x^2 - 3x + 2", "2sin(x)", "|x| / (x-1)"), ready to evaluate, and what is
// worth marking on its graph. Port of the tablet app's Expr.kt. Pure: no DOM.

const { abs, max } = Math;

/** Math.rint: to the nearest whole number, halves to the even one */
function rint(v) { const r = Math.round(v); return abs(v % 1) === 0.5 && r % 2 !== 0 ? r - 1 : r; }
function log10(v) { const l = Math.log10(v), r = Math.round(l); return 10 ** r === v ? r : l; }

const FUNCS = {
  sin: Math.sin, cos: Math.cos, tan: Math.tan,
  asin: Math.asin, acos: Math.acos, atan: Math.atan,
  arcsin: Math.asin, arccos: Math.acos, arctan: Math.atan,
  sinh: Math.sinh, cosh: Math.cosh, tanh: Math.tanh,
  sec: (v) => 1 / Math.cos(v), csc: (v) => 1 / Math.sin(v), cot: (v) => 1 / Math.tan(v),
  sqrt: Math.sqrt, cbrt: Math.cbrt, abs,
  ln: Math.log, log: log10, exp: Math.exp,
  floor: Math.floor, ceil: Math.ceil, sign: Math.sign,
  pi: (v) => v,
};
const NAMES = Object.keys(FUNCS).sort((a, b) => b.length - a.length);

function pow(p, q) {
  if (p < 0 && q !== rint(q)) {
    // (-8)^(1/3): a negative number to a fraction with an odd denominator has a real value
    for (let d = 3; d <= 9; d += 2) {
      const n = q * d;
      if (abs(n - rint(n)) < 1e-9) { const r = Math.pow(-p, q); return rint(n) % 2 === 0 ? r : -r; }
    }
    return NaN;
  }
  return Math.pow(p, q);
}

/** What parse() throws when the text is not a function of x; .message is Korean, for the user. */
export class BadExpr extends Error {}
const bad = (msg) => { throw new BadExpr(msg); };

const isDigit = (c) => /^\p{Nd}$/u.test(c);
const isLetter = (c) => /^\p{L}$/u.test(c);

// Nodes are plain functions x -> value.
const num = (v) => () => v;
const neg = (a) => (x) => -a(x);
const fn = (f, a) => (x) => f(a(x));
function bin(op, a, b) {
  switch (op) {
    case '+': return (x) => a(x) + b(x);
    case '-': return (x) => a(x) - b(x);
    case '*': return (x) => a(x) * b(x);
    case '/': return (x) => a(x) / b(x);
    default: return (x) => pow(a(x), b(x));
  }
}

class Parser {
  constructor(s) { this.s = s; this.i = 0; this.closingBar = false; }

  peek() { return this.i < this.s.length ? this.s[this.i] : ''; }

  parse() {
    const n = this.sum();
    if (this.i < this.s.length) bad(this.peek() === ')' ? '닫는 괄호가 더 많아요' : `'${this.peek()}' 을(를) 읽을 수 없어요`);
    return n;
  }

  sum() {
    let n = this.product();
    for (;;) {
      const c = this.peek();
      if (c !== '+' && c !== '-') return n;
      this.i++; n = bin(c, n, this.product());
    }
  }

  product() {
    let n = this.unary();
    for (;;) {
      const c = this.peek();
      if (c === '*' || c === '/') { this.i++; n = bin(c, n, this.unary()); }
      // 2x, x(x+1), 2sin(x), (x+1)(x-1): written next to each other means times
      else if (c === '(' || (c === '|' && !this.closingBar) || isLetter(c) || isDigit(c) || c === '.') n = bin('*', n, this.power());
      else return n;
    }
  }

  unary() {
    if (this.peek() === '-') { this.i++; return neg(this.unary()); }
    if (this.peek() === '+') { this.i++; return this.unary(); }
    return this.power();
  }

  power() {
    const base = this.atom();
    if (this.peek() !== '^') return base;
    this.i++;
    if (this.peek() === '-') { this.i++; return bin('^', base, neg(this.powerOperand())); }
    return bin('^', base, this.powerOperand());
  }

  powerOperand() {
    const b = this.atom();
    if (this.peek() !== '^') return b;
    this.i++;
    return bin('^', b, this.powerOperand());
  }

  atom() {
    const c = this.peek(), s = this.s;
    if (c === '(' || c === '|') {
      this.i++;
      const keep = this.closingBar; this.closingBar = c === '|';
      const n = this.sum();
      this.closingBar = keep;
      if (c === '(' && this.peek() !== ')') bad('괄호가 닫히지 않았어요');
      if (c === '|' && this.peek() !== '|') bad('절댓값 기호 | 가 닫히지 않았어요');
      this.i++;
      return c === '(' ? n : fn(abs, n);
    }
    if (isDigit(c) || c === '.') {
      const st = this.i;
      while (isDigit(this.peek()) || this.peek() === '.') this.i++;
      const v = Number(s.slice(st, this.i));
      return Number.isNaN(v) ? bad('숫자를 읽을 수 없어요') : num(v);
    }
    if (isLetter(c)) {
      const st = this.i;
      while (isLetter(this.peek())) this.i++;
      const word = s.slice(st, this.i);
      // the longest function name at the start; the rest is read again (so "xsin(x)" and "pix" work)
      const name = NAMES.find((n) => word.startsWith(n));
      if (!name) {
        this.i = st + 1;
        if (c === 'x') return (x) => x;
        if (c === 'e') return num(Math.E);
        return bad(`'${word}' 은(는) 모르는 이름이에요 (변수는 x 하나만 써요)`);
      }
      this.i = st + name.length;
      if (name === 'pi') return num(Math.PI);
      const f = FUNCS[name];
      // log2(x), log10(x)
      if (name === 'log' && isDigit(this.peek())) {
        const b0 = this.i;
        while (isDigit(this.peek())) this.i++;
        const base = Number(s.slice(b0, this.i));
        return fn((v) => Math.log(v) / Math.log(base), this.fnArg());
      }
      // sin^2(x)
      if (this.peek() === '^') {
        this.i++;
        let e;
        if (this.peek() === '-') { this.i++; e = neg(this.atom()); } else e = this.atom();
        return bin('^', fn(f, this.fnArg()), e);
      }
      return fn(f, this.fnArg());
    }
    return bad(c === '' ? '식이 끝나지 않았어요' : `'${c}' 을(를) 읽을 수 없어요`);
  }

  /** sin(x) or, without brackets, the next piece: sin x, sin 2x */
  fnArg() {
    if (this.peek() === '(') return this.atom();
    let n = this.power();
    while ((isLetter(this.peek()) && !NAMES.some((k) => this.s.startsWith(k, this.i))) || isDigit(this.peek())) n = bin('*', n, this.power());
    return n;
  }
}

const REPLACE = [['×', '*'], ['·', '*'], ['⋅', '*'], ['÷', '/'], ['−', '-'], ['–', '-'], ['π', 'pi'], ['√', 'sqrt'], ['²', '^2'], ['³', '^3'],
  ['**', '^'], [' ', ''], ['\t', ''], ['{', '('], ['}', ')'], ['[', '('], [']', ')']];

/** parse(text) -> { text, at(x) -> number (NaN where undefined) }; throws BadExpr (Korean message).
 *  "y = ..." and "f(x) = ..." are fine: only the right side counts. */
export function parse(raw) {
  const text = raw.trim();
  let s = text.slice(text.lastIndexOf('=') + 1).toLowerCase();
  for (const [a, b] of REPLACE) s = s.replaceAll(a, b);
  if (!s) bad('식을 적어 주세요');
  const root = new Parser(s).parse();
  return { text, at: (x) => { try { return root(x); } catch { return NaN; } } };
}

/** evaluate(text, x) -> number; throws BadExpr */
export function evaluate(text, x) { return parse(text).at(x); }

// ---- what is worth marking on a graph: where it crosses the axes and where it turns ----

const ok = Number.isFinite;

function bisect(f, a0, b0) {
  let a = a0, b = b0, fa = f(a);
  const fb = f(b);
  if (!ok(fa) || !ok(fb)) return null;
  if (fa === 0) return a;
  if (fb === 0) return b;
  if (fa * fb > 0) return null;
  for (let t = 0; t < 70; t++) {
    const m = (a + b) / 2, fm = f(m);
    if (!ok(fm)) return null;
    if (fa * fm <= 0) b = m; else { a = m; fa = fm; }
  }
  const x = (a + b) / 2;
  // a jump from one side of zero to the other (1/x, tan x) is not a zero
  const w = b0 - a0;
  if (abs(f(x)) > 1e-6 * max(1, abs(f(a0)) + abs(f(b0))) && abs(f(x - w * 1e-7) - f(x + w * 1e-7)) > 1e-3) return null;
  return x;
}

function clean(v) {
  // the searches stop within about 1e-8 of the true place: a value that close to a round one is it
  const r = rint(v * 1e5) / 1e5;
  return abs(v - r) < 5e-7 * max(1, abs(v)) ? (r === 0 ? 0 : r) : v;
}

function minimize(g, a0, b0) {
  let a = a0, b = b0;
  const r = 0.6180339887498949;
  let c = b - r * (b - a), d = a + r * (b - a), gc = g(c), gd = g(d);
  for (let t = 0; t < 80; t++) {
    if (gc < gd) { b = d; d = c; gd = gc; c = b - r * (b - a); gc = g(c); }
    else { a = c; c = d; gc = gd; d = a + r * (b - a); gd = g(d); }
  }
  return (a + b) / 2;
}

/** zeros(f, x0, x1, n = 1600) -> number[] ascending: where f is 0 (also where it only touches the axis) */
export function zeros(f, x0, x1, n = 1600) {
  const out = [], h = (x1 - x0) / n;
  let px = x0, py = f(px), ppy = NaN;
  for (let k = 1; k <= n; k++) {
    const x = x0 + h * k, y = f(x);
    if (ok(py) && ok(y)) {
      if (py === 0) out.push(px);
      else if (py * y < 0) { const z = bisect(f, px, x); if (z !== null) out.push(z); }
      else if (ok(ppy) && abs(py) < abs(ppy) && abs(py) <= abs(y) && abs(py) < 1e-2 * max(1, abs(ppy) + abs(y))) {
        // a dip towards zero without crossing: look for the lowest point of |f|
        const m = minimize((v) => abs(f(v)), px - h, x);
        if (abs(f(m)) < 1e-7) out.push(m);
      }
    }
    ppy = py; px = x; py = y;
  }
  if (ok(py) && py === 0) out.push(px);
  const res = [];
  for (const x of out.map(clean).sort((a, b) => a - b)) if (!res.length || abs(x - res[res.length - 1]) > h * 0.5) res.push(x);
  return res;
}

/** turns(f, x0, x1, n = 1600) -> { x, up }[] ascending: turning points (up = a peak, else a valley) */
export function turns(f, x0, x1, n = 1600) {
  const out = [], h = (x1 - x0) / n;
  let a = f(x0), b = f(x0 + h);
  for (let k = 2; k <= n; k++) {
    const x = x0 + h * k, c = f(x);
    if (ok(a) && ok(b) && ok(c)) {
      const up = b > a && b > c, down = b < a && b < c;
      if (up || down) {
        const xm = minimize(up ? (v) => -f(v) : f, x - 2 * h, x), ym = f(xm);
        // a real turn is smooth around its tip; a break (jump, pole) is not
        const e = h * 1e-3, l = f(xm - e), r = f(xm + e);
        if (ok(ym) && ok(l) && ok(r) && abs(ym) <= 4 * max(abs(a), abs(b), abs(c)) + 1e-9
          && abs(l - ym) < 1e-3 * max(1, abs(ym)) + abs(b - a) && abs(r - ym) < 1e-3 * max(1, abs(ym)) + abs(b - c)
          && xm > x0 + h * 0.5 && xm < x1 - h * 0.5) out.push({ x: clean(xm), up });
      }
    }
    a = b; b = c;
  }
  const seen = [];
  for (const p of out.sort((p, q) => p.x - q.x)) if (!seen.length || abs(p.x - seen[seen.length - 1].x) > h * 0.5) seen.push(p);
  // too many to be worth marking
  return seen.length > 60 ? [] : seen;
}

/** intersections(a, b, x0, x1) -> { x, y }[]: where two parsed functions meet ([] when more than 40) */
export function intersections(a, b, x0, x1) {
  const xs = zeros((x) => a.at(x) - b.at(x), x0, x1);
  return xs.length <= 40 ? xs.map((x) => ({ x, y: clean(a.at(x)) })).filter((p) => ok(p.y)) : [];
}

/** points(fns, x0, x1) -> { x, y, kind, fn, fn2 }[]: all marked points in the window x0..x1.
 *  fns = parsed functions (null = skip); kind "zero" | "yint" | "max" | "min" | "cross"; fn, fn2 = indices into
 *  fns (fn2 is -1 unless "cross"). "yint" is left out where a zero or a turning point already sits. */
export function points(fns, x0, x1) {
  const out = [];
  fns.forEach((f, i) => {
    if (!f) return;
    const zs = zeros(f.at, x0, x1);
    if (zs.length <= 40) for (const z of zs) out.push({ x: z, y: 0, kind: 'zero', fn: i, fn2: -1 });
    const y0 = f.at(0), ts = turns(f.at, x0, x1);
    if (x0 <= 0 && x1 >= 0 && ok(y0) && !zs.some((z) => abs(z) < 1e-9) && !ts.some((t) => abs(t.x) < 1e-9)) {
      out.push({ x: 0, y: clean(y0), kind: 'yint', fn: i, fn2: -1 });
    }
    for (const t of ts) {
      const y = clean(f.at(t.x));
      if (ok(y)) out.push({ x: t.x, y, kind: t.up ? 'max' : 'min', fn: i, fn2: -1 });      // (not in a hole: sin(x)/x at 0)
    }
  });
  for (let i = 0; i < fns.length; i++) {
    for (let j = i + 1; j < fns.length; j++) {
      if (fns[i] && fns[j]) for (const p of intersections(fns[i], fns[j], x0, x1)) out.push({ ...p, kind: 'cross', fn: i, fn2: j });
    }
  }
  return out;
}

/** formatNum(v) -> "1.5", "−0.25", "3.1416": short, without a trailing ".0", with a real minus sign */
export function formatNum(v) {
  if (!ok(v)) return '?';
  const a = abs(v);
  let s;
  if (a !== 0 && (a >= 1e6 || a < 1e-4)) s = v.toExponential(2).replace(/e\+(\d)$/, 'e$1');
  else {
    const d = a >= 100 ? 2 : 4;
    s = (Math.round(Number(a + 'e' + d)) / 10 ** d).toFixed(d).replace(/\.?0+$/, '');      // halves up, as written in decimal
    if (v < 0) s = '-' + s;
  }
  return s.replaceAll('-', '−');
}
