"""PDF (and HWP) library: page rendering, handwriting storage, notebooks, search.

Handwriting lives in a hidden `.sidetab` folder next to the file (so it travels with the file). A copy of it is
also written into the PDF itself (inkfile.py), so other programs show it; everything here reads the PDF as it
was before that (inkfile.pristine). A HWP is drawn from the PDF Hancom made of it (.sidetab/<name>.view.pdf).
Exporting with the handwriting drawn in is desk.Desk.export().

Two locks: `lock` guards the handwriting (held for moments), `draw` guards everything that uses MuPDF
(held while a page is drawn). Whoever needs both takes `draw` first.
"""
import base64
import collections
import ctypes
import io
import json
import logging
import os
import threading
import time

import pymupdf
from PIL import Image

import inkfile

log = logging.getLogger("pdf")
EXPORT_SUFFIX = "_필기"
HWP_EXT = (".hwp", ".hwpx")


def view_of(path):
    """The PDF that stands for a HWP on screen."""
    d, n = os.path.split(path)
    return os.path.join(d, ".sidetab", n + ".view.pdf")


def make_id(path):
    return base64.urlsafe_b64encode(os.path.abspath(path).encode("utf-8")).decode().rstrip("=")


def _decode_id(doc_id):
    pad = "=" * (-len(doc_id) % 4)
    return base64.urlsafe_b64decode(doc_id + pad).decode("utf-8")


# ---- ink geometry (must match web/shared/ink.js) ------------------------------------------------
def pressure_width(base, p, tool):
    if tool == "hl":
        return base
    p = min(1.0, max(0.0, p))
    if tool == "pencil":                 # colored pencil (tablet app): its line changes less with pressure
        return base * (0.5 + 0.5 * p)
    return base * (0.3 + 0.7 * p ** 0.8)


def pencil_rgb(rgb):
    """Colored pencil away from the tablet: drawn solid, a little lighter (the tablet adds the paper grain)."""
    return tuple(c + (1 - c) * 0.22 for c in rgb)


# ---- note paper (same as the tablet app's Paper.kt) -----------------------------------------------
MM = 72 / 25.4
PAPER_KINDS = ("lined", "grid", "dot", "cornell", "blank")


def parse_tpl(tpl):
    """'lined' / 'grid' (the first sizes: 22.7 pt lines, 14.17 pt squares) or 'kind:pitch' -> (kind, pitch)."""
    kind, _, v = (tpl or "").partition(":")
    if kind not in PAPER_KINDS:
        return "", 0.0
    try:
        p = float(v) if v else None
    except ValueError:
        p = None
    if p is None or not 3 <= p <= 60:
        p = {"lined": 22.7, "grid": 14.17, "dot": 5 * MM, "cornell": 8 * MM}.get(kind, 0.0)
    return kind, p


def ink_runs(pts, base, tool):
    """Split a stroke into polylines whose segments share one (quantized) width."""
    n = len(pts) // 3
    if n == 0:
        return []
    xy = [(pts[3 * i], pts[3 * i + 1]) for i in range(n)]
    ws = [pressure_width(base, pts[3 * i + 2], tool) for i in range(n)]
    if n == 1:
        return [(ws[0], [xy[0], xy[0]])]
    step = max(base * 0.08, 0.05)
    runs = []
    cur_w, cur = None, None
    for i in range(n - 1):
        w = round(((ws[i] + ws[i + 1]) / 2) / step) * step
        w = max(w, step)
        if w != cur_w:
            if cur:
                runs.append((cur_w, cur))
            cur_w, cur = w, [xy[i]]
        cur.append(xy[i + 1])
    runs.append((cur_w, cur))
    return runs


def _rgb(hexcolor):
    h = hexcolor.lstrip("#")
    return tuple(int(h[i:i + 2], 16) / 255 for i in (0, 2, 4))


def _set_hidden(path):
    try:
        ctypes.windll.kernel32.SetFileAttributesW(str(path), 0x2)
    except Exception:
        pass


class NotesUnreadable(Exception):
    pass


class PdfLibrary:
    def __init__(self, folders, recent_file=None):
        self.folders = [os.path.abspath(f) for f in folders if f and os.path.isdir(f)]
        # PDFs opened from anywhere with Windows "Open with > SideTab" (kept as a recent list)
        self.recent_file = recent_file
        self.extra = []
        if recent_file and os.path.exists(recent_file):
            try:
                with open(recent_file, "r", encoding="utf-8") as f:
                    self.extra = [p for p in json.load(f) if isinstance(p, str)]
            except (OSError, ValueError):
                self.extra = []
        # Search covers everything under these roots (e.g. the user folder), not only the listed folders.
        self.roots = []
        self._index = []
        self._index_t = 0.0
        self.lock = threading.RLock()
        self.draw = threading.RLock()
        self.used = {}              # doc_id -> when its handwriting was last needed (see trim)
        self._docs = collections.OrderedDict()  # path -> (mtime, doc)
        self._renders = collections.OrderedDict()  # key -> bytes
        self._render_bytes = 0
        self.ann_cache = {}  # doc_id -> dict
        self._backed_up = set()
        self._warned = set()
        self.last_op = 0.0
        self.dirty_since = 0.0
        self.dirty = set()
        self.notes_dir = None       # where "new note" PDFs are made
        self._rules = {}
        # PDFs opened with the older host (keep.json): taken over once by desk.Desk
        self.keep_file = os.path.join(os.path.dirname(recent_file), "keep.json") if recent_file else None
        self.opened = {}
        if self.keep_file and os.path.exists(self.keep_file):
            try:
                with open(self.keep_file, "r", encoding="utf-8") as f:
                    k = json.load(f)
                self.opened = {p: t for p, t in k.get("opened", {}).items() if isinstance(p, str)}
            except (OSError, ValueError):
                pass
        self.img_cache = None       # pictures just captured / pasted, before they belong to a PDF
        self._history_done = set()
        self.on_saved = None        # (pdf path, doc_id) after its notes file was written (inkfile.Baker.want)

    # ---- files ---------------------------------------------------------------------------------
    def add_external(self, path):
        """Remember a PDF the user opened explicitly (Open with); returns its id."""
        ap = os.path.abspath(path)
        if not ap.lower().endswith(".pdf") or not os.path.isfile(ap):
            raise FileNotFoundError(ap)
        with self.lock:
            key = os.path.normcase(ap)
            self.extra = [p for p in self.extra if os.path.normcase(p) != key]
            self.extra.insert(0, ap)
            del self.extra[40:]
            if self.recent_file:
                try:
                    with open(self.recent_file, "w", encoding="utf-8") as f:
                        json.dump(self.extra, f, ensure_ascii=False, indent=1)
                except OSError:
                    pass
        return make_id(ap)

    # ---- ruled lines ---------------------------------------------------------------------------------
    def rules(self, doc_id, n):
        """{"y0", "p", "y1"}: first ruled line, pitch and last line of page n (points), or None."""
        key = (doc_id, n)
        if key in self._rules:
            return self._rules[key]
        path = self.path_of(doc_id)
        res = None
        with self.draw:
            doc = pymupdf.open(view_of(path) if path.lower().endswith(HWP_EXT) else inkfile.pristine(path))
            try:
                page = doc[n]
                w, h = page.rect.width, page.rect.height
                tpl = (doc.metadata.get("subject") or "").partition("sidetab-note:")[2]
                kind, pitch = parse_tpl(tpl)
                if kind == "lined":
                    res = {"y0": 90.0, "p": pitch, "y1": h - 40}
                elif kind in ("grid", "dot"):
                    res = {"y0": pitch, "p": pitch, "y1": h - 2}
                elif kind == "cornell":
                    res = {"y0": 80.0 + pitch, "p": pitch, "y1": h - 150}
                elif not tpl:
                    ys = []
                    for d in page.get_drawings()[:6000]:
                        for it in d.get("items", []):
                            if it[0] == "l":
                                a, b = it[1], it[2]
                                if abs(a.y - b.y) < 0.6 and abs(a.x - b.x) > 0.4 * w:
                                    ys.append((a.y + b.y) / 2)
                            elif it[0] == "re":
                                r = it[1]
                                if r.height < 1.6 and r.width > 0.4 * w:
                                    ys.append((r.y0 + r.y1) / 2)
                    ys.sort()
                    u = []
                    for y in ys:
                        if not u or y - u[-1] > 1.0:
                            u.append(y)
                    if len(u) >= 5:
                        df = sorted(b - a for a, b in zip(u, u[1:]))
                        p = df[len(df) // 2]
                        if 8 <= p <= 60:
                            best, start = (0, 0), 0          # the longest run of evenly spaced lines
                            for k in range(1, len(u)):
                                if abs(u[k] - u[k - 1] - p) > 0.08 * p:
                                    start = k
                                if k - start > best[1] - best[0]:
                                    best = (start, k)
                            if best[1] - best[0] >= 4:
                                p = (u[best[1]] - u[best[0]]) / (best[1] - best[0])
                                res = {"y0": round(u[best[0]], 2), "p": round(p, 3), "y1": round(u[best[1]], 2)}
            finally:
                doc.close()
        if len(self._rules) > 400:
            self._rules.clear()
        self._rules[key] = res
        return res

    # ---- pictures pasted into notes ------------------------------------------------------------
    # A picture is a stroke-like object {"tool": "img", "src": "<sha1>.png", "pts": [x0, y0, 1, x1, y1, 1]}.
    # The file lives next to the PDF's notes (.sidetab/img); fresh ones wait in the cache folder.
    def save_image(self, data):
        import hashlib
        if not self.img_cache:
            raise OSError("no picture folder")
        os.makedirs(self.img_cache, exist_ok=True)
        name = hashlib.sha1(data).hexdigest()[:20] + ".png"
        path = os.path.join(self.img_cache, name)
        if not os.path.exists(path):
            with open(path, "wb") as f:
                f.write(data)
        return name

    def lift(self, doc_id, page_no, clip):
        """The PDF's own content inside clip=(x0, y0, x1, y1) (page points) as a sharp PNG, stored like
        a pasted picture. Used to move / copy text and figures of the PDF without touching the file."""
        path = self.path_of(doc_id)
        with self.draw:
            doc = self._doc(path)
            page = doc[page_no]
            r = pymupdf.Rect(*clip) & page.rect
            if r.is_empty or r.width < 2 or r.height < 2:
                raise ValueError("empty region")
            z = min(4.0, 2600.0 / max(r.width, r.height))
            png = page.get_pixmap(matrix=pymupdf.Matrix(z, z), clip=r, alpha=False).tobytes("png")
        return self.save_image(png), png

    def _img_dir(self, pdf_path):
        return os.path.join(os.path.dirname(pdf_path), ".sidetab", "img")

    def image_path(self, doc_id, src):
        if not src or os.path.basename(src) != src or not src.endswith(".png"):
            raise FileNotFoundError(src)
        p = os.path.join(self._img_dir(self.path_of(doc_id)), src)
        if os.path.exists(p):
            return p
        c = os.path.join(self.img_cache or "", src)
        if os.path.exists(c):
            return c
        raise FileNotFoundError(src)

    def _adopt_images(self, doc_id, strokes):
        """Copy pictures used by these strokes from the cache to the PDF's own folder."""
        import shutil
        try:
            d = self._img_dir(self.path_of(doc_id))
        except FileNotFoundError:
            return
        for s in strokes:
            src = s.get("src") if isinstance(s, dict) and s.get("tool") == "img" else None
            if not src or os.path.basename(src) != src:
                continue
            dst = os.path.join(d, src)
            c = os.path.join(self.img_cache or "", src)
            if not os.path.exists(dst) and os.path.exists(c):
                try:
                    os.makedirs(d, exist_ok=True)
                    _set_hidden(os.path.dirname(d))
                    shutil.copyfile(c, dst)
                except OSError as e:
                    log.warning("could not store picture %s (%s)", src, e)

    # ---- blank notebooks -----------------------------------------------------------------------
    def set_notes_dir(self, path):
        try:
            os.makedirs(path, exist_ok=True)
        except OSError:
            return
        self.notes_dir = os.path.abspath(path)
        with self.lock:
            if self.notes_dir not in self.folders:
                self.folders.append(self.notes_dir)

    def is_note(self, path):
        return bool(self.notes_dir) and os.path.normcase(os.path.dirname(os.path.abspath(path))) == os.path.normcase(self.notes_dir)

    @staticmethod
    def _paper(page, tpl):
        """Rule a blank page: lined, grid (squares), dot, cornell or blank, at the pitch in tpl
        ('lined' = 8 mm lines, 'grid' = 5 mm squares; 'kind:pitch' from the tablet's new-note card)."""
        w, h = page.rect.width, page.rect.height
        kind, step = parse_tpl(tpl)
        sh = page.new_shape()
        if kind == "lined":
            y = 90.0
            while y < h - 40:
                sh.draw_line((40, y), (w - 40, y))
                y += step
            sh.finish(color=(0.60, 0.67, 0.78), width=0.6)
        elif kind == "grid":
            x = step
            while x < w - 1:
                sh.draw_line((x, 0), (x, h))
                x += step
            y = step
            while y < h - 1:
                sh.draw_line((0, y), (w, y))
                y += step
            sh.finish(color=(0.70, 0.75, 0.83), width=0.5)
        elif kind == "dot":
            y = step
            while y < h - 1:
                x = step
                while x < w - 1:
                    sh.draw_circle((x, y), 0.75)
                    x += step
                y += step
            sh.finish(color=None, fill=(0.55, 0.60, 0.69))
        elif kind == "cornell":
            bottom = h - 150
            y = 80.0 + step
            while y < bottom - 2:
                sh.draw_line((40, y), (w - 40, y))
                y += step
            sh.finish(color=(0.60, 0.67, 0.78), width=0.6)
            sh.draw_line((40, 80), (w - 40, 80))
            sh.draw_line((170, 80), (170, bottom))
            sh.draw_line((40, bottom), (w - 40, bottom))
            sh.finish(color=(0.44, 0.52, 0.66), width=1.0)
        sh.commit()

    def new_note(self, tpl="lined", pages=3, name=None):
        if not self.notes_dir:
            raise OSError("no notes folder")
        if not parse_tpl(tpl)[0]:
            tpl = "lined"
        os.makedirs(self.notes_dir, exist_ok=True)
        base = "".join(ch for ch in name if ch not in '\\/:*?"<>|').strip() if name else ""
        base = base or time.strftime("노트 %Y-%m-%d %H%M")
        path = os.path.join(self.notes_dir, base + ".pdf")
        k = 2
        while os.path.exists(path):
            path = os.path.join(self.notes_dir, f"{base} ({k}).pdf")
            k += 1
        with self.draw:
            doc = pymupdf.open()
            for _ in range(pages):
                self._paper(doc.new_page(width=595, height=842), tpl)
            doc.set_metadata({"producer": "SideTab", "subject": "sidetab-note:" + tpl})
            doc.save(path, deflate=True)
            doc.close()
        return make_id(path)

    def set_roots(self, roots):
        self.roots = [os.path.abspath(r) for r in roots if r and os.path.isdir(r)]

    def build_index(self, max_files=40000):
        """All PDFs under the search roots (run in a worker thread; refreshed every few minutes)."""
        out, hwp = [], []
        skip = {"$recycle.bin", "system volume information", "node_modules", ".git", "appdata", ".sidetab"}
        for root in self.roots:
            for d, dirs, files in os.walk(root):
                dirs[:] = [x for x in dirs if x.lower() not in skip and not x.startswith(".")]
                for f in files:
                    if f.lower().endswith(".pdf"):
                        out.append(os.path.join(d, f))
                    elif f.lower().endswith((".hwp", ".hwpx")):
                        hwp.append(os.path.join(d, f))
                if len(out) >= max_files:
                    break
        self._index = out
        self._hwp_index = hwp[:max_files]
        self._index_t = time.time()
        return len(out)

    def hwp_path_of(self, doc_id):
        """A HWP / HWPX file found with the search (the tablet app reads those through a PDF made of them)."""
        try:
            p = _decode_id(doc_id)
        except Exception:
            raise FileNotFoundError(doc_id)
        ok = os.path.normcase(p) in getattr(self, "_hwp_extra", ()) or self._allowed(p)
        if not p.lower().endswith((".hwp", ".hwpx")) or not ok or not os.path.isfile(p):
            raise FileNotFoundError(p)
        return p

    def add_hwp(self, path):
        """A HWP the user pointed at on this computer (open in Hancom, or "Open with"): its id."""
        ap = os.path.abspath(path)
        if not ap.lower().endswith((".hwp", ".hwpx")) or not os.path.isfile(ap):
            raise FileNotFoundError(ap)
        if not hasattr(self, "_hwp_extra"):
            self._hwp_extra = set()
        self._hwp_extra.add(os.path.normcase(ap))
        return make_id(ap)

    def search(self, q, limit=60, hwp=False):
        import unicodedata
        words = [w for w in unicodedata.normalize("NFKC", q).lower().split() if w]
        if not words:
            return []
        hits = []
        for p in (list(self._index) + list(getattr(self, "_hwp_index", [])) if hwp else self._index):
            name = unicodedata.normalize("NFKC", os.path.basename(p)).lower()
            squeezed = name.replace(" ", "").replace("_", "").replace("+", "")
            if all(w in name or w in squeezed for w in words):
                try:
                    st = os.stat(p)
                except OSError:
                    continue
                hits.append({"id": make_id(p), "name": os.path.basename(p), "folder": os.path.dirname(p),
                             "mtime": st.st_mtime, "size": st.st_size,
                             "exported": os.path.splitext(p)[0].endswith(EXPORT_SUFFIX),
                             "annotated": os.path.exists(self._ann_path(p))})
        hits.sort(key=lambda d: -d["mtime"])
        return hits[:limit]

    def _allowed(self, path):
        ap = os.path.abspath(path)
        for r in self.roots:
            try:
                if os.path.commonpath([ap, r]) == r:
                    return True
            except ValueError:
                pass
        if os.path.normcase(ap) in {os.path.normcase(p) for p in self.extra}:
            return True
        for f in self.folders:
            try:
                if os.path.commonpath([ap, f]) == f:
                    return True
            except ValueError:
                pass
        return False

    def path_of(self, doc_id):
        try:
            p = _decode_id(doc_id)
        except Exception:
            raise FileNotFoundError(doc_id)
        if not p.lower().endswith((".pdf",) + HWP_EXT) or not self._allowed(p) or not os.path.isfile(p):
            raise FileNotFoundError(p)
        return p

    # ---- rendering -----------------------------------------------------------------------------
    def _doc(self, path):
        """The open document (call with `draw` held). A HWP: the PDF made of it."""
        if path.lower().endswith(HWP_EXT):
            path = view_of(path)
        src = inkfile.pristine(path)                # (without the ink written into the file)
        mtime = (src, os.path.getmtime(src))
        hit = self._docs.get(path)
        if hit and hit[0] == mtime:
            self._docs.move_to_end(path)
            return hit[1]
        if hit:
            self._docs.pop(path)[1].close()
        # Read into memory: an open file handle would stop the user from renaming or deleting the PDF
        # in Explorer while it is cached here.
        with open(src, "rb") as f:
            data = f.read()
        doc = pymupdf.open(stream=data, filetype="pdf")
        self._docs[path] = (mtime, doc, len(data))
        while len(self._docs) > 1 and (len(self._docs) > 4 or sum(d[2] for d in self._docs.values()) > 120 * 1048576):
            self._docs.popitem(last=False)[1][1].close()
        return doc

    def close_doc(self, path):
        """Forgets the open PDF (it is about to be replaced, or nobody looks at it any more)."""
        with self.draw:
            hit = self._docs.pop(path, None)
            if hit:
                hit[1].close()
            for k in [k for k in self._renders if k[0] == path]:
                self._render_bytes -= len(self._renders.pop(k))

    def info(self, doc_id):
        path = self.path_of(doc_id)
        with self.draw:
            pages = [{"w": round(p.rect.width, 2), "h": round(p.rect.height, 2)} for p in self._doc(path)]
        return {"id": doc_id, "name": os.path.basename(path), "pages": pages}

    def render_path(self, path, page_no, width, clip=None):
        """Page image `width` px wide. With clip=(x0,y0,x1,y1) in page points, only that part
        is rendered (at the same scale), for sharp text when zoomed in far."""
        width = int(max(64, min(16384 if clip else 4096, width)))
        src = inkfile.pristine(view_of(path) if path.lower().endswith(HWP_EXT) else path)
        key = (path, src, os.path.getmtime(src), page_no, width, clip)
        with self.draw:
            hit = self._renders.get(key)
            if hit:
                self._renders.move_to_end(key)
                return hit
            page = self._doc(path)[page_no]
            zoom = width / page.rect.width
            if clip:
                r = pymupdf.Rect(*clip) & page.rect
                if r.is_empty:
                    raise IndexError("empty clip")
                zoom = min(zoom, (8_000_000 / max(1.0, r.width * r.height)) ** 0.5)     # ~8 MP at most
                pix = page.get_pixmap(matrix=pymupdf.Matrix(zoom, zoom), clip=r, alpha=False)
            else:
                pix = page.get_pixmap(matrix=pymupdf.Matrix(zoom, zoom), alpha=False)
            img = Image.frombytes("RGB", (pix.width, pix.height), pix.samples)
            pix = None
        buf = io.BytesIO()
        # (it only goes to the window on this computer: WebP made it a third the size, and ten times slower)
        img.save(buf, "JPEG", quality=94, subsampling=0)
        data = buf.getvalue()
        with self.draw:
            if key not in self._renders:
                self._renders[key] = data
                self._render_bytes += len(data)
            while self._render_bytes > 24 * 1048576 and self._renders:
                self._render_bytes -= len(self._renders.popitem(last=False)[1])
        return data

    # ---- annotations ---------------------------------------------------------------------------
    @staticmethod
    def _ann_path(pdf_path):
        d, name = os.path.split(pdf_path)
        return os.path.join(d, ".sidetab", name + ".json")

    def get_ann(self, doc_id):
        with self.lock:
            self.used[doc_id] = time.time()
            if doc_id in self.ann_cache:
                return self.ann_cache[doc_id]
            path = self.path_of(doc_id)
            ap = self._ann_path(path)
            data = {"v": 1, "strokes": {}}
            if os.path.exists(ap):
                # A notes file that cannot be read right now (locked by a sync tool, half written)
                # must never be treated as "no notes": the next save would overwrite it.
                try:
                    with open(ap, "r", encoding="utf-8") as f:
                        data = json.load(f)
                except Exception as e:
                    log.error("notes file unreadable, not opening: %s (%s)", ap, e)
                    raise NotesUnreadable(ap)
                if ap not in self._backed_up and os.path.getsize(ap) > 30:
                    self._backed_up.add(ap)
                    try:   # one backup per session of what was there before this session's edits
                        import shutil
                        shutil.copyfile(ap, ap + ".bak")
                    except OSError:
                        pass
            data.setdefault("strokes", {})
            self.ann_cache[doc_id] = data
            if self._replay(ap, data):
                self._touched(doc_id)
            return data

    # ---- the journal: every edit is on the disk before the window or the tablet hears that it is stored.
    # The notes file itself is written a few seconds after the last stroke; if this program or the laptop dies
    # before that, the lines in <name>.pdf.json.ops hold what happened since (they go when the file is written).
    def _journal(self, doc_id, s, g):
        try:
            p = self._ann_path(self.path_of(doc_id)) + ".ops"
            os.makedirs(os.path.dirname(p), exist_ok=True)
            with open(p, "a", encoding="utf-8") as f:
                f.write(json.dumps({"s": s, "g": g}, ensure_ascii=False, separators=(",", ":")) + "\n")
                f.flush()
                os.fsync(f.fileno())
        except OSError as e:
            log.warning("journal: %s", e)

    @staticmethod
    def _replay(ap, data):
        try:
            with open(ap + ".ops", "r", encoding="utf-8", errors="replace") as f:
                lines = f.read().split("\n")
        except OSError:
            return 0
        S, G, n = data["strokes"], data.setdefault("gone", {}), 0
        for ln in lines:
            try:
                j = json.loads(ln) if ln else None
            except ValueError:
                continue                        # (the last line, cut off)
            if not isinstance(j, dict):
                continue
            for s in j.get("s", []):
                m = s.get("m", 0)
                if m >= S.get(s["id"], {}).get("m", 0) and m > G.get(s["id"], 0) * 1000 + 999:
                    n += S.get(s["id"]) != s
                    S[s["id"]] = s
                    G.pop(s["id"], None)
            for k, t in j.get("g", {}).items():
                if S.get(k, {}).get("m", 0) <= t * 1000 + 999:
                    n += S.pop(k, None) is not None
                    G[k] = max(t, G.get(k, 0))
        if n:
            log.info("%d edits taken back from the journal of %s", n, os.path.basename(ap)[:-5])
        return n or 1

    def recover(self, paths):
        """At the start: notes whose journal was left behind are put in order before anybody reads the files."""
        for p in paths:
            if os.path.exists(self._ann_path(p) + ".ops"):
                try:
                    self.get_ann(make_id(p))
                except (OSError, NotesUnreadable) as e:
                    log.warning("recover %s: %s", os.path.basename(p), e)
        self.flush(force=True)

    def apply(self, doc_id, op, replay_ts=None, trust=False, at_ms=None):
        """Store one edit. trust: the strokes carry their own time of change ("m", from a tablet whose
        clock agrees with ours), which is kept, so both copies end up identical. replay_ts (ms): the
        edit is sent AGAIN after a break and was made at that time. at_ms: when the window made it (its clock is ours):
        kept as its time, so that an edit sent again later is never older than one that was made before it.
        Whatever happened to a stroke after that (erased, moved, put back -- here or there) stays: an
        old edit must not bring erased writing back or undo a move.
        Returns "ok", "part" (some of it was out of date), "skip" (all of it) or False."""
        with self.lock:
            ann = self.get_ann(doc_id)
            kind = op.get("op")
            skipped = done = 0
            put, out = [], {}                      # for the journal
            now = int(time.time() * 1000)
            if at_ms:
                now = min(int(at_ms), now + 5000)
            gone = ann.setdefault("gone", {})       # remembered, so the other copy erases it too
            if kind == "add":
                for s in op.get("s", []):
                    if not isinstance(s, dict) or "id" not in s:
                        continue
                    at = int(s["m"]) if trust and s.get("m") else replay_ts
                    if at is not None:
                        cur = ann["strokes"].get(s["id"])
                        if (cur is not None and cur.get("m", 0) > at) or \
                                (replay_ts is not None and s["id"] in gone and gone[s["id"]] * 1000 + 999 >= at):
                            skipped += 1
                            continue
                    if not (trust and s.get("m")):
                        s["m"] = max(now, ann["strokes"].get(s["id"], {}).get("m", 0))       # when this computer last stored it (for merging)
                    if s["id"] in gone and s["m"] <= gone[s["id"]] * 1000 + 999:
                        s["m"] = max(now, int(gone[s["id"]]) * 1000 + 1000)      # put back (undo) in the second it was erased
                    ann["strokes"][s["id"]] = s
                    gone.pop(s["id"], None)
                    put.append(s)
                    done += 1
                self._adopt_images(doc_id, op.get("s", []))
            elif kind in ("del", "clear"):
                ids = op.get("ids", []) if kind == "del" else \
                    [k for k, s in ann["strokes"].items() if s.get("pg") == op.get("pg")]
                for sid in ids:
                    cur = ann["strokes"].get(sid)
                    if cur is None:
                        continue
                    if replay_ts is not None and cur.get("m", 0) > replay_ts:
                        skipped += 1
                        continue
                    del ann["strokes"][sid]
                    gone[sid] = out[sid] = max(int((replay_ts or now) / 1000), int(cur.get("m", 0) / 1000))
                    done += 1
            else:
                return False
            if not done:
                return "skip"
            self._journal(doc_id, put, out)
            self._touched(doc_id)
            return "part" if skipped else "ok"

    def _touched(self, doc_id):
        self.dirty.add(doc_id)
        self.last_op = time.time()
        if not self.dirty_since:
            self.dirty_since = self.last_op

    def drop(self, doc_id, save=False):
        """Handwriting nobody shows any more leaves memory (after it is saved)."""
        with self.lock:
            if doc_id in self.dirty or save:
                self.flush(force=True)
            if doc_id not in self.dirty:
                self.ann_cache.pop(doc_id, None)
                self.used.pop(doc_id, None)

    def trim(self, keep=(), idle=300):
        now = time.time()
        with self.lock:
            for d in [d for d in self.ann_cache if d not in keep and d not in self.dirty and now - self.used.get(d, 0) > idle]:
                self.ann_cache.pop(d)
                self.used.pop(d, None)

    def merge_ann(self, doc_id, data):
        """Join another computer's version of a PDF's notes into this one's (see sync.merge_notes).
        Returns True if this computer's notes changed."""
        import sync
        with self.lock:
            cur = self.get_ann(doc_id)
            before = sync.notes_hash(cur)
            both = sync.merge_notes(cur, {"strokes": dict(data.get("strokes", {})), "gone": dict(data.get("gone", {}))})
            for k in [k for k, t in both["gone"].items() if time.time() - t > 120 * 86400]:
                del both["gone"][k]
            if sync.notes_hash(both) == before:
                return False
            cur["strokes"], cur["gone"] = both["strokes"], both["gone"]
            self._adopt_images(doc_id, list(cur["strokes"].values()))
            self._touched(doc_id)
        self.flush(force=True)
        return True

    def flush(self, force=False):
        # Not while strokes are still coming in (serialising a big notebook every 1.5 s made writing
        # stutter): 3 s after the last stroke, or at the latest 10 s after the first unsaved one.
        now = time.time()
        if not force and self.dirty and now - self.last_op < 2 and now - self.dirty_since < 8:
            return
        with self.lock:
            dirty, self.dirty = self.dirty, set()
            self.dirty_since = 0.0
            for doc_id in dirty:
                try:
                    path = self.path_of(doc_id)
                except FileNotFoundError:
                    # the PDF was renamed/moved while open: keep the notes in memory and keep trying
                    self.dirty.add(doc_id)
                    if doc_id not in self._warned:
                        self._warned.add(doc_id)
                        log.warning("PDF for unsaved notes is gone (renamed or moved?): %s", doc_id[:40])
                    continue
                try:
                    ap = self._ann_path(path)
                    os.makedirs(os.path.dirname(ap), exist_ok=True)
                    _set_hidden(os.path.dirname(ap))
                    tmp = ap + ".tmp"
                    text = json.dumps(self.ann_cache[doc_id], ensure_ascii=False, separators=(",", ":"))  # C encoder
                    with open(tmp, "w", encoding="utf-8") as f:
                        f.write(text)
                        f.flush()
                        os.fsync(f.fileno())                          # (a power cut must not leave an empty file)
                    self._keep_history(ap)
                    os.replace(tmp, ap)
                    if os.path.exists(ap + ".ops"):
                        os.remove(ap + ".ops")
                    if self.on_saved:
                        self.on_saved(path, doc_id)
                except OSError as e:
                    # e.g. a sync tool holding the file: keep it dirty and try again next round
                    self.dirty.add(doc_id)
                    log.warning("could not save notes for %s (%s); will retry", os.path.basename(path), e)

    def _keep_history(self, ap):
        """Before the first save of a day replaces a notes file, keep that file as it was
        (.sidetab/history/<name>.<date>.json, the newest 10 per PDF). Handwriting erased or
        overwritten by any mistake can be brought back from there."""
        day = time.strftime("%Y%m%d")
        if (ap, day) in self._history_done:
            return
        self._history_done.add((ap, day))
        try:
            if not os.path.exists(ap) or os.path.getsize(ap) < 40:
                return
            import shutil
            hd = os.path.join(os.path.dirname(ap), "history")
            os.makedirs(hd, exist_ok=True)
            name = os.path.basename(ap)
            dst = os.path.join(hd, f"{name[:-5]}.{day}.json")
            if not os.path.exists(dst):
                shutil.copyfile(ap, dst)
            old = sorted(f for f in os.listdir(hd) if f.startswith(name[:-5] + ".") and f.endswith(".json"))
            for f in old[:-10]:
                os.remove(os.path.join(hd, f))
        except OSError as e:
            log.warning("could not keep a history copy of %s (%s)", ap, e)

    # ---- handwriting drawn into a page ------------------------------------------------------------
    def burn(self, page, strokes, doc_id):
        """Draws handwriting, pictures and covers onto a page as vector paths (call with `draw` held)."""
        items = sorted(strokes, key=lambda s: (s.get("tool") != "hl", s.get("z", 0)))
        derot = page.derotation_matrix if page.rotation else None

        def box(p):
            r = pymupdf.Rect(min(p[0], p[3]), min(p[1], p[4]), max(p[0], p[3]), max(p[1], p[4]))
            return r * derot if derot is not None else r
        covers = [s for s in items if s.get("tool") == "cover" and len(s.get("pts", [])) >= 6]
        if covers:             # parts of the PDF that were moved away or deleted: painted over
            sh = page.new_shape()
            for s in covers:
                sh.draw_rect(box(s["pts"]))
            sh.finish(color=None, fill=(1, 1, 1))
            sh.commit(overlay=True)
        for s in items:        # pictures first: handwriting stays on top of them
            if s.get("tool") != "img":
                continue
            try:
                page.insert_image(box(s["pts"]), filename=self.image_path(doc_id, s.get("src")), keep_proportion=False,
                                  rotate=-page.rotation if page.rotation else 0)
            except Exception as e:
                log.warning("picture left out (%s)", e)
        shape = page.new_shape()
        for s in items:
            if s.get("tool") in ("img", "cover"):
                continue
            color = _rgb(s.get("c", "#000000"))
            if s.get("tool") == "pencil":
                color = pencil_rgb(color)
            hl = s.get("tool") == "hl"
            for w, pts in ink_runs(s.get("pts", []), float(s.get("w", 1.5)), s.get("tool")):
                P = [pymupdf.Point(x, y) for x, y in pts]
                if derot is not None:
                    P = [p * derot for p in P]
                shape.draw_polyline(P)
                shape.finish(color=color, width=w, lineCap=1, lineJoin=1, closePath=False,
                             stroke_opacity=0.35 if hl else 1,
                             dashes=("[%.2f %.2f] 0" % (w * 2.6, w * 2.8)) if s.get("d") else None)
        shape.commit(overlay=True)
