"""Small Windows helpers the host still needs (kept from the old inject.py when the remote-desktop
part was removed on 2026-12-09): find / raise the laptop's note window, and the clipboard (text and
pictures) for the laptop PDF app's "copy" actions."""
import ctypes
import ctypes.wintypes as wt

user32 = ctypes.WinDLL("user32", use_last_error=True)
user32.GetWindowTextW.argtypes = [wt.HWND, wt.LPWSTR, ctypes.c_int]

WNDENUMPROC = ctypes.WINFUNCTYPE(wt.BOOL, wt.HWND, wt.LPARAM)
user32.EnumWindows.argtypes = [WNDENUMPROC, wt.LPARAM]
user32.IsWindowVisible.argtypes = [wt.HWND]
user32.ShowWindow.argtypes = [wt.HWND, ctypes.c_int]
user32.SetForegroundWindow.argtypes = [wt.HWND]
user32.GetWindowRect.argtypes = [wt.HWND, ctypes.POINTER(wt.RECT)]
user32.MoveWindow.argtypes = [wt.HWND, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int, wt.BOOL]


def find_windows(prefix):
    found = []

    def cb(hwnd, _):
        if user32.IsWindowVisible(hwnd):
            buf = ctypes.create_unicode_buffer(256)
            user32.GetWindowTextW(hwnd, buf, 256)
            if buf.value.startswith(prefix):
                found.append(hwnd)
        return True
    user32.EnumWindows(WNDENUMPROC(cb), 0)
    return found


def window_rect(hwnd):
    r = wt.RECT()
    user32.GetWindowRect(hwnd, ctypes.byref(r))
    return r.left, r.top, r.right, r.bottom


def show_window(hwnd, maximize=True, rect=None):
    """Bring a window to the front; optionally move it onto a given monitor rect first."""
    if rect:
        user32.ShowWindow(hwnd, 9)  # SW_RESTORE
        x, y, w, h = rect
        user32.MoveWindow(hwnd, x + 40, y + 40, max(400, w - 80), max(300, h - 80), True)
    if maximize:
        user32.ShowWindow(hwnd, 3)  # SW_MAXIMIZE
    else:
        user32.ShowWindow(hwnd, 9)
    # Windows only lets the foreground app hand focus over; a no-op Alt press unlocks it.
    user32.keybd_event(0x12, 0, 0, 0)
    user32.keybd_event(0x12, 0, 2, 0)
    return bool(user32.SetForegroundWindow(hwnd))


# ---- clipboard ---------------------------------------------------------------------------------
def set_clipboard_image(png_bytes):
    """Put a PNG on the Windows clipboard as a bitmap (CF_DIB), so Ctrl+V works in any app."""
    import io
    from PIL import Image
    img = Image.open(io.BytesIO(png_bytes)).convert("RGB")
    out = io.BytesIO()
    img.save(out, "BMP")
    dib = out.getvalue()[14:]  # strip BITMAPFILEHEADER
    k32 = ctypes.WinDLL("kernel32", use_last_error=True)
    k32.GlobalAlloc.restype = ctypes.c_void_p
    k32.GlobalAlloc.argtypes = [wt.UINT, ctypes.c_size_t]
    k32.GlobalLock.restype = ctypes.c_void_p
    k32.GlobalLock.argtypes = [ctypes.c_void_p]
    k32.GlobalUnlock.argtypes = [ctypes.c_void_p]
    k32.GlobalFree.argtypes = [ctypes.c_void_p]
    user32.OpenClipboard.argtypes = [wt.HWND]
    user32.SetClipboardData.restype = ctypes.c_void_p
    user32.SetClipboardData.argtypes = [wt.UINT, ctypes.c_void_p]
    h = k32.GlobalAlloc(0x0002, len(dib))  # GMEM_MOVEABLE
    if not h:
        return False
    ptr = k32.GlobalLock(h)
    ctypes.memmove(ptr, dib, len(dib))
    k32.GlobalUnlock(h)
    for _ in range(10):
        if user32.OpenClipboard(None):
            break
        import time
        time.sleep(0.03)
    else:
        k32.GlobalFree(h)
        return False
    try:
        user32.EmptyClipboard()
        ok = bool(user32.SetClipboardData(8, h))  # CF_DIB; the clipboard owns h now
    finally:
        user32.CloseClipboard()
    if not ok:
        k32.GlobalFree(h)
    return ok



# ---- clipboard text (laptop <-> note app) -----------------------------------------------------------
def _clip_api():
    k32 = ctypes.WinDLL("kernel32", use_last_error=True)
    k32.GlobalAlloc.restype = ctypes.c_void_p
    k32.GlobalAlloc.argtypes = [wt.UINT, ctypes.c_size_t]
    k32.GlobalLock.restype = ctypes.c_void_p
    k32.GlobalLock.argtypes = [ctypes.c_void_p]
    k32.GlobalUnlock.argtypes = [ctypes.c_void_p]
    user32.GetClipboardData.restype = ctypes.c_void_p
    user32.SetClipboardData.argtypes = [wt.UINT, ctypes.c_void_p]
    return k32


def _open_clipboard():
    import time as _t
    for _ in range(10):
        if user32.OpenClipboard(None):
            return True
        _t.sleep(0.03)
    return False


def get_clipboard_text(limit=20000):
    """Text currently on the Windows clipboard ('' if there is none)."""
    k32 = _clip_api()
    if not _open_clipboard():
        return ""
    try:
        h = user32.GetClipboardData(13)          # CF_UNICODETEXT
        if not h:
            return ""
        p = k32.GlobalLock(h)
        if not p:
            return ""
        try:
            return ctypes.wstring_at(p)[:limit]
        finally:
            k32.GlobalUnlock(h)
    finally:
        user32.CloseClipboard()


def set_clipboard_text(text):
    k32 = _clip_api()
    data = (text + "\0").encode("utf-16-le")
    if not _open_clipboard():
        return False
    try:
        user32.EmptyClipboard()
        h = k32.GlobalAlloc(0x0002, len(data))   # GMEM_MOVEABLE
        p = k32.GlobalLock(h)
        ctypes.memmove(p, data, len(data))
        k32.GlobalUnlock(h)
        return bool(user32.SetClipboardData(13, h))
    finally:
        user32.CloseClipboard()
