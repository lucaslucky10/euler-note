"""HWP / HWPX -> PDF, with the Hancom word processor installed on this computer.

The tablet app cannot draw HWP pages itself, so it sends the file here (or names one found with the
laptop's search) and gets a PDF back. Each result is kept in hwpcache/ under the file's fingerprint,
so the same file is converted once. One conversion at a time; Hancom runs hidden, as its own instance.
"""
import hashlib
import logging
import os
import subprocess
import threading
import time

log = logging.getLogger("hwp")
HERE = os.path.dirname(os.path.abspath(__file__))
CACHE = os.path.join(os.path.dirname(HERE), "hwpcache")
EXTS = (".hwp", ".hwpx")
_lock = threading.Lock()
_avail = None


def is_hwp(name):
    return str(name).lower().endswith(EXTS)


def available():
    """Is Hancom's automation object registered here?"""
    global _avail
    if _avail is None:
        try:
            import winreg
            winreg.CloseKey(winreg.OpenKey(winreg.HKEY_CLASSES_ROOT, r"HWPFrame.HwpObject\CLSID"))
            _avail = True
        except Exception:
            _avail = False
    return _avail


def looks_like_hwp(data):
    # HWP 5 = an OLE compound file, HWPX = a zip, HWP 3 = its own header
    return data[:8] == b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1" or data[:2] == b"PK" or data[:17] == b"HWP Document File"


def _hwp_pids():
    try:
        out = subprocess.run(["tasklist", "/FI", "IMAGENAME eq Hwp.exe", "/FO", "CSV", "/NH"], capture_output=True,
                             text=True, timeout=15, creationflags=0x08000000).stdout
        return {int(l.split('","')[1]) for l in out.splitlines() if l.lower().startswith('"hwp.exe"')}
    except Exception:
        return set()


def _focus_guard(stop, before):
    """While Hancom works (hidden), its window keeps becoming the foreground window, which would take the
    keyboard away from what the user is typing in. Whenever that happens, the window that had it gets it back."""
    try:
        import ctypes
        from ctypes import wintypes
        u, k = ctypes.windll.user32, ctypes.windll.kernel32
        cls = ctypes.create_unicode_buffer(120)

        def ours(h, pid):          # a Hancom that was not running before = the one working for us
            u.GetClassNameW(h, cls, 120)
            return "hwp.exe" in cls.value.lower() and pid not in before
        last = u.GetForegroundWindow()
        me = k.GetCurrentThreadId()
        ours_t = 0.0

        def give_back(tid):
            if last and u.IsWindow(last):
                u.AttachThreadInput(me, tid, True)
                u.SetForegroundWindow(last)
                u.AttachThreadInput(me, tid, False)
        while not stop.wait(0.02):
            h = u.GetForegroundWindow()
            if not h or h == last:
                continue
            pid = wintypes.DWORD()
            tid = u.GetWindowThreadProcessId(h, ctypes.byref(pid))
            if ours(h, pid.value):
                ours_t = time.time()
                give_back(tid)
            elif time.time() - ours_t < 0.3:
                give_back(tid)        # Hancom closed and Windows picked the next window: not the user's doing
            else:
                last = h
    except Exception:
        log.exception("focus guard")


def convert_bytes(data, name="문서.hwp", timeout=150):
    """-> path of the PDF. Raises RuntimeError with a message for the user."""
    if not looks_like_hwp(data):
        raise RuntimeError("한글(HWP) 파일이 아니에요.")
    ext = ".hwpx" if data[:2] == b"PK" else ".hwp"
    key = hashlib.sha1(data).hexdigest()
    out = os.path.join(CACHE, key + ".pdf")
    if os.path.isfile(out) and os.path.getsize(out) > 200:
        os.utime(out, None)
        return out
    if not available():
        raise RuntimeError("이 컴퓨터에는 한글 프로그램이 없어서 HWP를 바꿀 수 없어요.")
    os.makedirs(CACHE, exist_ok=True)
    src = os.path.join(CACHE, key + ext)
    tmp = os.path.join(CACHE, key + ".part.pdf")
    with _lock:
        if os.path.isfile(out) and os.path.getsize(out) > 200:
            return out
        with open(src, "wb") as f:
            f.write(data)
        before = _hwp_pids()
        t0 = time.time()
        stop = threading.Event()
        threading.Thread(target=_focus_guard, args=(stop, before), daemon=True).start()
        try:
            r = subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                                os.path.join(HERE, "hwp2pdf.ps1"), src, tmp],
                               capture_output=True, text=True, timeout=timeout, creationflags=0x08000000)
            msg = (r.stdout or "").strip().splitlines()[-1:] or [(r.stderr or "").strip()[:200]]
            ok = r.returncode == 0 and os.path.isfile(tmp) and os.path.getsize(tmp) > 200
        except subprocess.TimeoutExpired:
            ok, msg = False, ["timeout"]
            for pid in _hwp_pids() - before:      # the hidden Hancom we started is stuck (a question box?)
                subprocess.run(["taskkill", "/F", "/PID", str(pid)], capture_output=True, creationflags=0x08000000)
        finally:
            threading.Timer(0.7, stop.set).start()      # Hancom's closing moves the foreground once more
            try:
                os.remove(src)
            except OSError:
                pass
        if not ok:
            try:
                os.remove(tmp)
            except OSError:
                pass
            log.warning("hwp -> pdf failed for %s: %s", name, msg[0] if msg else "")
            raise RuntimeError("HWP를 PDF로 바꾸지 못했어요" + (" (시간 초과)" if msg == ["timeout"] else "") + ". 암호가 걸렸거나 손상된 파일일 수 있어요.")
        os.replace(tmp, out)
        log.info("hwp -> pdf: %s (%s, %.1f s)", name, msg[0] if msg else "", time.time() - t0)
        _trim()
        return out


def convert_file(path, timeout=150):
    with open(path, "rb") as f:
        return convert_bytes(f.read(), os.path.basename(path), timeout)


def _trim(max_mb=60):
    try:
        files = [(e.stat().st_mtime, e.stat().st_size, e.path) for e in os.scandir(CACHE) if e.name.endswith(".pdf")]
    except OSError:
        return
    total = sum(s for _, s, _ in files)
    for _, s, p in sorted(files):
        if total <= max_mb * 1048576:
            break
        try:
            os.remove(p)
            total -= s
        except OSError:
            pass
