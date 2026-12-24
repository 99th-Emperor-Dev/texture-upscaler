"""Run: python pc/tests/test_core.py   (needs the models in shared/models)"""
import io, sys, tempfile, threading, unittest, zipfile
from pathlib import Path
import numpy as np
from PIL import Image
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import core

ENGINE = core.pick_engine("auto", print)
rng = np.random.default_rng(1)


def smooth(h, w, period=True):
    y, x = np.mgrid[0:h, 0:w]
    k = 2 * np.pi
    return np.stack([127 + 90 * np.sin(k * x / w * 3), 127 + 90 * np.cos(k * y / h * 2),
                     127 + 60 * np.sin(k * (x / w + y / h)), np.full((h, w), 255)], -1).astype(np.uint8)


def png(a, mode="RGBA"):
    b = io.BytesIO(); Image.fromarray(a).convert(mode).save(b, "PNG"); return b.getvalue()


class T(unittest.TestCase):
    def up(self, a, s=3, style="fast"):
        return core.upscale(a, s, style, ENGINE)

    def test_gpu_matches_cpu(self):
        cpu = core.Engine(-1)
        for gpu, _ in core.list_gpus():
            for fp16 in (True, False):
                e = core.Engine(gpu, fp16)
                for img in (core.test_image(), smooth(37, 50)[..., :3].astype(np.float32) / 255):
                    for _ in range(3):
                        d = e.run("realesr-animevideov3-x4", 4, img) - cpu.run("realesr-animevideov3-x4", 4, img)
                        self.assertLess(np.abs(d).mean(), .005, (gpu, fp16))

    def test_scales(self):
        want = dict(nds=6, n64=5, gc=3, ps1=5, ps2=3, psp=4)
        want["3ds"] = 5
        for c in core.PRESETS["consoles"]:
            if c["id"] in want:
                self.assertEqual(core.auto_scale(c["height"], 1080), want[c["id"]], c["id"])

    def test_sizes_and_styles(self):
        for style in ("realistic", "anime", "fast", "pixel"):
            for s in (1, 2, 3, 4, 5, 6, 8, 12):
                r = self.up(smooth(24, 40), s, style)
                self.assertEqual(r.shape, (24 * s, 40 * s, 4))

    def test_tiny(self):
        for h, w in ((1, 1), (1, 8), (2, 3), (8, 4)):
            a = rng.integers(0, 256, (h, w, 4), np.uint8)
            self.assertEqual(self.up(a, 5).shape, (h * 5, w * 5, 4))

    def test_colour_kept(self):
        """Sharpening is wanted, a change of overall colour is not."""
        for style in ("realistic", "anime", "fast"):
            st = next(x for x in core.PRESETS["styles"] if x["id"] == style)
            for seed in range(3):
                a = smooth(32, 32); a[..., :3] = np.roll(a[..., :3], seed, -1) // (seed + 1)
                r = self.up(a, 4, style)[..., :3]
                self.assertLess(np.abs(r.mean((0, 1)) - a[..., :3].mean((0, 1))).max(), 3, style)
                src = a[..., :3].astype(np.float32) / 255
                raw = ENGINE.run(st["models"]["4"], 4, src)
                drift = lambda o: np.abs(o.reshape(32, 4, 32, 4, 3).mean((1, 3)) - src).mean()
                self.assertLess(drift(core.match_colour(raw, src, 4)), drift(raw))

    def test_seamless(self):
        a = smooth(64, 64)
        self.assertTrue(core.tiles_along(a, 0) and core.tiles_along(a, 1))
        r = self.up(a, 4, "realistic").astype(int)
        self.assertLess(np.abs(r[:, 0] - r[:, -1]).mean(), np.abs(np.diff(r, axis=1)).mean() * 2 + 1)

    def test_tile_joins_invisible(self):
        a = smooth(150, 150); big = self.up(a, 4)
        old, ENGINE.tile = ENGINE.tile, 64
        try: small = self.up(a, 4)
        finally: ENGINE.tile = old
        self.assertLess(np.abs(big.astype(int) - small).max(), 6)

    def test_alpha(self):
        a = np.zeros((32, 32, 4), np.uint8)
        a[8:24, 8:24] = (200, 40, 40, 128)
        r = self.up(a, 4, "realistic")
        self.assertEqual((r[..., 3].min(), r[..., 3].max()), (0, 128))
        edge = r[(r[..., 3] > 10)]
        self.assertGreater(edge[:, 0].min(), 150)          # no dark halo
        b = smooth(16, 16); b[..., 3] = 77
        self.assertTrue((self.up(b)[..., 3] == 77).all())

    def test_small_pictures(self):
        """Icons and small faces get the gentle model; walls and large pictures keep the chosen one."""
        def same(a): return (self.up(a, 4, "realistic") == self.up(a, 4, "fast")).all()
        icon = np.zeros((128, 128, 4), np.uint8); icon[20:57, 30:70] = smooth(37, 40)
        face = smooth(64, 64); face[:, 32:, :3] //= 3; face[32:, :, :3] //= 2
        wide = np.zeros((128, 128, 4), np.uint8); wide[20:57, 10:75] = smooth(37, 65)
        self.assertTrue(same(icon)); self.assertTrue(same(face))
        self.assertFalse(same(smooth(64, 64))); self.assertFalse(same(wide)); self.assertFalse(same(smooth(80, 80)))
        clear = icon.copy(); clear[..., 3] = 0
        self.up(clear, 4, "realistic")

    def test_solid_stays_solid(self):
        """A black frame must not let the bar behind it shine through, and empty stays empty."""
        a = np.zeros((96, 96, 4), np.uint8); a[..., 3] = 255
        a[30:60, 20:76] = (0, 200, 0, 0); a[40:50, 30:66] = (0, 200, 0, 136)
        for style in ("realistic", "anime", "fast"):
            for s in (3, 5, 8):
                r = self.up(a, s, style)[..., 3]
                self.assertTrue((r[:28 * s] == 255).all() and (r[62 * s:] == 255).all(), style)
                self.assertTrue((r[32 * s:38 * s, 22 * s:74 * s] == 0).all(), style)
                self.assertTrue((r[42 * s:48 * s, 32 * s:64 * s] == 136).all(), style)
                self.assertGreater(len(np.unique(r)), 6)                     # edges are still smooth

    def test_hidden_colour_kept(self):
        """Games that ignore alpha when adding light must not see a box around a shape."""
        a = np.zeros((16, 16, 4), np.uint8)
        a[np.tril_indices(16)] = (0, 255, 16, 255)
        r = self.up(a, 5, "realistic")
        self.assertTrue((r[:30, 50:] == 0).all())                          # empty half as it was
        edge = r[(r[..., 3] > 0)]
        self.assertGreater(edge[:, 1].min(), 200)                          # and no dark outline

    def test_straight_sides_sharp(self):
        """Games stretch the edge of a bar: nothing may show just past it, and all of it is solid."""
        a = np.zeros((16, 8, 4), np.uint8); a[5:, 0] = (16, 132, 8, 255)
        for style in ("realistic", "fast"):
            r = self.up(a, 5, style)[..., 3]
            self.assertTrue((r[:, 5:] == 0).all() and (r[:25] == 0).all() and (r[25:, :5] == 255).all())
        t = np.zeros((16, 16, 4), np.uint8); t[np.tril_indices(12)] = (0, 255, 16, 255)
        r = self.up(t, 5)[..., 3]
        self.assertTrue((r[60:] == 0).all())                               # flat side sharp
        self.assertGreater(len(np.unique(r)), 6)                           # slanted side smooth

    def test_stacked_letters(self):
        """Fonts can hold a different letter in red, green and blue: they must not mix."""
        a = np.full((96, 96, 4), 255, np.uint8)
        a[..., :3] = (rng.random((24, 24, 3)) > .5).repeat(4, 0).repeat(4, 1) * 255
        self.assertTrue(core.stacked(a)); self.assertFalse(core.stacked(smooth(96, 96)))
        self.assertFalse(core.stacked(np.dstack([a[..., 0]] * 3 + [a[..., 3]])))
        r = self.up(a, 3, "anime")
        for c in range(3):
            one = np.dstack([a[..., c]] * 3 + [a[..., 3]])
            alone = self.up(one, 3, "fast")[..., :3]
            whole = ((alone > 0) & (alone < 255)).all(-1)        # averages differ where a value was cut off at 0 or 255
            self.assertGreater(whole.sum(), 1000)
            self.assertLessEqual(np.abs(r[..., c].astype(int) - alone.mean(-1))[whole].max(), 1)

    def test_smaller_files(self):
        a = smooth(96, 96); a[:20, :20, 3] = 0; a[30:40, 30:40, 3] = 77
        big, less = (core.encode(a, True, ".png", s) for s in (False, True))
        x, y = (np.asarray(Image.open(io.BytesIO(d))).astype(int) for d in (big, less))
        self.assertTrue((x == a).all()); self.assertTrue((y[..., 3] == a[..., 3]).all())
        self.assertLessEqual(np.abs(x - y).max(), 1); self.assertLess(len(less), len(big) * .85)
        self.assertEqual((core.FEWER[0], core.FEWER[255]), (0, 255))
        self.assertEqual([core.auto_scale(h, 1080, True) for h in (192, 240, 272, 448, 1080)], [4, 3, 2, 2, 1])
        self.assertEqual(core.encode(a, True, ".webp", True), core.encode(a, True, ".webp"))

    def test_hidden_picture_kept(self):
        a = smooth(32, 32); a[:, :16, 3] = 0
        self.assertIs(core.bleed(a[..., :3], a[..., 3]).dtype, a.dtype)     # untouched
        r = self.up(a, 2)[:, :24, :3]
        self.assertGreater(r.std((0, 1)).min(), 30)                          # still a picture

    def test_zip(self):
        with tempfile.TemporaryDirectory() as d:
            src, dst = Path(d) / "in.zip", Path(d) / "out.zip"
            pal = io.BytesIO(); Image.fromarray(smooth(16, 16)).convert("RGB").quantize(8).save(pal, "PNG")
            tga = io.BytesIO(); Image.fromarray(smooth(16, 32)).save(tga, "TGA")
            dds = io.BytesIO(); Image.fromarray(smooth(16, 16)).save(dds, "DDS")
            files = {"GAME01/tex1_32x32_0123abcdef_14.png": png(smooth(32, 32)),
                     "GAME01/tex1_32x32_0123abcdef_14_mip1.png": png(smooth(16, 16)),
                     "ملفات/テクスチャ.png": png(smooth(16, 16), "RGB"), "pal.PNG": pal.getvalue(),
                     "a.tga": tga.getvalue(), "b.dds": dds.getvalue(), "gray.png": png(smooth(16, 16), "L"),
                     "textures.ini": b"[options]\n", "bad.png": b"not a png"}
            with zipfile.ZipFile(src, "w") as z:
                z.writestr("empty/", "")
                for n, b in files.items(): z.writestr(n, b)
            seen = []
            res = core.process(src, dst, 3, "fast", ENGINE, lambda *a: seen.append(a[0]))
            with zipfile.ZipFile(dst) as z:
                self.assertIsNone(z.testzip())
                self.assertEqual(set(z.namelist()), {n.replace("b.dds", "b.png") for n in files})
                self.assertEqual(z.read("textures.ini"), files["textures.ini"])
                self.assertEqual(z.read("bad.png"), files["bad.png"])
                for n, size in {"GAME01/tex1_32x32_0123abcdef_14.png": (96, 96), "a.tga": (96, 48),
                                "ملفات/テクスチャ.png": (48, 48), "pal.PNG": (48, 48), "b.png": (48, 48)}.items():
                    self.assertEqual(Image.open(io.BytesIO(z.read(n))).size, size, n)
            self.assertEqual((res["upscaled"], res["copied"], len(res["problems"])), (7, 2, 1))
            self.assertEqual(seen, list(range(1, 10)))

    def test_cancel_and_errors(self):
        with tempfile.TemporaryDirectory() as d:
            src, dst = Path(d) / "in.zip", Path(d) / "out.zip"
            with zipfile.ZipFile(src, "w") as z: z.writestr("a.png", png(smooth(16, 16)))
            ev = threading.Event(); ev.set()
            with self.assertRaises(core.Cancelled): core.process(src, dst, 2, "fast", ENGINE, cancel=ev)
            self.assertEqual([p.name for p in Path(d).iterdir()], ["in.zip"])
            with self.assertRaises(ValueError): core.process(src, src, 2, "fast", ENGINE)
            with zipfile.ZipFile(src, "w") as z: z.writestr("a.txt", "x")
            with self.assertRaises(ValueError): core.process(src, dst, 2, "fast", ENGINE)

    def test_engine_releases_gui(self):
        """The window must stay alive while the GPU works."""
        import time
        gaps, stop = [], threading.Event()
        def tick():
            last = time.perf_counter()
            while not stop.is_set():
                time.sleep(.005); now = time.perf_counter(); gaps.append(now - last); last = now
        th = threading.Thread(target=tick); th.start()
        self.up(rng.integers(0, 256, (256, 256, 4), np.uint8), 4, "realistic")
        stop.set(); th.join(); print("longest UI stall %.2fs" % max(gaps))
        self.assertLess(max(gaps), .5)


    def test_game_file(self):
        """A tiny hand-made 3DS game holding one CTPK texture, plus broken and encrypted copies."""
        import struct
        side, px = 16, bytes(rng.integers(0, 256, 16 * 16 * 4, dtype=np.uint8))
        ctpk = bytearray(0x80); ctpk[:4] = b"CTPK"; struct.pack_into("<HI", ctpk, 6, 1, 0x80)
        struct.pack_into("<IIIHH", ctpk, 0x24, len(px), 0, 0, side, side)
        data = bytes(ctpk) + px
        meta = struct.pack("<IIQQII", 0, 0xFFFFFFFF, 0, len(data), 0xFFFFFFFF, 2) + "a".encode("utf-16le") + bytes(2)
        l3 = bytearray(0x28); struct.pack_into("<I", l3, 0, 0x28); struct.pack_into("<III", l3, 0x1C, 0x28, len(meta), 0x28 + len(meta))
        romfs = bytearray(0x1000); romfs[:4] = b"IVFC"; struct.pack_into("<I", romfs, 0x4C, 12)
        romfs += l3 + meta + data; romfs += bytes(-len(romfs) % 0x200)
        head = bytearray(0x200); head[0x100:0x104] = b"NCCH"; struct.pack_into("<Q", head, 0x118, 0x0004000000ABCD00)
        struct.pack_into("<II", head, 0x1B0, 1, len(romfs) // 0x200)
        d = Path(tempfile.mkdtemp()); g = d / "\u0644\u0639\u0628\u0629.cxi"; g.write_bytes(head + romfs)
        r = core.process(g, d / "o.zip", 2, "pixel", None)
        self.assertEqual((r["upscaled"], r["copied"]), (1, 1))
        with zipfile.ZipFile(d / "o.zip") as z:
            tex, pack = z.namelist()
            self.assertRegex(tex, r"^0004000000ABCD00/tex1_16x16_[0-9A-F]{16}_0_mip0\.png$"); self.assertTrue(pack.endswith("/pack.json"))
            im = np.asarray(Image.open(io.BytesIO(z.read(tex))).convert("RGBA"))
        self.assertEqual(im.shape, (32, 32, 4)); self.assertEqual(tuple(im[0, 0]), tuple(px[3::-1]))
        for name, blob, why in (("enc.cxi", head + bytes(len(romfs)), "encrypted"), ("cut.cxi", (head + romfs)[:0x1400], "damaged|not supported"), ("no.3ds", b"x" * 5000, "3DS")):
            (d / name).write_bytes(blob)
            with self.assertRaisesRegex(ValueError, why): core.process(d / name, d / "p.zip", 2, "pixel", None)
        # The same game as Azahar compresses it: zstd frames with a table of them at the end.
        plain, step, frames, table = bytes(head + romfs), 1000, b"", b""
        for o in range(0, len(plain), step):
            part = plain[o:o + step]
            fr = struct.pack("<IBI", 0xFD2FB528, 0xA0, len(part)) + (len(part) << 3 | 1).to_bytes(3, "little") + part
            frames += fr; table += struct.pack("<II", len(fr), len(part))
        count = len(table) // 8
        body = frames + struct.pack("<II", 0x184D2A5E, len(table) + 9) + table + struct.pack("<IBI", count, 0, 0x8F92EAB1)
        packed = struct.pack("<4s4sBBHIQQ", b"Z3DS", b"NCCH", 1, 0, 32, 0, len(body), len(plain)) + body
        (d / "g.zcxi").write_bytes(packed)
        core.process(d / "g.zcxi", d / "oz.zip", 2, "pixel", None)
        with zipfile.ZipFile(d / "o.zip") as x, zipfile.ZipFile(d / "oz.zip") as y:
            self.assertEqual([(n, x.read(n)) for n in x.namelist()], [(n, y.read(n)) for n in y.namelist()])
        for k in range(300):
            b = bytearray(packed)
            for p in rng.integers(0, len(b), 6): b[p] = rng.integers(0, 256)
            (d / "f.zcxi").write_bytes(b)
            try: core.process(d / "f.zcxi", d / "f.zip", 1, "pixel", None)
            except ValueError: pass
        # The same texture inside a zlib stream at an odd place in an unknown archive.
        import zlib
        whole = zlib.compress(data, 9)
        for PACKED in (whole, struct.pack("<I", 0x10 | len(data) << 8) + whole[:-4]):
            arc = b"\x78\x9cno" + b"\x07" * 5 + PACKED + bytes(20)
            meta2 = struct.pack("<IIQQII", 0, 0xFFFFFFFF, 0, len(arc), 0xFFFFFFFF, 2) + "a".encode("utf-16le") + bytes(2)
            body = bytearray(0x1000); body[:4] = b"IVFC"; struct.pack_into("<I", body, 0x4C, 12)
            body += l3 + meta2 + arc; body += bytes(-len(body) % 0x200)
            top = bytearray(head); struct.pack_into("<I", top, 0x1B4, len(body) // 0x200)
            (d / "z.cxi").write_bytes(top + body)
            core.process(d / "z.cxi", d / "zz.zip", 2, "pixel", None)
            with zipfile.ZipFile(d / "zz.zip") as z: self.assertIn(tex, z.namelist())
        # A bare menu picture (Ben 10): kind, width, height, two zeros, then RGBA4 pixels.
        flat = struct.pack("<5H", 0xFFFF, 16, 8, 0, 0) + bytes(range(256))
        whole = b"\x07" * 5 + struct.pack("<I", 0x10 | len(flat) << 8) + zlib.compress(flat, 9)[:-4] + bytes(20)
        meta2 = struct.pack("<IIQQII", 0, 0xFFFFFFFF, 0, len(whole), 0xFFFFFFFF, 2) + "a".encode("utf-16le") + bytes(2)
        body = bytearray(0x1000); body[:4] = b"IVFC"; struct.pack_into("<I", body, 0x4C, 12)
        body += l3 + meta2 + whole; body += bytes(-len(body) % 0x200)
        top = bytearray(head); struct.pack_into("<I", top, 0x1B4, len(body) // 0x200)
        (d / "m.cxi").write_bytes(top + body)
        core.process(d / "m.cxi", d / "mm.zip", 2, "pixel", None)
        with zipfile.ZipFile(d / "mm.zip") as z: self.assertTrue([n for n in z.namelist() if "tex1_16x8_" in n and "_4_mip0" in n])
        # Level-5 (Inazuma Eleven): 8x8 tiles stored once each, an empty one, and the picture kept sideways.
        def game(blob):
            info = struct.pack("<IIQQII", 0, 0xFFFFFFFF, 0, len(blob), 0xFFFFFFFF, 2) + "a".encode("utf-16le") + bytes(2)
            body = bytearray(0x1000); body[:4] = b"IVFC"; struct.pack_into("<I", body, 0x4C, 12)
            top3 = bytearray(l3); struct.pack_into("<III", top3, 0x1C, 0x28, len(info), 0x28 + len(info))
            body += top3 + info + blob; body += bytes(-len(body) % 0x200)
            top = bytearray(head); struct.pack_into("<I", top, 0x1B4, len(body) // 0x200)
            return bytes(top + body)
        size = lambda n, kind: struct.pack("<I", n << 3 | kind)
        tiles = b"".join(struct.pack("<H", v) * 64 for v in (0xF00F, 0x0F0F, 0x00FF))         # red, green, blue in RGBA4
        order = struct.pack("<6h", 0, 1, 2, -1, 1, 0)                                         # 20x16: three across, two down
        def lz(b): return size(len(b), 1) + b"".join(b"\0" + b[k:k + 8] for k in range(0, len(b), 8))
        def rle(b): return size(len(b), 4) + b"".join(bytes([len(b[k:k + 128]) - 1]) + b[k:k + 128] for k in range(0, len(b), 128))
        seen = set()
        for first, second in ((lambda b: size(len(b), 0) + b, lz), (rle, rle), (lz, rle)):
            x, y = first(order), second(tiles); x += bytes(-len(x) % 4)
            im = bytearray(0x48); im[:4] = b"IMGC"; struct.pack_into("<HHHBBBBHHH", im, 4, 0x3030, 0, 0x30, 1, 1, 1, 16, 128, 20, 16)
            struct.pack_into("<I", im, 0x1C, 0x48); struct.pack_into("<III", im, 0x34, len(x), len(x), len(y))
            (d / "l.cxi").write_bytes(game(bytes(im) + x + y + bytes(64)))
            core.process(d / "l.cxi", d / "l.zip", 1, "pixel", None)
            with zipfile.ZipFile(d / "l.zip") as z:
                n = next(n for n in z.namelist() if "tex1_16x32_" in n and "_4_mip0" in n); seen.add(n)
                q = np.asarray(Image.open(io.BytesIO(z.read(n))).convert("RGBA"))[4::8, 4::8]
        R, G, B, E = (255, 0, 0, 255), (0, 255, 0, 255), (0, 0, 255, 255), (0, 0, 0, 0)
        self.assertEqual([[tuple(int(v) for v in c) for c in row] for row in q], [[R, E], [G, G], [B, R], [E, E]])
        self.assertEqual(len(seen), 1)
        fuzz = bytearray(head + romfs)
        for k in range(300):
            b = bytearray(fuzz); 
            for p in rng.integers(0x100, len(b), 12): b[p] = rng.integers(0, 256)
            (d / "f.cxi").write_bytes(b)
            try: core.process(d / "f.cxi", d / "f.zip", 1, "pixel", None)
            except ValueError: pass


if __name__ == "__main__":
    ok = unittest.main(exit=False).result.wasSuccessful()
    core.shutdown(ENGINE)
    sys.exit(not ok)
