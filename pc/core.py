"""Texture upscaling core: image maths, ncnn engine and zip pipeline (no GUI)."""
import gc
import io
import json
import math
import os
import sys
import threading
import time
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import ncnn
import numpy as np
from PIL import Image

import rom

PAD = 16            # source pixels of context around every texture and tile
SMALL = 64          # pictures up to this size have too few pixels for the detailed models
MAX_SIDE = 8192     # larger replacement textures are refused by many GPUs
KEEP_FORMAT = {".png": "PNG", ".tga": "TGA", ".bmp": "BMP", ".webp": "WEBP",
               ".jpg": "JPEG", ".jpeg": "JPEG"}
TO_PNG = {".dds", ".tif", ".tiff"}
IMAGE_EXTS = set(KEEP_FORMAT) | TO_PNG


def shared_dir():
    base = getattr(sys, "_MEIPASS", None)
    return Path(base) / "shared" if base else Path(__file__).resolve().parent.parent / "shared"


PRESETS = json.loads((shared_dir() / "presets.json").read_text("utf-8"))


class Cancelled(Exception):
    pass


def auto_scale(console_height, target_height, small=False):
    """Smallest whole multiple that reaches the target. Emulators want whole multiples.

    Smaller files use about 0.6 of it: a third of the pixels, and hard to tell apart in the game.
    """
    n = max(1, math.ceil(target_height / console_height))
    return max(min(n, 2), (n * 6 + 5) // 10) if small else n


# ---------------------------------------------------------------- engine
class Engine:
    """One ncnn device. device is a GPU index, or -1 for the CPU."""

    def __init__(self, device, fp16=True):
        self.device, self.fp16 = device, fp16
        self.nets = {}
        self.lock = threading.Lock()
        self.tile = 256 if device >= 0 else 128

    def _net(self, model):
        if model not in self.nets:
            net = ncnn.Net()
            net.opt.use_vulkan_compute = self.device >= 0
            net.opt.num_threads = max(1, (os.cpu_count() or 2) // 2)
            if not self.fp16:
                net.opt.use_fp16_packed = net.opt.use_fp16_storage = False
                net.opt.use_fp16_arithmetic = False
            if self.device >= 0:
                net.set_vulkan_device(self.device)
            path = shared_dir() / "models" / model
            if net.load_param(f"{path}.param") or net.load_model(f"{path}.bin"):
                raise RuntimeError(f"Could not load the AI model {model}")
            self.nets[model] = net
        return self.nets[model]

    def _infer(self, model, chw):
        ex = self._net(model).create_extractor()
        # ncnn.Mat(array) only borrows the array, so it must stay referenced until cloned
        array = np.ascontiguousarray(chw, np.float32)
        mat = ncnn.Mat(array).clone()
        ex.input("data", mat)
        ret, out = ex.extract("output")
        if ret != 0:
            raise MemoryError(f"inference failed ({ret})")
        out = np.array(out)
        if not np.isfinite(out).all():
            raise ArithmeticError("the GPU returned invalid numbers")
        return out

    def run(self, model, ms, img, check=lambda: None):
        """Upscale an HxWx3 float image (0..1) by the model's own factor, in tiles."""
        with self.lock:
            while True:
                try:
                    return self._tiles(model, ms, img, check)
                except MemoryError:
                    if self.tile <= 32:
                        raise
                    self.tile //= 2

    def _tiles(self, model, ms, img, check):
        h, w = img.shape[:2]
        src = np.pad(img, ((PAD, PAD), (PAD, PAD), (0, 0)), "edge").transpose(2, 0, 1)
        out = np.empty((h * ms, w * ms, 3), np.float32)
        t = self.tile
        for y in range(0, h, t):
            for x in range(0, w, t):
                check()
                th, tw = min(t, h - y), min(t, w - x)
                r = self._infer(model, src[:, y:y + th + 2 * PAD, x:x + tw + 2 * PAD])
                p = PAD * ms
                out[y * ms:(y + th) * ms, x * ms:(x + tw) * ms] = \
                    r[:, p:p + th * ms, p:p + tw * ms].transpose(1, 2, 0)
        return np.clip(out, 0, 1)


def shutdown(engine):
    """Free the networks before the GPU goes away, otherwise the process crashes on exit."""
    if engine:
        with engine.lock:
            engine.nets.clear()
    gc.collect()
    ncnn.destroy_gpu_instance()


def list_gpus():
    return [(i, ncnn.get_gpu_info(i).device_name()) for i in range(ncnn.get_gpu_count())]


def test_image():
    y, x = np.mgrid[0:64, 0:64].astype(np.float32)
    return np.stack([(np.sin(x / 5) + 1) / 2, (np.cos(y / 7) + 1) / 2,
                     ((x // 8 + y // 8) % 2)], -1).astype(np.float32)


def pick_engine(device="auto", log=lambda s: None):
    """Use the device asked for, or time every GPU against the CPU and keep the fastest.

    A GPU only counts if its picture matches the CPU's, so a broken driver is never used.
    """
    model, img = "realesr-animevideov3-x4", test_image()

    def bench(e):
        e.run(model, 4, img)                      # warm-up: shader compile
        t = time.perf_counter()
        for _ in range(3):
            r = e.run(model, 4, img)
        return (time.perf_counter() - t) / 3, r

    cpu = Engine(-1)
    cpu_time, ref = bench(cpu)
    if device == -1:
        log("Using the CPU")
        return cpu
    names = dict(list_gpus())
    best, best_time = cpu, cpu_time
    if device == "auto":
        log(f"CPU: {cpu_time * 1000:.0f} ms per test tile")
    for i in (names if device == "auto" else [device]):
        good, t = None, math.inf
        for fp16 in (True, False):                # some GPUs are far slower in half precision
            try:
                e = Engine(i, fp16)
                e_time, r = bench(e)
                if np.abs(r - ref).mean() < 0.02 and e_time < t:
                    good, t = e, e_time
            except Exception as exc:
                log(f"{names.get(i, i)}: {exc}")
        if good is None:
            log(f"{names.get(i, i)}: gives wrong results, not used")
            continue
        log(f"{names[i]}: {t * 1000:.1f} ms per test tile")
        if device != "auto" or t < best_time:
            best, best_time = good, t
    log(f"Using {names[best.device] if best.device >= 0 else 'the CPU'}")
    return best


# ---------------------------------------------------------------- image maths
def tiles_along(rgba, axis):
    """True if the texture wraps smoothly along axis (floor, wall, water...)."""
    a = np.moveaxis(rgba.astype(np.float32), axis, 0)
    if a.shape[0] < 4:
        return False
    seam = np.abs(a[0] - a[-1]).mean()
    inside = np.abs(np.diff(a, axis=0)).mean()
    return bool(seam <= inside * 1.5 + 1.0)


def pad_texture(img, wrap_y, wrap_x):
    img = np.pad(img, ((PAD, PAD), (0, 0), (0, 0)), "wrap" if wrap_y else "edge")
    return np.pad(img, ((0, 0), (PAD, PAD), (0, 0)), "wrap" if wrap_x else "edge")


def bleed(rgb, alpha):
    """Grow visible colours into fully transparent pixels so edges get no dark halo.

    Only done when the hidden pixels are one flat filler colour. If they hold a
    picture, the game may be using it, so it is left alone.
    """
    hidden = alpha == 0
    if not hidden.any() or hidden.all():
        return rgb
    vals = rgb[hidden]
    if (vals != vals[0]).any():
        return rgb
    out = rgb.astype(np.float32)
    known = ~hidden
    fallback = out[known].mean(0)
    for _ in range(PAD):
        if known.all():
            break
        k = np.pad(known.astype(np.float32), 1)
        c = np.pad(out * known[..., None], ((1, 1), (1, 1), (0, 0)))
        n = np.zeros_like(known, np.float32)
        s = np.zeros_like(out)
        h, w = known.shape
        for dy in (0, 1, 2):
            for dx in (0, 1, 2):
                n += k[dy:dy + h, dx:dx + w]
                s += c[dy:dy + h, dx:dx + w]
        new = ~known & (n > 0)
        out[new] = s[new] / n[new][:, None]
        known |= new
    out[~known] = fallback
    return out


def resize(img, w, h, how=Image.Resampling.LANCZOS):
    if img.shape[1] == w and img.shape[0] == h:
        return img
    return np.stack([np.asarray(Image.fromarray(img[..., c]).resize((w, h), how))
                     for c in range(img.shape[2])], -1)


def match_colour(out, src, scale):
    """Cancel the AI's slow colour drift: averaged back down, out must equal src."""
    h, w = src.shape[:2]
    down = out.reshape(h, scale, w, scale, -1).mean((1, 3))
    d = np.pad(src - down, ((2, 2), (2, 2), (0, 0)), "edge")
    d = sum(d[y:y + h, x:x + w] for y in range(5) for x in range(5)) / 25
    return out + resize(d.astype(np.float32), w * scale, h * scale, Image.Resampling.BILINEAR)


def small_picture(alpha, wraps):
    """True for icons, small faces and letters: the detailed models invent wrong features there.

    Only the visible part counts. Small solid textures that repeat are walls and floors,
    where the detailed models do well.
    """
    if alpha.min() == alpha.max():
        return max(alpha.shape) <= SMALL and not wraps
    ys, xs = np.nonzero(alpha.any(1))[0], np.nonzero(alpha.any(0))[0]
    return bool(max(np.ptp(ys), np.ptp(xs)) < SMALL)


def stacked(rgba):
    """True when red, green and blue hold different pictures, as in fonts with three letters in one place.

    Then the steps from pixel to pixel are strong in every colour, and have nothing to do with each other.
    """
    d = np.diff(rgba[..., :3].astype(np.float64), axis=1).reshape(-1, 3)
    size = np.sqrt((d ** 2).mean(0)) if len(d) else np.zeros(3)
    if size.min() < 40:
        return False
    a, b = [0, 0, 1], [1, 2, 2]
    return bool((np.abs((d[:, a] * d[:, b]).mean(0)) < .35 * size[a] * size[b]).all())


def restore_hidden(out, colour):
    """Put the original hidden colour back, except within 2 pixels of anything visible.

    Some games add a texture's colour to the screen without looking at its alpha, so the
    colours bleed() grew into the empty part would show up as a box.
    """
    seen = out[..., 3] > 0
    for axis in (0, 1):
        p = np.pad(seen, [(2, 2) if i == axis else (0, 0) for i in (0, 1)])
        n = seen.shape[axis]
        seen = np.any([p.take(range(i, i + n), axis) for i in range(5)], 0)
    out[~seen, :3] = colour


def sharp_box(alpha):
    """Where the picture can be cut (y0, y1, x0, x1): at sides that are one straight, even line."""
    h, w = alpha.shape
    ys, xs = np.nonzero(alpha.any(1))[0], np.nonzero(alpha.any(0))[0]
    if not len(ys):
        return 0, h, 0, w
    y0, y1, x0, x1 = ys[0], ys[-1] + 1, xs[0], xs[-1] + 1
    seen = alpha[y0:y1, x0:x1]
    even = lambda line: (line == line[0]).all()
    return (y0 if even(seen[0]) else 0, y1 if even(seen[-1]) else h,
            x0 if even(seen[:, 0]) else 0, x1 if even(seen[:, -1]) else w)


def keep_solid(big, alpha, scale):
    """Hold upscaled alpha inside the range of the 3x3 source pixels around it.

    Edges stay smooth, but solid parts stay fully solid and empty parts fully empty. A straight
    side of a bar or box stays sharp: games stretch such edges, and a soft one becomes a stripe.
    """
    y0, y1, x0, x1 = sharp_box(alpha)
    out = np.zeros_like(big)
    cut = np.s_[y0 * scale:y1 * scale, x0 * scale:x1 * scale]
    big, alpha = big[cut], alpha[y0:y1, x0:x1]
    p = np.pad(alpha, 1, "edge")
    h, w = alpha.shape
    near = [p[y:y + h, x:x + w] for y in range(3) for x in range(3)]
    grow = lambda a: a.repeat(scale, 0).repeat(scale, 1)
    out[cut] = np.clip(big, grow(np.min(near, 0)), grow(np.max(near, 0)))
    return out


def ai_scale(engine, style, img, scale, check):
    models = {int(k): v for k, v in style["models"].items()}
    ms = min((m for m in models if m >= scale), default=max(models))
    out = engine.run(models[ms], ms, img, check)
    if scale > 6:                                  # one 4x pass is not enough detail
        fast = {int(k): v for s in PRESETS["styles"] if s["id"] == "fast"
                for k, v in s["models"].items()}
        m2 = min((m for m in fast if m * ms >= scale), default=max(fast))
        out = engine.run(fast[m2], m2, out, check)
    out = resize(out, img.shape[1] * scale, img.shape[0] * scale)
    return match_colour(out, img, scale)


def upscale(rgba, scale, style_id, engine, check=lambda: None):
    """HxWx4 uint8 in, (H*scale)x(W*scale)x4 uint8 out."""
    style = next(s for s in PRESETS["styles"] if s["id"] == style_id)
    if scale == 1:
        return rgba.copy()
    if not style["models"] or (rgba == rgba[0, 0]).all():
        return rgba.repeat(scale, 0).repeat(scale, 1)
    alpha = rgba[..., 3]
    lo, hi = int(alpha.min()), int(alpha.max())
    wrap = tiles_along(rgba, 0), tiles_along(rgba, 1)
    p, (h, w) = PAD * scale, alpha.shape
    split = stacked(rgba)
    if split or small_picture(alpha, any(wrap)):
        style = next(s for s in PRESETS["styles"] if s["id"] == "fast")

    def go(plane):
        big = ai_scale(engine, style, pad_texture(plane, *wrap), scale, check)
        return big[p:p + h * scale, p:p + w * scale] * 255

    plain = rgba[..., :3]
    grown = bleed(plain, alpha)
    if split:                                      # each colour is a picture of its own
        rgb = np.dstack([go(np.repeat(grown[..., c:c + 1], 3, 2).astype(np.float32) / 255).mean(-1) for c in range(3)])
    else:
        rgb = go(grown.astype(np.float32) / 255)
    out = np.empty((h * scale, w * scale, 4), np.uint8)
    out[..., :3] = np.clip(np.rint(rgb), 0, 255)
    if lo == hi:
        out[..., 3] = lo
    else:                                          # stay in range: PS2 alpha tops out at 128
        a = go(np.repeat(alpha[..., None], 3, 2).astype(np.float32) / 255).mean(-1)
        out[..., 3] = keep_solid(np.rint(a), alpha, scale)
        if grown is not plain:
            restore_hidden(out, plain[alpha == 0][0])
    return out


# ---------------------------------------------------------------- files
def decode(data):
    im = Image.open(io.BytesIO(data))
    if getattr(im, "n_frames", 1) > 1:
        raise ValueError("animated image")
    im.load()
    if im.mode.startswith("I;16"):
        im = Image.fromarray((np.asarray(im).astype(np.uint32) // 257).astype(np.uint8))
    has_alpha = "A" in im.mode or "a" in im.mode or "transparency" in im.info
    return np.asarray(im.convert("RGBA")), has_alpha


# 128 shades of each colour instead of 256. Nobody sees it, and PNG files get about a third smaller.
FEWER = np.array([(((v * 127 + 127) // 255) * 255 + 63) // 127 for v in range(256)], np.uint8)


def encode(rgba, has_alpha, ext, small=False):
    fmt = KEEP_FORMAT.get(ext, "PNG")
    small = small and fmt == "PNG"
    if small:
        rgba = np.dstack([FEWER[rgba[..., :3]], rgba[..., 3]])       # alpha stays exact
    im = Image.fromarray(rgba)
    if not has_alpha or fmt == "JPEG":
        im = im.convert("RGB")
    opts = {"PNG": {"compress_level": 7 if small else 6}, "JPEG": {"quality": 95, "subsampling": 0},
            "WEBP": {"lossless": True, "exact": True}}.get(fmt, {})
    buf = io.BytesIO()
    im.save(buf, fmt, **opts)
    return buf.getvalue()


def read_source(path, status=lambda s: None, stopped=lambda: False):
    """List of (name, reader) for a zip, a folder, a 3DS game or one image, and a closer."""
    path = Path(path)
    if path.is_dir():
        files = sorted(f for f in path.rglob("*") if f.is_file())
        return [(f.relative_to(path).as_posix(), f.read_bytes) for f in files], lambda: None
    if path.suffix.lower() in rom.EXTS:
        return rom.read(path, status, stopped)
    if zipfile.is_zipfile(path):
        z = zipfile.ZipFile(path)
        infos = {i.filename: i for i in z.infolist() if not i.is_dir()}
        if any(i.flag_bits & 1 for i in infos.values()):
            z.close()
            raise ValueError("This zip has a password. Unlock it first, then try again.")
        return [(n, lambda i=i: z.read(i)) for n, i in infos.items()], z.close
    if path.suffix.lower() in IMAGE_EXTS:
        return [(path.name, path.read_bytes)], lambda: None
    raise ValueError("Please choose a .zip file, a folder, a 3DS game or an image.")


def process(src, dst, scale, style_id, engine, progress=lambda *a: None,
            cancel=threading.Event(), status=lambda s: None, small=False):
    """Upscale every image in src into the zip dst. Everything else is copied as it is.

    progress(done, total, name, before, after). Returns a dict with counts and problems.
    """
    def check():
        if cancel.is_set():
            raise Cancelled()

    dst = Path(dst)
    if Path(src).resolve() == dst.resolve():
        raise ValueError("Choose a different name for the output zip.")
    entries, close = read_source(src, status, cancel.is_set)
    part = dst.with_name(dst.name + ".part")
    result = {"upscaled": 0, "copied": 0, "problems": []}
    names = {n.lower() for n, _ in entries}
    total, done = len(entries), 0
    workers = max(2, min(8, (os.cpu_count() or 2) - 1))
    try:
        check()
        if not any(Path(n).suffix.lower() in IMAGE_EXTS for n, _ in entries):
            raise ValueError("No images were found in there.")
        with zipfile.ZipFile(part, "w", zipfile.ZIP_DEFLATED) as zout, \
                ThreadPoolExecutor(workers) as pool:
            waiting = []

            def flush(limit):
                nonlocal done
                while len(waiting) > limit:
                    name, before, after, fut = waiting.pop(0)
                    # pictures are already compressed, so just store them
                    stored = Path(name).suffix.lower() not in (".tga", ".bmp")
                    zout.writestr(name, fut.result(), zipfile.ZIP_STORED if stored
                                  else zipfile.ZIP_DEFLATED)
                    done += 1
                    progress(done, total, name, before, after)

            for name, read in entries:
                check()
                data = read()
                ext = Path(name).suffix.lower()
                if ext in IMAGE_EXTS:
                    try:
                        rgba, has_alpha = data if isinstance(data, tuple) else decode(data)
                    except Exception:
                        result["problems"].append(f"{name}: could not be read, copied unchanged")
                        rgba = None
                    if rgba is not None:
                        s = min(scale, max(1, MAX_SIDE // max(rgba.shape[:2])))
                        if s != scale:
                            result["problems"].append(f"{name}: already large, upscaled {s}x instead of {scale}x")
                        big = upscale(rgba, s, style_id, engine, check)
                        out_name = name
                        if ext in TO_PNG:
                            out_name = str(Path(name).with_suffix(".png")).replace("\\", "/")
                            if out_name.lower() in names:
                                out_name = name + ".png"
                        waiting.append((out_name, rgba, big, pool.submit(encode, big, has_alpha, ext, small)))
                        result["upscaled"] += 1
                        flush(workers * 2)
                        continue
                flush(0)
                zout.writestr(name, data)
                result["copied"] += 1
                done += 1
                progress(done, total, name, None, None)
            flush(0)
        os.replace(part, dst)
    finally:
        close()
        if part.exists():
            part.unlink()
    return result
