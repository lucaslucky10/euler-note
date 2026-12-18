"""adb for the 오일러 노트 tablet app, when the tablet is plugged in with a USB cable (USB debugging on):

  * `adb reverse tcp:PORT tcp:PORT`, so the app reaches this laptop at http://127.0.0.1:PORT over the cable
    (its fastest route, and it works without Wi-Fi);
  * "USB로 연결" in the settings: the connection key handed to the app over the cable, so nothing has to be typed;
  * "open this on the tablet" while the app is not connected: wake the tablet and bring the app to the
    front (over the cable, or over a wireless-debugging link that is already there), so it connects.

adb.exe is looked for on the PATH, in the Android SDK and in host/platform-tools. Without it there is simply no
cable route (Wi-Fi and Tailscale still work). This module never changes the tablet's adb mode (no `adb tcpip`,
`adb usb`, `adb connect`/`disconnect`), and starts the adb server only when the user asks for the cable route."""
import asyncio
import glob
import logging
import os
import shutil

log = logging.getLogger("adb")

PACKAGE = "io.github.eulernote"
# Commands with extras (the key, a document to open) go to the app's Shell alias, which only adb may start;
# a plain launch can also go to the activity itself.
SHELL = PACKAGE + "/com.sidetab.notes.Shell"
ACTIVITY = PACKAGE + "/com.sidetab.notes.MainActivity"


def find_adb():
    p = shutil.which("adb")
    if p:
        return p
    pats = [os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"),
            os.path.expandvars(r"%LOCALAPPDATA%\Microsoft\WinGet\Packages\Google.PlatformTools*\platform-tools\adb.exe")]
    for pat in pats:
        hits = glob.glob(pat)
        if hits:
            return hits[0]
    own = os.path.join(os.path.dirname(os.path.abspath(__file__)), "platform-tools", "adb.exe")
    return own if os.path.exists(own) else None


def _q(s):
    """one argument for the tablet's shell"""
    return "'" + str(s).replace("'", "'\\''") + "'"


class AdbLink:
    def __init__(self, port):
        self.adb = find_adb()
        self.port = port
        self.devices = {}     # serial -> state ("device", "unauthorized", ...)
        self.ready = set()    # USB tablets with the reverse port set up
        self.wready = set()   # tablets reachable over an existing wireless-debugging link
        self.wake = asyncio.Event()

    async def run(self, *args, timeout=10):
        if not self.adb:
            return 1, ""
        try:
            p = await asyncio.create_subprocess_exec(self.adb, *args, stdout=asyncio.subprocess.PIPE,
                                                     stderr=asyncio.subprocess.STDOUT,
                                                     creationflags=0x08000000)
            try:
                out, _ = await asyncio.wait_for(p.communicate(), timeout)
            except asyncio.TimeoutError:
                try:
                    p.kill()
                except ProcessLookupError:
                    pass
                return 1, "timeout"
            return p.returncode, out.decode("utf-8", "replace")
        except OSError as e:
            return 1, str(e)

    async def _ensure(self, serial):
        self._ensure_n = getattr(self, "_ensure_n", 0) + 1
        if serial in self.ready and self._ensure_n % 5:
            return True   # already set up: only re-check now and then (each adb call costs a process start)
        rc, out = await self.run("-s", serial, "reverse", "--list")
        if f"tcp:{self.port} tcp:{self.port}" not in out:
            rc, out = await self.run("-s", serial, "reverse", f"tcp:{self.port}", f"tcp:{self.port}")
            if rc != 0:
                log.warning("adb reverse failed on %s: %s", serial, out.strip())
                return False
            log.info("adb reverse tcp:%d ready on %s", self.port, serial)
        return True

    async def _start(self, serial, *extras):
        """am start of the note app with these extras: through the Shell alias, else (an older app) the activity."""
        out = ""
        for comp in (SHELL, ACTIVITY):
            rc, out = await self.run("-s", serial, "shell", "am", "start", "-n", comp, *extras, timeout=8)
            if rc == 0 and "Error" not in out:
                return True, out
        return False, out

    async def launch_notes(self):
        """Wake the tablet and bring the note app to the front, which then connects by itself.
        Over USB if the cable is in, else over a wireless-debugging link. False if neither is up."""
        for s in list(self.ready) + [s for s in self.wready if s not in self.ready]:
            await self.run("-s", s, "shell", "input", "keyevent", "KEYCODE_WAKEUP", timeout=5)
            ok, out = await self._start(s, "--ez", "from_pc", "true")
            if ok:
                log.info("brought the note app to the front on %s", s)
                return True
            log.info("could not open the note app on %s: %s", s, out.strip()[:160])
        return False

    async def send_key(self, token):
        """"USB로 연결": the adb server up, the cable route set, and the key handed to the app on every tablet
        plugged in. -> {"ok", "msg"} for the user."""
        if not self.adb:
            return {"ok": False, "msg": "이 노트북에 adb가 없어요. Android SDK Platform-Tools를 설치하면 USB 케이블로 연결할 수 있어요."}
        if not self.server_up():
            await self.run("start-server", timeout=20)
        rc, out = await self.run("devices")
        seen = {}
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 2 and not self.is_wireless(parts[0]):
                seen[parts[0]] = parts[1]
        if not seen:
            return {"ok": False, "msg": "USB로 연결된 태블릿이 없어요. 태블릿에서 USB 디버깅을 켜고 케이블을 꽂아 주세요."}
        if all(st != "device" for st in seen.values()):
            return {"ok": False, "msg": "태블릿 화면에 뜬 'USB 디버깅 허용' 창에서 허용을 눌러 주세요."}
        done = 0
        for serial, st in seen.items():
            if st != "device" or not await self._ensure(serial):
                continue
            self.ready.add(serial)
            await self.run("-s", serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP", timeout=5)
            ok, out = await self._start(serial, "--es", "st_token", _q(token))
            if ok:
                done += 1
                log.info("connection key sent to %s over USB", serial)
            else:
                log.info("could not hand the key to %s: %s", serial, out.strip()[:160])
        self.wake.set()
        if not done:
            return {"ok": False, "msg": "태블릿에서 오일러 노트를 열지 못했어요. 앱이 설치돼 있는지 확인해 주세요."}
        return {"ok": True, "msg": "태블릿에 연결 키를 보냈어요. 케이블이 꽂혀 있는 동안 USB로 연결돼요."}

    @staticmethod
    def server_up():
        import socket
        try:
            socket.create_connection(("127.0.0.1", 5037), 0.3).close()
            return True
        except OSError:
            return False

    @staticmethod
    def is_wireless(serial):
        return ":" in serial or "_adb-tls-connect" in serial

    async def _sleep(self, s):
        self.wake.clear()
        try:
            await asyncio.wait_for(self.wake.wait(), s)
        except asyncio.TimeoutError:
            pass

    async def loop(self):
        if not self.adb:
            log.info("adb not found: no USB cable route to the tablet")
            return
        while True:
            if not self.server_up():
                await self._sleep(15)       # never starts the adb server just to look (it would stay in memory)
                continue
            rc, out = await self.run("devices")
            seen = {}
            for line in out.splitlines()[1:]:
                parts = line.split()
                if len(parts) >= 2:
                    seen[parts[0]] = parts[1]
            self.wready = {s for s, st in seen.items() if st == "device" and self.is_wireless(s)}
            for serial, state in seen.items():
                if self.is_wireless(serial):
                    continue          # wireless debugging: only used to open the app
                if state == "device":
                    if await self._ensure(serial) and serial not in self.ready:
                        self.ready.add(serial)
                elif self.devices.get(serial) != state:
                    log.info("tablet %s is %s (approve USB debugging on the tablet)", serial, state)
            for serial in list(self.ready):
                if seen.get(serial) != "device":
                    self.ready.discard(serial)
            self.devices = seen
            # every look starts a process: often only while the cable is in and not yet set up
            await self._sleep(12 if self.ready or not seen else 5)
