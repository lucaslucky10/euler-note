"""A picture without its background.

cut(png, kind) -> (png, kind used)
  paper  what is written or drawn on paper, a board, a plain backdrop: cutout()
  photo  a thing or a person in front of anything: OpenCV's GrabCut (without OpenCV, as paper)
  auto   whichever of the two fits the picture
"""
import io

import numpy as np
from PIL import Image


def looks_paper(im):
    """Mostly one even, light (or board-dark) ground with thin things on it?"""
    k = 420 / max(im.size)
    s = im.convert("RGB").resize((max(8, int(im.width * k)), max(8, int(im.height * k))), Image.BILINEAR)
    a = np.asarray(s).astype(np.float32)
    h, w = a.shape[:2]
    # the ground: the median of every ninth of the picture (light may fall off to one side)
    flat = 0
    tone = []
    for y in range(3):
        for x in range(3):
            t = a[y * h // 3:(y + 1) * h // 3, x * w // 3:(x + 1) * w // 3].reshape(-1, 3)
            m = np.median(t, axis=0)
            tone.append(m)
            flat += float((np.abs(t - m).max(axis=1) < 22).mean())
    flat /= 9
    tone = np.array(tone)
    grey = float(np.median(tone.max(axis=1) - tone.min(axis=1)))
    spread = float(np.abs(tone - np.median(tone, axis=0)).max())
    return flat > 0.72 and grey < 46 and spread < 70


def have_cv2():
    try:
        import importlib.util
        return importlib.util.find_spec("cv2") is not None
    except (ImportError, ValueError):
        return False


def cut(png, kind="auto"):
    if kind not in ("paper", "photo"):
        kind = "paper" if looks_paper(Image.open(io.BytesIO(png))) else "photo"
    if kind == "photo" and have_cv2():
        return photo(png), kind
    return cutout(png), "paper"


# ---- picture background -------------------------------------------------------------------------
def _box(z, r):
    """the mean of the (2r + 1)-square around each place (edges repeated)"""
    for ax in (0, 1):
        c = np.cumsum(np.pad(z.astype(np.float64), [(r + 1, r) if i == ax else (0, 0) for i in (0, 1)], mode="edge"), axis=ax)
        n = z.shape[ax]
        z = (np.take(c, range(2 * r + 1, 2 * r + 1 + n), axis=ax) - np.take(c, range(n), axis=ax)) / (2 * r + 1)
    return z.astype(np.float32)


def _ground(im, w, h):
    """(the empty paper under everything at w x h, how much it is grained). Light that falls off is followed by a
    smooth surface laid through the tones most tiles have; near the paper that can be seen, by that paper itself.
    What is drawn on it, also large filled areas, does not count."""
    k = min(1.0, 480 / max(im.size))
    sw, sh = max(12, int(im.width * k)), max(12, int(im.height * k))
    s = np.asarray(im.resize((sw, sh), Image.BOX)).astype(np.float32)
    n = 14
    ys, xs = np.linspace(0, sh, n + 1).astype(int), np.linspace(0, sw, n + 1).astype(int)
    edge = np.concatenate([s[0], s[-1], s[:, 0], s[:, -1]])
    light = float(np.median(edge.mean(axis=1))) > 110
    P, T = [], []
    for a in range(n):
        for b in range(n):
            t = s[ys[a]:max(ys[a] + 1, ys[a + 1]), xs[b]:max(xs[b] + 1, xs[b + 1])].reshape(-1, 3)
            l = t.sum(axis=1)
            t = t[l >= np.median(l)] if light else t[l <= np.median(l)]         # (the half without the ink)
            P.append(((b + .5) / n, (a + .5) / n))
            T.append(np.median(t, axis=0))
    P, T = np.array(P), np.array(T)
    f = lambda x, y: np.stack([np.ones_like(x), x, y, x * x, x * y, y * y], axis=-1)
    A = f(P[:, 0], P[:, 1])
    ref = np.median(edge, axis=0)
    e = np.sqrt(((T - ref) ** 2).sum(axis=1))
    wt = 1 / (1 + (e / 40) ** 4)
    for _ in range(12):
        c = np.linalg.lstsq(A * wt[:, None], T * wt[:, None], rcond=None)[0]
        e = np.sqrt(((T - A @ c) ** 2).sum(axis=1))
        q = max(6.0, 2.5 * float(np.median(e)))
        wt = np.where(e < q * 2, (1 - np.clip(e / (q * 2), 0, 1) ** 2) ** 2, 0) + 1e-4
    gx, gy = np.meshgrid((np.arange(sw) + .5) / sw, (np.arange(sh) + .5) / sh)
    base = (f(gx, gy) @ c).astype(np.float32)
    off = np.sqrt(((s - base) ** 2).sum(axis=2))
    m = (off < max(16.0, 2.2 * float(np.percentile(off, 45)))).astype(np.float32)
    r = max(2.0, 0.035 * max(sw, sh))
    blur = lambda z: _box(_box(z, int(r)), int(r))
    wm = blur(m)
    near = np.dstack([blur((s[:, :, i] - base[:, :, i]) * m) for i in range(3)]) / (wm + 0.04)[:, :, None]
    g = np.clip(base + near, 0, 255)
    noise = float(np.percentile(np.sqrt(((s - g) ** 2).sum(axis=2))[m > 0], 90)) if m.any() else 6.0
    big = np.dstack([np.asarray(Image.fromarray(g[:, :, i].astype(np.float32), "F").resize((w, h), Image.BILINEAR)) for i in range(3)])
    if k < 1:                                                                 # the grain is finer than the small picture shows
        full = np.asarray(im.resize((w, h)) if im.size != (w, h) else im).astype(np.float32)[::3, ::3]
        z = np.sqrt(((full - big[::3, ::3]) ** 2).sum(axis=2))
        noise = max(noise, float(np.percentile(z[z < 45], 80)) if (z < 45).any() else 0)
    return big, noise


def cutout(png):
    """Makes the background of a picture transparent and returns the new PNG.
    Works for what ends up in notes: photos / captures of paper, whiteboards, printed figures and
    drawings on a plain backdrop. The background is estimated locally (so uneven lighting and paper
    shading go away too); everything clearly different from it -- ink, lines, coloured areas -- stays."""
    im = Image.open(io.BytesIO(png)).convert("RGBA")
    if max(im.size) > 2600:
        k = 2600 / max(im.size)
        im = im.resize((max(1, int(im.width * k)), max(1, int(im.height * k))), Image.LANCZOS)
    flat = Image.new("RGB", im.size, "white")              # (what cannot be seen is paper, not black)
    flat.paste(im, mask=im.getchannel("A"))
    rgb = np.asarray(flat).astype(np.float32)
    a0 = np.asarray(im)[:, :, 3].astype(np.float32) / 255
    h, w = rgb.shape[:2]
    bg, noise = _ground(flat, w, h)
    d = np.sqrt(((rgb - bg) ** 2).sum(axis=2))            # distance from the background
    lo = max(13.0, noise * 1.7)
    hi = lo + 32
    alpha = np.clip((d - lo) / (hi - lo), 0, 1)
    alpha = alpha * alpha * (3 - 2 * alpha)
    # un-mix the background out of half-transparent edge pixels so no pale halo stays
    am = np.maximum(alpha, 0.08)[:, :, None]
    fg = np.clip((rgb - bg * (1 - am)) / am, 0, 255)
    alpha = alpha * a0
    fg[alpha < 0.004] = 0                                  # (what cannot be seen does not have to be stored)
    out = np.dstack([fg, alpha * 255]).astype(np.uint8)
    res = Image.fromarray(out, "RGBA")
    buf = io.BytesIO()
    res.save(buf, "PNG", optimize=True)
    return buf.getvalue()

# ---- photo: the thing in the middle stays ----------------------------------------------------------------
def by_grabcut(rgb):
    import cv2
    h, w = rgb.shape[:2]
    k = 700 / max(h, w)
    s = cv2.resize(rgb, (max(16, int(w * k)), max(16, int(h * k))), interpolation=cv2.INTER_AREA)
    m = np.zeros(s.shape[:2], np.uint8)
    d = max(2, int(min(s.shape[:2]) * 0.03))
    cv2.grabCut(cv2.cvtColor(s, cv2.COLOR_RGB2BGR), m, (d, d, s.shape[1] - 2 * d, s.shape[0] - 2 * d),
                np.zeros((1, 65)), np.zeros((1, 65)), 6, cv2.GC_INIT_WITH_RECT)
    return cv2.GaussianBlur(np.isin(m, (1, 3)).astype(np.float32), (0, 0), 0.8)


def finish(rgb, mask):
    """The mask at full size, its edge laid on the picture's own edge, and the old background's colour taken
    out of what is half transparent (no pale rim on white paper)."""
    import cv2
    h, w = rgb.shape[:2]
    m = cv2.resize(mask, (w, h), interpolation=cv2.INTER_CUBIC).clip(0, 1)
    f = rgb.astype(np.float32) / 255
    r = max(2, round(max(h, w) * 0.0035))
    try:
        g = cv2.ximgproc.guidedFilter(guide=f, src=m, radius=r, eps=4e-3).clip(0, 1)
        sure = cv2.blur(((m > 0.04) & (m < 0.96)).astype(np.float32), (2 * r + 1, 2 * r + 1))
        k = (sure * 3).clip(0, 1)
        m = g * k + m * (1 - k)
    except AttributeError:
        pass
    m = ((m - 0.06) / 0.88).clip(0, 1)
    F = f
    for rad in (max(3, round(max(h, w) * 0.02)), max(2, r)):
        n = (2 * rad + 1, 2 * rad + 1)
        ma, mb = cv2.blur(m, n)[..., None], cv2.blur(1 - m, n)[..., None]
        fa = cv2.blur(F * m[..., None], n) / (ma + 1e-5)
        fb = cv2.blur(f * (1 - m[..., None]), n) / (mb + 1e-5)
        F = (fa + m[..., None] * (f - m[..., None] * fa - (1 - m[..., None]) * fb)).clip(0, 1)
    out = np.where(m[..., None] > 0.995, f, F)
    out[m < 0.004] = 0                       # (what cannot be seen does not have to be stored)
    return np.dstack([(out * 255 + 0.5).astype(np.uint8), (m * 255 + 0.5).astype(np.uint8)])


def photo(png):
    im = Image.open(io.BytesIO(png)).convert("RGBA")
    if max(im.size) > 3000:
        k = 3000 / max(im.size)
        im = im.resize((max(1, int(im.width * k)), max(1, int(im.height * k))), Image.LANCZOS)
    a0 = np.asarray(im)[:, :, 3]
    base = Image.new("RGBA", im.size, (128, 128, 128, 255))      # (what is transparent already: a plain grey)
    base.alpha_composite(im)
    rgb = np.asarray(base.convert("RGB"))
    out = finish(rgb, by_grabcut(rgb))
    out[:, :, 3] = np.minimum(out[:, :, 3], a0)
    b = io.BytesIO()
    Image.fromarray(out, "RGBA").save(b, "PNG", compress_level=3)
    return b.getvalue()
