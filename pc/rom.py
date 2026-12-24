"""Takes the textures out of a decrypted 3DS game, named the way Azahar looks for them."""
import ctypes as C
import json
import os
import re
import sys
import tempfile
import zlib
from pathlib import Path

import numpy as np

EXTS = {".3ds", ".cci", ".cxi", ".cia", ".app", ".zcci", ".zcxi", ".zcia"}


class Info(C.Structure):
    _fields_ = [("id", C.c_char * 17), ("name", C.c_char * 384), ("icon", C.c_ubyte * (48 * 48 * 4)), ("has_icon", C.c_int32)]


TEXTURE = C.CFUNCTYPE(C.c_int, C.c_void_p, C.c_char_p, C.c_int, C.c_int, C.POINTER(C.c_ubyte))
PROGRESS = C.CFUNCTYPE(C.c_int, C.c_void_p, C.c_int, C.c_int)


def _dll():
    base = getattr(sys, "_MEIPASS", None)
    p = Path(base) / "extract.dll" if base else Path(os.environ["USERPROFILE"]) / "upscaler-build/dll/extract.dll"
    d = C.CDLL(str(p))
    d.tx_error.restype = C.c_char_p
    return d


def read(path, status=lambda s: None, stopped=lambda: False):
    """Same shape as core.read_source. Readers return (rgba, has_alpha), or bytes for pack.json."""
    d, raw = _dll(), str(path).encode("utf-8")
    info = Info()
    code = d.tx_info(raw, C.byref(info))
    if code:
        raise ValueError(d.tx_error(code).decode())
    folder, title = info.id.decode(), " ".join(info.name.decode("utf-8", "replace").split())
    # Big games hold more pictures than memory does, so they wait in a temporary file.
    store = tempfile.TemporaryFile()
    entries, failed = [], []

    def reader(at, size, w, h):
        def get():
            store.seek(at)
            a = np.frombuffer(zlib.decompress(store.read(size)), np.uint8).reshape(h, w, 4)
            return a, bool((a[..., 3] != 255).any())
        return get

    def texture(_, name, w, h, data):
        try:
            z = zlib.compress(C.string_at(data, w * h * 4), 1)
            at = store.tell()
            store.write(z)
            entries.append((f"{folder}/{name.decode()}", reader(at, len(z), w, h)))
            return 1
        except Exception as exc:                 # an exception cannot cross the C code
            failed.append(exc)
            return 0

    def progress(_, percent, found):
        status(f"Looking for textures in {title or 'the game'}: {percent}%, {found} found")
        return 0 if stopped() or failed else 1

    try:
        code = d.tx_extract(raw, TEXTURE(texture), PROGRESS(progress), None)
        if failed:
            raise failed[0]
        if code and not stopped():
            raise ValueError(d.tx_error(code).decode())
        if not entries and not stopped():
            raise ValueError("No textures in a known format were found in this game.")
    except BaseException:
        store.close()
        raise
    pack = {"author": "Texture Upscaler", "version": "1.0", "description": f"Upscaled textures for {title}",
            "options": {"skip_mipmap": True, "flip_png_files": True, "use_new_hash": True}, "textures": {}}
    entries.append((f"{folder}/pack.json", lambda: json.dumps(pack, indent=2, ensure_ascii=False).encode("utf-8")))
    return entries, store.close
