"""오일러 노트 문제집 PDF 만들기: 문제 PDF + 해설 PDF -> PDF 하나 (문제마다 정답·해설 버튼).

결과 PDF = 문제 쪽들 (+ 따로 준 빠른 정답 쪽) + 해설 쪽들. 첨부 파일 `eulernote-exam.json`에
문제마다 위치(page, y, box)·정답(ans)·해설 조각(sol)을 넣는다
(오일러 노트 태블릿 앱이 읽는 Exam 형식).
노트북 프로그램(host/mock.py)이 모의고사를 만들 때 쓰고, 명령줄에서 따로 돌릴 수도 있다.

사용법
  python exam_engine.py 문제.pdf 해설.pdf -o 결과.pdf [--key 빠른정답.pdf] [--title 제목]
  python exam_engine.py 문제와해설.pdf -o 결과.pdf [--split 21]   # 한 PDF에 문제와 해설이 다 있을 때
      --split N : 해설이 시작하는 쪽(1부터, PDF 뷰어에 보이는 번호). 없으면 저절로 찾는다
                  ("정답과 해설" 같은 제목 줄 / 번호가 1부터 다시 시작하는 곳 / 문제마다 바로 뒤에 "풀이" 가 붙은 꼴).
  --dump 폴더   : 찾은 결과를 확인용으로 쓴다. exam.json, report.txt,
                  pages/p000.png (쪽마다 문제 상자=파랑, 해설 조각=초록, 단 나눔=회색 점선),
                  sols/s001.png (문제마다 해설 조각을 이어 붙인 그림)
  --plan plan.json : 찾은 것을 고친다 (아래). 고친 뒤 --dump로 다시 본다.
  --sol-text    : 해설 글자를 solText에 넣는다 (기본은 넣지 않음).

쪽 번호: --split 만 1부터. 계획 JSON·결과 JSON·미리보기 그림 이름(p000.png)은 모두 0부터 = 결과 PDF의 쪽.
좌표: pt, 쪽 왼쪽 위가 (0,0), 아래로 갈수록 y 증가 (미리보기 그림에 50pt마다 눈금이 있다).

plan.json (모두 선택; 번호 키는 문자열 "3" 도 되고 숫자도 된다)
  {"title": "2026 화학 모의고사 1회",
   "split": 21,                          # --split 과 같다 (한 PDF일 때)
   "columns": {"4": 297.5, "5": 0},      # 쪽 4의 단 나눔 x / 0 = 한 단
   "answers": {"1": "③", "7": "12"},    # 정답 고치기
   "prob_start": {"5": [1, 310, 420]},   # 문제 5가 시작하는 곳 [쪽, x, y] (x는 어느 단인지 고르는 데 쓴다)
   "sol_start": {"5": [6, 60, 300], "9": null},   # 해설 시작 [쪽, x, y] / null = 해설 없음
   "stops": [[7, 320, 600]],             # 여기서 앞 문제·해설 상자를 끊는다 (광고·그림 설명 등 빼기)
   "drop": [21, 22],                     # 문제가 아닌데 잡힌 번호
   "problems": {"3": {"title": "...", "box": [x0, y0, x1, y1], "sol": [[쪽, x0, y0, x1, y1]]}},
                                         # 마지막에 그 문제의 칸을 그대로 덮어쓴다
   "replace": false}                     # true면 "problems"를 [ {n, title, page, y, box, ans, sol}, ... ]
                                         # 목록으로 받아 찾은 것을 통째로 바꾼다
"""
import argparse
import bisect
import json
import os
import re
import sys

import pymupdf

ATTACH = 'eulernote-exam.json'
INF = 1e9

CIRC = '①②③④⑤⑥⑦⑧⑨⑩'
ANS = r'(?:[①-⑩](?:\s*[,，]\s*[①-⑩])*|-?\d+(?:[./]\d+)?|[ㄱ-ㅎ](?:\s*[,，]\s*[ㄱ-ㅎ])*)'

NUM_PATS = [
    ('word', re.compile(r'^(?:연습\s*문제|문제|예제|문항|유제|기출)\s*(\d{1,3})(?!\d)\s*[.:)\-—–]?\s*(.*)$')),
    ('dot', re.compile(r'^(\d{1,3})\s*[.．](?![\d])\s*(.*)$')),
    ('paren', re.compile(r'^(\d{1,3})\s*\)\s*(.*)$')),
    ('beon', re.compile(r'^(\d{1,3})\s*번(?![가-힣])\s*[.:)]?\s*(.*)$')),
    ('bare', re.compile(r'^(\d{1,3})(?:\s+(.*))?$')),
]
SOL_PATS = [
    ('sol', re.compile(r'^[\[【(]?\s*(?:해설|풀이|정답\s*(?:과|및)?\s*해설)\s*[\]】)]?\s*(\d{1,3})(?!\d)\s*번?\s*[.:)]?\s*(.*)$')),
] + NUM_PATS
GROUP = re.compile(r'^[\[【(]\s*(\d{1,3})\s*[~∼～\-–]\s*(\d{1,3})\s*[\]】)]')
SECTION = re.compile(r'^문\s*항\s*정\s*보\s*표$|^정\s*답\s*(?:과|및)\s*채\s*점|^(?:\d{4}\S*\s*)?(?:빠른\s*)?정\s*답\s*(?:과|및)\s*해\s*설|^(?:빠른\s*)?정\s*답\s*(?:표)?$|^해\s*설(?:\s*편)?$|^정답\s*및\s*풀이')
SOL_MARK = re.compile(r'^(?:[\[【<(]\s*(?:풀이|해설|정답\s*(?:및|과)?\s*해설)\s*[\]】>)]|(?:단계별\s*)?(?:풀이|해설)\s*(?:$|[:：)])|정답\s*(?:및|과)\s*해설\s*$)')
PAGE_NUM = re.compile(r'^[-–—(\[]?\s*\d{1,4}\s*[-–—)\]]?$|^\d{1,4}\s*/\s*\d{1,4}$|^-\s*\d+\s*-$')
ANS_IN = re.compile(r'[\[【(<]?\s*정\s*답(?!\s*률)(?!\s*(?:과|및)\s*해설)\s*[\]】)>]?\s*[:：]?\s*(' + ANS + ')')
ANS_LEAD = re.compile(r'^\s*([①-⑩](?:\s*[,，]\s*[①-⑩])*)')
ANS_DAP = re.compile(r'(?:^|\s)답\s*[:：]?\s*([①-⑩](?:\s*[,，]\s*[①-⑩])*)')
ANS_COLON = re.compile(r'(?:^|\s)(?:정\s*)?답\s*[:：]\s*(' + ANS + r'|[가-힣]{1,10})\s*$')
PAIR = re.compile(r'(?<![\d.])(\d{1,3})\s*[.):번\-]?\s*([①-⑩](?:\s*,\s*[①-⑩])*)')
PAIR_LINE = re.compile(r'^(\d{1,3})(?:\s*[.):번\-]\s*|\s+)([①-⑩](?:\s*,\s*[①-⑩])*|-?\d+(?:[./]\d+)?)$')


def norm(s):
    return re.sub(r'\s+', ' ', s or '').strip()


def r1_(v):
    return round(float(v), 1)


# ---------------------------------------------------------------- layout
class Line:
    __slots__ = ('page', 'x0', 'y0', 'x1', 'y1', 'text', 'size', 'bold', 'first', 'margin', 'reg')

    def __init__(self, page, x0, y0, x1, y1, text, size, bold, first):
        self.page, self.x0, self.y0, self.x1, self.y1 = page, x0, y0, x1, y1
        self.text, self.size, self.bold, self.first = text, size, bold, first
        self.margin, self.reg = False, -1

    @property
    def rect(self):
        return pymupdf.Rect(self.x0, self.y0, self.x1, self.y1)


def is_bold(span):
    return bool(span['flags'] & 16) or bool(re.search(r'bold|black|heavy|extra|[-_ ]b$|bd$', span['font'], re.I))


def raw_lines(page, pno):
    out = []
    for b in page.get_text('dict', flags=pymupdf.TEXTFLAGS_TEXT)['blocks']:
        if b.get('type', 0) != 0:
            continue
        for ln in b['lines']:
            dx, dy = ln['dir']
            if abs(dy) > 0.3 or dx <= 0:
                continue
            sp = [s for s in ln['spans'] if s['text'].strip()]
            if not sp:
                continue
            out.append(Line(pno, min(s['bbox'][0] for s in sp), min(s['bbox'][1] for s in sp),
                            max(s['bbox'][2] for s in sp), max(s['bbox'][3] for s in sp),
                            ''.join(s['text'] for s in ln['spans']), sp[0]['size'], is_bold(sp[0]), sp[0]['text'].strip()))
    return out


def mark_margins(doc, pl, pages):
    """Running heads and page numbers (same text, digits aside, at the same height on many pages)."""
    n = len(pages)
    sig = {}

    def key(l, H):
        zone = 't' if l.y1 < H * 0.12 else ('b' if l.y0 > H * 0.88 else None)
        t = norm(l.text)
        if re.match(r'^(?:문제\s*)?\d{1,3}\s*[.．)번]\s*\S', t):     # "5. 다음 …" first on every page is a problem, not a running head
            return zone and (zone, round(l.y0 / 4), t)
        return zone and (zone, round(l.y0 / 4), re.sub(r'\d+', '#', t))
    for p in pages:
        H = doc[p].rect.height
        for l in pl[p]:
            k = key(l, H)
            if k:
                sig.setdefault(k, set()).add(p)
    need = max(2, min(0.5 * n, 3))
    for p in pages:
        H = doc[p].rect.height
        for l in pl[p]:
            k = key(l, H)
            if not k:
                continue
            hits = set()
            for d in (-1, 0, 1):
                hits |= sig.get((k[0], k[1] + d, k[2]), set())
            if len(hits) >= need or PAGE_NUM.match(norm(l.text)) or l.y1 < H * 0.05 or l.y0 > H * 0.965:
                l.margin = True
        # one problem a page, its number alone and bold at the top, while the page's number is at the foot
        low = [l for l in pl[p] if l.margin and l.y0 > H * 0.88 and PAGE_NUM.match(norm(l.text))]
        for l in pl[p]:
            if low and l.margin and l.bold and H * 0.05 < l.y0 < H * 0.12 and re.fullmatch(r'\d{1,3}', norm(l.text)):
                l.margin = False
        # only the outermost lines are running heads/feet (a label repeated under a heading is body)
        body_top = min((l.y0 for l in pl[p] if not l.margin), default=H)
        body_bot = max((l.y1 for l in pl[p] if not l.margin), default=0)
        for l in pl[p]:
            if l.margin and body_top < l.y0 and l.y1 < body_bot:
                l.margin = False


def find_split(body, W):
    """x of the gutter of a two-column page, or None."""
    if len(body) < 6:
        return None
    xs = list(range(int(W * 0.3), int(W * 0.7), 2))
    cross = [sum(1 for l in body if l.x0 < x - 2 and l.x1 > x + 2) for x in xs]
    m = min(cross)
    if m > max(2, 0.12 * len(body)):
        return None
    best, run = None, None
    for i, c in enumerate(cross):
        if c == m:
            run = (run[0], i) if run and run[1] == i - 1 else (i, i)
            if best is None or run[1] - run[0] > best[1] - best[0] or \
                    (run[1] - run[0] == best[1] - best[0] and abs(xs[(run[0] + run[1]) // 2] - W / 2) < abs(xs[(best[0] + best[1]) // 2] - W / 2)):
                best = run
    c = (xs[best[0]] + xs[best[1]]) / 2
    left = [l for l in body if l.x1 <= c + 2]
    right = [l for l in body if l.x0 >= c - 2]
    chars = sum(len(l.text) for l in body) or 1
    if len(left) < 3 or len(right) < 3:
        return None
    if sum(len(l.text) for l in left) < 0.12 * chars or sum(len(l.text) for l in right) < 0.12 * chars:
        return None
    lx = max(l.x1 for l in left)
    rx = min(l.x0 for l in right)
    return (lx + rx) / 2 if rx > lx else c


def merge_lines(lines, split):
    def side(l):
        if split is None:
            return 0
        return 0 if l.x1 <= split + 2 else (1 if l.x0 >= split - 2 else 2)
    lines = sorted(lines, key=lambda l: (round(l.y0), l.x0))
    out = []
    for l in lines:
        for m in reversed(out[-10:]):
            if side(m) != side(l) or m.margin != l.margin:
                continue
            ov = min(m.y1, l.y1) - max(m.y0, l.y0)
            if ov < 0.5 * min(m.y1 - m.y0, l.y1 - l.y0):
                continue
            if -2 <= l.x0 - m.x1 <= 40:
                m.text = m.text.rstrip() + ' ' + l.text.lstrip()
            elif -2 <= m.x0 - l.x1 <= 40:
                m.text = l.text.rstrip() + ' ' + m.text.lstrip()
                m.size, m.bold, m.first = l.size, l.bold, l.first
            else:
                continue
            m.x0, m.y0, m.x1, m.y1 = min(m.x0, l.x0), min(m.y0, l.y0), max(m.x1, l.x1), max(m.y1, l.y1)
            break
        else:
            out.append(l)
    return out


class Region:
    __slots__ = ('page', 'x0', 'y0', 'x1', 'y1', 'kind', 'edge')

    def __init__(self, page, x0, y0, x1, y1, kind):
        self.page, self.x0, self.y0, self.x1, self.y1, self.kind = page, x0, y0, x1, y1, kind
        self.edge = x0


class Layout:
    """Lines, columns and reading order of every page of the document."""

    def __init__(self, doc, groups, col_override=None):
        self.doc = doc
        col_override = col_override or {}
        pl = {p: raw_lines(doc[p], p) for p in range(len(doc))}
        for g in groups:
            mark_margins(doc, pl, g)
        self.top, self.bot, self.split = {}, {}, {}
        for p in range(len(doc)):
            H = doc[p].rect.height
            heads = [l.y1 for l in pl[p] if l.margin and l.y1 < H / 2]
            foots = [l.y0 for l in pl[p] if l.margin and l.y0 > H / 2]
            self.top[p] = max(heads) + 1 if heads else 0.0
            self.bot[p] = min(foots) - 1 if foots else H
        # columns: per page, then the group's usual gutter for pages that could not tell
        for g in groups:
            got = {}
            for p in g:
                W = doc[p].rect.width
                if str(p) in col_override:
                    v = float(col_override[str(p)])
                    got[p] = v if v > 0 else None
                    continue
                got[p] = find_split([l for l in pl[p] if not l.margin], W)
            twos = sorted(v for p, v in got.items() if v)
            if twos and len(twos) >= 0.5 * len([p for p in g if any(not l.margin for l in pl[p])]):
                s = twos[len(twos) // 2]
                for p in g:
                    if got[p] is None and str(p) not in col_override:
                        body = [l for l in pl[p] if not l.margin]
                        cr = sum(1 for l in body if l.x0 < s - 6 and l.x1 > s + 6)
                        left = sum(1 for l in body if l.x1 <= s + 2)
                        if body and cr <= max(1, 0.1 * len(body)) and left:
                            got[p] = s
            self.split.update(got)
        self.lines = []
        self.regions = []
        self._content = {}
        for p in range(len(doc)):
            ls = merge_lines(pl[p], self.split.get(p))
            body = [l for l in ls if not l.margin]
            regs, spans = self._regions(p, body)
            base = len(self.regions)
            self.regions += regs
            s = self.split.get(p)
            for l in body:
                cy = (l.y0 + l.y1) / 2
                sp = id(l) in spans
                cx = (l.x0 + l.x1) / 2 if (sp or not s) else ((l.x0 + min(l.x1, s)) / 2 if l.x0 < s else (l.x0 + l.x1) / 2)
                for i, R in enumerate(regs):
                    if R.y0 - 0.01 <= cy <= R.y1 + 0.01 and (R.kind == 'full' or (not sp and R.x0 <= cx <= R.x1)):
                        l.reg = base + i
                        break
                if l.reg < 0:     # (should not happen) the nearest region of the page
                    l.reg = base + min(range(len(regs)), key=lambda i: abs((regs[i].y0 + regs[i].y1) / 2 - cy))
                self.lines.append(l)
        self.lines.sort(key=lambda l: (l.reg, l.y0, l.x0))
        self.keys = [(l.reg, l.y0) for l in self.lines]
        for i, R in enumerate(self.regions):
            xs = sorted(l.x0 for l in self.lines if l.reg == i)
            common = [x for k, x in enumerate(xs) if (k > 0 and x - xs[k - 1] < 2.5) or (k + 1 < len(xs) and xs[k + 1] - x < 2.5)]
            R.edge = min(common) if common else (xs[0] if xs else R.x0)

    def _regions(self, p, body):
        """Bands down the page: full-width parts (titles, wide tables) and two-column parts.
        -> (regions in reading order, ids of the lines that go across both columns)"""
        W = self.doc[p].rect.width
        top, bot = self.top[p], self.bot[p]
        s = self.split.get(p)
        if not s:
            return [Region(p, 0, top, W, bot, 'full')], set()
        left_edge = min((l.x0 for l in body), default=0)
        wide = [r for r in self.page_stuff(p)
                if r.x0 < s - 6 and r.x1 > s + 6 and r.width >= 0.5 * W and r.height < 0.6 * (bot - top)
                and r.y1 > top and r.y0 < bot]
        boxes = [r for r in wide if r.height > 8]

        def span(l):
            # really across both columns (titles, wide boxes, tables): starts at the left edge or is
            # centred; a column line that only sticks out into the gutter is not
            if l.x0 < s - 6 and l.x1 > s + 6 and (l.x0 <= left_edge + 25 or abs((l.x0 + l.x1) / 2 - W / 2) < 12):
                return True
            cy = (l.y0 + l.y1) / 2
            return any(r.y0 <= cy <= r.y1 for r in boxes)
        spans = {id(l) for l in body if span(l)}
        items = [(l.y0, l.y1, 'S' if id(l) in spans else 'C') for l in body] + [(r.y0, r.y1, 'S') for r in wide]
        runs = []
        for y0, y1, k in sorted(items):
            if runs and runs[-1][0] == k:
                runs[-1][2] = max(runs[-1][2], y1)
            else:
                runs.append([k, y0, y1])
        if not runs:
            return [Region(p, 0, top, s, bot, 'L'), Region(p, s, top, W, bot, 'R')], spans
        out = []
        for i, (k, a, b) in enumerate(runs):
            y0 = top if i == 0 else (runs[i - 1][2] + a) / 2
            y1 = bot if i == len(runs) - 1 else (b + runs[i + 1][1]) / 2
            if k == 'S':
                out.append(Region(p, 0, y0, W, y1, 'full'))
            else:
                out += [Region(p, 0, y0, s, y1, 'L'), Region(p, s, y0, W, y1, 'R')]
        return out, spans

    # ---- positions in reading order: (region index, y)
    def pos_at(self, page, x, y):
        best = None
        for i, R in enumerate(self.regions):
            if R.page != page:
                continue
            if R.y0 - 1 <= y <= R.y1 + 1 and R.x0 - 1 <= x <= R.x1 + 1:
                return (i, float(y))
            d = abs(y - min(max(y, R.y0), R.y1)) + abs(x - min(max(x, R.x0), R.x1))
            if best is None or d < best[0]:
                best = (d, i)
        if best is None:
            raise ValueError(f'쪽 {page}가 없다')
        return (best[1], float(y))

    def first_pos(self, page):
        for i, R in enumerate(self.regions):
            if R.page >= page:
                return (i, -INF)
        return (len(self.regions), -INF)

    def end_pos(self):
        return (len(self.regions) - 1, INF)

    def lines_between(self, a, b):
        i = bisect.bisect_left(self.keys, a)
        j = bisect.bisect_left(self.keys, b)
        return self.lines[i:j]

    def page_stuff(self, p):
        if p not in self._content:
            page = self.doc[p]
            rects = []
            try:
                for d in page.get_drawings():
                    r = pymupdf.Rect(d['rect'])
                    if r.is_empty and r.width < 0.5 and r.height < 0.5:
                        continue
                    rects.append(r)
            except Exception:
                pass
            try:
                for im in page.get_image_info():
                    rects.append(pymupdf.Rect(im['bbox']))
            except Exception:
                pass
            self._content[p] = rects
        return self._content[p]

    def content_box(self, p, clip):
        box = None
        for l in self._page_lines(p):
            r = l.rect & clip
            if not r.is_empty and r.height > 0.3 * (l.y1 - l.y0):
                box = r if box is None else box | r
        for r0 in self.page_stuff(p):
            x0, y0 = max(r0.x0, clip.x0), max(r0.y0, clip.y0)
            x1, y1 = min(r0.x1, clip.x1), min(r0.y1, clip.y1)
            if x1 < x0 or y1 < y0 or (x1 - x0 < 1 and y1 - y0 < 1):
                continue
            if r0.height >= clip.height * 0.95 or r0.width >= clip.width * 0.97 or \
                    (r0.width < 2 and r0.height > clip.height * 0.5):
                continue      # frames, column rules, page borders
            r = pymupdf.Rect(x0, y0, max(x1, x0 + 0.1), max(y1, y0 + 0.1))
            box = r if box is None else box | r
        if box is None:
            return None
        box = pymupdf.Rect(max(clip.x0, box.x0 - 4), max(clip.y0, box.y0 - 3),
                           min(clip.x1, box.x1 + 4), min(clip.y1, box.y1 + 3))
        return box if box.height > 4 and box.width > 4 else None

    def _page_lines(self, p):
        if not hasattr(self, '_bypage'):
            self._bypage = {}
            for l in self.lines:
                self._bypage.setdefault(l.page, []).append(l)
        return self._bypage.get(p, [])

    def flow(self, a, b, pad=3):
        """Pieces [page, x0, y0, x1, y1] from position a up to position b, down the columns."""
        segs = []
        r0, ya = a
        r1, yb = b
        r1 = min(r1, len(self.regions) - 1)
        for r in range(r0, r1 + 1):
            R = self.regions[r]
            top = max(R.y0, ya - pad) if r == r0 else R.y0
            bot = min(R.y1, yb - 1.5) if r == r1 else R.y1
            if bot - top < 4:
                continue
            clip = pymupdf.Rect(R.x0, top, R.x1, bot)
            box = self.content_box(R.page, clip)
            if box is None:
                continue
            if box.height < 15 and not any(not (l.rect & clip).is_empty for l in self._page_lines(R.page)):
                continue      # only a rule or a frame edge
            if r == r0:
                box.y0 = top
            segs.append([R.page, r1_(box.x0), r1_(box.y0), r1_(box.x1), r1_(box.y1)])
        return segs


# ---------------------------------------------------------------- detection
class Cand:
    __slots__ = ('n', 'kind', 'style', 'line', 'pos', 'rest')

    def __init__(self, n, kind, line, rest):
        self.n, self.kind, self.line, self.rest = n, kind, line, rest
        self.style = (kind, round(line.size * 2) / 2, line.bold)
        self.pos = (line.reg, line.y0)


def candidates(lay, pats, lines):
    out = []
    for l in lines:
        R = lay.regions[l.reg]
        if l.x0 > R.edge + 14:
            continue
        t = norm(l.text)
        for kind, rx in pats:
            m = rx.match(t)
            if not m:
                continue
            num = m.group(1)
            n = int(num)
            rest = (m.group(2) or '').strip()
            if n <= 0 or n > 300:
                break
            if kind == 'bare':
                ok = l.first == num or (num.startswith('0') and len(num) == 2) or \
                    re.match(r'[\[【(]?\s*(?:정\s*답|[①-⑩]|해설|풀이)', rest)
                if not ok:
                    break
            out.append(Cand(n, kind, l, rest))
            break
    return out


def compat(a, b):
    return a.style[0] == b.style[0] and a.style[2] == b.style[2] and abs(a.style[1] - b.style[1]) <= 0.6


def best_chain(cs, valid=None):
    """The longest run of candidates numbered n, n+1, ... in reading order, in one style."""
    if not cs:
        return []
    cs = sorted(cs, key=lambda c: c.pos)
    w = [1.0 if (valid is None or c.n in valid) else 0.1 for c in cs]
    score, par = list(w), [-1] * len(cs)
    seen = {}
    for i, c in enumerate(cs):
        for d, bonus in ((1, 1.0), (2, 0.4), (3, 0.15)):
            for j in seen.get(c.n - d, ()):
                if compat(cs[j], c):
                    s = score[j] + w[i] * bonus
                    if s > score[i] + 1e-9:
                        score[i], par[i] = s, j
        seen.setdefault(c.n, []).append(i)
    i = max(range(len(cs)), key=lambda k: (score[k], -k))
    out = []
    while i >= 0:
        out.append(cs[i])
        i = par[i]
    return out[::-1]


def pick_problems(cs):
    """The consecutive chain, or -- for books of chosen exercises ("연습문제 1, 4, 16 …", numbers that
    restart each chapter) -- every heading of the strongest "연습문제/문제 N" style."""
    chain = best_chain(cs)
    sets = {}
    for c in sorted(cs, key=lambda c: c.pos):
        if c.kind == 'word':
            sets.setdefault(c.style, []).append(c)
    best = max(sets.values(), key=len, default=[])
    best = [c for k, c in enumerate(best) if k == 0 or c.n != best[k - 1].n]    # "연습문제11 (이어서)"
    if len(best) >= 3 and len(best) > 1.3 * len(chain):
        return best
    return chain


def number_runs(cs, like=None):
    """The candidates of one style as runs that each begin again at 1 (a book of several tests)."""
    runs = []
    for c in sorted(cs, key=lambda c: c.pos):
        if like is not None and not compat(like, c):
            continue
        if runs and 1 <= c.n - runs[-1][-1].n <= 3:
            runs[-1].append(c)
        elif c.n == 1:
            runs.append([c])
    return [r for r in runs if len(r) >= 3]


def test_sets(pc, sc, chain):
    """Several tests in one PDF: -> (problems, solutions, places where a solution stops, first of each test)
    with numbers that go on from test to test, or None."""
    if not chain or chain[0].kind == 'paren':
        return None
    runs = number_runs(pc, chain[0])
    total = sum(map(len, runs))
    if len(runs) < 2 or total < 1.5 * len(chain) or total < 4 * len(runs):
        return None
    want = [[c.n for c in r] for r in runs]
    best, score = [], 0.0
    styles = []
    for c in sc:
        if not any(compat(x, c) for x in styles):
            styles.append(c)
    for x in styles:
        rs = number_runs(sc, x)
        if len(rs) != len(runs):
            continue
        hit = sum(len(set(w) & {c.n for c in r}) for w, r in zip(want, rs))
        told = sum(1 for r in rs for c in r if re.search('정답|해설|풀이', c.rest[:60]))
        if hit + 0.6 * told > score and hit >= 0.6 * total:
            best, score = rs, hit + 0.6 * told
    ids, k = {}, 0
    for i, r in enumerate(runs):
        for c in r:
            k += 1
            ids[(i, c.n)] = k
    sols = []
    for i, r in enumerate(best):
        for c in r:
            if (i, c.n) in ids:
                sols.append((c, ids[(i, c.n)]))
    used = {id(c) for c, _ in sols}
    ends = [c.pos for c in sc if id(c) not in used and compat(c, chain[0])] if sols else []
    for c, n in sols:
        c.n = n
    firsts = [r[0] for r in runs]
    k = 0
    for r in runs:
        for c in r:
            k += 1
            c.n = k
    return [c for r in runs for c in r], [c for c, _ in sols], ends, firsts


def set_name(lay, c):
    """The heading over the first problem of a test: "[2021년 … 기말]", "3회", "제2회 모의고사"."""
    before = lay.lines_between((max(0, c.pos[0] - 2), -INF), c.pos)[-6:]
    for l in reversed(before):
        t = norm(l.text).strip('[]【】()<>〈〉 ')
        if re.search(r'\d{4}|\d\s*회|\d\s*장|단원|기말|중간|모의', t) and len(t) <= 40:
            return t
    return ''


def renumber(probs, sols=None):
    """Numbers that repeat (chapters): 1, 2, 3 … in order (the title keeps the book's own number).
    Solutions are paired by order when there are as many."""
    if len({c.n for c in probs}) == len(probs):
        return False
    if sols is not None and len(sols) == len(probs):
        for k, c in enumerate(sols):
            c.n = k + 1
    elif sols:
        sols.clear()
    for k, c in enumerate(probs):
        c.n = k + 1
    return True


def find_key_tables(lay, pages, valid=None):
    """Page by page, so the first answer sheet in the document wins."""
    answers, boxes = {}, []
    for p in sorted(pages):
        a, b = _key_tables(lay, {p}, valid)
        for n, v in a.items():
            answers.setdefault(n, v)
        boxes += b
    return answers, boxes


def _key_tables(lay, pages, valid=None):
    """Answer tables ("1 ③ 2 ⑤ …", a row of numbers over a row of answers, a list of "1. ③" lines).
    -> ({n: ans}, [(page, rect)])"""
    answers, boxes = {}, []
    doc = lay.doc
    for p in pages:
        words = doc[p].get_text('words')
        rows = []
        for w in sorted(words, key=lambda w: ((w[1] + w[3]) / 2, w[0])):
            yc = (w[1] + w[3]) / 2
            if rows and abs(rows[-1]['yc'] - yc) <= 3:
                rows[-1]['w'].append(w)
            else:
                rows.append({'yc': yc, 'w': [w]})
        used = set()
        for i, row in enumerate(rows):
            if i in used:
                continue
            ws = sorted(row['w'], key=lambda w: w[0])
            nums = [(int(re.sub(r'번$', '', w[4])), w) for w in ws if re.fullmatch(r'\d{1,3}번?', w[4])]
            if len(nums) < 3 or len(nums) < 0.6 * len(ws):
                continue
            seq = [n for n, _ in nums]
            if sum(1 for a, b in zip(seq, seq[1:]) if b == a + 1) < 2:
                continue
            gaps = [b[1][0] - a[1][0] for a, b in zip(nums, nums[1:])]
            tol = max(10, 0.45 * sorted(gaps)[len(gaps) // 2])
            for j in range(i + 1, min(i + 4, len(rows))):
                if rows[j]['yc'] - row['yc'] > 45:
                    break
                cand = rows[j]['w']
                got = {}
                for n, w in nums:
                    xc = (w[0] + w[2]) / 2
                    near = [v for v in cand if abs((v[0] + v[2]) / 2 - xc) < tol]
                    if near:
                        v = min(near, key=lambda v: abs((v[0] + v[2]) / 2 - xc))
                        if re.fullmatch(ANS, v[4]) or len(v[4]) <= 4:
                            got[n] = v[4]
                vals = list(got.values())
                labelled = any(re.match(r'^(?:번호|문항|정답|답|문제)$', w[4]) for w in ws + cand)
                circ = sum(1 for v in vals if re.match(r'[①-⑩]', v)) >= 0.5 * max(1, len(vals))
                varied = len(vals) >= 5 and len(set(vals)) >= 3
                if len(got) >= 0.6 * len(nums) and len(got) >= 3 and min(gaps) >= 12 and (labelled or circ or varied):
                    for n, a in got.items():
                        if valid is None or n in valid:
                            answers.setdefault(n, a)
                    used.add(j)
                    r = pymupdf.Rect(min(w[0] for w in ws), min(w[1] for w in ws), max(w[2] for w in ws), max(w[3] for w in ws))
                    for v in cand:
                        r |= pymupdf.Rect(v[:4])
                    boxes.append((p, r))
                    break
    # inline pairs / a list of "1. ③" lines
    run = []

    def flush():
        if len(run) >= 3:
            for l, n, a in run:
                if valid is None or n in valid:
                    answers.setdefault(n, a)
            r = pymupdf.Rect(run[0][0].rect)
            for l, _, _ in run:
                if l.page == run[0][0].page:
                    r |= l.rect
            boxes.append((run[0][0].page, r))
        run.clear()
    for l in lay.lines:
        if l.page not in pages:
            continue
        t = norm(l.text)
        prs = PAIR.findall(t)
        if len(prs) >= 3 and len(''.join(re.sub(PAIR, '', t).split())) <= 12:
            for n, a in prs:
                if valid is None or int(n) in valid:
                    answers.setdefault(int(n), a)
            boxes.append((l.page, l.rect))
            flush()
            continue
        m = PAIR_LINE.match(t)
        if m and (not run or (int(m.group(1)) == run[-1][1] + 1 and l.page == run[-1][0].page)):
            run.append((l, int(m.group(1)), m.group(2)))
        else:
            flush()
            if m:
                run.append((l, int(m.group(1)), m.group(2)))
    flush()
    return answers, boxes


def score_table(doc, pages):
    """The school's "정답 및 채점기준표": one row of a ruled table per problem, its number in the middle of
    the (merged) first cell, rows going on over the page break. -> {n: [[page, x0, y0, x1, y1], ...]}"""
    out, last, pending, on = {}, None, [], False
    for p in pages:
        t = re.sub(r'\s+', '', doc[p].get_text())
        if re.search('정답(?:및|과)채점기준', t):
            on = True
        if not on:
            continue
        try:
            tabs = [tb for tb in doc[p].find_tables().tables if tb.row_count and tb.col_count >= 2]
        except Exception:
            tabs = []
        if not tabs:
            continue
        tb = max(tabs, key=lambda q: (q.bbox[2] - q.bbox[0]) * (q.bbox[3] - q.bbox[1]))
        x0, _, x1, _ = tb.bbox
        firsts = [c for r in tb.rows for c in r.cells[:1] if c]
        for c in firsts:
            w = re.sub(r'\s+', '', doc[p].get_text(clip=pymupdf.Rect(c)))
            seg = [p, r1_(x0), r1_(c[1]), r1_(x1), r1_(c[3])]
            if re.fullmatch(r'\d{1,3}번?', w):
                last = int(w.rstrip('번'))
                out.setdefault(last, []).extend(pending + [seg])
                pending = []
            elif w:
                continue                 # the heading row
            elif c is firsts[0] or (len(firsts) > 1 and c is firsts[1] and not out.get(last, [[-1]])[-1][0] == p) and last is not None:
                (out[last] if last is not None else pending).append(seg)
            else:
                pending.append(seg)      # (its number is printed on the next page)
    return out


def answer_from_lines(cand_rest, lines):
    m = ANS_LEAD.match(cand_rest or '')
    if m:
        return m.group(1), 'sol-head'
    t0 = cand_rest or ''
    m = ANS_IN.search(t0)
    if m:
        return m.group(1), 'sol-text'
    for l in lines[:15]:
        t = norm(l.text)
        m = ANS_IN.search(t) or ANS_DAP.search(t) or ANS_COLON.search(t)
        if m:
            return m.group(1), 'sol-text'
    for k, l in enumerate(lines[:-1]):       # a "답" heading with the answer on the next line
        if re.fullmatch(r'[\[【(]?\s*정?\s*답\s*[\]】)]?\s*[:：]?', norm(l.text)):
            t = norm(lines[k + 1].text)
            if re.fullmatch(ANS, t) or re.fullmatch(r'[가-힣]{1,10}', t):
                return t, 'sol-text'
    return '', ''


def short_title(lay, c):
    t = norm(c.line.text)
    if len(t) <= len(str(c.n)) + 3:
        nxt = lay.lines_between((c.pos[0], c.pos[1] + 0.01), (c.pos[0] + 1, -INF))[:1]
        if nxt:
            t = (t + ' ' + norm(nxt[0].text)).strip()
    return t if len(t) <= 40 else t[:39] + '…'


# ---------------------------------------------------------------- main build
def build(prob_pdf, sol_pdf=None, key_pdf=None, plan=None, title=None, split=None, sol_text=False, log=print):
    plan = plan or {}
    out = pymupdf.open()
    srcs = []
    for path in [prob_pdf, key_pdf, sol_pdf]:
        if not path:
            srcs.append(0)
            continue
        d = pymupdf.open(path)
        if d.needs_pass:
            raise SystemExit(f'암호가 걸린 PDF: {path}')
        out.insert_pdf(d)
        srcs.append(len(d))
        d.close()
    for pg in out:
        if pg.rotation:
            pg.remove_rotation()
        if pg.cropbox != pg.mediabox:
            pg.set_mediabox(pg.cropbox)
    nP, nK, nS = srcs
    combined = sol_pdf is None
    split = plan.get('split', split)
    if combined:
        groups = [list(range(len(out)))]
    else:
        groups = [g for g in (list(range(nP)), list(range(nP, nP + nK)), list(range(nP + nK, nP + nK + nS))) if g]
    lay = Layout(out, groups, plan.get('columns'))
    info = {'pages': len(out), 'mode': None, 'split': {str(p): (r1_(v) if v else 0) for p, v in lay.split.items()}}

    def pages_from(pos):
        return set(range(lay.regions[pos[0]].page if pos[0] < len(lay.regions) else len(out), len(out)))

    # ---- which part is problems, which is solutions
    if not combined:
        prob_end = lay.first_pos(nP)
        sol_begin = lay.first_pos(nP + nK)
        mode = 'separate'
    else:
        prob_end = sol_begin = None
        mode = None
        if split:
            prob_end = sol_begin = lay.first_pos(int(split) - 1)
            mode = 'split'
        else:
            for l in lay.lines:
                if lay.regions[l.reg].page > 0 and SECTION.match(norm(l.text)) and l.x0 <= lay.regions[l.reg].edge + 40:
                    prob_end = sol_begin = (l.reg, l.y0)
                    mode = 'heading'
                    break
    allc = candidates(lay, SOL_PATS, lay.lines)
    keyans, keyboxes = {}, []
    ends, firsts = [], []

    def in_key(c):
        return any(c.line.page == p and pymupdf.Rect(c.line.rect).intersects(r) for p, r in keyboxes)

    if mode is not None:
        ka, kb = find_key_tables(lay, pages_from(prob_end))
        keyans.update(ka)
        keyboxes += kb
        pc = [c for c in allc if c.pos < prob_end and c.kind != 'sol' and not in_key(c)]
        probs = pick_problems(pc)
        valid = {c.n for c in probs}
        sc = [c for c in allc if c.pos >= sol_begin and not in_key(c)]
        several = test_sets(pc, sc, best_chain(pc))
        if several:
            probs, sols, ends, firsts = several
            info['renumbered'], info['sets'] = True, len(firsts)
            keyans = {}
        else:
            sols = best_chain(sc, valid) if len(valid) == len(probs) else pick_problems(sc)
            info['renumbered'] = renumber(probs, sols)
    else:
        ka, kb = find_key_tables(lay, set(range(len(out))))
        keyboxes += kb
        cs = [c for c in allc if not in_key(c)]
        A = pick_problems([c for c in cs if c.kind != 'sol'])
        probs, sols = A, []
        several = test_sets([c for c in cs if c.kind != 'sol'], [], best_chain([c for c in cs if c.kind != 'sol']))
        if several and len(several[3]) >= 3:
            probs, sols, ends, firsts = several
            A, info['renumbered'], info['sets'] = [], True, len(firsts)
        else:
            info['renumbered'] = renumber(A)
        if A and not info['renumbered']:
            nA = {c.n for c in A}
            after = best_chain([c for c in cs if c.pos > A[-1].pos], nA)
            before = best_chain([c for c in cs if c.pos < A[0].pos and c.kind != 'sol'])
            okd = lambda B, ref: len(B) >= max(2, 0.3 * len(ref)) and len({c.n for c in B} & {c.n for c in ref}) >= 0.6 * len(B)
            if okd(after, A):
                probs, sols, mode = A, after, 'restart'
                prob_end = sol_begin = after[0].pos
            elif before and okd(A, before):
                probs, sols, mode = before, A, 'restart'
                prob_end = sol_begin = A[0].pos
        if mode is None and probs:
            # interleaved: each problem followed by its own "풀이 / 해설" heading
            marks = []
            for k, c in enumerate(probs):
                nxt = probs[k + 1].pos if k + 1 < len(probs) else lay.end_pos()
                for l in lay.lines_between((c.pos[0], c.pos[1] + 0.01), nxt):
                    if SOL_MARK.match(norm(l.text)):
                        marks.append((c, l))
                        break
            if len(marks) >= max(1, 0.5 * len(probs)):
                mode = 'interleaved'
                sols = [Cand(c.n, 'mark', l, norm(SOL_MARK.sub('', norm(l.text)))) for c, l in marks]
        if mode is None:
            mode = 'problems-only'
        if mode in ('restart',):
            ka, kb = find_key_tables(lay, pages_from(prob_end), {c.n for c in probs})
            keyans.update(ka)
        elif mode == 'interleaved':
            pass
        elif mode == 'problems-only' and len(ka) < 0.5 * len(probs):
            pass          # a small table of a problem, not the answers
        else:
            keyans.update(ka)
    info['mode'] = mode
    if mode != 'separate' and mode != 'interleaved':
        valid = {c.n for c in probs}
        keyans = {n: a for n, a in keyans.items() if n in valid}
    log(f'방식: {mode}, 문제 {len(probs)}개, 해설 {len(sols)}개, 정답표 {len(keyans)}개')

    rows = {}
    if mode in ('separate', 'heading', 'split'):
        rows = score_table(out, sorted(pages_from(sol_begin)))
        if len({c.n for c in probs} & set(rows)) < max(2, 0.5 * len(probs)):
            rows = {}
        else:
            info['mode'], sols, keyans = 'table', [], {}

    # ---- group instructions "[3~4] …" start the first problem of the group
    pstart = {}
    ptitle = {}
    for k, c in enumerate(probs):
        pstart[c.n] = c.pos
        ptitle[c.n] = short_title(lay, c)
    if firsts:
        name = ''
        for c in probs:
            if any(c is q for q in firsts):
                name = set_name(lay, c)
            if name:
                ptitle[c.n] = (name + ' · ' + ptitle[c.n])[:60]
    groups_found = []
    prob_lines = [l for l in lay.lines if prob_end is None or (l.reg, l.y0) < prob_end]
    for l in prob_lines:
        if l.x0 > lay.regions[l.reg].edge + 14:
            continue
        m = GROUP.match(norm(l.text))
        if not m:
            continue
        a = int(m.group(1))
        if a in pstart:
            before = [c.pos for c in probs if c.n < a]
            if (l.reg, l.y0) < pstart[a] and (not before or (l.reg, l.y0) > max(before)):
                pstart[a] = (l.reg, l.y0)
                groups_found.append([a, int(m.group(2))])
    sstart = {c.n: c.pos for c in sols}
    srest = {c.n: c.rest for c in sols}

    # ---- plan: starts and stops
    for n in plan.get('drop', []):
        pstart.pop(int(n), None)
        sstart.pop(int(n), None)

    def ppos(v):
        if len(v) == 2:
            return lay.pos_at(int(v[0]), 1.0, float(v[1]))
        return lay.pos_at(int(v[0]), float(v[1]), float(v[2]))
    for n, v in (plan.get('prob_start') or {}).items():
        n = int(n)
        if v is None:
            pstart.pop(n, None)
            continue
        pstart[n] = ppos(v)
        hit = lay.lines_between((pstart[n][0], pstart[n][1] - 3), (pstart[n][0], pstart[n][1] + 12))[:1]
        ptitle[n] = (norm(hit[0].text)[:40] if hit else f'{n}번')
    for n, v in (plan.get('sol_start') or {}).items():
        n = int(n)
        if v is None:
            sstart.pop(n, None)
            continue
        sstart[n] = ppos(v)
        srest[n] = None
    stops = set(pstart.values()) | set(sstart.values()) | set(ends)
    if prob_end is not None:
        stops.add(prob_end)
    if not combined:
        for g in groups[1:]:
            stops.add(lay.first_pos(g[0]))
    for p, r in keyboxes:
        stops.add(lay.pos_at(p, (r.x0 + r.x1) / 2, r.y0))
    for v in plan.get('stops') or []:
        stops.add(ppos(v))
    stops = sorted(stops)

    def next_stop(a):
        i = bisect.bisect_right(stops, a)
        return stops[i] if i < len(stops) else lay.end_pos()

    # ---- assemble
    answers_plan = {int(k): str(v) for k, v in (plan.get('answers') or {}).items()}
    probs_out = []
    for n in sorted(pstart):
        a = pstart[n]
        segs = lay.flow(a, next_stop(a))
        R = lay.regions[a[0]]
        y = max(0.0, a[1] - 2)
        box = segs[0][1:] if segs and segs[0][0] == R.page else [r1_(R.x0), r1_(y), r1_(R.x1), r1_(min(R.y1, y + 30))]
        ent = {'n': n, 'title': ptitle.get(n, f'{n}번'), 'page': R.page, 'y': r1_(y), 'box': box, 'ans': '', 'sol': []}
        if len(segs) > 1 and segs[0][0] == R.page:      # the rest of a problem that goes on in the next column or page
            ent['more'] = segs[1:]
        src = ''
        if n in sstart:
            s = sstart[n]
            ent['sol'] = lay.flow(s, next_stop(s))
            if not ent['sol']:
                SR = lay.regions[s[0]]
                ent['sol'] = [[SR.page, r1_(SR.x0), r1_(s[1]), r1_(SR.x1), r1_(min(SR.y1, s[1] + 60))]]
            body = lay.lines_between((s[0], s[1] + 0.01), next_stop(s))
            a2, src = answer_from_lines(srest.get(n) or '', body)
            if srest.get(n) is None:     # a start from the plan: read its own line too
                a2, src = answer_from_lines('', lay.lines_between((s[0], s[1] - 3), next_stop(s)))
            ent['ans'] = a2
            if sol_text:
                ent['solText'] = '\n'.join(norm(l.text) for l in lay.lines_between((s[0], s[1] - 3), next_stop(s)))[:3000]
        for a, b in groups_found:
            if a < n <= b:
                ent['group'] = a             # the text they share stands with problem a
        if n in rows and n not in sstart:
            ent['sol'] = rows[n]
        if n in keyans:
            ent['ans'], src = keyans[n], 'key'
        if n in answers_plan:
            ent['ans'], src = answers_plan[n], 'plan'
        ent['_src'] = src
        probs_out.append(ent)
    over = plan.get('problems')
    if plan.get('replace') and isinstance(over, list):
        probs_out = [dict(p, _src='plan') for p in over]
    elif isinstance(over, dict):
        byn = {p['n']: p for p in probs_out}
        for k, v in over.items():
            n = int(k)
            if n in byn:
                byn[n].update(v)
            else:
                ent = {'n': n, 'title': f'{n}번', 'page': 0, 'y': 0.0, 'ans': '', 'sol': [], '_src': 'plan'}
                ent.update(v)
                probs_out.append(ent)
        probs_out.sort(key=lambda p: p['n'])
    exam = {'v': 2, 'title': plan.get('title') or title or '', 'problems': []}
    for p in probs_out:
        e = {k: p[k] for k in ('n', 'title', 'page', 'y', 'box', 'more', 'group', 'ans', 'sol') if k in p}
        if 'solText' in p:
            e['solText'] = p['solText']
        exam['problems'].append(e)
    info.update({'groups': groups_found, 'key_answers': len(keyans),
                 'answer_source': {str(p['n']): p.get('_src', '') for p in probs_out},
                 'regions': [[R.page, R.kind, r1_(R.x0), r1_(R.y0), r1_(R.x1), r1_(R.y1)] for R in lay.regions],
                 'key_boxes': [[p, r1_(r.x0), r1_(r.y0), r1_(r.x1), r1_(r.y1)] for p, r in keyboxes],
                 'sol_starts': {str(n): [lay.regions[s[0]].page, r1_(s[1])] for n, s in sstart.items()}})
    return out, exam, info, lay


def check(exam, info):
    warn = []
    ns = [p['n'] for p in exam['problems']]
    if not ns:
        return ['문제를 하나도 못 찾았다 -> plan.json의 prob_start나 replace로 넣어야 한다']
    miss = sorted(set(range(min(ns), max(ns) + 1)) - set(ns))
    if miss:
        warn.append(f'빠진 번호: {miss}')
    if min(ns) != 1:
        warn.append(f'첫 번호가 {min(ns)}')
    noans = [p['n'] for p in exam['problems'] if not p['ans']]
    if noans:
        warn.append(f'정답 없음: {noans}')
    nosol = [p['n'] for p in exam['problems'] if not p['sol']]
    if nosol:
        warn.append(f'해설 없음: {nosol}')
    for p in exam['problems']:
        if sum(s[4] - s[2] for s in p['sol']) > 3000:
            warn.append(f'{p["n"]}번 해설이 너무 길다 ({len(p["sol"])}조각) - 다음 해설 시작을 놓쳤을 수 있다')
    return warn


# ---------------------------------------------------------------- output
def save_pdf(out, exam, path):
    data = json.dumps(exam, ensure_ascii=False, separators=(',', ':')).encode('utf-8')
    if ATTACH in out.embfile_names():
        out.embfile_del(ATTACH)
    out.embfile_add(ATTACH, data, filename=ATTACH, ufilename=ATTACH, desc='Euler Note exam (problems, answers, solutions)')
    out.save(path, garbage=3, deflate=True, use_objstms=0)
    raw = open(path, 'rb').read()
    if b'eulernote-exam.json' not in raw:
        print('경고: 결과 파일 바이트에서 첨부 이름이 보이지 않는다 (오일러 노트의 빠른 거르기에 걸릴 수 있음)')
    return len(raw)


def dump(path_pdf, exam, info, lay, folder, zoom=1.25):
    os.makedirs(os.path.join(folder, 'pages'), exist_ok=True)
    os.makedirs(os.path.join(folder, 'sols'), exist_ok=True)
    for d in ('pages', 'sols'):
        for f in os.listdir(os.path.join(folder, d)):
            if f.endswith('.png'):
                os.remove(os.path.join(folder, d, f))
    with open(os.path.join(folder, 'exam.json'), 'w', encoding='utf-8') as f:
        json.dump(exam, f, ensure_ascii=False, indent=1)
    with open(os.path.join(folder, 'detect.json'), 'w', encoding='utf-8') as f:
        json.dump(info, f, ensure_ascii=False, indent=1)
    src = pymupdf.open(path_pdf)
    doc = pymupdf.open()
    doc.insert_pdf(src)
    font = pymupdf.Font('cjk')
    blue, green, red, gray, orange = (0.1, 0.3, 0.95), (0.0, 0.6, 0.2), (0.9, 0.1, 0.1), (0.55, 0.55, 0.55), (0.95, 0.5, 0.0)

    def label(page, x, y, text, color, size=9):
        tw = pymupdf.TextWriter(page.rect, color=color)
        w = font.text_length(text, size)
        page.draw_rect(pymupdf.Rect(x, y - size, x + w + 2, y + 2), color=None, fill=(1, 1, 1), fill_opacity=0.6)
        tw.append((x + 1, y), text, font=font, fontsize=size)
        tw.write_text(page)
    for pg in doc:
        W, H = pg.rect.width, pg.rect.height
        for k in range(0, int(H), 50):
            pg.draw_line((0, k), (6 if k % 100 else 12, k), color=gray, width=0.6)
            if k % 100 == 0 and k:
                label(pg, 13, k + 3, str(k), gray, 6)
        for k in range(0, int(W), 50):
            pg.draw_line((k, 0), (k, 6 if k % 100 else 12), color=gray, width=0.6)
            if k % 100 == 0 and k:
                label(pg, k + 1, 19, str(k), gray, 6)
        for R in lay.regions:
            if R.page == pg.number:
                pg.draw_rect(pymupdf.Rect(R.x0 + 1, R.y0 + 1, R.x1 - 1, R.y1 - 1), color=gray, width=0.4, dashes='[2 3] 0')
        label(pg, W - 70, 30, f'page {pg.number}', red, 9)
    for p in exam['problems']:
        pg = doc[p['page']]
        b = pymupdf.Rect(p['box'])
        pg.draw_rect(b, color=blue, width=1.2)
        pg.draw_rect(pymupdf.Rect(b.x1 - 14, b.y0, b.x1, b.y0 + 14), color=red, fill=red, fill_opacity=0.35, width=0.8)
        pg.draw_line((b.x0 - 4, p['y']), (b.x0 + 20, p['y']), color=red, width=1.5)
        t = f"#{p['n']} 답 {p['ans'] or '?'}"
        label(pg, b.x1 - 16 - font.text_length(t, 9) - 2, b.y0 + 11, t, blue, 9)
        for k, s in enumerate(p['sol']):
            sp = doc[s[0]]
            r = pymupdf.Rect(s[1:])
            sp.draw_rect(r, color=green, width=1.0)
            t = f"해설 {p['n']}" + (f" ({k + 1}/{len(p['sol'])})" if len(p['sol']) > 1 else '') + f" 답 {p['ans'] or '?'}"
            label(sp, max(r.x0 + 2, r.x1 - font.text_length(t, 8) - 4), r.y0 + 10, t, green, 8)
    for p, r0, y0, r1, y1 in info.get('key_boxes', []):
        doc[p].draw_rect(pymupdf.Rect(r0, y0, r1, y1), color=orange, width=1.2)
        label(doc[p], r0 + 2, y1 + 9, '정답표', orange, 8)
    mat = pymupdf.Matrix(zoom, zoom)
    for pg in doc:
        pg.get_pixmap(matrix=mat).save(os.path.join(folder, 'pages', f'p{pg.number:03d}.png'))
    # solution crops, stacked
    for p in exam['problems']:
        if not p['sol']:
            continue
        w = max(s[3] - s[1] for s in p['sol']) + 20
        h = sum(s[4] - s[2] + 14 for s in p['sol']) + 22
        sd = pymupdf.open()
        sp = sd.new_page(width=w, height=h)
        label(sp, 4, 12, f"{p['n']}번  정답 {p['ans'] or '?'}  |  {p['title']}", red, 9)
        y = 20
        for s in p['sol']:
            r = pymupdf.Rect(10, y, 10 + s[3] - s[1], y + s[4] - s[2])
            sp.show_pdf_page(r, src, s[0], clip=pymupdf.Rect(s[1:]))
            sp.draw_rect(r, color=green, width=0.6)
            label(sp, r.x1 - 50, r.y0 + 9, f'p{s[0]}', green, 7)
            y += s[4] - s[2] + 14
        sp.get_pixmap(matrix=pymupdf.Matrix(1.4, 1.4)).save(os.path.join(folder, 'sols', f"s{p['n']:03d}.png"))
        sd.close()
    lines = [f"{exam['title']}  (쪽 {info['pages']}, 방식 {info['mode']})", '',
             'n | page | y | box | ans (출처) | 해설 조각 | 제목']
    for p in exam['problems']:
        lines.append(f"{p['n']} | {p['page']} | {p['y']} | {[round(v) for v in p['box']]} | {p['ans'] or '-'} ({info['answer_source'].get(str(p['n']), '')}) | "
                     f"{' '.join('p%d:%d-%d' % (s[0], s[2], s[4]) for s in p['sol']) or '-'} | {p['title']}")
    lines += ['', '확인할 것:'] + (check(exam, info) or ['(없음)'])
    lines += ['', '단 나눔 x (쪽: x, 0=한 단): ' + ', '.join(f'{k}:{v}' for k, v in info['split'].items())]
    with open(os.path.join(folder, 'report.txt'), 'w', encoding='utf-8') as f:
        f.write('\n'.join(lines) + '\n')
    src.close()
    doc.close()


# ---------------------------------------------------------------- main
def main():
    sys.stdout.reconfigure(encoding='utf-8')
    ap = argparse.ArgumentParser(description='문제 PDF + 해설 PDF -> 오일러 노트 문제집 PDF (문제마다 정답·해설 버튼)')
    ap.add_argument('problems', help='문제 PDF (또는 문제와 해설이 다 든 PDF)')
    ap.add_argument('solutions', nargs='?', help='해설 PDF')
    ap.add_argument('-o', '--out', required=True, help='결과 PDF')
    ap.add_argument('--key', help='빠른 정답 PDF (문제와 해설 사이에 넣는다)')
    ap.add_argument('--title')
    ap.add_argument('--split', type=int, help='한 PDF일 때 해설이 시작하는 쪽 (1부터)')
    ap.add_argument('--plan', help='고치기 JSON')
    ap.add_argument('--dump', help='확인용 폴더')
    ap.add_argument('--sol-text', action='store_true')
    a = ap.parse_args()
    outp = os.path.abspath(a.out)
    for s in (a.problems, a.solutions, a.key):
        if s and os.path.abspath(s) == outp:
            raise SystemExit('결과 파일이 원본과 같다. 원본은 덮어쓰지 않는다.')
    plan = {}
    if a.plan:
        with open(a.plan, encoding='utf-8') as f:
            plan = json.load(f)
    title = a.title or os.path.splitext(os.path.basename(outp))[0]
    out, exam, info, lay = build(a.problems, a.solutions, a.key, plan, title, a.split, a.sol_text)
    os.makedirs(os.path.dirname(outp) or '.', exist_ok=True)
    size = save_pdf(out, exam, outp)
    out.close()
    ps = exam['problems']
    print(f'만듦: {outp} ({size:,} B, 쪽 {info["pages"]})')
    print(f'문제 {len(ps)}개, 정답 {sum(1 for p in ps if p["ans"])}개, 해설 {sum(1 for p in ps if p["sol"])}개')
    for w in check(exam, info):
        print('확인: ' + w)
    if a.dump:
        dump(outp, exam, info, lay, a.dump)
        print(f'확인용: {os.path.abspath(a.dump)} (report.txt, pages/, sols/)')


if __name__ == '__main__':
    main()
