"""Settings, folders and small Windows helpers shared by the host's modules."""
import ctypes
import ipaddress
import json
import os
import secrets
import socket
import subprocess
from ctypes import wintypes

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
WEB = os.path.join(ROOT, "web")
DATA = os.path.join(ROOT, "data")
NO_WINDOW = 0x08000000
KEEP = ("port", "token", "search_roots", "pdf_folders", "notes_folder", "tailscale")


def known_folder(name):
    import winreg
    key = {"downloads": "{374DE290-123F-4565-9164-39C4925E467B}", "desktop": "Desktop",
           "documents": "Personal", "pictures": "My Pictures"}[name]
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                            r"Software\Microsoft\Windows\CurrentVersion\Explorer\User Shell Folders") as k:
            return os.path.expandvars(winreg.QueryValueEx(k, key)[0])
    except OSError:
        return None


def new_token():
    """The connection key: easy to type on the tablet (no look-alike letters), about 100 bits."""
    abc = "abcdefghjkmnpqrstuvwxyz23456789"
    return "-".join("".join(secrets.choice(abc) for _ in range(4)) for _ in range(5))


def load_config():
    path = os.path.join(ROOT, "config.json")
    cfg = {}
    if os.path.exists(path):
        with open(path, "r", encoding="utf-8") as f:
            cfg = json.load(f)
    new = {k: v for k, v in cfg.items() if k in KEEP}
    new.setdefault("port", 8765)
    new.setdefault("token", new_token())
    new.setdefault("pdf_folders", [p for p in (known_folder("downloads"), known_folder("desktop"), known_folder("documents")) if p])
    if new != cfg:
        with open(path, "w", encoding="utf-8") as f:
            json.dump(new, f, ensure_ascii=False, indent=2)
    return new


def is_proxied(request):
    """The request came over Tailscale, not from this laptop itself."""
    h = request.headers
    return bool(h.get("X-Forwarded-For") or h.get("Tailscale-User-Login") or (request.host or "").lower().endswith(".ts.net"))


def from_here(request):
    """The connection itself comes from this laptop (the window, Tailscale's proxy, the USB cable's adb reverse)."""
    peer = request.remote or ""
    return peer == "::1" or peer.startswith("127.") or peer.startswith("::ffff:127.")


def is_remote(request):
    """Another device: over the Wi-Fi (LAN) or through Tailscale."""
    return not from_here(request) or is_proxied(request)


def lan_addrs():
    """This laptop's IPv4 addresses in the local network (the Wi-Fi or a cable), the likeliest first."""
    def ok(ip):
        try:
            a = ipaddress.IPv4Address(ip)
        except ValueError:
            return False
        return a.is_private and not a.is_loopback and not a.is_link_local and a not in ipaddress.IPv4Network("100.64.0.0/10")
    first = None
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 9))        # (nothing is sent: this only picks the interface of the default route)
            first = s.getsockname()[0]
    except OSError:
        pass
    found = []
    try:
        import psutil
        stats = psutil.net_if_stats()
        skip = ("vethernet", "virtualbox", "vmware", "loopback", "tailscale", "bluetooth", "hyper-v", "wsl", "docker", "zerotier")
        for name, addrs in psutil.net_if_addrs().items():
            if any(w in name.lower() for w in skip) or (name in stats and not stats[name].isup):
                continue
            found += [a.address for a in addrs if a.family == socket.AF_INET and ok(a.address)]
    except Exception:
        try:
            found = [i[4][0] for i in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET)]
        except OSError:
            found = []
    out = [first] if first and ok(first) and (first in found or not found) else []
    for ip in found:
        if ok(ip) and ip not in out:
            out.append(ip)
    return out[:3]


class Job:
    """A Windows job: the programs put into it end when this process ends, however it ends."""

    def __init__(self):
        k = self.k = ctypes.WinDLL("kernel32", use_last_error=True)
        k.CreateJobObjectW.restype = wintypes.HANDLE
        k.CreateJobObjectW.argtypes = (ctypes.c_void_p, wintypes.LPCWSTR)
        k.SetInformationJobObject.argtypes = (wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD)
        k.AssignProcessToJobObject.argtypes = (wintypes.HANDLE, wintypes.HANDLE)
        self.h = k.CreateJobObjectW(None, None)
        info = (ctypes.c_ubyte * 144)()                          # JOBOBJECT_EXTENDED_LIMIT_INFORMATION (x64)
        ctypes.c_uint32.from_buffer(info, 16).value = 0x2000      # KILL_ON_JOB_CLOSE
        k.SetInformationJobObject(self.h, 9, info, 144)

    def add(self, popen):
        self.k.AssignProcessToJobObject(self.h, int(popen._handle))
        return popen


def start_hidden(args, **kw):
    return subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                            creationflags=NO_WINDOW, **kw)
