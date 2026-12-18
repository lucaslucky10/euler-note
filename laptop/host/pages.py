"""A document's pages as they look: the strokes on a page, and a page (or a part of it) with its handwriting
drawn in, as a JPEG. Used by the mock exam (mock.py) for the problem and solution pictures.
Pages are counted from 0.
"""
import io

import pymupdf
from PIL import Image


class Pages:
    def __init__(self, host):
        self.host, self.desk, self.lib = host, host.desk, host.lib

    def strokes(self, rel, n=None):
        """The strokes of a document (of page n only, if given), as copies."""
        with self.lib.lock:
            ann = self.lib.get_ann(self.desk.doc_id(rel))
            return [dict(s) for s in ann["strokes"].values() if n is None or s.get("pg", 0) == n]

    def picture(self, rel, n, width=1100, clip=None, ink=True):
        """Page n with its handwriting as a JPEG; clip: [x0, y0, x1, y1] in points."""
        v = self.desk.view_pdf(rel)
        st = self.strokes(rel, n) if ink else []
        with self.lib.draw:
            with open(v, "rb") as f:
                src = pymupdf.open(stream=f.read(), filetype="pdf")
            if not 0 <= n < len(src):
                src.close()
                raise IndexError(f"{n + 1}쪽이 없어요. 전체 {len(src)}쪽이에요.")
            one = pymupdf.open()
            one.insert_pdf(src, from_page=n, to_page=n)
            src.close()
            page = one[0]
            self.lib.burn(page, st, self.desk.doc_id(rel))
            r = pymupdf.Rect(*clip) & page.rect if clip else page.rect
            z = min(width / r.width, 1560 / r.height)
            pix = page.get_pixmap(matrix=pymupdf.Matrix(z, z), clip=r, alpha=False)
            im = Image.frombytes("RGB", (pix.width, pix.height), pix.samples)
            one.close()
        b = io.BytesIO()
        im.save(b, "JPEG", quality=84)
        return b.getvalue()
