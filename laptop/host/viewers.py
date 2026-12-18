"""Which PDF is open in the laptop's PDF viewer right now (PDF-XChange Editor, Acrobat, Sumatra...)?

The window title is not reliable (PDF-XChange shows the document's *title* property, not the file
name), so the open file handles of the viewer process are read instead; the title only helps to
pick the active tab when several PDFs are open.
"""
import ctypes
import ctypes.wintypes as wt
import os
import re

import psutil

user32 = ctypes.WinDLL("user32", use_last_error=True)
VIEWERS = {"pxceditor.exe", "pdfxedit.exe", "pdfxcview.exe", "acrobat.exe", "acrord32.exe", "sumatrapdf.exe",
           "foxitpdfreader.exe", "foxitreader.exe", "foxitpdfeditor.exe"}
_WNDENUM = ctypes.WINFUNCTYPE(wt.BOOL, wt.HWND, wt.LPARAM)


def _windows():
    """Visible top-level windows in z-order (front first): [(pid, title)]."""
    out = []

    def cb(hwnd, _):
        if user32.IsWindowVisible(hwnd):
            buf = ctypes.create_unicode_buffer(512)
            user32.GetWindowTextW(hwnd, buf, 512)
            if buf.value:
                pid = wt.DWORD()
                user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
                out.append((pid.value, buf.value))
        return True
    user32.EnumWindows(_WNDENUM(cb), 0)
    return out


def _doc_title(path):
    try:
        import pymupdf
        with pymupdf.open(path) as d:
            return (d.metadata or {}).get("title") or ""
    except Exception:
        return ""


HWP_APPS = {"hwp.exe"}
_HWP_TITLE = re.compile(r"^(.+?\.hwpx?)\s*\[(.+?)\]\s*-", re.I)


def open_hwps():
    """HWP / HWPX files open in Hancom (windows the user can see), front window first: [(z, path)].
    The title bar reads "name.hwp [folder\\] - 한글"; the open file handles cover the other tabs."""
    wins = _windows()
    found, seen = [], set()

    def add(z, path):
        key = os.path.normcase(os.path.abspath(path))
        if key not in seen and os.path.isfile(path):
            seen.add(key)
            found.append((z, os.path.abspath(path)))

    procs = {}
    for p in psutil.process_iter(["pid", "name"]):
        if (p.info["name"] or "").lower() in HWP_APPS:
            procs[p.info["pid"]] = p
    for z, (pid, title) in enumerate(wins):
        if pid in procs:
            m = _HWP_TITLE.match(title.strip().lstrip("*").strip())
            if m:
                add(z, os.path.join(m.group(2).strip(), m.group(1).strip().lstrip("*").strip()))
    first = {}
    for z, (pid, _) in enumerate(wins):
        first.setdefault(pid, z)
    for pid, p in procs.items():
        if pid not in first:
            continue                # no window: e.g. the hidden one that makes PDFs
        try:
            files = [f.path for f in p.open_files() if f.path.lower().endswith((".hwp", ".hwpx"))]
            files += [a for a in p.cmdline()[1:] if a.lower().endswith((".hwp", ".hwpx"))]
        except (psutil.Error, OSError):
            continue
        for f in files:
            add(first[pid] + 0.5, f)
    found.sort()
    return found


def open_docs():
    """PDFs in the viewers and HWPs in Hancom together, the front window first."""
    docs = [(z, f) for z, _, _, f in _open_pdfs()] + open_hwps()
    docs.sort(key=lambda d: d[0])
    return [f for _, f in docs]


def open_pdfs():
    """PDF files open in viewer apps, the one most likely on screen first."""
    return [f for *_, f in _open_pdfs()]


def _open_pdfs():
    wins = _windows()
    order = {}
    for i, (pid, title) in enumerate(wins):
        order.setdefault(pid, (i, title))
    found = []
    for p in psutil.process_iter(["pid", "name"]):
        if (p.info["name"] or "").lower() not in VIEWERS:
            continue
        try:
            files = [f.path for f in p.open_files() if f.path.lower().endswith(".pdf")]
            if not files:  # some viewers do not keep the file open: fall back to the command line
                files = [a for a in p.cmdline()[1:] if a.lower().endswith(".pdf") and os.path.isfile(a)]
        except (psutil.Error, OSError):
            continue
        z, title = order.get(p.info["pid"], (10_000, ""))
        head = title.rsplit(" - ", 1)[0].strip().rstrip("*").strip().lower()
        for f in dict.fromkeys(files):
            base = os.path.basename(f).lower()
            stem = os.path.splitext(base)[0]
            active = bool(head) and (head in (base, stem) or (len(files) > 1 and _doc_title(f).strip().lower() == head))
            try:
                atime = os.path.getatime(f)
            except OSError:
                atime = 0
            found.append((z, 0 if active or len(files) == 1 else 1, -atime, f))
    found.sort()
    return [f for *_, f in found]
