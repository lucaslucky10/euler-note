"""The desktop app's side of the host: the library, the documents, and the live link with the tablet.

A document is known by its relative name everywhere ("노트/물리.pdf", "노트북 파일/다운로드/x.pdf"), the same
name on the tablet (see sync.py). What is kept in step, both ways:

  handwriting      stroke by stroke, live (op), also the stroke being written right now (live); after a
                   break both copies are merged (later change wins, erased stays erased)
  PDFs, HWPs       notebooks at once; other PDFs only in the list until they are opened (want)
  changed pages    by version: "pv" (ms of the last page edit); the newer PDF replaces the older
  folders, stars,  one flat map key -> [value, time], merged key by key (Meta)
  ○/✕ marks
  deleted          gone.json + the trash folder; renamed: a message, else new name + gone old one

Nothing here runs unless the app is open.
"""
import asyncio
import hashlib
import io
import json
import logging
import os
import re
import shutil
import subprocess
import threading
import time
import unicodedata
from itertools import accumulate

import pymupdf
from aiohttp import WSMsgType, web
from PIL import Image

import inkfile
import pdfstore
from common import from_here, is_remote
import sync as syncmod

log = logging.getLogger("desk")
NOTES = syncmod.NOTES
HWP_EXT = (".hwp", ".hwpx")
BIG = 60 * 1048576             # a notebook PDF larger than this stays on the tablet until it is opened here
TRASH_DAYS = 30


def is_hwp(name):
    return name.lower().endswith(HWP_EXT)


def title_of(rel):
    return re.sub(r"\.(pdf|hwpx|hwp)$", "", rel.rsplit("/", 1)[-1], flags=re.I)


def clean_name(s):
    return re.sub(r'[\\/:*?"<>|\x00-\x1f]', "_", s or "").strip().strip(".")[:120]


def nfc(s):
    return unicodedata.normalize("NFC", s or "")


def write_json(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, separators=(",", ":"))
    os.replace(tmp, path)


def read_json(path, default):
    try:
        with open(path, "r", encoding="utf-8") as f:
            d = json.load(f)
        return d if isinstance(d, type(default)) else default
    except (OSError, ValueError):
        return default


class Meta:
    """key -> [value or None, when (ms)]. Keys:  F:<folder path> = 1   C:<path> = "#rrggbb"   G:<path> = glyph
    M:<rel> = folder path   S:<"f:"path | "d:"rel> = 1   X:<rel>#<n> = "o" | "x" """

    def __init__(self, path):
        self.path = path
        self.m = {k: v for k, v in read_json(path, {}).items() if isinstance(v, list) and len(v) == 2}

    def save(self):
        old = time.time() * 1000 - 180 * 86400_000
        for k in [k for k, (v, t) in self.m.items() if v is None and t < old]:
            del self.m[k]
        write_json(self.path, self.m)

    def get(self, k):
        v = self.m.get(k)
        return v[0] if v else None

    def put(self, changes, at=None):
        """Changes made here, now (or at that time, ms) -> the delta to send."""
        now = at or int(time.time() * 1000)
        d = {}
        for k, v in changes.items():
            if self.get(k) != v:
                t = max(now, self.m[k][1] + 1) if k in self.m else now
                self.m[k] = [v, t]
                d[k] = [v, t]
        if d:
            self.save()
        return d

    def merge(self, other):
        d = {}
        for k, v in (other or {}).items():
            if not isinstance(v, list) or len(v) != 2 or not isinstance(k, str):
                continue
            mine = self.m.get(k)
            if mine is None or v[1] > mine[1]:
                if mine is None or mine[0] != v[0]:
                    d[k] = v
                self.m[k] = v
        if d:
            self.save()
        return d

    def live(self, prefix):
        return {k[len(prefix):]: v for k, (v, _) in self.m.items() if k.startswith(prefix) and v is not None}


def squeezed(s):
    """For finding: no spaces (many PDFs have none, or have them in the wrong places), plain letters for 𝑅 and Ⅱ."""
    return re.sub(r"\s+", "", unicodedata.normalize("NFKC", str(s))).lower()


def find_on(page, want):
    """Where the squeezed text stands on a page: for every place the boxes of its lines, as the page is seen."""
    s, at = [], []
    ln = 0
    for b in page.get_text("rawdict", flags=pymupdf.TEXT_PRESERVE_LIGATURES)["blocks"]:
        for line in b.get("lines", ()):
            ln += 1
            for sp in line["spans"]:
                for c in sp["chars"]:
                    for x in squeezed(c["c"]):
                        s.append(x)
                        at.append((ln, c["bbox"]))
    s, out, k = "".join(s), [], 0
    while len(out) < 200:
        k = s.find(want, k)
        if k < 0:
            break
        rows = {}
        for n, b in at[k:k + len(want)]:
            o = rows.get(n)
            rows[n] = b if o is None else (min(o[0], b[0]), min(o[1], b[1]), max(o[2], b[2]), max(o[3], b[3]))
        boxes = [pymupdf.Rect(b) * page.rotation_matrix for b in rows.values()]
        out.append([[round(min(r.x0, r.x1), 1), round(min(r.y0, r.y1), 1), round(max(r.x0, r.x1), 1), round(max(r.y0, r.y1), 1)] for r in boxes])
        k += len(want)
    return out


class Desk:
    def __init__(self, host):
        self.host = host
        self.lib = host.lib
        self.sl = host.synclib
        self.data = os.path.join(host.root, "data")
        self.cache = os.path.join(host.root, "cache")
        os.makedirs(self.data, exist_ok=True)
        os.makedirs(os.path.join(self.cache, "thumb"), exist_ok=True)
        self.meta = Meta(os.path.join(self.data, "meta.json"))
        self._last_marks = {}
        self.tablet_docs = read_json(os.path.join(self.data, "tablet.json"), {})     # what the tablet has
        self.pv = read_json(os.path.join(self.data, "pv.json"), {})
        self.moved = read_json(os.path.join(self.data, "moved.json"), {})          # old rel -> [new rel, when (ms)]
        self.sl.where = read_json(os.path.join(self.data, "where.json"), {})        # 기타/… -> the path
        self.reg = read_json(os.path.join(self.data, "docs.json"), {})               # documents outside 노트/: rel -> opened (s)
        self.stamps = read_json(os.path.join(self.data, "stamps.json"), {})
        self.settings = {"keep": False, "theme": "auto", "push_downloads": False, "ink_file": True, "lan": False,
                         **read_json(os.path.join(self.data, "settings.json"), {})}
        self.apps = {}                 # ws -> {"docs": set(rel), "view": (rel, page)}
        self.last_seen = read_json(os.path.join(self.data, "seen.json"), {}).get("t", 0)
        self.waiting = {}              # rel -> [futures]: PDFs asked for from the tablet
        self.pages_lock = threading.Lock()
        self.counts = {}               # rel -> (when the test beside it was written, how many problems)
        self.exam_ms = {}
        self.texts = {}                # rel -> (key, [page text])
        self._lib_timer = None
        self.own_dir_t = {}           # folder -> its mtime right after the ink was written into a file there
        self.baker = inkfile.Baker(self.lib, os.path.join(self.cache, "pristine"),
                                   enabled=lambda: bool(self.settings.get("ink_file", True)), on_written=self._ink_written)
        self._import_registry()
        self._sweep()
        self.lib.recover(list(self.rels().values()))
        self.lib.on_saved = self.baker.want
        threading.Timer(12, self.ink_check).start()

    # ---------------------------------------------------------------------------------- files by rel
    def _import_registry(self):
        """Documents outside the notebook folder that were opened or written on with the older host."""
        if self.reg:
            return
        for p, t in self.lib.opened.items():
            if os.path.isfile(p) and "\\Temp\\" not in p:
                self.reg[self.sl.rel_of(p)] = t
        for rel in self.tablet_docs:
            if not rel.startswith(NOTES + "/"):
                self.reg.setdefault(rel, 0)
        self.save_reg()

    def register(self, rel):
        """A document outside the notebook folder joins the library."""
        if not rel.startswith(NOTES + "/"):
            self.reg[rel] = int(time.time())
            self.save_reg()
            if rel.startswith("기타/"):
                self.sl.where[rel] = self.path(rel)
                write_json(os.path.join(self.data, "where.json"), self.sl.where)
            g = self.sl.gone()
            if g.pop(rel, None) is not None:
                write_json(self.sl.gone_file, g)

    def save_reg(self):
        write_json(os.path.join(self.data, "docs.json"), self.reg)

    # ---------------------------------------------------------------------------------- ink in the files
    def _ink_written(self, path):
        """(A file was just replaced by one with its ink: the folder watcher is not to take it for the user's doing.)"""
        d = os.path.dirname(path)
        try:
            self.own_dir_t[os.path.normcase(d)] = os.stat(d).st_mtime
        except OSError:
            pass

    def ink_check(self):
        """Every document whose file does not hold its notes as they are now (written while this program was
        off, or the setting was changed) is written again."""
        try:
            on = bool(self.settings.get("ink_file", True))
            for rel, p in self.rels().items():
                if is_hwp(rel):
                    continue
                try:
                    t = inkfile.tail(p)
                    stamp = self.stamp(rel, p)[0] if on else [0, 0, 0, 0]
                except OSError:
                    continue
                if (stamp[1] and (not t or t["ink"] != inkfile.stamp_text(stamp))) or (t and not stamp[1]):
                    self.baker.want(p, delay=0.2)
            self.save_stamps()
        except Exception:
            log.exception("ink check")

    def _sweep(self):
        """Old caches and trash go (called once per start): this folder must stay small."""
        now = time.time()
        for d, days in (("thumb", 60), ("text", 60)):
            p = os.path.join(self.cache, d)
            for e in os.scandir(p) if os.path.isdir(p) else ():
                if now - e.stat().st_mtime > days * 86400:
                    os.remove(e.path)
        trash = os.path.join(self.lib.notes_dir, ".sidetab", "trash")
        for e in os.scandir(trash) if os.path.isdir(trash) else ():
            try:
                t = time.mktime(time.strptime(e.name[:15], "%Y%m%d-%H%M%S"))
                if now - t > TRASH_DAYS * 86400:
                    shutil.rmtree(e.path) if e.is_dir() else os.remove(e.path)
            except (ValueError, OSError):
                pass
        imgs = self.lib.img_cache
        for e in os.scandir(imgs) if imgs and os.path.isdir(imgs) else ():
            if now - e.stat().st_mtime > 7 * 86400:
                os.remove(e.path)

    def path(self, rel):
        return self.sl.path_of(syncmod.safe_rel(rel))

    def here(self, rel):
        try:
            return os.path.isfile(self.path(rel))
        except (FileNotFoundError, ValueError):
            return False

    def doc_id(self, rel):
        return self.host._tab_doc(rel)

    @staticmethod
    def side(path, ext):
        d, n = os.path.split(path)
        return os.path.join(d, ".sidetab", n + ext)

    def view_pdf(self, rel, make=True):
        """The PDF that is drawn for a document: itself, or the one Hancom made of a HWP."""
        p = self.path(rel)
        if not is_hwp(rel):
            return inkfile.pristine(p)
        v = pdfstore.view_of(p)
        if not os.path.isfile(v) and make:
            import hwpconv
            made = hwpconv.convert_file(p)
            os.makedirs(os.path.dirname(v), exist_ok=True)
            shutil.move(made, v)
        return v

    def stamp(self, rel, path):
        """[latest change ms, strokes, latest erase s], pictures used: read again only when the file changed."""
        ap = self.lib._ann_path(path)
        try:
            st = os.stat(ap)
        except OSError:
            return [0, 0, 0, 0], []
        key = [int(st.st_mtime * 1000), st.st_size]
        hit = self.stamps.get(rel)
        if hit and hit[0] == key and len(hit[1]) == 4:
            return hit[1], hit[2]
        try:
            with open(ap, "r", encoding="utf-8") as f:
                d = json.load(f)
        except (OSError, ValueError):
            return [0, 0, 0, 0], []
        imgs = sorted({s["src"] for s in d.get("strokes", {}).values() if s.get("tool") == "img" and s.get("src")})
        self.stamps[rel] = [key, syncmod.notes_stamp(d), imgs]
        self._stamps_dirty = True
        return self.stamps[rel][1], imgs

    def lost_pictures(self, rel, srcs):
        """Those of the pictures in the notes whose file is not here (made on the tablet while it was not connected)."""
        out = []
        for src in srcs:
            try:
                self.sl.img_path(rel, src)
            except FileNotFoundError:
                out.append(src)
        return out

    async def ask_pictures(self, say, rel, strokes):
        srcs = sorted({s["src"] for s in strokes if isinstance(s, dict) and s.get("tool") == "img" and s.get("src")})
        lost = await self.run(self.lost_pictures, rel, srcs) if srcs else None
        if lost:
            await say({"t": "noimg", "rel": rel, "imgs": lost})

    def rels(self):
        """Every document on this laptop that belongs to the library: rel -> path."""
        out = {}
        nd = self.lib.notes_dir
        for e in os.scandir(nd):
            if e.is_file() and e.name.lower().endswith((".pdf",) + HWP_EXT):
                out[NOTES + "/" + e.name] = e.path
        for rel in list(self.reg):
            try:
                p = self.path(rel)
            except (FileNotFoundError, ValueError):
                continue
            if os.path.isfile(p):
                out[rel] = p
        return out

    def manifest(self):
        """What this laptop has, for the tablet ("list")."""
        self.lib.flush(force=True)
        out = {}
        for rel, p in self.rels().items():
            try:
                size, mt = inkfile.pristine_stat(p)
                stamp, imgs = self.stamp(rel, p)
                lost = self.lost_pictures(rel, imgs)
                out[rel] = {"size": size, "nh": "1" if stamp[1] or stamp[2] else "", "imgs": imgs, "st": stamp,
                            "mt": int(mt), "pv": self.pv.get(rel, 0), "ex": self.exam_at(rel), "tpl": self.template(p) if rel.startswith(NOTES + "/") else ""}
                if lost:
                    out[rel]["noimg"] = lost
            except (OSError, ValueError):
                continue
        self.save_stamps()
        return out

    def save_stamps(self):
        if getattr(self, "_stamps_dirty", False):
            self._stamps_dirty = False
            self.stamps = {k: v for k, v in self.stamps.items() if self.here(k)}
            write_json(os.path.join(self.data, "stamps.json"), self.stamps)

    def template(self, path):
        try:
            with open(self.side(path, ".tpl"), "r", encoding="utf-8") as f:
                return f.read().strip()
        except OSError:
            pass
        if is_hwp(path):
            return ""
        try:
            return self.sl._tpl(path, os.stat(path)) or ""
        except OSError:
            return ""

    def set_template(self, path, tpl):
        p = self.side(path, ".tpl")
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, "w", encoding="utf-8") as f:
            f.write(tpl)

    def library(self):
        """Everything the library screen shows: what is here, and what only the tablet has."""
        here = self.rels()
        folder_of = self.meta.live("M:")
        stars = self.meta.live("S:")
        docs = []
        for rel in {**self.tablet_docs, **here}:
            t = self.tablet_docs.get(rel)
            p = here.get(rel)
            if p is None and not self.here(rel) and t is None:
                continue
            mt = size = 0
            ink = [0, 0, 0]
            if p is None and t is not None and self.here(rel):
                p = self.path(rel)                 # on this laptop all along (a PDF of the user's own folders)
            if p:
                try:
                    size, mt = inkfile.pristine_stat(p)
                    ink = self.stamp(rel, p)[0]
                    mt = max(mt, ink[0] / 1000)
                except OSError:
                    pass
            if t:
                mt, size = max(mt, t.get("mt", 0) / 1000), size or t.get("size", 0)
            docs.append({"rel": rel, "title": title_of(rel), "hwp": is_hwp(rel), "mt": int(mt * 1000), "size": size,
                         "here": bool(p), "tablet": t is not None,
                         "ink": bool(ink[1]) or bool(t and t.get("ink")), "inkAt": ink[0],
                         "folder": folder_of.get(rel, "" if rel.startswith(NOTES + "/") else "노트북"),
                         "star": ("d:" + rel) in stars, "own": not rel.startswith(NOTES + "/")})
        for d in docs:
            n = self.exam_count(d["rel"]) if d["here"] else 0
            if n:
                v = list(self.meta.live(f"X:{d['rel']}#").values())
                run = self.meta.get("E:" + d["rel"])
                d.update(exam=n, o=v.count("o"), x=v.count("x"), run=bool(run and not run.get("done")))
        docs.sort(key=lambda d: -d["mt"])
        self.save_stamps()
        colors, glyphs = self.meta.live("C:"), self.meta.live("G:")
        paths = sorted(self.meta.live("F:"))
        if any(d["folder"] == "노트북" for d in docs):
            paths = ["노트북"] + [p for p in paths if p != "노트북"]
        folders = [{"path": p, "color": colors.get(p), "glyph": glyphs.get(p), "star": ("f:" + p) in stars} for p in paths]
        known = {f["path"] for f in folders}
        for d in docs:
            if d["folder"] and d["folder"] not in known:
                d["folder"] = ""
        return {"docs": docs, "folders": folders, "tablet": self.tablet_state(), "trash": len(self.trash_list())}

    def tablet_state(self):
        on = [st for st in self.host.tabs.values()]
        return {"on": bool(on), "usb": any(st.get("usb") for st in on), "v": max([st.get("v", 1) for st in on], default=0),
                "seen": int(time.time() * 1000) if on else self.last_seen, "view": self.host.tab_view}

    # ---------------------------------------------------------------------------------- telling the windows
    async def to_apps(self, msg, rel=None, skip=None):
        s = json.dumps(msg, ensure_ascii=False)
        for ws, st in list(self.apps.items()):
            if ws is skip or (rel is not None and rel not in st["docs"]):
                continue
            await self.host._send_quiet(ws, s)

    def lib_changed(self):
        """The library changed: the windows load it again (gathered: many files can arrive at once)."""
        loop = asyncio.get_running_loop()
        if self._lib_timer is None or self._lib_timer.done():
            async def later():
                await asyncio.sleep(0.25)
                await self.to_apps({"t": "lib"})
            self._lib_timer = loop.create_task(later())

    async def send_tabs(self, msg, skip=None, subs=None):
        s = json.dumps(msg, ensure_ascii=False)
        for ws, st in list(self.host.tabs.items()):
            if ws is skip or (subs is not None and st.get("v", 1) < 2 and subs not in st["subs"]):
                continue
            await self.host._send_quiet(ws, s)

    async def relay_op(self, rel, op, skip_tab=None, skip_app=None):
        """An edit was stored: to every window that shows the document, and to the tablet. (The newer
        tablet app takes edits of documents it has not open too.)"""
        await self.to_apps({"t": "op", "rel": rel, "op": op}, rel=rel, skip=skip_app)
        await self.send_tabs({"t": "op", "rel": rel, "op": op}, skip=skip_tab, subs=rel)

    async def notes_to_apps(self, rel):
        if any(rel in st["docs"] for st in self.apps.values()):
            await self.to_apps(await self.run(self.notes_msg, rel), rel=rel)

    def now_called(self, rel, ts=0):
        """A document that was renamed while a window was cut off from us: its new name. ts (ms): when the edit for it
        was made -- by now another document can have the old name."""
        for _ in range(20):
            to, at = self.moved.get(rel) or (None, 0)
            if not to or (self.here(rel) and not 0 < ts < at):
                break
            rel = to
        return rel

    def note_moved(self, a, b):
        self.moved.pop(b, None)
        self.moved[a] = [b, int(time.time() * 1000)]
        write_json(os.path.join(self.data, "moved.json"), dict(list(self.moved.items())[-300:]))

    def notes_msg(self, rel):
        with self.lib.lock:
            ann = self.lib.get_ann(self.doc_id(rel))
            return {"t": "notes", "rel": rel, "strokes": list(ann["strokes"].values())}

    def run(self, fn, *a):
        return asyncio.get_running_loop().run_in_executor(self.host.pool, fn, *a)

    # gone.json: rel -> when a document of that name was deleted (s). It stays when a NEW document gets the name:
    # the tablet's copy of the old one then goes to its trash instead of being joined with the new one.
    def ungone(self, rel):
        """That very document is back (put back, renamed to this, sent by the tablet)."""
        g = self.sl.gone()
        if g.pop(rel, None) is not None:
            write_json(self.sl.gone_file, g)

    # ---------------------------------------------------------------------------------- the window's socket
    async def ws_app(self, request):
        ws = web.WebSocketResponse(max_msg_size=64 * 1024 * 1024, heartbeat=40)
        await ws.prepare(request)
        st = self.apps[ws] = {"docs": set(), "view": None, "lan": not from_here(request)}
        held = {}                 # rel -> the edit that could not be stored: those after it wait for it
        try:
            await ws.send_str(json.dumps({"t": "tablet", **self.tablet_state()}, ensure_ascii=False))
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    continue
                m = json.loads(msg.data)
                t, rel = m.get("t"), m.get("rel")
                try:
                    if t in ("op", "open") and rel and (to := self.now_called(rel, int(m.get("ts") or 0) if t == "op" else 0)) != rel:
                        if t == "open" or rel in st["docs"]:
                            st["docs"].discard(rel)
                            await ws.send_str(json.dumps({"t": "renamed", "rel": rel, "to": to}, ensure_ascii=False))
                        rel = to
                    if t == "op":
                        if held.get(rel, m.get("n")) != m.get("n"):
                            raise pdfstore.NotesUnreadable("an edit before this one waits")
                        doc_id, ts = self.doc_id(rel), int(m.get("ts") or 0)
                        rts = ts if m.get("re") else None
                        if rts:               # sent again after a break (or kept by a window that was closed then): as of when it was made
                            if self.sl.gone().get(rel, 0) * 1000 > rts:
                                raise FileNotFoundError(rel)            # (it was for a document of that name that is deleted)
                            for s in m["op"].get("s", []):
                                s["m"] = rts
                        ok = await self.run(self.lib.apply, doc_id, m["op"], rts or None, bool(rts), ts or None)
                        held.pop(rel, None)
                        if "n" in m:
                            await ws.send_str(json.dumps({"t": "ack", "n": m["n"]}))
                        if rts and ok in ("part", "skip"):
                            await ws.send_str(json.dumps(await self.run(self.notes_msg, rel), ensure_ascii=False))
                        if ok and ok != "skip":
                            await self.relay_op(rel, m["op"], skip_app=ws)
                    elif t == "live":
                        await self.to_apps(m, rel=rel, skip=ws)
                        await self.send_tabs(m, subs=rel)
                    elif t == "open":
                        st["docs"].add(rel)
                        await self.send_tabs(self.watched())
                        await ws.send_str(json.dumps(await self.run(self.notes_msg, rel), ensure_ascii=False))
                    elif t == "view":
                        st["view"] = {"rel": rel, "page": int(m.get("page") or 0), "at": time.time()} if rel else None
                    elif t == "close":
                        st["docs"].discard(rel)
                        await self.send_tabs(self.watched())
                        await self.run(self.forget, rel)
                except ConnectionError:
                    raise
                except (OSError, ValueError, KeyError, pdfstore.NotesUnreadable) as e:
                    again = t == "op" and isinstance(e, pdfstore.NotesUnreadable)
                    if again and "n" in m:
                        held.setdefault(rel, m["n"])
                    if not m.get("old"):
                        log.warning("window: %s %s: %r", t, rel, e)
                    await ws.send_str(json.dumps({"t": "error", "rel": m.get("rel"), "what": t, "n": m.get("n"), "again": again,
                                                  "msg": "필기 파일을 지금 읽거나 쓸 수 없어요. 저장될 때까지 다시 해 볼게요." if again else "이 문서가 지워졌거나 옮겨졌어요. 방금 쓴 것은 노트북에 따로 보관해 두었어요."},
                                                 ensure_ascii=False))
        except (ConnectionResetError, ConnectionError):
            pass
        finally:
            self.apps.pop(ws, None)
            await self.send_tabs(self.watched())
            for rel in st["docs"]:
                await self.run(self.forget, rel)
        return ws

    def watched(self):
        """The documents on this screen: the tablet sends strokes while they are being written only for these."""
        return {"t": "watch", "rels": sorted({r for st in self.apps.values() for r in st["docs"]})}

    def forget(self, rel):
        """A document nobody shows any more: saved, and out of memory."""
        if any(rel in st["docs"] for st in self.apps.values()):
            return
        try:
            doc_id = self.doc_id(rel)
        except (FileNotFoundError, ValueError):
            return
        self.lib.drop(doc_id)
        if self.apps:
            return
        self.lib.close_doc(self.view_pdf(rel, make=False))
        if not is_hwp(rel):
            self.lib.close_doc(self.path(rel))

    # ---------------------------------------------------------------------------------- the tablet's socket
    async def ws_tab(self, request):
        host = self.host
        ws = web.WebSocketResponse(max_msg_size=64 * 1024 * 1024, heartbeat=25)
        await ws.prepare(request)
        st = {"subs": set(), "skew": 0, "cid": None, "aux": False, "v": 1, "usb": not is_remote(request), "lan": not from_here(request)}
        host.tabs[ws] = st
        t0 = time.time()
        say = lambda o: ws.send_str(json.dumps(o, ensure_ascii=False))      # noqa: E731
        try:
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    continue
                m = json.loads(msg.data)
                t = m.get("t")
                try:
                    if t == "hello":
                        st["cid"], st["v"] = m.get("cid"), int(m.get("v") or 1)
                        try:
                            st["skew"] = int(time.time() * 1000) - int(m["now"])
                        except (KeyError, TypeError, ValueError):
                            pass
                        log.info("tablet connected (v%d, %s, clock %+d ms)", st["v"], "USB" if st["usb"] else "Wi-Fi" if st["lan"] else "Tailscale", -st["skew"])
                        await say({"t": "hello", "v": 2, "pc": "laptop", "notes_only": False, "ai": False, "hand": False,
                                   "now": int(time.time() * 1000)})
                        await host._hand_inbox(ws)
                        await say(self.watched())
                        await self.to_apps({"t": "tablet", **self.tablet_state()})
                    elif st["v"] < 2:
                        pass                  # an app from before this host: it would upload everything it has
                    elif t == "list":
                        docs, gone = await self.run(self.manifest), await self.run(self.sl.gone)
                        await say({"t": "list", "docs": docs, "gone": {k: int(v * 1000) - st["skew"] for k, v in gone.items()}})
                    elif t == "meta":
                        d = self.meta.merge(m.get("m"))
                        if m.get("full"):                      # on connecting: what is newer here goes back
                            theirs = m.get("m") or {}
                            back = {k: v for k, v in self.meta.m.items() if k not in theirs or theirs[k][1] < v[1]}
                            if back:
                                await say({"t": "meta", "m": back})
                        if d:
                            self.lib_changed()
                            await self.to_apps({"t": "meta", "m": d})
                    elif t == "mine":
                        await self.on_mine(ws, m.get("docs") or {}, full=m.get("full", True))
                    elif t == "delete":
                        await self.on_delete(ws, m, st)
                    elif t == "rename":
                        await self.on_tab_rename(m)
                    elif t == "sub":
                        rel = syncmod.safe_rel(m["rel"])
                        doc_id = await self.run(self.doc_id, rel)
                        if m.get("keep", True):
                            st["subs"].add(rel)
                        if isinstance(m.get("notes"), dict):
                            if await self.run(self.lib.merge_ann, doc_id, m["notes"]):
                                await self.notes_to_apps(rel)
                                self.lib_changed()
                        data = await self.run(self.sl.read_notes, rel)
                        await self.ask_pictures(say, rel, data.get("strokes", {}).values())
                        if m.get("have") and syncmod.same_stamp(m["have"], syncmod.notes_stamp(data)):
                            await say({"t": "notes", "rel": rel, "reply": True, "same": True})      # (nothing to send twice)
                            await self.run(self.forget, rel)
                            continue
                        await say({"t": "notes", "rel": rel, "reply": True,
                                   "data": {"strokes": data.get("strokes", {}), "gone": data.get("gone", {})}})
                        await self.run(self.forget, rel)
                    elif t == "unsub":
                        st["subs"].discard(m.get("rel"))
                    elif t == "view":
                        rel = syncmod.safe_rel(m["rel"])
                        host.tab_view = {"rel": rel, "page": int(m.get("page") or 0), "at": time.time()}
                        await self.to_apps({"t": "follow", **host.tab_view})
                    elif t == "live":
                        await self.to_apps(m, rel=m.get("rel"))
                    elif t == "op":
                        rel = syncmod.safe_rel(m["rel"])
                        doc_id = await self.run(self.doc_id, rel)
                        rts = int(m.get("ts") or 0) + st["skew"] if m.get("re") else None
                        ok = await self.run(self.lib.apply, doc_id, m["op"], rts, abs(st["skew"]) < 4000)
                        if "n" in m:
                            await say({"t": "ack", "n": m["n"]})
                        if ok == "part" or ok == "skip" and rts:
                            await self.notes_to_apps(rel)
                            data = await self.run(self.sl.read_notes, rel)
                            await say({"t": "notes", "rel": rel, "data": {"strokes": data.get("strokes", {}), "gone": data.get("gone", {})}})
                        elif ok == "ok":
                            await self.relay_op(rel, m["op"], skip_tab=ws)
                        if m["op"].get("op") == "add":
                            await self.ask_pictures(say, rel, m["op"].get("s") or [])
                    elif t == "nofile":                         # asked for, but the tablet does not have it
                        self.arrived(m.get("rel"), False)
                except ConnectionError:
                    raise
                except (OSError, ValueError, KeyError, pdfstore.NotesUnreadable) as e:         # (a file in use must not end the link)
                    if not isinstance(e, FileNotFoundError):
                        log.warning("tablet: %s %s: %r", t, m.get("rel"), e)
                    await say({"t": "error", "rel": m.get("rel"), "what": t, "msg": type(e).__name__})
        except (ConnectionResetError, ConnectionError):
            pass
        finally:
            host.tabs.pop(ws, None)
            self.last_seen = int(time.time() * 1000)
            write_json(os.path.join(self.data, "seen.json"), {"t": self.last_seen})
            log.info("tablet left after %d s", time.time() - t0)
            if not host.tabs:
                host.tab_view = None
            await self.to_apps({"t": "tablet", **self.tablet_state()})
        return ws

    async def on_mine(self, ws, docs, full=True):
        """The tablet says what it has: rel -> {size, mt, ink, tpl, exam, pv}."""
        good = {}
        for rel, d in docs.items():
            try:
                good[syncmod.safe_rel(rel)] = {k: d.get(k) for k in ("size", "mt", "ink", "tpl", "exam", "pv")}
            except ValueError:
                continue
        if full:
            self.tablet_docs = good
        else:
            self.tablet_docs.update(good)
        write_json(os.path.join(self.data, "tablet.json"), self.tablet_docs)
        for rel, d in good.items():
            if not self.here(rel):
                continue
            p = self.path(rel)
            if not rel.startswith(NOTES + "/"):
                if rel not in self.reg:
                    self.reg[rel] = 0
                    self._reg_dirty = True
            if d.get("tpl") and not os.path.isfile(self.side(p, ".tpl")):
                await self.run(self.set_template, p, d["tpl"])
            if d.get("exam") and not os.path.isfile(self.side(p, ".exam.json")):
                await ws.send_str(json.dumps({"t": "want", "rel": rel, "what": "exam"}))
        if getattr(self, "_reg_dirty", False):
            self._reg_dirty = False
            self.save_reg()
        self.lib_changed()

    async def on_delete(self, ws, m, st):
        rel = syncmod.safe_rel(m["rel"])
        ts = (int(m["ts"]) + st["skew"]) / 1000 if m.get("ts") else time.time()
        if rel.startswith(NOTES + "/"):
            done = await self.run(self.trash, rel, ts)
            await self.tell_marks()
            if done == "moved":
                log.info("deleted on the tablet: %s", rel)
                await self.to_apps({"t": "gone", "rel": rel})
        else:
            # one of the laptop's own PDFs: only the tablet's copy went; the file here is the user's own
            done = True
            self.reg.pop(rel, None)
            self.save_reg()
        self.tablet_docs.pop(rel, None)
        self.lib_changed()
        await ws.send_str(json.dumps({"t": "deleted", "rel": rel, "ok": bool(done)}, ensure_ascii=False))

    async def tell_marks(self):
        ch, self._last_marks = self._last_marks, {}
        if ch:
            await self.send_tabs({"t": "meta", "m": ch})
            await self.to_apps({"t": "meta", "m": ch})

    async def on_tab_rename(self, m):
        a, b = syncmod.safe_rel(m["rel"]), syncmod.safe_rel(m["to"])
        if self.here(a) and not self.here(b):
            for k in range(6):
                try:
                    await self.run(self._rename_files, a, b)
                    break
                except PermissionError as e:        # another program holds the file: then both names exist for now
                    if k == 5:
                        log.warning("rename %s: %s", a, e)
                        return
                    await asyncio.sleep(1)
            self.rekey(a, b, tell=False)
            await self.to_apps({"t": "renamed", "rel": a, "to": b})
        if a in self.tablet_docs:
            self.tablet_docs[b] = self.tablet_docs.pop(a)
        self.lib_changed()

    def arrived(self, rel, ok=True):
        for f in self.waiting.pop(rel, []):
            if not f.done():
                f.set_result(ok)

    async def fetch(self, rel, timeout=120):
        """Has the tablet send a document that is not on this laptop yet."""
        if self.here(rel):
            return True
        if not self.host.tabs:
            return False
        f = asyncio.get_running_loop().create_future()
        first = rel not in self.waiting
        self.waiting.setdefault(rel, []).append(f)
        if first:
            await self.send_tabs({"t": "want", "rel": rel, "what": "doc"})
        try:
            return await asyncio.wait_for(f, timeout)
        except asyncio.TimeoutError:
            self.waiting.pop(rel, None)
            return False

    # ---------------------------------------------------------------------------------- trash, names, pages
    def _sides(self, p):
        """Everything that belongs to a document besides the file itself."""
        d, n = os.path.split(p)
        s = os.path.join(d, ".sidetab")
        return [(os.path.join(s, n + x), x) for x in
                (".json", ".json.bak", ".json.ops", ".tpl", ".exam.json", ".orig", ".view.pdf")]

    def trash(self, rel, ts=None):
        rel = syncmod.safe_rel(rel)
        ts = float(ts or time.time())
        g = self.sl.gone()
        p = self.path(rel)
        if os.path.exists(p):
            if inkfile.pristine_stat(p)[1] > ts + 5:
                return False                        # another document, made after that
            try:
                if self.stamp(rel, p)[0][0] > (ts + 5) * 1000:
                    return False                    # written in since
            except (OSError, ValueError):
                pass
            try:
                self.settle(p)                      # (before anything is written down about it)
            except FileNotFoundError:
                pass
        if ts > g.get(rel, 0):
            g[rel] = ts
            write_json(self.sl.gone_file, {k: v for k, v in g.items() if time.time() - v < 120 * 86400})
        if not os.path.exists(p):
            return True
        pv = self.pv.pop(rel, None)
        if pv is not None:
            self.save_pv()
        marks, self._last_marks = self.test_marks(rel, ts), {}
        stamp = time.strftime("%Y%m%d-%H%M%S ")
        d = os.path.join(self.lib.notes_dir, ".sidetab", "trash", stamp + os.path.basename(p))
        os.makedirs(d, exist_ok=True)
        with open(os.path.join(d, "origin.txt"), "w", encoding="utf-8") as f:
            f.write(rel)
        if pv:
            write_json(os.path.join(d, "pages.json"), pv)         # (the version of its pages: put back with it, or an older copy would win)
        if marks:
            write_json(os.path.join(d, "marks.json"), marks)
            self._last_marks = self.meta.put({f"{k[0]}:{rel}{k[1:]}": None for k in marks}, at=int(ts * 1000))
        os.replace(p, os.path.join(d, os.path.basename(p)))
        for s, _ in self._sides(p):
            if os.path.exists(s):
                os.replace(s, os.path.join(d, os.path.basename(s)))
        return "moved"

    def test_marks(self, rel, ts):
        """Marks, answers and times of a test, set before ts (s): "X#3" -> "o", "E" -> {...}"""
        out = {}
        for k, (v, t) in list(self.meta.m.items()):
            if v is not None and k[:2] in ("X:", "Y:", "N:", "H:", "E:") and t <= ts * 1000 + 5000:
                r, sep, n = k[2:].rpartition("#")
                if (r == rel and sep) or (k[0] == "E" and k[2:] == rel):
                    out[k[0] + ("#" + n if k[0] != "E" else "")] = v
        return out

    def trash_list(self):
        t = os.path.join(self.lib.notes_dir, ".sidetab", "trash")
        out = []
        for e in os.scandir(t) if os.path.isdir(t) else ():
            try:
                at = time.mktime(time.strptime(e.name[:15], "%Y%m%d-%H%M%S"))
            except ValueError:
                continue
            if e.is_dir():
                try:
                    with open(os.path.join(e.path, "origin.txt"), encoding="utf-8") as f:
                        rel = f.read().strip()
                except OSError:
                    continue
            elif e.name.lower().endswith(".pdf"):           # trashed by the older host: the bare files
                rel = NOTES + "/" + e.name[16:]
            else:
                continue
            out.append({"id": e.name, "rel": rel, "title": title_of(rel), "at": int(at * 1000)})
        return sorted(out, key=lambda x: -x["at"])

    def restore(self, tid):
        if os.path.basename(tid) != tid:
            raise ValueError(tid)
        t = os.path.join(self.lib.notes_dir, ".sidetab", "trash")
        item = next((x for x in self.trash_list() if x["id"] == tid), None)
        if not item:
            raise FileNotFoundError(tid)
        name = item["rel"].rsplit("/", 1)[-1]
        dst = self.unique(name)
        base = os.path.join(t, tid)
        files = {}
        if os.path.isdir(base):
            src = os.path.join(base, name)
            files = {n: os.path.join(base, n) for n in os.listdir(base) if n not in (name, "origin.txt", "marks.json", "pages.json")}
        else:
            src = base
            if os.path.exists(base + ".json"):
                files = {name + ".json": base + ".json"}
        os.replace(src, dst)
        now = time.time()
        os.utime(dst, (now, now))
        side = os.path.join(os.path.dirname(dst), ".sidetab")
        for n, p in files.items():
            os.replace(p, os.path.join(side, os.path.basename(dst) + n[len(name):]))
        rel = NOTES + "/" + os.path.basename(dst)
        if os.path.isdir(base):
            pv = read_json(os.path.join(base, "pages.json"), 0)
            if pv:
                self.pv[rel] = pv
                self.save_pv()
            self._last_marks = self.meta.put({f"{k[0]}:{rel}{k[1:]}": v for k, v in read_json(os.path.join(base, "marks.json"), {}).items()})
            shutil.rmtree(base, ignore_errors=True)
        self.ungone(rel)
        return rel

    def purge(self, tid=None):
        t = os.path.join(self.lib.notes_dir, ".sidetab", "trash")
        for x in self.trash_list():
            if tid is None or x["id"] == tid:
                p = os.path.join(t, x["id"])
                shutil.rmtree(p, ignore_errors=True) if os.path.isdir(p) else os.remove(p)
                if os.path.exists(p + ".json"):
                    os.remove(p + ".json")

    def unique(self, name):
        base, ext = os.path.splitext(name)
        base = clean_name(base) or "문서"
        p = os.path.join(self.lib.notes_dir, base + ext)
        k = 2
        while os.path.exists(p):
            p = os.path.join(self.lib.notes_dir, f"{base} ({k}){ext}")
            k += 1
        return p

    def _rename_files(self, rel, new_rel):
        a, b = self.path(rel), self.path(new_rel)
        self.settle(a)
        olds = self._sides(a)
        news = self._sides(b)
        os.rename(a, b)
        for (o, _), (n, _) in zip(olds, news):
            if os.path.exists(o):
                os.replace(o, n)
        if rel in self.pv:
            self.pv[new_rel] = self.pv.pop(rel)
            self.save_pv()
        self.ungone(new_rel)
        self.note_moved(rel, new_rel)

    def settle(self, p):
        """Before a document is moved: its notes are on the disk (a virus scanner can hold the file for a moment)."""
        i = pdfstore.make_id(p)
        for _ in range(8):
            self.lib.drop(i, save=True)
            if i not in self.lib.dirty:
                return
            time.sleep(0.25)
        raise PermissionError("the notes cannot be saved now: " + os.path.basename(p))

    def rekey(self, a, b, tell=True):
        ch = {}
        f = self.meta.get("M:" + a)
        if f is not None:
            ch["M:" + b], ch["M:" + a] = f, None
        if self.meta.get("S:d:" + a):
            ch["S:d:" + b], ch["S:d:" + a] = 1, None
        for t in "XYNH":                                         # (the tests: see mock.py)
            for k, v in self.meta.live(f"{t}:{a}#").items():
                ch[f"{t}:{b}#{k}"], ch[f"{t}:{a}#{k}"] = v, None
        if self.meta.get("E:" + a):
            ch["E:" + b], ch["E:" + a] = self.meta.get("E:" + a), None
        return self.meta.put(ch)

    def save_pv(self):
        write_json(os.path.join(self.data, "pv.json"), self.pv)

    def _move_exam(self, p, mapping):
        """The pages of a test were changed: its problems and solutions are where they went."""
        f = self.side(p, ".exam.json")
        try:
            with open(f, encoding="utf-8") as h:
                e = json.load(h)
            at = lambda i: mapping[i] if 0 <= i < len(mapping) else -1          # noqa: E731
            out = []
            for q in e.get("problems") or []:
                if at(q["page"]) < 0:
                    continue
                q["page"] = at(q["page"])
                for k in ("more", "sol"):
                    if q.get(k):
                        q[k] = [[at(g[0]), *g[1:]] for g in q[k] if at(g[0]) >= 0]
                out.append(q)
            if not out:
                return os.remove(f)
            e.update(problems=out, size=os.path.getsize(p), m=int(time.time() * 1000))
            write_json(f, e)
        except (OSError, ValueError, KeyError):
            pass

    def edit_pages(self, rel, kind, at, to=None, tpl=None):
        """Changes the pages of a notebook PDF (kind: add / dup / del / move). Returns (rel, mapping)
        with mapping[old page] = new page or -1. The user's own PDFs are never changed: the edit goes
        into a copy among the notebooks."""
        if is_hwp(rel):
            raise PermissionError("HWP는 쪽을 바꿀 수 없어요. 먼저 PDF로 바꿔 주세요.")
        self.lib.flush(force=True)
        if not rel.startswith(NOTES + "/"):
            rel = self.copy_to_notes(rel)
        p = self.path(rel)
        with self.lib.draw, self.lib.lock:
            data = inkfile.pristine_bytes(p)
            doc = pymupdf.open(stream=data, filetype="pdf")
            try:
                if doc.needs_pass:
                    raise PermissionError("암호가 걸린 PDF는 쪽을 바꿀 수 없어요.")
                n = len(doc)
                at = max(0, min(int(at), n if kind == "add" else n - 1))
                order = list(range(n))
                if kind == "add":
                    ref = doc[min(max(at - 1, 0), n - 1)].rect
                    page = doc.new_page(at, width=ref.width, height=ref.height)
                    own = self.template(p)
                    self.lib._paper(page, tpl or own or "blank")
                    mapping = [i if i < at else i + 1 for i in order]
                elif kind == "dup":
                    doc.fullcopy_page(at, at + 1 if at + 1 < n else -1)
                    mapping = [i if i <= at else i + 1 for i in order]
                elif kind == "del":
                    if n < 2:
                        raise PermissionError("마지막 한 쪽은 지울 수 없어요.")
                    doc.delete_page(at)
                    mapping = [-1 if i == at else i if i < at else i - 1 for i in order]
                elif kind == "move":
                    to = max(0, min(int(to), n - 1))
                    order.insert(to, order.pop(at))
                    doc.select(order)
                    mapping = [order.index(i) for i in range(n)]
                else:
                    raise ValueError(kind)
                orig = self.side(p, ".orig")
                if not os.path.exists(orig) and not self.template(p):
                    shutil.copyfile(inkfile.pristine(p), orig)     # (a ruled notebook can be drawn again: no copy kept)
                tmp = p + ".part"
                doc.save(tmp, garbage=3, deflate=True)
            finally:
                doc.close()
            with pymupdf.open(tmp) as check:
                if len(check) != n + {"add": 1, "dup": 1, "del": -1, "move": 0}[kind]:
                    os.remove(tmp)
                    raise OSError("쪽을 바꾼 PDF가 올바르지 않아요.")
            self.lib.close_doc(p)
            os.replace(tmp, p)
            self.baker.want(p, delay=3)
            self.pv[rel] = int(time.time() * 1000)
            self.save_pv()
            self._move_exam(p, mapping)
            # the ink moves along with its page
            ann = self.lib.get_ann(self.doc_id(rel))
            gone = [k for k, s in ann["strokes"].items() if s.get("pg", 0) < n and mapping[s.get("pg", 0)] < 0]
            moved = [{**s, "pg": mapping[s.get("pg", 0)]} for k, s in ann["strokes"].items()
                     if s.get("pg", 0) < n and mapping[s.get("pg", 0)] not in (-1, s.get("pg", 0))]
            if kind == "dup":
                now = int(time.time() * 1000)
                moved += [{**s, "id": f"d{now:x}{i:x}", "pg": at + 1, "z": s.get("z", 0)}
                          for i, s in enumerate(list(ann["strokes"].values())) if s.get("pg") == at]
        ops = ([{"op": "del", "ids": gone}] if gone else []) + ([{"op": "add", "s": moved}] if moved else [])
        return rel, mapping, ops

    def copy_to_notes(self, rel):
        src = self.path(rel)
        dst = self.unique(os.path.basename(src))
        shutil.copyfile(inkfile.pristine(src), dst)
        self.lib.flush(force=True)
        for (o, ext), (n, _) in zip(self._sides(src), self._sides(dst)):
            if ext in (".json", ".tpl", ".exam.json") and os.path.exists(o):
                os.makedirs(os.path.dirname(n), exist_ok=True)
                shutil.copyfile(o, n)
        imgs = os.path.join(os.path.dirname(src), ".sidetab", "img")
        stamp, used = self.stamp(rel, src)
        for s in used:
            t = os.path.join(self.lib.notes_dir, ".sidetab", "img", s)
            if os.path.exists(os.path.join(imgs, s)) and not os.path.exists(t):
                os.makedirs(os.path.dirname(t), exist_ok=True)
                shutil.copyfile(os.path.join(imgs, s), t)
        new = NOTES + "/" + os.path.basename(dst)
        return new

    # ---------------------------------------------------------------------------------- pictures of pages
    def doc_key(self, p):
        st = os.stat(p)
        return f"{int(st.st_mtime * 1000):x}-{st.st_size:x}"

    def info(self, rel):
        p = self.path(rel)
        v = self.view_pdf(rel)
        with self.lib.draw:
            doc = self.lib._doc(v)
            pages = [[round(q.rect.width, 2), round(q.rect.height, 2)] for q in doc]
            toc = [[lv, t, pg - 1] for lv, t, pg in doc.get_toc(simple=True)[:3000] if pg > 0]
        if not rel.startswith(NOTES + "/"):
            self.reg[rel] = int(time.time())
            self.save_reg()
        tpl = self.template(p)
        return {"ok": True, "rel": rel, "title": title_of(rel), "pages": pages, "toc": toc, "tpl": tpl, "hwp": is_hwp(rel),
                "v": self.doc_key(v), "own": not rel.startswith(NOTES + "/"), "exam": self.exam(rel, v),
                "marks": self.meta.live("X:" + rel + "#"), "given": self.meta.live("Y:" + rel + "#"),
                "notes": self.meta.live("N:" + rel + "#"), "run": self.meta.get("E:" + rel), "tries": self.meta.live("H:" + rel + "#")}

    def exam_at(self, rel):
        """When the description of that test was last changed here (ms; 0: there is none)."""
        f = self.side(self.path(rel), ".exam.json")
        return (self.exam_ms.get(rel) or int(os.stat(f).st_mtime * 1000)) if self.exam_count(rel) else 0

    def exam_count(self, rel):
        """How many problems the test beside that PDF has (0: it is none)."""
        f = self.side(self.path(rel), ".exam.json")
        try:
            st = os.stat(f)
        except OSError:
            return 0
        if st.st_size < 40:
            return 0
        hit = self.counts.get(rel)
        if not hit or hit[0] != st.st_mtime_ns:
            e = read_json(f, {})
            hit = self.counts[rel] = (st.st_mtime_ns, len(e.get("problems") or []))
            self.exam_ms[rel] = int(e.get("m") or 0)
        return hit[1]

    def exam(self, rel, view):
        """Problems / answers / solutions of a workbook PDF (kept beside it), or None."""
        side = self.side(self.path(rel), ".exam.json")
        size = os.path.getsize(view)
        e = read_json(side, {})
        if e.get("problems") and e.get("size", size) == size:
            return e["problems"]
        if e.get("none") == size or is_hwp(rel):
            return None
        try:
            import exam
            with self.lib.draw:
                r = exam.build(view)
        except Exception as x:
            log.info("exam: %s: %r", rel, x)
            r = {}
        os.makedirs(os.path.dirname(side), exist_ok=True)
        if r.get("ok") and r.get("problems"):
            write_json(side, {**r, "size": size})
            return r["problems"]
        if not e.get("problems"):
            write_json(side, {"none": size})
        return None

    def thumb(self, rel, w=340):
        """The first page with its handwriting, small."""
        p = self.path(rel)
        v = self.view_pdf(rel, make=False)
        if not os.path.isfile(v):
            raise FileNotFoundError(v)
        self.lib.flush()
        try:
            at = os.path.getmtime(self.lib._ann_path(p))
        except OSError:
            at = 0
        key = hashlib.sha1(f"{rel}|{self.doc_key(v)}|{at}|{w}|2".encode()).hexdigest()[:24]
        out = os.path.join(self.cache, "thumb", key + ".webp")
        if os.path.exists(out):
            return out
        old = self.thumb_names().get(rel)
        strokes = []
        if at:
            with self.lib.lock:
                ann = self.lib.ann_cache.get(pdfstore.make_id(p)) or read_json(self.lib._ann_path(p), {})
                strokes = [s for s in ann.get("strokes", {}).values() if s.get("pg", 0) == 0]
        with self.lib.draw:
            with open(v, "rb") as f:
                src = pymupdf.open(stream=f.read(), filetype="pdf")
            one = pymupdf.open()
            one.insert_pdf(src, from_page=0, to_page=0, annots=True)
            src.close()
            page = one[0]
            self.lib.burn(page, strokes, pdfstore.make_id(p))
            z = w / page.rect.width
            pix = page.get_pixmap(matrix=pymupdf.Matrix(z, z), alpha=False)
            im = Image.frombytes("RGB", (pix.width, pix.height), pix.samples)
            one.close()
        if im.height > im.width * 1.5:
            im = im.crop((0, 0, im.width, int(im.width * 1.5)))
        im.save(out, "WEBP", quality=78, method=3)
        if old and old != key:
            try:
                os.remove(os.path.join(self.cache, "thumb", old + ".webp"))
            except OSError:
                pass
        self.thumb_names()[rel] = key
        return out

    def thumb_names(self):
        if not hasattr(self, "_thumbs"):
            self._thumbs = {}
        return self._thumbs

    def words(self, rel, n):
        with self.lib.draw:
            page = self.lib._doc(self.view_pdf(rel))[n]
            return [[round(x0, 1), round(y0, 1), round(x1, 1), round(y1, 1), w, b, ln] for x0, y0, x1, y1, w, b, ln, _ in page.get_text("words")]

    def find(self, rel, q, pages=None):
        """Every place of q: [page, x0, y0, x1, y1], one for each line it runs over."""
        out = []
        for i, hits in self.find_each(rel, q, pages):
            for h in hits:
                out += [[i, *b] for b in h]
            if len(out) > 1500:
                break
        return out

    def find_each(self, rel, q, pages=None):
        want = squeezed(q)
        if not want:
            return
        texts = self.page_texts(rel)
        for i in range(len(texts)) if pages is None else pages:
            if not 0 <= i < len(texts) or want not in squeezed(texts[i]) and len(texts[i]) < 20000:
                continue
            with self.lib.draw:
                page = self.lib._doc(self.view_pdf(rel))[i]
                hits = find_on(page, want) or [[[round(v, 1) for v in r]] for r in page.search_for(q)[:200]]
            if hits:
                yield i, hits

    def page_texts(self, rel):
        """The text of every page, squeezed for searching; kept in a small cache file."""
        v = self.view_pdf(rel, make=False)
        key = self.doc_key(v)
        hit = self.texts.get(rel)
        if hit and hit[0] == key:
            return hit[1]
        f = os.path.join(self.cache, "text", hashlib.sha1((rel + key).encode()).hexdigest()[:24] + ".json")
        t = read_json(f, [])
        if not t:
            with self.lib.draw, pymupdf.open(v) as doc:
                t = [re.sub(r"\s+", " ", nfc(p.get_text())).strip().lower()[:20000] for p in doc]
            write_json(f, t)
        self.texts[rel] = (key, t)
        if len(self.texts) > 40:
            self.texts.pop(next(iter(self.texts)))
        return t

    def search_text(self, q, limit=60):
        words = [squeezed(w) for w in q.split()]
        out = []
        if not words:
            return out
        for rel in self.rels():
            try:
                for i, t in enumerate(self.page_texts(rel)):
                    s = squeezed(t)
                    if all(w in s for w in words):
                        k = s.find(words[0])
                        k = next((i for i, n in enumerate(accumulate(len(squeezed(c)) for c in t)) if n > k), 0)      # (its place in the text with the spaces)
                        out.append({"rel": rel, "title": title_of(rel), "page": i, "text": t[max(0, k - 40):k + 90]})
                        break
            except Exception as e:
                log.info("text of %s: %r", rel, e)
            if len(out) >= limit:
                break
        return out

    # ---------------------------------------------------------------------------------- new documents
    def new_note(self, tpl, pages=3, name=None):
        doc_id = self.lib.new_note(tpl, pages=max(1, min(60, int(pages))), name=clean_name(name) if name else None)
        p = self.lib.path_of(doc_id)
        self.set_template(p, tpl)
        rel = NOTES + "/" + os.path.basename(p)
        return rel

    def import_bytes(self, name, data):
        """A PDF, HWP or picture dropped on the window -> a document among the notebooks."""
        low = name.lower()
        if data[:5] == b"%PDF-":
            name = os.path.splitext(name)[0] + ".pdf"
        elif is_hwp(low):
            import hwpconv
            if not hwpconv.looks_like_hwp(data):
                raise ValueError("HWP 파일이 아니에요.")
        elif data[:4] == b"\x89PNG" or data[:3] == b"\xff\xd8\xff" or data[:4] == b"RIFF" or data[:3] == b"GIF" or data[:2] == b"BM":
            from PIL import ImageOps
            im = ImageOps.exif_transpose(Image.open(io.BytesIO(data))).convert("RGB")
            im.thumbnail((2600, 2600))
            b = io.BytesIO()
            im.save(b, "JPEG", quality=88)
            doc = pymupdf.open()
            w = 595.0
            page = doc.new_page(width=w, height=w * im.height / im.width)
            page.insert_image(page.rect, stream=b.getvalue())
            data = doc.tobytes(deflate=True)
            doc.close()
            name = os.path.splitext(name)[0] + ".pdf"
        else:
            raise ValueError("PDF, HWP, 그림 파일만 넣을 수 있어요.")
        base, ext = os.path.splitext(name)
        same = os.path.join(self.lib.notes_dir, (clean_name(base) or "문서") + ext)
        if os.path.isfile(same) and inkfile.pristine_stat(same)[0] == len(data):
            if inkfile.pristine_bytes(same) == data:
                return NOTES + "/" + os.path.basename(same)
        p = self.unique(name)
        tmp = p + ".part"
        with open(tmp, "wb") as f:
            f.write(data)
        os.replace(tmp, p)
        rel = NOTES + "/" + os.path.basename(p)
        if ext.lower() == ".pdf" and b"eulernote-" in data:
            self.unpack(rel)
        return rel

    def adopt_ink(self, rel, p):
        """A PDF with ink written in by Euler Note somewhere else (moved, copied, sent) and no notes beside it:
        the strokes it carries become its notes here."""
        if os.path.exists(self.lib._ann_path(p)) or not inkfile.tail(p):
            return
        notes, imgs = inkfile.embedded_notes(p)
        if not notes or not notes.get("strokes"):
            return
        for n, b in imgs.items():
            q = os.path.join(os.path.dirname(p), ".sidetab", "img", n)
            if not os.path.exists(q):
                os.makedirs(os.path.dirname(q), exist_ok=True)
                with open(q, "wb") as f:
                    f.write(b)
        self.lib.merge_ann(self.doc_id(rel), notes)
        log.info("strokes carried in %s are live again (%d)", os.path.basename(p), len(notes["strokes"]))

    def unpack(self, rel):
        """An Euler Note package PDF (docs/pdf-package-format.md of the tablet app): its strokes live again."""
        p = self.path(rel)
        try:
            with self.lib.draw, pymupdf.open(p) as d:
                names = set(d.embfile_names())
                get = lambda n: d.embfile_get(n) if n in names else None      # noqa: E731
                base, notes, ex = get("eulernote-base.pdf"), get("eulernote-notes.json"), get("eulernote-exam.json")
                imgs = {n.split("/", 1)[1]: d.embfile_get(n) for n in names
                        if re.fullmatch(r"eulernote-img/[0-9a-f]{20}\.png", n)}
            if base and base[:5] == b"%PDF-":
                with open(p + ".part", "wb") as f:
                    f.write(base)
                os.replace(p + ".part", p)
            for n, b in imgs.items():
                q = os.path.join(os.path.dirname(p), ".sidetab", "img", n)
                os.makedirs(os.path.dirname(q), exist_ok=True)
                with open(q, "wb") as f:
                    f.write(b)
            if ex:
                write_json(self.side(p, ".exam.json"), {**json.loads(ex), "size": os.path.getsize(p)})
            if notes and (base or not names & {"eulernote-base.pdf"}):
                self.lib.merge_ann(self.doc_id(rel), json.loads(notes))
        except Exception:
            log.exception("package %s", rel)

    def export(self, rel, folder=None, name=None, over=False):
        """The document with its handwriting drawn in, as one PDF that other programs show and Euler Note
        opens again with living strokes."""
        v = self.view_pdf(rel)
        doc_id = self.doc_id(rel)
        self.lib.flush(force=True)
        with self.lib.lock:
            ann = self.lib.get_ann(doc_id)
            strokes = [dict(s) for s in ann["strokes"].values()]
        with open(v, "rb") as f:
            clean = f.read()
        self.lib.draw.acquire()
        try:
            return self._export(rel, doc_id, clean, strokes, folder, name, over)
        finally:
            self.lib.draw.release()

    def _export(self, rel, doc_id, clean, strokes, folder, name, over):
        doc = pymupdf.open(stream=clean, filetype="pdf")
        by = {}
        for s in strokes:
            by.setdefault(s.get("pg", 0), []).append(s)
        for pg, items in by.items():
            if pg < len(doc):
                self.lib.burn(doc[pg], items, doc_id)
        if strokes and not doc.needs_pass:
            doc.embfile_add("eulernote-base.pdf", clean)
            doc.embfile_add("eulernote-notes.json", json.dumps({"v": 1, "strokes": {s["id"]: s for s in strokes}, "gone": {}},
                                                               ensure_ascii=False, separators=(",", ":")).encode("utf-8"))
            for src in {s.get("src") for s in strokes if s.get("tool") == "img" and s.get("src")}:
                try:
                    with open(self.lib.image_path(doc_id, src), "rb") as f:
                        doc.embfile_add("eulernote-img/" + src, f.read())
                except OSError:
                    pass
        folder = folder or self.host.downloads()
        base = name or title_of(rel) + ("_필기" if strokes else "")
        out = os.path.join(folder, base + ".pdf")
        k = 2
        while os.path.exists(out) and not over:
            out = os.path.join(folder, f"{base} ({k}).pdf")
            k += 1
        doc.save(out + ".part", garbage=1, deflate=True)
        doc.close()
        os.replace(out + ".part", out)
        return out

    def hwp_to_pdf(self, rel):
        """A HWP -> an ordinary PDF document, with what was written on it."""
        v = self.view_pdf(rel)
        dst = self.unique(title_of(rel) + ".pdf")
        shutil.copyfile(v, dst)
        new = NOTES + "/" + os.path.basename(dst)
        self.lib.flush(force=True)
        a = self.lib._ann_path(self.path(rel))
        if os.path.exists(a):
            shutil.copyfile(a, self.lib._ann_path(dst))
        return new


# ---- HTTP ------------------------------------------------------------------------------------------
def attach(app, host):
    d = host.desk
    run = d.run
    draw = lambda fn, *a: asyncio.get_running_loop().run_in_executor(host.draw, fn, *a)      # noqa: E731
    J = lambda o, **k: web.json_response(o, dumps=lambda x: json.dumps(x, ensure_ascii=False), **k)      # noqa: E731
    fail = lambda m: J({"ok": False, "msg": m})      # noqa: E731
    forever = {"Cache-Control": "private, max-age=31536000, immutable"}

    async def library(r):
        return J(await run(d.library))

    async def doc(r):
        rel = r.query["rel"]
        if not d.here(rel):
            if rel not in d.tablet_docs:
                return fail("이 문서를 찾을 수 없어요.")
            if not host.tabs:
                return fail("이 문서는 아직 태블릿에만 있어요. 태블릿에서 오일러 노트를 열면 바로 받아 와요.")
            if not await d.fetch(rel):
                return fail("태블릿에서 문서를 받지 못했어요. 잠시 뒤 다시 열어 주세요.")
        if is_hwp(rel) and not os.path.isfile(d.view_pdf(rel, make=False)):
            try:
                await asyncio.get_running_loop().run_in_executor(None, d.view_pdf, rel)
            except RuntimeError as e:
                return fail(str(e))
        fresh = rel not in d.reg and not rel.startswith(NOTES + "/")
        if fresh:
            d.register(rel)
        if not is_hwp(rel):
            await run(d.adopt_ink, rel, d.path(rel))
        try:
            info = await draw(d.info, rel)
        except Exception as e:
            log.exception("open %s", rel)
            return fail("이 파일을 열 수 없어요: " + str(e)[:100])
        if fresh:
            await d.send_tabs({"t": "changed"})          # opened here for the first time: the tablet gets it too
            d.lib_changed()
        return J(info)

    async def page(r):
        q = r.query
        clip = tuple(round(float(v), 1) for v in q["c"].split(","))[:4] if q.get("c") else None
        try:
            p = await run(d.view_pdf, q["rel"], False)
            data = await draw(d.lib.render_path, p, int(q["n"]), int(q.get("w", 1200)), clip)
        except (FileNotFoundError, IndexError, ValueError):
            raise web.HTTPNotFound()
        return web.Response(body=data, content_type="image/jpeg", headers=forever)

    async def thumb(r):
        try:
            return web.FileResponse(await draw(d.thumb, r.query["rel"]), headers=forever if r.query.get("v") else {})
        except Exception as e:
            if not isinstance(e, (FileNotFoundError, KeyError)):
                log.info("thumbnail %s: %r", r.query.get("rel"), e)
            raise web.HTTPNotFound()

    async def img(r):
        try:
            return web.FileResponse(await run(lambda: d.lib.image_path(d.doc_id(r.query["rel"]), r.query["src"])), headers=forever)
        except (FileNotFoundError, KeyError, ValueError):
            raise web.HTTPNotFound()

    async def meta(r):
        b = await r.json()
        delta = d.meta.put({str(k): v for k, v in (b.get("set") or {}).items()})
        if delta:
            await d.send_tabs({"t": "meta", "m": delta})
            await d.to_apps({"t": "meta", "m": delta})
            d.lib_changed()
        return J({"ok": True})

    async def made(rel, folder=None):
        """A document appeared here: filed, and on its way to the tablet."""
        if folder:
            delta = d.meta.put({"M:" + rel: folder})
            await d.send_tabs({"t": "meta", "m": delta})
        await d.send_tabs({"t": "changed"})
        d.lib_changed()
        return J({"ok": True, "rel": rel})

    async def new(r):
        b = await r.json()
        return await made(await draw(d.new_note, b.get("tpl", "lined:22.68"), b.get("pages", 3), b.get("name")), b.get("folder"))

    async def imp(r):
        return await imp_bytes(r.query.get("name", "문서.pdf"), await r.read(), r.query.get("folder"))

    async def imp_bytes(name, data, folder=None):
        try:
            rel = await draw(d.import_bytes, name, data)
        except ValueError as e:
            return fail(str(e))
        except Exception as e:
            log.exception("import")
            return fail("가져오지 못했어요: " + str(e)[:100])
        return await made(rel, folder)

    async def add_path(r):
        """A file of this laptop (found with the search, or given to the app by Explorer)."""
        b = await r.json()
        p = b.get("path") or pdfstore._decode_id(b.get("id", ""))
        if not os.path.isfile(p) or not p.lower().endswith((".pdf",) + HWP_EXT):
            return fail("파일을 찾을 수 없어요.")
        if p.lower().endswith(".pdf"):
            await run(d.lib.add_external, p)
        else:
            d.lib.add_hwp(p)
            if not d.lib._allowed(p):
                d.lib.extra.insert(0, os.path.abspath(p))
        rel = d.sl.rel_of(p)
        d.register(rel)
        if p.lower().endswith(".pdf"):
            await run(d.adopt_ink, rel, p)
        return await made(rel)

    async def rename(r):
        b = await r.json()
        rel, name = syncmod.safe_rel(b["rel"]), clean_name(b.get("name"))
        if not name:
            return fail("이름을 적어 주세요.")
        if not rel.startswith(NOTES + "/"):
            return fail("노트북 폴더에 있는 원본 파일은 이름을 바꾸지 않아요.")
        to = NOTES + "/" + name + os.path.splitext(rel)[1]
        if to == rel:
            return J({"ok": True, "rel": rel})
        if d.here(to) or to in d.tablet_docs:
            return fail("같은 이름의 문서가 이미 있어요.")
        if d.here(rel):
            try:
                await run(d._rename_files, rel, to)
            except PermissionError:
                return fail("다른 프로그램이 이 파일을 쓰고 있어요.")
        delta = d.rekey(rel, to)
        if rel in d.tablet_docs:
            d.tablet_docs[to] = d.tablet_docs.pop(rel)
        if host.tabs:
            await d.send_tabs({"t": "rename", "rel": rel, "to": to})
        else:
            g = d.sl.gone()
            g[rel] = time.time()
            write_json(d.sl.gone_file, g)
        if delta:
            await d.send_tabs({"t": "meta", "m": delta})
        await d.to_apps({"t": "renamed", "rel": rel, "to": to})
        d.lib_changed()
        return J({"ok": True, "rel": to})

    async def delete(r):
        b = await r.json()
        for rel in b["rels"]:
            rel = syncmod.safe_rel(rel)
            if rel.startswith(NOTES + "/"):
                try:
                    await run(d.trash, rel)
                    await d.tell_marks()
                except PermissionError:
                    return fail(f"다른 프로그램이 쓰고 있어서 지우지 못했어요: {title_of(rel)}")
            else:
                d.reg.pop(rel, None)           # the user's own file stays where it is
                g = d.sl.gone()
                g[rel] = time.time()
                write_json(d.sl.gone_file, g)
            d.tablet_docs.pop(rel, None)
            await d.send_tabs({"t": "gone", "rel": rel, "ts": int(time.time() * 1000)})
            await d.to_apps({"t": "gone", "rel": rel})
        d.save_reg()
        d.lib_changed()
        return J({"ok": True})

    async def trash(r):
        return J({"items": await run(d.trash_list)})

    async def restore(r):
        rel = await run(d.restore, (await r.json())["id"])
        await d.tell_marks()
        return await made(rel)

    async def purge(r):
        await run(d.purge, (await r.json()).get("id"))
        d.lib_changed()
        return J({"ok": True})

    async def pages(r):
        b = await r.json()
        rel = syncmod.safe_rel(b["rel"])
        try:
            new_rel, mapping, ops = await draw(d.edit_pages, rel, b["op"], b["at"], b.get("to"), b.get("tpl"))
        except PermissionError as e:
            return fail(str(e) if not e.errno else "다른 프로그램이 이 PDF를 쓰고 있어요.")
        except Exception as e:
            log.exception("pages")
            return fail("쪽을 바꾸지 못했어요: " + str(e)[:100])
        doc_id = d.doc_id(new_rel)
        await d.send_tabs({"t": "pdf", "rel": new_rel, "pv": d.pv[new_rel], "size": os.path.getsize(d.path(new_rel))})
        for op in ops:
            await run(d.lib.apply, doc_id, op)
            await d.relay_op(new_rel, op)
        await d.to_apps({"t": "pdf", "rel": new_rel}, rel=new_rel)
        if d.exam_count(new_rel):
            await d.to_apps({"t": "exam", "rel": new_rel})
            await d.send_tabs({"t": "exam", "rel": new_rel})
        if new_rel != rel:
            await d.send_tabs({"t": "changed"})
        d.lib_changed()
        return J({"ok": True, "rel": new_rel, "map": mapping})

    async def export(r):
        b = await r.json()
        try:
            out = await draw(d.export, b["rel"])
        except Exception as e:
            log.exception("export")
            return fail("PDF를 만들지 못했어요: " + str(e)[:100])
        return J({"ok": True, "path": out, "name": os.path.basename(out)})

    async def to_pdf(r):
        return await made(await run(d.hwp_to_pdf, (await r.json())["rel"]))

    async def show(r):
        """Open a file or its folder in Windows (asked for by the laptop's own window only)."""
        if is_remote(r):
            raise web.HTTPForbidden()
        b = await r.json()
        p = b.get("path") or d.path(b["rel"])
        if not os.path.exists(p):
            return fail("파일이 없어요.")
        if b.get("open"):
            os.startfile(p)
        else:
            subprocess.Popen(["explorer", "/select,", os.path.normpath(p)])
        return J({"ok": True})

    async def words(r):
        return J({"w": await draw(d.words, r.query["rel"], int(r.query["n"]))})

    async def find(r):
        q = r.query.get("q", "").strip()
        return J({"hits": await draw(d.find, r.query["rel"], q) if q else []})

    async def search(r):
        q = r.query.get("q", "")
        ex = asyncio.get_running_loop()
        await host.need_index()
        have = {os.path.normcase(p) for p in d.rels().values()}
        files = await ex.run_in_executor(None, lambda: d.lib.search(q, 40, hwp=True))
        files = [f for f in files if os.path.normcase(os.path.join(f["folder"], f["name"])) not in have]
        return J({"text": await ex.run_in_executor(None, d.search_text, q), "files": files})

    async def recent_files(r):
        """PDFs and HWPs that came into Downloads / Desktop lately."""
        def work():
            have = {os.path.normcase(p) for p in d.rels().values()}
            out = []
            for f in d.lib.folders:
                if f == d.lib.notes_dir:
                    continue
                for e in os.scandir(f):
                    if e.is_file() and e.name.lower().endswith((".pdf",) + HWP_EXT) and os.path.normcase(e.path) not in have:
                        st = e.stat()
                        out.append({"id": pdfstore.make_id(e.path), "name": e.name, "folder": f, "mtime": st.st_mtime, "size": st.st_size})
            return sorted(out, key=lambda x: -x["mtime"])[:80]
        return J({"files": await run(work)})

    async def settings(r):
        if r.method == "POST":
            b = await r.json()
            if "lan" in b and is_remote(r):
                raise web.HTTPForbidden()          # (who may come in over the Wi-Fi is decided at the laptop only)
            ink, lan = d.settings.get("ink_file", True), d.settings.get("lan", False)
            d.settings.update({k: b[k] for k in b if k in d.settings})
            write_json(os.path.join(d.data, "settings.json"), d.settings)
            if d.settings.get("ink_file", True) != ink:
                await run(d.ink_check)
            if bool(d.settings.get("lan")) != bool(lan):
                await host.set_lan(bool(d.settings.get("lan")))
        return J({**d.settings, "notes_dir": d.lib.notes_dir})

    async def connect(r):
        """What to type into the tablet ("⋯ → 설정 → 노트북 → 연결 주소와 키"): the addresses and the key. The laptop's window only."""
        if is_remote(r):
            raise web.HTTPForbidden()
        return J(await host.connect_info())

    async def usb_key(r):
        """"USB로 연결": the key handed to the tablet app over the cable (adb)."""
        if is_remote(r):
            raise web.HTTPForbidden()
        return J(await host.adb.send_key(host.cfg["token"]))

    async def usage(r):
        def size(p):
            t = 0
            for dp, _, fs in os.walk(p):
                for f in fs:
                    try:
                        t += os.path.getsize(os.path.join(dp, f))
                    except OSError:
                        pass
            return t
        return J({"notes": await run(size, d.lib.notes_dir), "cache": await run(size, d.cache)})

    async def open_tablet(r):
        rel = (await r.json())["rel"]
        if not host.tabs:
            woke = await host.adb.launch_notes()
            host.tab_inbox.append((time.time(), {"t": "open", "rel": rel}))
            return J({"ok": True, "state": "woke" if woke else "kept"})
        await d.send_tabs({"t": "open", "rel": rel})
        return J({"ok": True, "state": "sent"})

    # ---- files to and from the tablet
    async def sync_pdf(r):
        try:
            rel = syncmod.safe_rel(r.query["rel"])
            view = r.query.get("part") == "view"
            if r.method == "PUT":
                tmp_dir = os.path.join(d.cache, "in")
                os.makedirs(tmp_dir, exist_ok=True)
                tmp = os.path.join(tmp_dir, hashlib.sha1((rel + str(view)).encode()).hexdigest()[:16])
                n = 0
                with open(tmp, "wb") as f:
                    async for chunk in r.content.iter_chunked(262144):
                        f.write(chunk)
                        n += len(chunk)
                want = r.headers.get("Content-Length")
                with open(tmp, "rb") as f:
                    head = f.read(8)
                if (want and int(want) != n) or ((view or not is_hwp(rel)) and head[:5] != b"%PDF-"):
                    os.remove(tmp)
                    raise web.HTTPBadRequest()
                pv = int(r.query.get("pv") or 0)
                if not view and d.here(rel) and d.pv.get(rel, 0) > pv:
                    os.remove(tmp)
                    return J({"ok": False, "newer": True})        # pages were changed here later
                if not rel.startswith(NOTES + "/") and d.here(rel):
                    os.remove(tmp)                                  # never over one of the user's own files
                    d.arrived(rel)
                    return J({"ok": True})

                def put():
                    p = d.path(rel)
                    q = pdfstore.view_of(p) if view else p
                    os.makedirs(os.path.dirname(q), exist_ok=True)
                    d.lib.close_doc(q)
                    for k in range(12):
                        try:
                            shutil.move(tmp, q)
                            break
                        except PermissionError:
                            if k == 11:
                                raise
                            time.sleep(0.4)
                    mt = (d.tablet_docs.get(rel) or {}).get("mt", 0) / 1000
                    if not view and 0 < mt < time.time():
                        os.utime(q, (mt, mt))                       # (as old as it is on the tablet, not "just now")
                    if not view and pv:
                        d.pv[rel] = pv
                        d.save_pv()
                    d.ungone(rel)
                    if not rel.startswith(NOTES + "/"):
                        d.reg.setdefault(rel, 0)
                        d.save_reg()
                    if not view:
                        d.baker.want(q, delay=2)
                await run(put)
                log.info("received %s%s (%.1f MB)", rel, " (view)" if view else "", n / 1e6)
                if not view:
                    if not is_hwp(rel) or os.path.isfile(pdfstore.view_of(d.path(rel))):
                        d.arrived(rel)
                    await d.to_apps({"t": "pdf", "rel": rel}, rel=rel)
                    d.lib_changed()
                return J({"ok": True})
            p = d.path(rel)
            if view:
                p = await asyncio.get_running_loop().run_in_executor(None, d.view_pdf, rel)
            if not os.path.isfile(p):
                raise web.HTTPNotFound()
            p = await run(inkfile.pristine, p)
            return web.FileResponse(p, headers={"X-Pv": str(d.pv.get(rel, 0))})
        except (KeyError, ValueError, FileNotFoundError, RuntimeError):
            raise web.HTTPNotFound()

    async def sync_exam(r):
        p = d.path(r.query["rel"])
        f = d.side(p, ".exam.json")
        if r.method == "PUT":
            e = await r.json()
            if e.get("problems") and os.path.isfile(p) and int(e.get("m") or 0) >= d.exam_at(r.query["rel"]):
                e["size"] = os.path.getsize(p)
                write_json(f, e)
            return J({"ok": True})
        if not os.path.isfile(f):
            raise web.HTTPNotFound()
        return web.FileResponse(f)

    g, p_ = app.router.add_get, app.router.add_post
    g("/ws/app", d.ws_app)
    g("/ws/tab", d.ws_tab)
    for path, fn in (("library", library), ("doc", doc), ("page", page), ("thumb", thumb), ("img", img), ("words", words),
                     ("find", find), ("search", search), ("recent", recent_files), ("trash", trash), ("usage", usage), ("settings", settings),
                     ("connect", connect)):
        g("/api/d/" + path, fn)
    for path, fn in (("meta", meta), ("new", new), ("import", imp), ("add", add_path), ("rename", rename), ("delete", delete),
                     ("restore", restore), ("purge", purge), ("pages", pages), ("export", export), ("to-pdf", to_pdf),
                     ("show", show), ("settings", settings), ("open-tablet", open_tablet), ("usb-key", usb_key)):
        p_("/api/d/" + path, fn)
    app.router.add_route("*", "/api/sync/pdf", sync_pdf)
    app.router.add_route("*", "/api/sync/exam", sync_exam)
