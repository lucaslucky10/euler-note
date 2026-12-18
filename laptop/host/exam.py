"""모의고사 모드: which problem is where in a workbook PDF, its answer, and where its solution is.

The tablet app asks for this once per PDF (`POST /api/exam`) and keeps the answer beside the PDF, so
"답 보기 / 해설 보기" work without a computer afterwards.

The format a workbook has to follow ("오일러 노트 모의고사 형식"), either of:

1. Bookmarks in the PDF (what LaTeX's hyperref / bookmark packages, Word and 한글 headings make):
     `N. 제목`               -> problem N starts where the bookmark points
     `해설 N. 제목`          -> its solution starts there (also `풀이 N`, `정답 N`, `해설 N번`)
     `정답` / `빠른 정답`     -> a page of lines `N. 답` (the answers; optional)
   A solution runs from its bookmark to the next solution's bookmark, down the columns of the page
   (two columns are noticed from where the bookmarks point).

2. A file `<PDF 이름>.exam.json` beside the PDF, for PDFs without such bookmarks (pages count from 1):
     {"problems": [{"n": 1, "page": 3, "ans": "13", "sol_page": 73}, ...]}
   optional per problem: "title", "y" (top of the problem, points from the top of its page),
   "sol_y", "sol_end_page".

What comes out (pages from 0, y in PDF points from the top of the page):
  {"ok": true, "v": 1, "problems": [{"n", "title", "page", "y", "ans", "sol": [[page, x0, y0, x1, y1], ...]}]}
"""
import json
import os
import re

import pymupdf

V = 1
_PROB = re.compile(r"^\s*(?:문제\s*)?(\d{1,3})\s*(?:번|[.)]|$)\s*(.*)$")
_SOL = re.compile(r"^\s*(?:해설|풀이|정답\s*과?\s*해설|정답)\s*(\d{1,3})\s*(?:번|[.)]|$)\s*(.*)$")
_ANS_PAGE = re.compile(r"^\s*(?:빠른\s*)?정답(?:\s*표)?\s*$")
_ANS_LINE = re.compile(r"^\s*(\d{1,3})\s*[.)]\s*(\S.{0,23}?)\s*$")


def _content_box(page, clip):
    """The part of `clip` that has anything in it (text, pictures, lines), a little padded."""
    box = None
    for b in page.get_text("blocks", clip=clip):
        r = pymupdf.Rect(b[:4]) & clip
        if not r.is_empty:
            box = r if box is None else box | r
    try:
        for d in page.get_drawings():
            r = pymupdf.Rect(d["rect"]) & clip
            if not r.is_empty and r.height < clip.height * 0.95:
                box = r if box is None else box | r
    except Exception:
        pass
    if box is None:
        return None
    box = pymupdf.Rect(max(clip.x0, box.x0 - 10), max(clip.y0, box.y0 - 6), min(clip.x1, box.x1 + 10), min(clip.y1, box.y1 + 6))
    return box if box.height > 4 else None


def _margins(doc, pages):
    """Top and bottom of the body on those pages: running heads and page numbers (text that sits at
    the same height on most pages) are left out."""
    tops, bots = [], []
    for i in pages[:12]:
        p = doc[i]
        h = p.rect.height
        blocks = p.get_text("blocks")
        tops.append([b[3] for b in blocks if b[3] < h * 0.13])
        bots.append([b[1] for b in blocks if b[1] > h * 0.87])
    need = max(2, len(tops) * 0.6)

    def common(per_page, pick):
        ys = [y for l in per_page for y in l]
        ok = [y for y in ys if sum(1 for l in per_page if any(abs(v - y) <= 3 for v in l)) >= need]
        return pick(ok) if ok else None
    top, bot = common(tops, max), common(bots, min)
    return (top + 3 if top else None), (bot - 3 if bot else None)


def _from_bookmarks(doc):
    toc = doc.get_toc(simple=False)
    probs, sols, ans_at = {}, {}, None
    for lvl, title, pno, dest in toc:
        if pno < 1 or pno > len(doc):
            continue
        page = doc[pno - 1]
        to = dest.get("to") if isinstance(dest, dict) else None
        # a bookmark's target is in PDF coordinates (from the bottom of the page)
        x = float(to.x) if to is not None else 0.0
        y = page.rect.height - float(to.y) if to is not None and to.y > 0 else 0.0
        y = min(max(y, 0.0), page.rect.height)
        m = _SOL.match(title)
        if m:
            sols.setdefault(int(m.group(1)), (pno - 1, x, y))
            continue
        if _ANS_PAGE.match(title):
            if ans_at is None:
                ans_at = pno - 1
            continue
        m = _PROB.match(title)
        if m and not sols:              # (numbered headings after the solutions began are not problems)
            probs.setdefault(int(m.group(1)), (pno - 1, y, m.group(2).strip()))
    if len(probs) < 2:
        return None
    out = [{"n": n, "title": t, "page": pg, "y": round(y, 1), "ans": "", "sol": []} for n, (pg, y, t) in sorted(probs.items())]

    # ---- the answers: a page of "N. 답" lines
    answers = {}
    if ans_at is not None:
        first_sol = min((s[0] for s in sols.values()), default=len(doc))
        for i in range(ans_at, min(len(doc), max(ans_at + 1, first_sol + 1), ans_at + 6)):
            for b in doc[i].get_text("blocks"):
                for line in b[4].split("\n"):
                    m = _ANS_LINE.match(line)
                    if m and int(m.group(1)) in probs:
                        answers.setdefault(int(m.group(1)), m.group(2))

    # ---- the solutions: from each bookmark to the next, down the columns
    if sols:
        order = sorted(sols.items(), key=lambda kv: (kv[1][0], _col(doc, kv[1]), kv[1][2]))
        pages = sorted({s[0] for s in sols.values()})
        two = any(s[1] > doc[s[0]].rect.width * 0.42 for s in sols.values())
        top, bot = _margins(doc, list(range(pages[0], len(doc))))
        for k, (n, (pg, x, y)) in enumerate(order):
            end = order[k + 1][1] if k + 1 < len(order) else (len(doc) - 1, 1e9, 1e9)
            segs = _flow(doc, (pg, x, y), end, two, top, bot)
            for p in out:
                if p["n"] == n:
                    p["sol"] = segs
                    if not answers.get(n):
                        a = _answer_in(doc, segs)
                        if a:
                            answers[n] = a
    for p in out:
        p["ans"] = answers.get(p["n"], "")
    return out


def _col(doc, s):
    return 1 if s[1] > doc[s[0]].rect.width * 0.42 else 0


def _flow(doc, start, end, two, top, bot):
    """The column pieces from `start` up to `end` (both (page, x, y)), each trimmed to what is in it."""
    segs = []
    pg, col = start[0], (_col(doc, start) if two else 0)
    y = max(0.0, start[2] - 4)
    epg, ecol, ey = end[0], (_col(doc, end) if two and end[1] < 1e8 else (1 if two else 0)), end[2]
    for _ in range(40):                       # (a solution longer than that is a wrong bookmark)
        page = doc[pg]
        w, h = page.rect.width, page.rect.height
        x0, x1 = (0.0, w) if not two else ((0.0, w / 2) if col == 0 else (w / 2, w))
        last = pg == epg and col == ecol
        y1 = (ey - 4) if last and ey < 1e8 else ((bot - 2) if bot else h)
        y0 = max(y, (top + 2) if top else 0.0) if segs else y
        if y1 - y0 > 6:
            box = _content_box(page, pymupdf.Rect(x0, y0, x1, y1))
            if box is not None:
                segs.append([pg, round(box.x0, 1), round(box.y0, 1), round(box.x1, 1), round(box.y1, 1)])
        if last:
            break
        if two and col == 0:
            col = 1
        else:
            pg, col = pg + 1, 0
        y = 0.0
        if pg >= len(doc) or (pg, col) > (epg, ecol):
            break
    return segs


def _answer_in(doc, segs):
    """`정답 31` printed inside a solution."""
    for pg, x0, y0, x1, y1 in segs:
        t = doc[pg].get_text("text", clip=pymupdf.Rect(x0, y0, x1, y1))
        m = re.search(r"정답\s*[:：]?\s*\n?\s*([①-⑮]|-?\d[\d./]*)", t)
        if m:
            return m.group(1)
    return ""


def _from_sidecar(doc, side):
    with open(side, encoding="utf-8") as f:
        j = json.load(f)
    out = []
    items = sorted(j.get("problems", []), key=lambda p: int(p["n"]))
    n_pages = len(doc)
    for k, p in enumerate(items):
        pg = min(max(int(p.get("page", 1)) - 1, 0), n_pages - 1)
        segs = []
        if p.get("sol_page"):
            sp = min(max(int(p["sol_page"]) - 1, 0), n_pages - 1)
            ep = min(max(int(p.get("sol_end_page", p["sol_page"])) - 1, sp), n_pages - 1)
            for i in range(sp, ep + 1):
                r = doc[i].rect
                y0 = float(p.get("sol_y", 0)) if i == sp else 0.0
                box = _content_box(doc[i], pymupdf.Rect(0, y0, r.width, r.height)) or pymupdf.Rect(0, y0, r.width, r.height)
                segs.append([i, round(box.x0, 1), round(box.y0, 1), round(box.x1, 1), round(box.y1, 1)])
        out.append({"n": int(p["n"]), "title": str(p.get("title", "")), "page": pg, "y": float(p.get("y", 0)),
                    "ans": str(p.get("ans", "")), "sol": segs})
    return out or None


def build(path, side=None):
    """The exam description of that PDF, or {"ok": False, "msg": ...}."""
    doc = pymupdf.open(path)
    try:
        probs = None
        if side is None:
            cand = os.path.splitext(path)[0] + ".exam.json"
            side = cand if os.path.isfile(cand) else None
        if side:
            try:
                probs = _from_sidecar(doc, side)
            except Exception as e:
                return {"ok": False, "msg": "exam.json 파일을 읽지 못했어요: " + str(e)[:80]}
        if probs is None:
            probs = _from_bookmarks(doc)
        if not probs:
            return {"ok": False, "none": True,
                    "msg": "이 PDF에는 문제·해설 책갈피가 없어요. 책갈피(‘1. …’, ‘해설 1. …’, ‘정답’)가 있는 PDF나 "
                           "같은 이름의 .exam.json 파일이 있으면 모의고사 모드가 켜져요."}
        return {"ok": True, "v": V, "pages": len(doc), "problems": probs}
    finally:
        doc.close()


if __name__ == "__main__":
    import sys
    sys.stdout.reconfigure(encoding="utf-8")
    r = build(sys.argv[1])
    if not r.get("ok"):
        print(r)
    else:
        ps = r["problems"]
        print(len(ps), "problems;", sum(1 for p in ps if p["ans"]), "answers;", sum(1 for p in ps if p["sol"]), "solutions")
        for p in ps[:6] + ps[-2:]:
            print(p["n"], p["title"][:30], "| p", p["page"] + 1, "y", p["y"], "| ans", p["ans"], "| sol", p["sol"])
        if len(sys.argv) > 2:           # pictures of one solution, to look at
            n = int(sys.argv[2])
            d = pymupdf.open(sys.argv[1])
            for k, (pg, x0, y0, x1, y1) in enumerate(next(p for p in ps if p["n"] == n)["sol"]):
                d[pg].get_pixmap(clip=pymupdf.Rect(x0, y0, x1, y1), dpi=110).save(f"{sys.argv[3]}/sol{n}_{k}.png")
