"""모의고사: a PDF of problems and answers (or two or three PDFs) becomes a test that can be taken.

- find():   the problems, answers and solutions, located by exam_engine.py (from the text and the layout of
            the pages: nothing is sent anywhere). partners() guesses which document holds the solutions.
- make():   one PDF keeps its place and gets a description beside it; several are joined into a new one, and
            the handwriting already on them comes along.
- fix():    an answer, a place or a whole problem put right by hand.
- judge():  a written answer against the key: True / False / None (cannot be told: look at the solution).
- wrong():  the wrong problems on fresh paper, as a test of their own.

What was done with a test is kept in the shared marks (desk.Meta), so both devices show the same:
  X:<rel>#<n> = "o" | "x"    Y:<rel>#<n> = the answer given    N:<rel>#<n> = a remark on the answer
  E:<rel> = {"s": started (ms) or 0, "u": used before that (ms), "lim": minutes or 0, "done": ms or 0, "only": [n] or null}
  H:<rel>#<ms> = {"o", "x", "n", "u"}  (a finished try)
Page numbers start at 0 here.
"""
import asyncio
import base64
import json
import logging
import os
import re
import threading
import time
from difflib import SequenceMatcher
from fractions import Fraction

import pymupdf
from aiohttp import web

import exam_engine
import pdfstore
import sync as syncmod

log = logging.getLogger("mock")
SOL = re.compile(r"해\s*설|풀\s*이(?!\s*집)|답\s*지|solution", re.I)
KEY = re.compile(r"빠른\s*정답|정답\s*표|^정답|[_\s\-(\[]정답(?!.*해설)", re.I)
PROB = re.compile(r"문제\s*지|문제\s*집|문제|시험지|학생용|모의고사")
CIRC = "①②③④⑤⑥⑦⑧⑨⑩"


# ---- answers ---------------------------------------------------------------------------------------
def _tidy(s):
    s = str(s or "").strip()
    for i, c in enumerate(CIRC):
        s = s.replace(c, f" {i + 1} ")
    s = re.sub(r"(?<=\d)\s*번", " ", s).replace("，", ",").replace("−", "-").replace("–", "-")
    return re.sub(r"\s+", " ", s).strip()


def kind(ans):
    """choice: picked from ①..⑤   short: compared as text   essay: only the solution can tell"""
    a = str(ans or "").strip()
    if not a:
        return "essay"
    if re.fullmatch(rf"[{CIRC}](?:\s*[,，]?\s*[{CIRC}])*", a):
        return "choice"
    return "short" if len(a) <= 24 else "essay"


def _num(s):
    s = re.sub(r"\s+", "", s)
    try:
        return Fraction(s)
    except (ValueError, ZeroDivisionError):
        return None


def judge(given, ans):
    g, a = _tidy(given), _tidy(ans)
    if not g or not a or kind(ans) == "essay":
        return None
    if kind(ans) == "choice":
        return sorted(re.findall(r"\d+", g)) == sorted(re.findall(r"\d+", a))
    x, y = _num(g), _num(a)
    if x is not None and y is not None:
        return x == y
    flat = lambda s: re.sub(r"[\s$\\{}()]", "", s).casefold()      # noqa: E731
    return True if flat(g) == flat(a) else (False if y is not None else None)


# ---- finding ---------------------------------------------------------------------------------------
def stem(title):
    t = re.sub(r"\s\(\d+\)$", "", title)
    t = re.sub(r"빠른\s*정답|정답\s*(?:및|과|\+)?\s*해설|해설\s*(?:지|완성)?|풀이\s*(?:지|집)?|답\s*지|정답|문제\s*(?:지|집)?|학생용|필기", "", t)
    return re.sub(r"[\s_\-\[\]().,+~]+", "", t).casefold()


def partners(desk, rel, title_of):
    """Documents that look like the solutions / the answer table of this one, best first."""
    me, tail = title_of(rel), re.search(r"\((\d+)\)$", title_of(rel))
    base = stem(me)
    out = []

    def words(r):
        try:
            t = re.sub(r"[^가-힣A-Za-z]+", "", " ".join(desk.page_texts(r)[:40]))        # (some PDFs have no spaces)
            return {t[i:i + 5] for i in range(len(t) - 4)}
        except Exception:
            return set()
    mine = None
    for d in desk.library()["docs"]:
        t = d["title"]
        if d["rel"] == rel or d["hwp"] or not (SOL.search(t) or KEY.search(t)):
            continue
        s = SequenceMatcher(None, base, stem(t)).ratio()
        if s < 0.72 or re.findall(r"\d+", base) != re.findall(r"\d+", stem(t)):
            continue
        tl = re.search(r"\((\d+)\)$", t)
        if d["here"]:                             # (1회 모의고사_해설 of which subject? what they say tells)
            mine = mine or words(rel)
            w = words(d["rel"])
            s += min(0.6, 6 * len(mine & w) / max(1, min(len(mine), len(w))))
        s += 0.05 if (tl and tl.group(1)) == (tail and tail.group(1)) else 0
        out.append({"rel": d["rel"], "title": t, "role": "key" if KEY.search(t) and not re.search("해설|풀이", t) else "sol", "score": round(s, 3)})
    return sorted(out, key=lambda o: -o["score"])[:8]


def report(problems, pages):
    ns = [p["n"] for p in problems]
    return {"n": len(ns), "pages": pages, "answers": sum(1 for p in problems if p.get("ans")), "solutions": sum(1 for p in problems if p.get("sol")),
            "choice": sum(1 for p in problems if kind(p.get("ans")) == "choice"),
            "missing": sorted(set(range(min(ns), max(ns) + 1)) - set(ns))[:60] if ns else [],
            "no_answer": [p["n"] for p in problems if not p.get("ans")], "no_solution": [p["n"] for p in problems if not p.get("sol")],
            "long": [p["n"] for p in problems if sum(s[4] - s[2] for s in p.get("sol") or []) > 3000]}


class Mock:
    def __init__(self, host, pages):
        self.host, self.desk, self.lib, self.sc = host, host.desk, host.lib, pages
        self.last = None                 # (what was asked, what was found): making it right after looking costs nothing
        self.lock = threading.Lock()

    # ---- making
    def find(self, rel, sol=None, key=None, plan=None, split=None, title=None):
        D = self.desk
        src = [D.view_pdf(r) if r else None for r in (rel, sol, key)]
        ask = json.dumps([[r and [r, D.doc_key(p)] for r, p in zip((rel, sol, key), src)], plan, split, title], sort_keys=True)
        with self.lock:
            if self.last and self.last[0] == ask:
                return self.last[1]
            M = exam_engine
            try:
                with self.lib.draw:
                    doc, exam, info, lay = M.build(src[0], src[1], src[2], plan=plan or {}, title=title, split=split, log=lambda *a, **k: None)
                    data = doc.tobytes(garbage=3, deflate=True, use_objstms=0)
                    sizes = [[round(p.rect.width, 1), round(p.rect.height, 1)] for p in doc]
                    doc.close()
                    with pymupdf.open(src[0]) as one:
                        np_ = len(one)
                        plain = all(not p.rotation and p.cropbox == p.mediabox for p in one)
                    nk = 0
                    if key:
                        with pymupdf.open(src[2]) as k:
                            nk = len(k)
            except SystemExit as e:
                raise ValueError(str(e)) from None
            got = {"exam": exam, "data": data, "sizes": sizes, "at": [0, np_ + nk, np_], "plain": plain and not sol and not key}
            self.last = (ask, got)
            return got

    def preview(self, rel, **k):
        from desk import title_of
        got = self.find(rel, **k)
        return {"ok": True, **report(got["exam"]["problems"], len(got["sizes"])), "title": title_of(rel),
                "problems": [{"n": p["n"], "title": p["title"], "page": p["page"], "ans": p["ans"], "sol": len(p["sol"])} for p in got["exam"]["problems"]]}

    def preview_png(self, rel, n, width=900, **k):
        """Page n of what make() would give, with the places found: problems blue, solutions green."""
        got = self.find(rel, **k)
        with self.lib.draw, pymupdf.open(stream=got["data"], filetype="pdf") as doc:
            return self._boxes(doc, got["exam"]["problems"], n, width)

    def boxes_png(self, rel, n, width=900):
        e = self.load(rel)
        with self.lib.draw, pymupdf.open(self.desk.view_pdf(rel)) as doc:
            one = pymupdf.open()
            one.insert_pdf(doc, from_page=n, to_page=n)
            try:
                return self._boxes(one, e["problems"], n, width, at=0)
            finally:
                one.close()

    @staticmethod
    def _boxes(doc, problems, n, width, at=None):
        page = doc[n if at is None else at]
        for p in problems:
            for pg, *b in ([[p["page"], *p["box"]]] if p.get("box") else []) + [list(m) for m in p.get("more") or []]:
                if pg == n:
                    page.draw_rect(pymupdf.Rect(b), color=(.15, .35, .95), width=1.2)
                    page.insert_text((b[0] + 2, b[1] + 9), f"{p['n']}", fontsize=10, color=(.1, .2, .95))
            for pg, *b in p.get("sol") or []:
                if pg == n:
                    page.draw_rect(pymupdf.Rect(b), color=(0, .6, .25), width=1.2)
                    page.insert_text((b[2] - 24, b[1] + 9), f"S{p['n']}", fontsize=10, color=(0, .5, .2))
        z = width / page.rect.width
        return page.get_pixmap(matrix=pymupdf.Matrix(z, z), alpha=False).tobytes("jpeg", 82)

    def make(self, rel, sol=None, key=None, plan=None, split=None, title=None, name=None, told=None):
        """-> (rel of the test, whether it is a new document, its report)
        told: {n: {"page", "box", "ans", "sol"}}: the places, given by hand (a scan has no text to search);
        pages count through all the documents one after the other."""
        from desk import NOTES, clean_name, title_of
        got = self.find(rel, sol=sol, key=key, plan=plan, split=split, title=title)
        problems = got["exam"]["problems"]
        if told:
            e = {"problems": [] if told.get("only") else problems}
            problems = self._change(e, {k: v for k, v in told.items() if k != "only"})
        if not problems:
            raise ValueError("문제를 찾지 못했어요. 글자가 없는 스캔 PDF이거나 문제 번호가 특이한 문서일 수 있어요.")
        D = self.desk
        if got["plain"] and not name:
            self.save(rel, {"v": 3, "title": got["exam"].get("title") or title_of(rel), "problems": problems})
            return rel, False, report(problems, len(got["sizes"]))
        t = clean_name(name or (re.sub(r"[\s_\-]*(?:\[?문제\s*(?:지|집)?\]?)(?=\s*(?:\(\d+\))?$)", "", title_of(rel)).strip() or title_of(rel)) + " 모의고사")
        p = D.unique(t + ".pdf")
        with open(p + ".part", "wb") as f:
            f.write(got["data"])
        os.replace(p + ".part", p)
        new = NOTES + "/" + os.path.basename(p)
        ink, now = {}, int(time.time() * 1000)
        for r, at in zip((rel, sol, key), got["at"]):
            for i, s in enumerate(self.sc.strokes(r) if r else []):
                k = f"m{now:x}{at:x}-{i:x}"
                ink[k] = {**s, "id": k, "pg": s.get("pg", 0) + at, "m": now}
                if s.get("src"):
                    self._image(r, p, s["src"])
        if ink:
            self.lib.merge_ann(D.doc_id(new), {"strokes": ink})
        self.save(new, {"v": 3, "title": got["exam"].get("title") or t, "problems": problems})
        return new, True, report(problems, len(got["sizes"]))

    def _image(self, rel, path, src):
        a = os.path.join(os.path.dirname(self.desk.path(rel)), ".sidetab", "img", os.path.basename(src))
        b = os.path.join(os.path.dirname(path), ".sidetab", "img", os.path.basename(src))
        if os.path.isfile(a) and not os.path.isfile(b):
            os.makedirs(os.path.dirname(b), exist_ok=True)
            with open(a, "rb") as f, open(b, "wb") as g:
                g.write(f.read())

    # ---- what is kept beside the PDF
    def _file(self, rel):
        return self.desk.side(self.desk.path(rel), ".exam.json")

    def load(self, rel):
        try:
            with open(self._file(rel), encoding="utf-8") as f:
                e = json.load(f)
        except (OSError, ValueError):
            e = {}
        if not e.get("problems"):
            raise ValueError("이 문서는 아직 모의고사가 아니에요.")
        return e

    def save(self, rel, e):
        e["problems"].sort(key=lambda p: p["n"])
        e["size"] = os.path.getsize(self.desk.view_pdf(rel))
        e["m"] = int(time.time() * 1000)
        f = self._file(rel)
        os.makedirs(os.path.dirname(f), exist_ok=True)
        with open(f + ".part", "w", encoding="utf-8") as g:
            json.dump(e, g, ensure_ascii=False, separators=(",", ":"))
        os.replace(f + ".part", f)

    def fix(self, rel, change, drop=()):
        """change: {n: {"ans", "title", "page", "y", "box", "sol"}} -- a number that is not there yet is a new problem."""
        e = self.load(rel)
        self._change(e, change, drop)
        self.save(rel, e)
        return e["problems"]

    @staticmethod
    def _change(e, change, drop=()):
        by = {p["n"]: p for p in e["problems"]}
        for n, c in (change or {}).items():
            n = int(n)
            p = by.setdefault(n, {"n": n, "title": f"{n}번", "page": 0, "y": 0.0, "ans": "", "sol": []})
            for k in ("ans", "title"):
                if k in c:
                    p[k] = str(c[k] or "").strip()[:200]
            if "page" in c:
                p["page"] = max(0, int(c["page"]))
            if "group" in c:
                p["group"] = int(c["group"] or 0)
            if c.get("box"):
                p["box"] = [round(float(v), 1) for v in c["box"]][:4]
                p["y"] = p["box"][1]
                p.pop("more", None)
            elif "y" in c:
                p["y"] = round(float(c["y"]), 1)
            if "sol" in c:
                p["sol"] = [[int(s[0]), *[round(float(v), 1) for v in s[1:5]]] for s in c["sol"] or []]
            if c.get("more"):
                p["more"] = [[int(s[0]), *[round(float(v), 1) for v in s[1:5]]] for s in c["more"]]
        e["problems"] = [p for p in by.values() if p["n"] not in {int(n) for n in drop or ()}]
        if not e["problems"]:
            raise ValueError("문제가 하나도 남지 않아요.")
        return e["problems"]

    def forget(self, rel):
        """No test any more: the PDF and its handwriting stay."""
        with open(self._file(rel), "w", encoding="utf-8") as f:
            json.dump({"none": os.path.getsize(self.desk.view_pdf(rel))}, f)

    # ---- where a problem is
    def area(self, problems, p, sizes):
        """The problem with the room under it, where its solution is written: [[page, x0, y0, x1, y1]]"""
        W, H = sizes[p["page"]]
        b = p.get("box") or [0, p["y"], W, H]
        segs = [[p["page"], *b]] + [list(s) for s in p.get("more") or []]
        for s in segs:
            w, h = sizes[s[0]]
            two = s[3] - s[1] < w * 0.56
            s[1], s[3] = (max(0, s[1] - 6), min(w, s[3] + 6)) if two else (0, w)
            below = [q["y"] for q in problems if q is not p and q["page"] == s[0] and q["y"] > s[2] + 4
                     and (not two or not q.get("box") or (q["box"][0] < s[3] - 8 and q["box"][2] > s[1] + 8))]
            s[2], s[4] = max(0, s[2] - 4), max(s[4], min(below, default=h - 24) - 3)
        return segs

    def _pieces(self, rel, segs, width, ink):
        return [self.sc.picture(rel, s[0], width, s[1:], ink) for s in segs]

    # ---- the wrong ones again
    def wrong(self, rel, ns, name=None):
        from desk import NOTES, clean_name, title_of
        e = self.load(rel)
        ps = [p for p in e["problems"] if p["n"] in set(ns)]
        if not ps:
            raise ValueError("모을 문제가 없어요.")
        D = self.desk
        W, H, L = 595.0, 842.0, 42.0
        out, probs = pymupdf.open(), []
        with self.lib.draw, pymupdf.open(D.view_pdf(rel)) as src:
            sizes = [[p.rect.width, p.rect.height] for p in src]

            def put(page, seg, y):
                r = pymupdf.Rect(*seg[1:]) & src[seg[0]].rect
                k = min((W - 2 * L) / r.width, 1.25, (H - y - 30) / r.height)
                t = pymupdf.Rect(L, y, L + r.width * k, y + r.height * k)
                page.show_pdf_page(t, src, seg[0], clip=r)
                return t
            for p in ps:
                sw, sh = sizes[p["page"]]
                nxt = min((q["y"] for q in e["problems"] if q["page"] == p["page"] and q["y"] > p["y"] + 4), default=sh - 20)
                segs = [[p["page"], *(p.get("box") or [0, p["y"], sw, nxt])]] + [list(s) for s in p.get("more") or []]
                h = next((q for q in e["problems"] if q["n"] == p.get("group") and q.get("box")), None)
                if h:
                    segs = [[h["page"], *h["box"]]] + [list(s) for s in h.get("more") or []] + segs
                page, y, first = out.new_page(width=W, height=H), 40.0, None
                for s in segs:
                    if y > 80 and (s[4] - s[2]) * min((W - 2 * L) / max(1, s[3] - s[1]), 1.25) > H - y - 60:
                        page, y = out.new_page(width=W, height=H), 40.0
                    t = put(page, s, y)
                    first = first or [page.number, t]
                    y = t.y1 + 8
                y += 14
                while y < H - 40:
                    page.draw_line((L, y), (W - L, y), color=(.8, .83, .88), width=.6)
                    y += 22.68
                probs.append({"n": p["n"], "title": p["title"], "page": first[0], "y": round(first[1].y0, 1),
                              "box": [round(v, 1) for v in first[1]], "ans": p.get("ans", ""), "sol": []})
            page, y = None, 0
            for p, q in zip(ps, probs):
                for s in p.get("sol") or []:
                    k = min((W - 2 * L) / max(1, s[3] - s[1]), 1.25)
                    if page is None or y + min((s[4] - s[2]) * k, H - 90) > H - 30:
                        page, y = out.new_page(width=W, height=H), 40.0
                    page.insert_text((L, y), f"{p['n']}", fontsize=11, color=(.2, .4, .9))
                    t = put(page, s, y + 5)
                    q["sol"].append([page.number, *[round(v, 1) for v in t]])
                    y = t.y1 + 26
            data = out.tobytes(garbage=4, deflate=True, use_objstms=0)
            out.close()
        t = clean_name(name or re.sub(r"\s*(?:오답노트|모의고사)$", "", title_of(rel)) + " 오답노트")
        path = D.unique(t + ".pdf")
        with open(path, "wb") as f:
            f.write(data)
        new = NOTES + "/" + os.path.basename(path)
        self.save(new, {"v": 3, "title": t, "from": rel, "problems": probs})
        return new, len(probs)


def attach(app, host, pages):
    d, m = host.desk, Mock(host, pages)
    host.mock = m
    J = web.json_response
    loop = asyncio.get_running_loop

    async def run(fn, *a, **k):
        return await loop().run_in_executor(host.pool, lambda: fn(*a, **k))

    def guarded(fn):
        async def h(request):
            try:
                return await fn(request)
            except (LookupError, ValueError, KeyError, FileNotFoundError, RuntimeError, pdfstore.NotesUnreadable) as e:
                return J({"ok": False, "msg": str(e) or type(e).__name__})
        return h

    async def here(rel):
        rel = syncmod.safe_rel(rel)
        if not d.here(rel):
            await d.fetch(rel)
        return rel

    async def what(b):
        return {"rel": await here(b["rel"]), "sol": await here(b["sol"]) if b.get("sol") else None, "key": await here(b["key"]) if b.get("key") else None,
                "plan": b.get("plan") or None, "split": int(b["split"]) if b.get("split") else None, "title": b.get("title") or None}

    async def put(changes):
        delta = d.meta.put(changes)
        if delta:
            await d.send_tabs({"t": "meta", "m": delta})
            await d.to_apps({"t": "meta", "m": delta})

    async def changed(rel):
        await d.to_apps({"t": "exam", "rel": rel})
        await d.send_tabs({"t": "exam", "rel": rel})

    async def partner(r):
        from desk import title_of
        return J({"ok": True, "list": await run(partners, d, syncmod.safe_rel(r.query["rel"]), title_of)})

    async def find(r):
        return J(await run(m.preview, **await what(await r.json())))

    async def look(r):
        b = await r.json()
        return web.Response(body=await run(m.preview_png, n=int(b.get("n", 0)), width=min(1600, int(b.get("w", 900))), **await what(b)), content_type="image/jpeg")

    async def boxes(r):
        return web.Response(body=await run(m.boxes_png, await here(r.query["rel"]), int(r.query["n"]), min(1600, int(r.query.get("w", 900)))), content_type="image/jpeg")

    async def make(r):
        b = await r.json()
        w = await what(b)
        rel, new, rep = await run(m.make, name=b.get("name") or None, told=b.get("told") or None, **w)
        if new:
            f = d.meta.get("M:" + w["rel"])
            if f:
                await put({"M:" + rel: f})
            await d.send_tabs({"t": "changed"})
        await changed(rel)
        d.lib_changed()
        log.info("test %s: %s", rel, {k: v for k, v in rep.items() if isinstance(v, int)})
        return J({"ok": True, "rel": rel, "new": new, **rep})

    async def get(r):
        rel = await here(r.query["rel"])
        e = await run(m.load, rel)
        mt = lambda k: d.meta.live(f"{k}:{rel}#")                # noqa: E731
        return J({"ok": True, "rel": rel, "title": e.get("title", ""), "problems": [{**p, "kind": kind(p.get("ans"))} for p in e["problems"]],
                  "marks": mt("X"), "given": mt("Y"), "notes": mt("N"), "run": d.meta.get("E:" + rel), "tries": mt("H")})

    async def fix(r):
        b = await r.json()
        rel = await here(b["rel"])
        ps = await run(m.fix, rel, b.get("set") or {}, b.get("drop") or [])
        await changed(rel)
        return J({"ok": True, "problems": ps})

    async def forget(r):
        rel = await here((await r.json())["rel"])
        await run(m.forget, rel)
        await changed(rel)
        return J({"ok": True})

    async def wrong(r):
        b = await r.json()
        rel = await here(b["rel"])
        ns = b.get("ns") or [int(n) for n, v in d.meta.live(f"X:{rel}#").items() if v == "x"]
        new, n = await run(m.wrong, rel, ns, b.get("name"))
        f = d.meta.get("M:" + rel)
        if f:
            await put({"M:" + new: f})
        await d.send_tabs({"t": "changed"})
        d.lib_changed()
        return J({"ok": True, "rel": new, "n": n})

    async def submit(r):
        """The end of a try: what can be told from the answers alone is marked."""
        b = await r.json()
        rel = await here(b["rel"])
        e = await run(m.load, rel)
        now = int(time.time() * 1000)
        st = dict(d.meta.get("E:" + rel) or {})
        used = int(st.get("u", 0)) + (now - st["s"] if st.get("s") else 0)
        if st.get("lim"):
            used = min(used, st["lim"] * 60000)
        only = set(st.get("only") or [p["n"] for p in e["problems"]])
        given, ch, left = d.meta.live(f"Y:{rel}#"), {}, []
        o = x = 0
        for p in e["problems"]:
            if p["n"] not in only:
                continue
            v = judge(given.get(str(p["n"])), p.get("ans"))
            if v is None and kind(p.get("ans")) == "choice" and not given.get(str(p["n"])):
                v = False if given else None               # (nothing typed at all: the answers are on the paper)
            if v is None:
                left.append(p["n"])
            else:
                ch[f"X:{rel}#{p['n']}"] = "o" if v else "x"
                o, x = o + v, x + (not v)
        ch[f"E:{rel}"] = {"s": 0, "u": used, "lim": st.get("lim", 0), "done": now, "only": st.get("only")}
        ch[f"H:{rel}#{now}"] = {"o": o, "x": x, "n": len(only), "u": used}
        await put(ch)
        return J({"ok": True, "o": o, "x": x, "left": left, "used": used})

    def gather(rel, n):
        """A problem, and pictures: the text it shares, the problem with what is written at it, its solution."""
        e = m.load(rel)
        p = next((q for q in e["problems"] if q["n"] == n), None)
        if p is None:
            raise ValueError(f"{n}번 문제가 없어요.")
        with host.lib.draw:
            sizes = [[q.rect.width, q.rect.height] for q in host.lib._doc(d.view_pdf(rel))]
        h = next((q for q in e["problems"] if q["n"] == p.get("group") and q.get("box")), None)
        text = m._pieces(rel, [[h["page"], *h["box"]], *(h.get("more") or [])], 1000, False) if h else []
        return p, text, m._pieces(rel, m.area(e["problems"], p, sizes), 1100, True), m._pieces(rel, (p.get("sol") or [])[:5], 900, False)

    async def problem(r):
        rel, n = await here(r.query["rel"]), int(r.query["n"])
        p, text, mine, sol = await run(gather, rel, n)
        b64 = lambda l: [base64.b64encode(x).decode() for x in l]         # noqa: E731
        return J({"ok": True, "rel": rel, "problem": p, "kind": kind(p.get("ans")), "given": d.meta.get(f"Y:{rel}#{n}"), "mark": d.meta.get(f"X:{rel}#{n}"),
                  "note": d.meta.get(f"N:{rel}#{n}"), "shared": b64(text), "mine": b64(mine), "solution": b64(sol)})

    g, p_ = app.router.add_get, app.router.add_post
    for path, fn in (("partners", partner), ("boxes", boxes), ("get", get), ("problem", problem)):
        g("/api/x/" + path, guarded(fn))
    for path, fn in (("find", find), ("look", look), ("make", make), ("fix", fix), ("forget", forget), ("wrong", wrong), ("submit", submit)):
        p_("/api/x/" + path, guarded(fn))
