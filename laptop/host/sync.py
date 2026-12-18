"""The laptop's documents by relative name, as the tablet note app (오일러 노트) sees them.

A document is identified by a relative name ("노트/..", "노트북 파일/..", "기타/.."), not by an absolute
path or SideTab's document id, because the tablet keeps its own copy of every PDF and its notes.
Notes are merged stroke by stroke: both sides keep tombstones ("gone") for erased strokes, so writing
on the tablet while the laptop was off and then writing on the laptop joins up instead of one copy
replacing the other.
"""
import hashlib
import json
import os

NOTES, FILES, OTHER = "노트", "노트북 파일", "기타"


def notes_hash(data):
    """Stable fingerprint of a notes file's meaning (strokes + erased ids), not of its bytes."""
    if not data:
        return ""
    core = {"s": data.get("strokes", {}), "g": sorted(data.get("gone", {}))}
    if not core["s"] and not core["g"]:
        return ""
    return hashlib.sha1(json.dumps(core, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode("utf-8")).hexdigest()


def notes_stamp(data):
    """[latest change (ms), strokes, latest erase (s), sum of the changes]: cheap to compare, the same on the tablet app."""
    if not data:
        return [0, 0, 0, 0]
    s, g = data.get("strokes", {}), data.get("gone", {})
    return [max((int(x.get("m", 0)) for x in s.values()), default=0), len(s), max((int(t) for t in g.values()), default=0),
            sum(int(x.get("m", 0)) for x in s.values()) % 1000000007]


def same_stamp(a, b):
    return len(a) == len(b) == 4 and a[0] == b[0] and a[1] == b[1] and a[3] == b[3] and abs(a[2] - b[2]) <= 2


def merge_notes(a, b):
    """Two versions of the same notes joined, stroke by stroke. Nothing written on either side is
    lost: of a stroke changed on both sides the later change wins ("m" = when the computer last
    stored it, ms); a stroke erased on one side stays erased unless it was put back after that."""
    gone = dict(a.get("gone", {}))
    for k, t in b.get("gone", {}).items():
        gone[k] = max(t, gone.get(k, 0))
    strokes = {}
    for src in (a, b):
        for k, s in src.get("strokes", {}).items():
            old = strokes.get(k)
            if old is None or s.get("m", 0) >= old.get("m", 0):
                strokes[k] = s
    for k in list(strokes):
        if k in gone:
            if strokes[k].get("m", 0) > gone[k] * 1000 + 999:    # put back (undo) after it was erased
                del gone[k]
            else:
                del strokes[k]
    return {"v": 1, "strokes": strokes, "gone": gone}


def safe_rel(rel):
    rel = str(rel).replace("\\", "/").strip("/")
    parts = [p for p in rel.split("/") if p]
    if not parts or any(p in (".", "..") or ":" in p for p in parts) or not parts[-1].lower().endswith((".pdf", ".hwp", ".hwpx")):
        raise ValueError("bad name")
    return "/".join(parts)


class Library:
    """Relative name <-> file on this laptop."""

    def __init__(self, lib):
        self.lib = lib
        self.gone_file = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "gone.json")

    # ---- notebooks that were deleted (on the tablet): {rel: when, seconds} ---------------------------
    # Kept so that a deleted notebook does not come back from a computer that still has it.
    def gone(self):
        try:
            with open(self.gone_file, "r", encoding="utf-8") as f:
                g = json.load(f)
            return {k: float(v) for k, v in g.items()} if isinstance(g, dict) else {}
        except (OSError, ValueError):
            return {}

    # ---- names <-> paths --------------------------------------------------------------------------
    def rel_of(self, path):
        ap = os.path.abspath(path)
        nd = self.lib.notes_dir
        if nd and os.path.normcase(os.path.dirname(ap)) == os.path.normcase(nd):
            return NOTES + "/" + os.path.basename(ap)
        for i, r in enumerate(self.lib.roots):
            try:
                if os.path.commonpath([ap, r]) == r:
                    return (FILES if i == 0 else f"{FILES} {i + 1}") + "/" + os.path.relpath(ap, r).replace("\\", "/")
            except ValueError:
                pass
        return OTHER + "/" + hashlib.sha1(os.path.normcase(os.path.dirname(ap)).encode("utf-8")).hexdigest()[:8] + "/" + os.path.basename(ap)

    def path_of(self, rel):
        rel = safe_rel(rel)
        head, _, rest = rel.partition("/")
        if head == NOTES and self.lib.notes_dir:
            return os.path.join(self.lib.notes_dir, *rest.split("/"))
        for i, r in enumerate(self.lib.roots):
            if head == (FILES if i == 0 else f"{FILES} {i + 1}"):
                return os.path.join(r, *rest.split("/"))
        if head == OTHER:
            for p in self.lib.extra:
                if self.rel_of(p) == rel:
                    return p
            p = getattr(self, "where", {}).get(rel)         # (opened some other day: desk.py keeps the place)
            if p:
                return p
        raise FileNotFoundError(rel)

    def _tpl(self, path, st):
        key = (path, st.st_mtime, st.st_size)
        cache = self.__dict__.setdefault("_tpl_cache", {})
        if key not in cache:
            tpl = ""
            try:
                import pymupdf
                with pymupdf.open(path) as d:
                    tpl = ((d.metadata or {}).get("subject") or "").partition("sidetab-note:")[2]
            except Exception:
                pass
            if len(cache) > 500:
                cache.clear()
            cache[key] = tpl
        return cache[key]

    def read_notes(self, rel):
        p = self.path_of(rel)
        self.lib.flush(force=True)
        ap = self.lib._ann_path(p)
        if not os.path.exists(ap):
            return {"v": 1, "strokes": {}}
        with open(ap, "r", encoding="utf-8") as f:
            return json.load(f)

    def img_path(self, rel, src, must_exist=True):
        if os.path.basename(src) != src or not src.endswith(".png"):
            raise FileNotFoundError(src)
        p = os.path.join(os.path.dirname(self.path_of(rel)), ".sidetab", "img", src)
        if must_exist and not os.path.exists(p):
            c = os.path.join(self.lib.img_cache or "", src)
            if os.path.exists(c):
                return c
            raise FileNotFoundError(src)
        return p
