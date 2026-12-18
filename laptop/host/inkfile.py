"""The handwriting written into the PDF file itself, so any program that opens the file shows it.

The file on disk becomes the PDF exactly as it was (byte for byte) followed by one incremental update:
the ink drawn onto the pages (content streams marked /EulerNoteInk, the convention of the tablet app's
own export, PdfPack.kt) and the strokes as `eulernote-notes.json` (+ pictures), so a copy moved away from
its .sidetab folder still opens with live strokes. A comment line after the final %%EOF says where the
original ends:

    %EulerNoteInk 1 base=<bytes> sha1=<of those bytes> mt=<their mtime> ink=<notes stamp>

Euler Note never reads the ink part: `pristine(path)` is a file with only the original bytes (cached), and
that is what is drawn, searched and sent to the tablet. Writing the ink again always starts from those
bytes, so nothing piles up, and taking the ink out is cutting the file back.
"""
import hashlib
import json
import logging
import os
import re
import threading
import time
import zlib

import pymupdf

log = logging.getLogger("inkfile")

TAG = b"%EulerNoteInk 1 "
MARK = b"/EulerNoteInk"
_LINE = re.compile(rb"%EulerNoteInk 1 base=(\d+) sha1=([0-9a-f]{40}) mt=([0-9.]+) ink=([0-9,\-]*)\s*$")
CACHE = None                    # set by Baker: where the original bytes of written-in files are kept
_seen = {}                      # path -> ((mtime_ns, size), result) for tail(), pristine()
_seen_lock = threading.Lock()
IMG_LIMIT = 24 * 1048576        # pictures carried along in the file, at most
NOTES_LIMIT = 6 * 1048576       # the live strokes are carried along when their file is no bigger (most are far smaller)


def _key(st):
    return (st.st_mtime_ns, st.st_size)


def tail(path, st=None):
    """The ink line at the end of a written-in file: {"base", "sha", "mt", "ink"}, or None."""
    try:
        st = st or os.stat(path)
    except OSError:
        return None
    k = ("t", path)
    with _seen_lock:
        hit = _seen.get(k)
        if hit and hit[0] == _key(st):
            return hit[1]
    res = None
    if st.st_size > 200:
        try:
            with open(path, "rb") as f:
                f.seek(st.st_size - 200)
                t = f.read()
            i = t.rfind(TAG)
            m = _LINE.match(t[i:]) if i >= 0 else None
            if m and 0 < int(m.group(1)) < st.st_size:
                res = {"base": int(m.group(1)), "sha": m.group(2).decode(), "mt": float(m.group(3)), "ink": m.group(4).decode()}
        except OSError:
            res = None
    with _seen_lock:
        _seen[k] = (_key(st), res)
    return res


def pristine_stat(path):
    """(size, mtime) of the document as it was before any ink was written into it."""
    st = os.stat(path)
    t = tail(path, st)
    return (t["base"], t["mt"]) if t else (st.st_size, st.st_mtime)


def _copy_path(name):
    os.makedirs(CACHE, exist_ok=True)
    return os.path.join(CACHE, name + ".pdf")


def pristine(path):
    """A file with the document as it was before its ink was written in: `path` itself when no ink is in it,
    otherwise a copy kept in the cache (its mtime is that of the original)."""
    if not CACHE or not path.lower().endswith(".pdf"):
        return path
    try:
        st = os.stat(path)
    except OSError:
        return path
    k = ("p", path)
    with _seen_lock:
        hit = _seen.get(k)
        if hit and hit[0] == _key(st) and (hit[1] == path or os.path.exists(hit[1])):
            return hit[1]
    res = path
    t = tail(path, st)
    try:
        if t:
            c = _copy_path(t["sha"])
            if not os.path.exists(c):
                with open(path, "rb") as f:
                    data = f.read(t["base"])
                if hashlib.sha1(data).hexdigest() == t["sha"]:
                    _write(c, data, t["mt"])
                else:
                    log.warning("ink line of %s does not match its start: read as it is", os.path.basename(path))
                    c = None
            res = c or path
        elif st.st_size < 400 * 1048576:
            # no line at the end, but ink of ours inside: the file was saved again by another program
            with open(path, "rb") as f:
                data = f.read()
            if MARK in data:
                c = _copy_path("s" + hashlib.sha1(data).hexdigest())
                if not os.path.exists(c):
                    clean = strip_bytes(data)
                    _write(c, clean if clean is not None else data, st.st_mtime)
                res = c
    except OSError as e:
        log.warning("pristine %s: %s", os.path.basename(path), e)
        res = path
    with _seen_lock:
        _seen[k] = (_key(st), res)
    return res


def pristine_bytes(path):
    with open(pristine(path), "rb") as f:
        return f.read()


def _write(dst, data, mt=None):
    tmp = dst + f".{os.getpid()}.{threading.get_ident()}.part"
    with open(tmp, "wb") as f:
        f.write(data)
    if mt:
        os.utime(tmp, (mt, mt))
    os.replace(tmp, dst)


def strip_doc(doc):
    """Takes our ink (marked content streams, the ink form) and our attachments out of an open PDF.
    True if anything was there."""
    any_ = False
    for page in doc:
        cs = page.get_contents()
        keep = [x for x in cs if doc.xref_get_key(x, "EulerNoteInk")[1] != "true"]
        if len(keep) != len(cs):
            any_ = True
            doc.xref_set_key(page.xref, "Contents", "[" + " ".join(f"{x} 0 R" for x in keep) + "]" if keep else "[]")
        res = doc.xref_get_key(page.xref, "Resources/XObject/EulerNoteInk")
        if res[0] != "null":
            doc.xref_set_key(page.xref, "Resources/XObject/EulerNoteInk", "null")
            any_ = True
    for n in [n for n in doc.embfile_names() if n.startswith("eulernote-") and n != "eulernote-exam.json"]:
        doc.embfile_del(n)
        any_ = True
    return any_


def strip_bytes(data):
    """The PDF without our ink, or None when it cannot be read."""
    try:
        with pymupdf.open(stream=data, filetype="pdf") as d:
            if d.needs_pass:
                return None
            strip_doc(d)
            return d.tobytes(garbage=1, deflate=True)
    except Exception as e:
        log.warning("could not take the ink out: %s", e)
        return None


def embedded_notes(path):
    """The strokes a written-in file carries (eulernote-notes.json) and its pictures, or (None, {})."""
    try:
        with pymupdf.open(path) as d:
            names = set(d.embfile_names())
            notes = json.loads(d.embfile_get("eulernote-notes.json")) if "eulernote-notes.json" in names else None
            imgs = {n.split("/", 1)[1]: d.embfile_get(n) for n in names
                    if re.fullmatch(r"eulernote-img/[0-9a-f]{20}\.png", n)}
        return notes, imgs
    except Exception as e:
        log.info("no strokes in %s (%s)", os.path.basename(path), e)
        return None, {}


def stamp_text(stamp):
    return ",".join(str(int(x)) for x in stamp)


# ---- the ink of a page as one content stream (PyMuPDF's Shape is far too slow for thousands of strokes);
# the same lines pdfstore.burn draws: widths from the pressure in quantized runs, round ends, pencil lighter
def ink_body(items):
    """(content for highlighter strokes, content for the rest), in page coordinates (pts as stored)."""
    from pdfstore import ink_runs, pencil_rgb, _rgb
    out = ([], [])
    for k, seq in enumerate((sorted((s for s in items if s.get("tool") == "hl"), key=lambda s: s.get("z", 0)),
                             sorted((s for s in items if s.get("tool") not in ("hl", "img", "cover")), key=lambda s: s.get("z", 0)))):
        o = out[k]
        col, dashed = None, False
        for s in seq:
            try:
                rgb = _rgb(s.get("c") or "#000000")
            except ValueError:
                rgb = (0, 0, 0)
            if s.get("tool") == "pencil":
                rgb = pencil_rgb(rgb)
            c = "%.3f %.3f %.3f RG" % rgb
            if c != col:
                o.append(c)
                col = c
            d = bool(s.get("d"))
            for w, pts in ink_runs(s.get("pts") or [], float(s.get("w", 1.5) or 1.5), s.get("tool")):
                if d:
                    o.append("[%.2f %.2f] 0 d" % (w * 2.6, w * 2.8))
                elif dashed:
                    o.append("[] 0 d")
                dashed = d
                o.append("%.2f w %.1f %.1f m" % (w, pts[0][0], pts[0][1]))
                o.append(" ".join(["%.1f %.1f l" % q for q in pts[1:]]) + " S")
    return "\n".join(out[0]), "\n".join(out[1])


def packed(items):
    """ink_body, compressed (done before MuPDF is needed: it holds no lock)."""
    hl, pen = ink_body(items)
    return (zlib.compress(hl.encode("latin-1"), 3) if hl else None, zlib.compress(pen.encode("latin-1"), 3) if pen else None)


def _new_stream(doc, data, packed=False):
    x = doc.get_new_xref()
    doc.update_object(x, "<<>>")
    doc.update_stream(x, data, compress=False)
    if packed:
        doc.xref_set_key(x, "Filter", "/FlateDecode")
    doc.xref_set_key(x, "EulerNoteInk", "true")
    return x


def _attach(doc, name, data, z=None):
    """An attachment; z: its bytes already compressed (MuPDF would take seconds for a big notes file)."""
    if name in doc.embfile_names():
        doc.embfile_del(name)
    if z is None:
        doc.embfile_add(name, data)
        return
    n0 = doc.xref_length()
    mark = b"%eulernote-placeholder%"
    doc.embfile_add(name, mark)
    x = next((i for i in range(n0, doc.xref_length()) if doc.xref_is_stream(i) and doc.xref_stream_raw(i) == mark), None)
    if x is None:
        doc.embfile_upd(name, data)
        return
    doc.update_stream(x, z, compress=False)
    doc.xref_set_key(x, "Filter", "/FlateDecode")
    doc.xref_set_key(x, "DL", str(len(data)))
    doc.xref_set_key(x, "Params/Size", str(len(data)))


def _gs_name(doc, page, opacity):
    """The name of an ExtGState with that stroke opacity in the page's resources (made by PyMuPDF, which knows
    how to add to resources the page may share or inherit)."""
    before = set(page.get_contents())
    sh = page.new_shape()
    sh.draw_line((-9, -9), (-9, -9))
    sh.finish(color=(1, 1, 1), width=0.01, stroke_opacity=opacity)
    sh.commit(overlay=True)
    for x in page.get_contents():
        if x not in before:
            doc.xref_set_key(x, "EulerNoteInk", "true")
            m = re.search(rb"/(\S+) gs", doc.xref_stream(x) or b"")
            if m:
                return m.group(1).decode()
    return None


class Baker:
    """Writes the ink into the files, one at a time, a moment after the notes were saved."""
    DELAY = 1.0          # after the notes file was written
    MIN_GAP = 6.0        # between two writes of the same file
    RETRY = 20.0         # the file was in use by another program

    def __init__(self, lib, cache, enabled=lambda: True, on_written=None):
        global CACHE
        CACHE = cache
        self.lib = lib
        self.enabled = enabled
        self.on_written = on_written           # (path) after a file was replaced
        self.want_ = {}                         # path -> (doc_id, when)
        self.last = {}                          # path -> when it was last written
        self.failed = {}                        # path -> stat key of a file that cannot take ink (encrypted, broken)
        self.cv = threading.Condition()
        self.stopping = False
        self.t = threading.Thread(target=self._run, name="ink-into-file", daemon=True)
        self.t.start()
        self._sweep()

    def want(self, path, doc_id=None, delay=None):
        if not path.lower().endswith(".pdf"):
            return
        with self.cv:
            due = time.time() + (self.DELAY if delay is None else delay)
            due = max(due, self.last.get(path, 0) + self.MIN_GAP)
            old = self.want_.get(path)
            self.want_[path] = (doc_id or old and old[0], max(due, old[1]) if old else due)
            self.cv.notify()

    def stop(self):
        with self.cv:
            self.stopping = True
            self.cv.notify()

    def flush(self, timeout=20):
        """Writes everything that is waiting now (before the program ends)."""
        end = time.time() + timeout
        with self.cv:
            for p, (d, _) in list(self.want_.items()):
                self.want_[p] = (d, 0)
            self.cv.notify()
        while time.time() < end:
            with self.cv:
                if not self.want_:
                    return
            time.sleep(0.1)

    def _run(self):
        while True:
            with self.cv:
                while not self.stopping:
                    now = time.time()
                    due = [(w, p) for p, (_, w) in self.want_.items()]
                    if due and min(due)[0] <= now:
                        break
                    self.cv.wait(timeout=(min(due)[0] - now) if due else None)
                if self.stopping:
                    return
                when, path = min((w, p) for p, (_, w) in self.want_.items())
                doc_id = self.want_.pop(path)[0]
            try:
                again = self.bake(path, doc_id)
            except Exception:
                log.exception("ink into %s", os.path.basename(path))
                again = None
            self.last[path] = time.time()
            if again:
                self.want(path, doc_id, delay=again)

    def _sweep(self):
        """Copies of originals nobody asked for in a week go (they are made again when needed)."""
        try:
            now = time.time()
            for e in os.scandir(CACHE) if os.path.isdir(CACHE) else ():
                st = e.stat()
                born = getattr(st, "st_birthtime", st.st_ctime)
                if now - born > 7 * 86400 or e.name.endswith(".part"):
                    try:
                        os.remove(e.path)
                    except OSError:
                        pass
        except OSError:
            pass

    # ---- writing one file
    def bake(self, path, doc_id=None):
        """Makes the file hold exactly its notes (or no ink when it is turned off / there is none).
        Returns seconds after which to try again, or None."""
        from pdfstore import make_id, NotesUnreadable
        import sync
        try:
            st0 = os.stat(path)
        except OSError:
            return None
        if self.failed.get(path) == _key(st0):
            return None
        doc_id = doc_id or make_id(path)
        on = self.enabled()
        strokes, stamp = [], [0, 0, 0, 0]
        if on:
            try:
                with self.lib.lock:
                    ann = self.lib.get_ann(doc_id)
                    strokes = [dict(s) for s in ann["strokes"].values()]
                    stamp = sync.notes_stamp(ann)
            except (FileNotFoundError, NotesUnreadable) as e:
                log.info("ink into %s: notes not readable (%s)", os.path.basename(path), e)
                return None
        t = tail(path, st0)
        ink = stamp_text(stamp)
        if not strokes:
            if not t:
                return None                                 # nothing in it, nothing to put in
        elif t and t["ink"] == ink:
            return None                                     # up to date
        src = pristine(path)
        with open(src, "rb") as f:
            base = f.read()
        base_mt = t["mt"] if t else os.stat(src).st_mtime if src != path else st0.st_mtime
        d = os.path.join(os.path.dirname(path), ".sidetab")
        os.makedirs(d, exist_ok=True)
        tmp = os.path.join(d, os.path.basename(path) + ".ink.part")
        if not strokes:
            _write(tmp, base)
            return self._swap(tmp, path, st0, "ink taken out")
        by = {}
        for s in strokes:
            by.setdefault(s.get("pg", 0), []).append(s)
        bodies = {pg: (items, packed(items)) for pg, items in by.items()}
        nj = json.dumps({"v": 1, "strokes": {s["id"]: s for s in strokes}, "gone": {}},
                        ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        notes = (nj, zlib.compress(nj, 3)) if len(nj) <= NOTES_LIMIT else None
        with self.lib.draw:
            res = self._make(tmp, base, base_mt, strokes, bodies, notes, doc_id, ink)
        if res is None:
            self.failed[path] = _key(st0)
            return None
        return self._swap(tmp, path, st0, "%d strokes written in" % len(strokes))

    def _make(self, tmp, base, base_mt, strokes, bodies, notes, doc_id, ink):
        with open(tmp, "wb") as f:
            f.write(base)
        doc = pymupdf.open(tmp)
        try:
            if doc.needs_pass or doc.is_encrypted:
                log.info("ink: %s is locked with a password: left as it is", os.path.basename(tmp))
                return None
            if not doc.can_save_incrementally():
                # broken in a way MuPDF had to repair: written out clean once, and that is the original from now on
                data = doc.tobytes(garbage=1, deflate=True)
                doc.close()
                base = data
                with open(tmp, "wb") as f:
                    f.write(base)
                doc = pymupdf.open(tmp)
                if not doc.can_save_incrementally():
                    return None
            for pg, (items, (hl, pen)) in sorted(bodies.items()):
                if not 0 <= pg < len(doc):
                    continue
                page = doc[pg]
                first = page.get_contents()
                other = [s for s in items if s.get("tool") in ("img", "cover")]
                if other:                                   # pictures and white covers: few, drawn by PyMuPDF
                    self.lib.burn(page, other, doc_id)
                for x in page.get_contents():
                    if x not in first:
                        doc.xref_set_key(x, "EulerNoteInk", "true")
                if hl or pen:
                    # [q] the page [Q q <page coordinates> cm] [q /gs gs] [highlighter] [Q] [pen] [Q]
                    gs = _gs_name(doc, page, 0.35) if hl else None
                    m = ~page.transformation_matrix
                    if page.rotation:
                        m = page.derotation_matrix * m
                    add = [_new_stream(doc, ("Q\nq %.6f %.6f %.6f %.6f %.4f %.4f cm 1 J 1 j\n" % tuple(m)).encode())]
                    if hl:
                        add += [_new_stream(doc, ("q /%s gs\n" % gs if gs else "q\n").encode()), _new_stream(doc, hl, True),
                                _new_stream(doc, b"\nQ\n")]
                    if pen:
                        add.append(_new_stream(doc, pen, True))
                    add.append(_new_stream(doc, b"\nQ\n"))
                    head = _new_stream(doc, b"q\n")
                    cs = page.get_contents()
                    doc.xref_set_key(page.xref, "Contents", "[" + " ".join(f"{x} 0 R" for x in [head] + cs + add) + "]")
            if notes:
                _attach(doc, "eulernote-notes.json", notes[0], notes[1])
            elif "eulernote-notes.json" in doc.embfile_names():
                doc.embfile_del("eulernote-notes.json")
            total = 0
            for src in sorted({s.get("src") for s in strokes if s.get("tool") == "img" and s.get("src")}):
                try:
                    with open(self.lib.image_path(doc_id, src), "rb") as f:
                        b = f.read()
                except OSError:
                    continue
                total += len(b)
                if total > IMG_LIMIT or not notes:
                    break
                _attach(doc, "eulernote-img/" + src, b)
            n = len(doc)
            doc.save(tmp, incremental=True, encryption=pymupdf.PDF_ENCRYPT_KEEP, deflate=True)
        finally:
            doc.close()
        sha = hashlib.sha1(base).hexdigest()
        with open(tmp, "ab") as f:
            f.write(b"\n" + TAG + f"base={len(base)} sha1={sha} mt={base_mt:.3f} ink={ink}\n".encode())
        with open(tmp, "rb") as f:
            if hashlib.sha1(f.read(len(base))).hexdigest() != sha:
                raise OSError("the start of the written file is not the original")
        with pymupdf.open(tmp) as check:
            if len(check) != n or check.is_repaired:
                raise OSError("the written file does not open as it should")
        t = tail(tmp)
        if not t or t["base"] != len(base) or t["ink"] != ink:
            raise OSError("the ink line at the end of the file does not read back")
        return True

    def _swap(self, tmp, path, st0, what):
        try:
            if _key(os.stat(path)) != _key(st0):
                os.remove(tmp)
                return 2.0                                  # changed meanwhile (another program, a sync): once more
        except OSError:
            return None
        for k in range(6):
            try:
                os.replace(tmp, path)
                break
            except PermissionError:
                if k == 5:
                    try:
                        os.remove(tmp)
                    except OSError:
                        pass
                    log.info("ink: %s is in use by another program; trying again later", os.path.basename(path))
                    return self.RETRY
                time.sleep(0.25)
        log.info("ink: %s (%s)", os.path.basename(path), what)
        if self.on_written:
            try:
                self.on_written(path)
            except Exception:
                log.exception("after writing ink")
        return None
