"""What the notes ask this laptop to do: workbook problems, HWP -> PDF, pictures, files found by the search,
a document sent from the tablet. Used by the desktop window (web/app) and the tablet app alike.
Documents are named by "rel" (see sync.py).
"""
import asyncio
import json
import logging
import os
import subprocess

from aiohttp import web

import inkfile
import pdfstore
from common import ROOT
import sync as syncmod
import winutil

log = logging.getLogger("host")


def attach(app, host):
    async def api_img_cutout(request):
        # a pasted picture without its background (asked for by the tablet)
        import matte
        try:
            if request.query.get("rel"):
                path = host.synclib.img_path(syncmod.safe_rel(request.query["rel"]), request.query["src"])
            else:
                path = host.lib.image_path(request.query["id"], request.query["src"])
        except (FileNotFoundError, KeyError, ValueError):
            raise web.HTTPNotFound()

        def work():
            with open(path, "rb") as f:
                return host.lib.save_image(matte.cut(f.read(), request.query.get("kind", "auto"))[0])
        try:
            src = await asyncio.get_running_loop().run_in_executor(None, work)
        except Exception as e:
            log.exception("cutout")
            return web.json_response({"ok": False, "msg": "배경을 지우지 못했어요: " + str(e)[:100]})
        return web.json_response({"ok": True, "src": src})

    async def api_img_matte(request):
        # the same for the picture window of the laptop app: a PNG in, a PNG out (x-kind: how it was done)
        import matte
        data = await request.read()
        if data[:4] != b"\x89PNG" or len(data) > 60_000_000:
            raise web.HTTPBadRequest()
        try:
            out, kind = await asyncio.get_running_loop().run_in_executor(None, matte.cut, data, request.query.get("kind", "auto"))
        except Exception as e:
            log.exception("matte")
            return web.json_response({"ok": False, "msg": "배경을 지우지 못했어요: " + str(e)[:100]})
        return web.Response(body=out, content_type="image/png", headers={"X-Kind": kind, "Cache-Control": "no-store"})

    async def api_tab_send(request):
        """The tablet app's "컴퓨터로 보내기": this document with its handwriting drawn in, saved on this
        computer -- beside the file it came from if that is here (a HWP opened from this laptop, a PDF in
        the user's folders), else in Downloads -- and shown (opened, or its folder) if asked.
        Query: rel, size (of the tablet's PDF), origin (id of the file it came from), open = file|folder.
        Body: {"notes": the tablet's notes}. Answers need=pdf / need=imgs when something must be sent first."""
        loop = asyncio.get_running_loop()
        q = request.query
        try:
            rel = syncmod.safe_rel(q["rel"])
            body = await request.json()
        except (KeyError, ValueError):
            raise web.HTTPBadRequest()
        try:
            path = host.synclib.path_of(rel)
        except FileNotFoundError:
            path = None
        if not path or not os.path.isfile(path) or (q.get("size") and str(inkfile.pristine_stat(path)[0]) != q["size"]):
            return web.json_response({"ok": False, "need": "pdf"})
        doc_id = await loop.run_in_executor(host.pool, host._tab_doc, rel)
        if isinstance(body.get("notes"), dict):
            changed = await loop.run_in_executor(host.pool, host.lib.merge_ann, doc_id, body["notes"])
            if changed:
                await host.notes_replaced(doc_id)
        data = await loop.run_in_executor(host.pool, host.synclib.read_notes, rel)
        missing = set()
        for s in data.get("strokes", {}).values():
            if s.get("tool") == "img" and s.get("src"):
                try:
                    host.synclib.img_path(rel, s["src"])
                except FileNotFoundError:
                    missing.add(s["src"])
        if missing and q.get("skip_imgs") != "1":       # (skip_imgs: the tablet has none of them either)
            return web.json_response({"ok": False, "need": "imgs", "imgs": sorted(missing)})
        try:
            dest = await loop.run_in_executor(host.draw, place_sent, rel, path, q.get("origin", ""))
        except Exception as e:
            log.exception("send from the tablet")
            return web.json_response({"ok": False, "msg": "PDF를 만들지 못했어요: " + str(e)[:120]})
        log.info("the tablet sent %s -> %s", rel, dest)
        how = q.get("open", "")
        try:
            if how == "file":
                os.startfile(dest)
            elif how == "folder":
                subprocess.Popen(["explorer", "/select,", dest])
        except OSError as e:
            log.info("could not show %s (%s)", dest, e)
        await host.desk.to_apps({"t": "toast", "msg": "태블릿에서 보낸 파일을 저장했어요: " + os.path.basename(dest), "path": dest})
        return web.json_response({"ok": True, "path": dest, "name": os.path.basename(dest),
                                  "pc": "laptop"})

    def place_sent(rel, path, origin):
        """Where a PDF sent from the tablet is put (see api_tab_send)."""
        title = os.path.splitext(os.path.basename(path))[0]
        where = None
        if origin:
            try:
                op = pdfstore._decode_id(origin)
                if os.path.isfile(op) and (host.lib._allowed(op) or os.path.normcase(op) in getattr(host.lib, "_hwp_extra", ())):
                    where, title = os.path.dirname(op), os.path.splitext(os.path.basename(op))[0]
            except Exception:
                where = None
        if where is None and not rel.startswith(syncmod.NOTES + "/"):
            where = os.path.dirname(path)
        where = where or host.downloads()
        # A file of that name that an earlier send made (and nobody changed since) is replaced by the new
        # version; any other file of that name is the user's own and is never overwritten.
        made = sent_record()
        old = os.path.join(where, title + pdfstore.EXPORT_SUFFIX + ".pdf")
        key = os.path.normcase(os.path.abspath(old))
        mine = os.path.exists(old) and made.get(key) == int(os.path.getmtime(old))
        dest = host.desk.export(rel, where, title + pdfstore.EXPORT_SUFFIX, over=mine)
        made[os.path.normcase(os.path.abspath(dest))] = int(os.path.getmtime(dest))
        sent_record(made)
        return dest

    def sent_record(new=None):
        """Files that "컴퓨터로 보내기" wrote here: {normcase path: mtime then}. Only those are replaced."""
        f = os.path.join(ROOT, "data", "sent.json")
        if new is not None:
            new = dict(list({k: v for k, v in new.items() if os.path.exists(k)}.items())[-500:])
            with open(f + ".tmp", "w", encoding="utf-8") as fh:
                json.dump(new, fh, ensure_ascii=False)
            os.replace(f + ".tmp", f)
            return new
        try:
            with open(f, "r", encoding="utf-8") as fh:
                return json.load(fh)
        except (OSError, ValueError):
            return {}

    async def api_sync_img(request):
        try:
            rel, src = syncmod.safe_rel(request.query["rel"]), request.query["src"]
            if request.method == "PUT":
                data = await request.read()
                dst = host.synclib.img_path(rel, src, must_exist=False)
                os.makedirs(os.path.dirname(dst), exist_ok=True)
                tmp = dst + ".tmp"
                with open(tmp, "wb") as f:
                    f.write(data)
                os.replace(tmp, dst)                       # (whole or not at all)
                await host.desk.to_apps({"t": "pic", "rel": rel, "src": src})
                return web.json_response({"ok": True})
            return web.FileResponse(host.synclib.img_path(rel, src))
        except (KeyError, ValueError, FileNotFoundError):
            raise web.HTTPNotFound()

    async def api_rules(request):
        # the ruled lines of a page (a SideTab notebook, or lines found in the PDF itself)
        try:
            doc_id = request.query.get("id") or await asyncio.get_running_loop().run_in_executor(host.pool, host._tab_doc, request.query["rel"])
            r = await asyncio.get_running_loop().run_in_executor(
                host.draw, host.lib.rules, doc_id, int(request.query.get("n", 0)))
        except (KeyError, ValueError, FileNotFoundError):
            raise web.HTTPNotFound()
        return web.json_response(r or {})

    async def api_lift(request):
        q = request.query
        try:
            clip = tuple(float(v) for v in q["c"].split(","))[:4]
            src, png = await asyncio.get_running_loop().run_in_executor(
                host.draw, lambda: host.lib.lift(host._tab_doc(q["rel"]), int(q["n"]), clip))
        except (FileNotFoundError, IndexError, KeyError, ValueError):
            raise web.HTTPBadRequest()
        copied = False
        if q.get("clip") == "1":
            copied = await asyncio.get_running_loop().run_in_executor(None, winutil.set_clipboard_image, png)
        return web.json_response({"ok": True, "src": src, "copied": bool(copied)})

    async def api_img_post(request):
        data = await request.read()
        if data[:4] != bytes([0x89, 0x50, 0x4E, 0x47]) or len(data) > 40_000_000:
            raise web.HTTPBadRequest()
        src = await asyncio.get_running_loop().run_in_executor(None, host.lib.save_image, data)
        return web.json_response({"ok": True, "src": src})

    async def api_want(request):
        # the tablet app wants a PDF it found with the laptop's search: make it one of the shared ones
        loop = asyncio.get_running_loop()
        try:
            path = host.lib.path_of(request.query["id"])
        except (KeyError, FileNotFoundError):
            return web.json_response({"ok": False})
        try:
            rel = host.synclib.rel_of(path)
            if rel.startswith("기타/"):
                await loop.run_in_executor(host.pool, host.lib.add_external, path)
        except Exception:
            return web.json_response({"ok": False})
        host.desk.register(rel)
        return web.json_response({"ok": True, "rel": rel, "name": os.path.basename(path)})

    async def api_current_for_home(request):
        return web.json_response(await host.current_for_home(hwp=request.query.get("hwp") == "1"))

    async def api_exam(request):
        # 모의고사 모드 (the tablet app): the problems of a workbook PDF, their answers and where the
        # solutions are (exam.py). The PDF comes along in the body when this computer has no copy.
        import exam as exammod
        import tempfile
        loop = asyncio.get_running_loop()
        q = request.query
        data = await request.read()
        path, tmp = None, None
        try:
            p = host.synclib.path_of(syncmod.safe_rel(q.get("rel", "")))
            if os.path.isfile(p) and (not q.get("size") or str(inkfile.pristine_stat(p)[0]) == q.get("size")):
                path = await loop.run_in_executor(None, inkfile.pristine, p)
        except Exception:
            path = None
        if path is None and data[:5] == b"%PDF-":
            fd, tmp = tempfile.mkstemp(suffix=".pdf")
            with os.fdopen(fd, "wb") as f:
                f.write(data)
            path = tmp
        if path is None:
            return web.json_response({"ok": False, "need": True})
        try:
            res = await loop.run_in_executor(host.draw, exammod.build, path)
        except Exception as e:
            log.info("exam: %s could not be read (%s)", q.get("rel"), str(e)[:120])
            res = {"ok": False, "msg": "이 PDF를 읽지 못했어요."}
        finally:
            if tmp:
                try:
                    os.remove(tmp)
                except OSError:
                    pass
        if res.get("ok"):
            log.info("exam: %s -> %d problems", q.get("rel"), len(res["problems"]))
        return web.json_response(res)

    async def api_hwp_convert(request):
        # the tablet app sends a HWP / HWPX file and gets it back as a PDF (made by Hancom on this computer)
        import hwpconv
        data = await request.read()
        name = request.query.get("name", "문서.hwp")
        try:
            pdf = await asyncio.get_running_loop().run_in_executor(None, hwpconv.convert_bytes, data, name)
        except RuntimeError as e:
            return web.json_response({"ok": False, "msg": str(e), "hancom": hwpconv.available()}, status=422)
        except Exception as e:
            log.exception("hwp convert")
            return web.json_response({"ok": False, "msg": "HWP를 바꾸지 못했어요: " + str(e)[:100]}, status=422)
        return web.FileResponse(pdf, headers={"Content-Type": "application/pdf"})

    async def api_hwp_file(request):
        # a HWP the tablet found with this computer's search: the file itself
        try:
            return web.FileResponse(host.lib.hwp_path_of(request.query["id"]))
        except (KeyError, FileNotFoundError):
            raise web.HTTPNotFound()

    async def api_search(request):
        q = request.query.get("q", "")
        hwp = request.query.get("hwp") == "1"
        await host.need_index()
        items = await asyncio.get_running_loop().run_in_executor(None, lambda: host.lib.search(q, hwp=hwp))
        return web.json_response({"items": items, "indexed": len(host.lib._index)})

    async def api_clipboard(request):
        text = await asyncio.get_running_loop().run_in_executor(None, winutil.get_clipboard_text)
        return web.json_response({"ok": True, "text": text})

    g, p = app.router.add_get, app.router.add_post
    app.router.add_route("*", "/api/sync/img", api_sync_img)
    g("/api/current-for-home", api_current_for_home)
    g("/api/want", api_want)
    p("/api/hwp/convert", api_hwp_convert)
    g("/api/hwp/file", api_hwp_file)
    p("/api/exam", api_exam)
    g("/api/rules", api_rules)
    p("/api/img/cutout", api_img_cutout)
    p("/api/img/matte", api_img_matte)
    p("/api/img", api_img_post)
    p("/api/lift", api_lift)
    p("/api/tab/send", api_tab_send)
    g("/api/search", api_search)
    g("/api/clipboard", api_clipboard)
