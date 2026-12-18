"""오일러 노트 host: what runs behind the desktop app (app/EulerNote.exe).

It serves the window (web/app), keeps this laptop and the tablet in step (desk.py: /ws/app, /ws/tab,
/api/d/*, /api/sync/*) and does what the notes ask of a computer (tools_api.py: HWP -> PDF, pictures,
search; mock.py: 모의고사).

The tablet comes in over the USB cable (adbctl.py), over the same Wi-Fi (setting "같은 Wi-Fi로 태블릿 연결",
off by default: then the host listens on the local network too) or over Tailscale if that is installed.
Everything that does not come from this laptop itself needs the connection key (config.json "token").

It only runs while it is needed: the desktop app starts it, and it ends by itself when the window is closed
(unless "닫아도 계속 동기화" is on) and nothing has used it for a while. Heavy parts (search index, open PDFs)
are loaded when first needed and let go again.

By hand, for debugging:  python host/main.py --stay
"""
import asyncio
import json
import logging
import os
import secrets
import shutil
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor

from aiohttp import web

os.environ.setdefault("OPENBLAS_NUM_THREADS", "1")      # (numpy would keep ~200 MB aside for threads that nothing here needs)
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import adbctl  # noqa: E402
import common  # noqa: E402
import desk as deskmod  # noqa: E402
import mock  # noqa: E402
import pages  # noqa: E402
import pdfstore  # noqa: E402
import sync as syncmod  # noqa: E402
import tools_api  # noqa: E402
from common import DATA, ROOT, WEB, from_here, is_remote, known_folder  # noqa: E402

log = logging.getLogger("host")
TAB_INBOX_S = 15 * 60       # how long "open this on the tablet" waits for the tablet app to connect


class Host:
    def __init__(self, cfg):
        self.cfg = cfg
        self.root = ROOT
        self.tabs = {}              # ws -> {subs, skew, cid, v, usb}: the tablet app
        self.tab_inbox = []         # [(when, msg)]: requests for the tablet app while it is not connected
        self.tab_view = None        # {"rel", "page"}: what the tablet shows now
        self.lib = pdfstore.PdfLibrary(cfg["pdf_folders"], os.path.join(ROOT, "recent.json"))
        self.pool = ThreadPoolExecutor(1, thread_name_prefix="notes")      # handwriting files: in order, quick
        self.draw = ThreadPoolExecutor(1, thread_name_prefix="draw")       # everything that uses MuPDF
        roots = cfg.get("search_roots")
        if not roots:
            try:
                common_dir = os.path.commonpath(self.lib.folders) if self.lib.folders else ""
            except ValueError:
                common_dir = ""
            # a real folder (not a bare drive): search all of it; otherwise just the PDF folders
            roots = [common_dir] if common_dir and len(common_dir.rstrip("\\/")) > 3 else list(self.lib.folders)
        self.lib.set_roots(roots)
        nd = cfg.get("notes_folder")
        if not nd:
            nd = os.path.join(known_folder("documents") or os.path.join(os.path.expanduser("~"), "Documents"), "오일러 노트")
        self.lib.set_notes_dir(nd)
        self.lib.img_cache = os.path.join(ROOT, "imgcache")
        self.synclib = syncmod.Library(self.lib)
        self.desk = deskmod.Desk(self)
        self.adb = adbctl.AdbLink(cfg["port"])
        self.runner = None          # the web server (main)
        self.lan_site = None        # listening on the local network too ("같은 Wi-Fi로 태블릿 연결")
        self.lan_err = None
        self._ts = None
        self.stop_event = asyncio.Event()
        self.hold_until = time.time() + 90      # time for the window to open
        self.index_lock = asyncio.Lock()
        self.job = common.Job()

    @staticmethod
    async def _send_quiet(ws, msg):
        try:
            await ws.send_str(msg)
        except (ConnectionError, RuntimeError):
            pass

    def downloads(self):
        return known_folder("downloads") or os.path.join(os.path.expanduser("~"), "Downloads")

    # ---- documents by name --------------------------------------------------------------------------
    def _tab_rel(self, doc_id):
        try:
            return self.synclib.rel_of(self.lib.path_of(doc_id))
        except (FileNotFoundError, ValueError):
            return None

    def _tab_doc(self, rel):
        path = self.synclib.path_of(syncmod.safe_rel(rel))
        if not os.path.isfile(path):
            raise FileNotFoundError(path)
        return pdfstore.make_id(path)

    async def notes_replaced(self, doc_id):
        rel = self._tab_rel(doc_id)
        if rel:
            await self.desk.notes_to_apps(rel)

    async def _hand_inbox(self, ws):
        now = time.time()
        items = [m for t, m in self.tab_inbox if now - t < TAB_INBOX_S]
        self.tab_inbox = []
        for m in items:
            await ws.send_str(json.dumps(m, ensure_ascii=False))

    async def current_for_home(self, hwp=False):
        """The tablet app's "노트북에 열린 문서": which PDF / HWP is open in the viewer or Hancom here."""
        import viewers
        try:
            paths = await asyncio.get_running_loop().run_in_executor(None, viewers.open_docs if hwp else viewers.open_pdfs)
        except Exception:
            log.exception("viewer lookup")
            paths = []
        for path in paths:
            try:
                is_hwp = path.lower().endswith((".hwp", ".hwpx"))
                doc_id = self.lib.add_hwp(path) if is_hwp else self.lib.add_external(path)
            except FileNotFoundError:
                continue
            rel = self.synclib.rel_of(path)
            self.desk.register(rel)
            return {"ok": True, "hwp": is_hwp, "id": doc_id, "rel": rel, "name": os.path.basename(path)}
        return {"ok": False, "msg": "노트북의 한글이나 PDF 뷰어에 열린 문서가 없어요." if hwp
                else "노트북의 PDF 뷰어(PDF-XChange 등)에 열린 PDF가 없어요."}

    async def need_index(self):
        """The list of all PDF / HWP files under the search folders: made when first searched."""
        async with self.index_lock:
            if not self.lib._index_t or time.time() - self.lib._index_t > 900:
                t0 = time.time()
                n = await asyncio.get_running_loop().run_in_executor(None, self.lib.build_index)
                log.info("search index: %d files (%.1f s)", n, time.time() - t0)

    # ---- background ---------------------------------------------------------------------------------
    def hold(self, seconds):
        self.hold_until = max(self.hold_until, time.time() + seconds)

    async def housekeeping(self):
        loop = asyncio.get_running_loop()
        seen, n, folder_t = None, 0, 0
        while True:
            await asyncio.sleep(1.5)
            n += 1
            try:
                await loop.run_in_executor(self.pool, self.lib.flush)
                if n % 3 == 0:                  # a file put into the notes folder by hand, or taken away
                    t = os.stat(self.lib.notes_dir).st_mtime
                    if folder_t and t != folder_t and t != self.desk.own_dir_t.get(os.path.normcase(self.lib.notes_dir)):
                        self.desk.lib_changed()
                        if self.tabs:
                            await self.desk.send_tabs({"t": "changed"})
                    folder_t = t
                if n % 4 == 0 and self.desk.settings["push_downloads"]:
                    seen = await self._new_downloads(seen)
                if n % 40 == 0:
                    keep = set()
                    for st in self.desk.apps.values():
                        for rel in st["docs"]:
                            try:
                                keep.add(self._tab_doc(rel))
                            except (FileNotFoundError, ValueError):
                                pass
                    await loop.run_in_executor(self.pool, self.lib.trim, keep)
                if self.desk.apps:
                    self.hold(6)
                if time.time() > self.hold_until and "--stay" not in sys.argv:
                    log.info("nothing needs the host any more")
                    self.stop_event.set()
            except Exception:
                log.exception("housekeeping")

    async def _new_downloads(self, seen):
        """With "새 다운로드를 태블릿으로" on: a PDF or HWP that just arrived joins the library."""
        now = {}
        for e in os.scandir(self.downloads()):
            if e.is_file() and e.name.lower().endswith((".pdf", ".hwp", ".hwpx")):
                st = e.stat()
                now[e.path] = (st.st_mtime, st.st_size)
        if seen is not None:
            for p in now:
                if p not in seen and time.time() - now[p][0] < 600:
                    self.desk.register(self.synclib.rel_of(p))
                    log.info("new download: %s", os.path.basename(p))
                    await self.desk.send_tabs({"t": "changed"})
                    self.desk.lib_changed()
        return now

    async def tailscale(self):
        """The tablet's wireless way in (https://<laptop>.<tailnet>.ts.net), open only while we run."""
        exe = shutil.which("tailscale") or r"C:\Program Files\Tailscale\tailscale.exe"
        if "--no-tailscale" in sys.argv or os.environ.get("EULER_NO_TS") or self.cfg.get("tailscale") is False or not os.path.isfile(exe):
            return
        while True:
            p = self.job.add(common.start_hidden([exe, "serve", "--https=443", f"http://127.0.0.1:{self.cfg['port']}"]))
            self._ts = p
            t0 = time.time()
            try:
                while p.poll() is None:
                    await asyncio.sleep(2)
            finally:
                if p.poll() is None:
                    p.kill()
            log.info("tailscale serve ended (%s) after %d s", p.returncode, time.time() - t0)
            await asyncio.sleep(30)

    def tailscale_name(self):
        """https://<this laptop>.<tailnet>.ts.net while `tailscale serve` runs, else None."""
        if self._ts is None or self._ts.poll() is not None:
            return None
        exe = shutil.which("tailscale") or r"C:\Program Files\Tailscale\tailscale.exe"
        try:
            out = subprocess.run([exe, "status", "--json"], capture_output=True, timeout=5, creationflags=common.NO_WINDOW).stdout
            name = (json.loads(out.decode("utf-8", "replace")).get("Self") or {}).get("DNSName", "").rstrip(".")
        except (OSError, ValueError, subprocess.TimeoutExpired):
            return None
        return "https://" + name if name.endswith(".ts.net") else None

    # ---- the same Wi-Fi -----------------------------------------------------------------------------
    async def set_lan(self, on):
        """Listen on the local network too (0.0.0.0, the same port), or stop. What comes in that way always
        needs the key (make_app: auth)."""
        if on and self.lan_site is None and self.runner is not None:
            site = web.TCPSite(self.runner, "0.0.0.0", self.cfg["port"])
            try:
                await site.start()
            except OSError as e:
                self.lan_err = str(e)[:160]
                log.warning("could not listen on the local network: %s", e)
                return False
            self.lan_site, self.lan_err = site, None
            log.info("listening on the local network too (port %d): %s", self.cfg["port"], ", ".join(common.lan_addrs()) or "no address yet")
        elif not on and self.lan_site is not None:
            site, self.lan_site = self.lan_site, None
            await site.stop()
            for ws, st in list(self.tabs.items()) + list(self.desk.apps.items()):
                if st.get("lan"):
                    await ws.close()
            log.info("no longer listening on the local network")
        return True

    async def connect_info(self):
        loop = asyncio.get_running_loop()
        port, lan = self.cfg["port"], self.lan_site is not None
        addrs = await loop.run_in_executor(None, common.lan_addrs)
        return {"ok": True, "token": self.cfg["token"], "port": port, "lan": lan, "lan_error": self.lan_err,
                "addrs": [f"http://{a}:{port}" for a in addrs] if lan else [],
                "tailscale": await loop.run_in_executor(None, self.tailscale_name),
                "adb": bool(self.adb.adb), "usb": len(self.adb.ready), "tablets": len(self.tabs)}


# ---- HTTP ----------------------------------------------------------------------------------------
def make_app(host):
    token = host.cfg["token"]

    def keyed(request):
        k = request.query.get("k") or request.cookies.get("sidetab_k") or request.headers.get("X-Key") or ""
        return secrets.compare_digest(k.encode("utf-8", "replace"), token.encode("utf-8"))

    @web.middleware
    async def auth(request, handler):
        p = request.path
        if not from_here(request) and host.lan_site is None:
            raise web.HTTPForbidden(text="오일러 노트: 같은 Wi-Fi 연결이 꺼져 있어요")
        # Another device (the Wi-Fi, Tailscale) needs the key for everything, the page and its files too;
        # this laptop's own window needs it for the API.
        if (is_remote(request) or p.startswith("/api/") or p.startswith("/ws/")) and not keyed(request):
            raise web.HTTPForbidden(text="오일러 노트: 접근 키가 필요해요")
        if p == "/" and request.query.get("k") == token:          # the key goes into the cookie, not into the address
            resp = web.HTTPFound(str(request.rel_url.without_query_params("k")))
        else:
            resp = await handler(request)
        if not resp.prepared:
            if request.query.get("k") == token:
                resp.set_cookie("sidetab_k", token, max_age=10 * 365 * 86400, httponly=True, samesite="Strict")
            resp.headers.setdefault("Cache-Control", "no-cache")
        return resp

    app = web.Application(middlewares=[auth], client_max_size=400 * 1024 * 1024)

    async def ping(request):
        return web.json_response({"ok": True, "app": "오일러 노트 host", "v": 2, "notes_only": False},
                                 headers={"Access-Control-Allow-Origin": "*"})

    async def index(request):
        return web.FileResponse(os.path.join(WEB, "app", "index.html"))

    def local(request):
        if is_remote(request):
            raise web.HTTPForbidden()

    async def quit_(request):
        """The window was closed."""
        local(request)
        if request.query.get("soft") == "1":
            host.hold_until = min(host.hold_until, time.time() + 4)
        else:
            host.stop_event.set()
        return web.json_response({"ok": True})

    async def hold(request):
        local(request)
        host.hold(90)
        return web.json_response({"ok": True, "tablet": bool(host.tabs), "keep": host.desk.settings["keep"]})

    async def state(request):
        return web.json_response({"tablets": len(host.tabs), "windows": len(host.desk.apps), "adb": host.adb.devices,
                                  "lan": host.lan_site is not None, "ann": len(host.lib.ann_cache), "docs": len(host.lib._docs)})

    app.router.add_get("/", index)
    app.router.add_get("/ping", ping)
    app.router.add_post("/api/quit", quit_)
    app.router.add_post("/api/hold", hold)
    app.router.add_get("/api/state", state)
    app.router.add_static("/s/", WEB, follow_symlinks=False)
    deskmod.attach(app, host)
    tools_api.attach(app, host)
    mock.attach(app, host, pages.Pages(host))
    return app


async def main():
    cfg = common.load_config()
    os.makedirs(os.path.join(ROOT, "logs"), exist_ok=True)
    os.makedirs(DATA, exist_ok=True)
    from logging.handlers import RotatingFileHandler
    handlers = [RotatingFileHandler(os.path.join(ROOT, "logs", "host.log"), maxBytes=1_000_000, backupCount=1, encoding="utf-8")]
    if sys.stdout is not None:
        handlers.append(logging.StreamHandler(sys.stdout))
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(levelname)s %(message)s", handlers=handlers)
    logging.getLogger("aiohttp.access").setLevel(logging.WARNING)
    host = Host(cfg)
    runner = host.runner = web.AppRunner(make_app(host), access_log=None)
    await runner.setup()
    try:
        await web.TCPSite(runner, "127.0.0.1", cfg["port"]).start()
    except OSError:
        log.info("the host is already running")
        await runner.cleanup()
        return
    log.info("ready on 127.0.0.1:%d (pid %d)", cfg["port"], os.getpid())
    if host.desk.settings.get("lan"):
        await host.set_lan(True)
    tasks = [asyncio.create_task(host.housekeeping()), asyncio.create_task(host.tailscale()), asyncio.create_task(host.adb.loop())]
    try:
        await host.stop_event.wait()
    finally:
        log.info("shutting down")
        for t in (tasks[0], tasks[2]):
            t.cancel()
        host.lib.flush(force=True)
        await asyncio.get_running_loop().run_in_executor(None, host.desk.baker.flush, 15)       # (the ink into the files, before we go)
        for ws in list(host.tabs) + list(host.desk.apps):
            try:
                await asyncio.wait_for(ws.close(), 1)
            except (asyncio.TimeoutError, ConnectionError, RuntimeError):
                pass
        # the wireless way in is shut only after the goodbye went through it: else the tablet thinks it is
        # still connected (for up to 40 s) and does not look for us when we are opened again
        await asyncio.sleep(0.2)
        tasks[1].cancel()
        try:
            await asyncio.wait_for(runner.cleanup(), 3)
        except asyncio.TimeoutError:
            pass
        host.lib.flush(force=True)
        host.desk.baker.flush(10)


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
    os._exit(0)                 # (worker threads of a half-done job must not keep the process alive)
