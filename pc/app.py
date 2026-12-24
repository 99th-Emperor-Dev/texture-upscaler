"""Texture Upscaler for Windows."""
import os
import queue
import sys
import threading
import time
import traceback
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, ttk

from PIL import Image, ImageTk

import core

try:
    from tkinterdnd2 import DND_FILES, TkinterDnD
except ImportError:
    TkinterDnD = None

BG, CARD, LINE, TEXT, DIM, ACCENT = "#15171c", "#1e2128", "#343946", "#eceef2", "#9aa1ae", "#4f8cff"
P = core.PRESETS


class App:
    def __init__(self, root):
        self.root, self.q = root, queue.Queue()
        self.src = self.dst = None
        self.engine, self.engine_key = None, None
        self.cancel = threading.Event()
        self.worker = None
        self.closing = False
        root.title("Texture Upscaler")
        root.configure(bg=BG)
        root.minsize(720, 640)
        self.styles()
        self.build()
        self.update_scale()
        root.protocol("WM_DELETE_WINDOW", self.close)
        root.after(50, self.poll)

    def styles(self):
        s = ttk.Style(self.root)
        s.theme_use("clam")
        s.configure(".", background=BG, foreground=TEXT, font=("Segoe UI", 10), bordercolor=LINE,
                    lightcolor=CARD, darkcolor=CARD, fieldbackground=CARD, troughcolor=CARD)
        s.configure("Dim.TLabel", foreground=DIM)
        s.configure("H.TLabel", font=("Segoe UI Semibold", 18))
        s.configure("TButton", background=CARD, padding=(14, 8))
        s.map("TButton", background=[("disabled", BG), ("active", LINE)], foreground=[("disabled", DIM)])
        s.configure("Go.TButton", background=ACCENT, foreground="#0b1020", font=("Segoe UI Semibold", 11))
        s.map("Go.TButton", background=[("disabled", LINE), ("active", "#78a7ff")])
        s.configure("TCombobox", arrowcolor=TEXT, padding=6)
        s.map("TCombobox", fieldbackground=[("readonly", CARD)], foreground=[("disabled", DIM), ("readonly", TEXT)],
              selectbackground=[("readonly", CARD)], selectforeground=[("readonly", TEXT)])
        s.configure("Horizontal.TProgressbar", background=ACCENT)
        for k, v in (("background", CARD), ("foreground", TEXT), ("selectBackground", ACCENT)):
            self.root.option_add(f"*TCombobox*Listbox.{k}", v)

    def build(self):
        f = ttk.Frame(self.root, padding=20)
        f.pack(fill="both", expand=True)
        f.columnconfigure((0, 1), weight=1, uniform="c")
        ttk.Label(f, text="Texture Upscaler", style="H.TLabel").grid(row=0, column=0, columnspan=2, sticky="w")

        self.drop = tk.Label(f, bg=CARD, fg=TEXT, font=("Segoe UI", 11), height=4, cursor="hand2",
                             highlightthickness=1, highlightbackground=LINE, wraplength=620,
                             text="Drop a zip of textures or a 3DS game here, or click to choose one")
        self.drop.grid(row=1, column=0, columnspan=2, sticky="ew", pady=(14, 6))
        self.drop.bind("<Button-1>", lambda e: self.choose_zip())
        if TkinterDnD:
            self.drop.drop_target_register(DND_FILES)
            self.drop.dnd_bind("<<Drop>>", self.dropped)
        self.folder_btn = ttk.Button(f, text="Choose a folder instead", command=self.choose_folder)
        self.folder_btn.grid(row=2, column=0, sticky="w", pady=(0, 10))

        def combo(row, col, label, values, current, cmd=None):
            box = ttk.Frame(f)
            box.grid(row=row, column=col, sticky="ew", padx=(0, 8) if col == 0 else (8, 0), pady=6)
            ttk.Label(box, text=label, style="Dim.TLabel").pack(anchor="w")
            c = ttk.Combobox(box, values=values, state="readonly")
            c.current(current)
            c.pack(fill="x", pady=(3, 0))
            c.bind("<<ComboboxSelected>>", lambda e: (c.selection_clear(), cmd and cmd()))
            return c

        targets = [t["name"] for t in P["targets"]]
        self.console = combo(3, 0, "Original console", [c["name"] for c in P["consoles"]], 0, self.console_changed)
        self.target = combo(3, 1, "Game will be shown at", targets, targets.index(P["default_target"]), self.update_scale)
        self.style = combo(4, 0, "Texture style", [s["name"] for s in P["styles"]], 0)
        self.scale = combo(4, 1, "Upscale amount", ["Auto"] + [f"{n}x" for n in (2, 3, 4, 5, 6, 8, 10, 12)], 0, self.update_scale)
        self.gpus = core.list_gpus()
        self.device = combo(5, 0, "Run on", ["Auto (fastest)"] + [n for _, n in self.gpus] + ["CPU"], 0)
        self.size = combo(5, 1, "File size", ["Best quality", "Smaller files"], 0, self.update_scale)
        self.info = ttk.Label(f, style="Dim.TLabel", wraplength=660, justify="left")
        self.info.grid(row=6, column=0, columnspan=2, sticky="w", pady=(8, 0))

        self.go = ttk.Button(f, text="Upscale", style="Go.TButton", command=self.start)
        self.go.grid(row=7, column=0, sticky="ew", padx=(0, 8), pady=(12, 8))
        self.show = ttk.Button(f, text="Show output file", command=self.reveal, state="disabled")
        self.show.grid(row=7, column=1, sticky="ew", padx=(8, 0), pady=(12, 8))
        self.bar = ttk.Progressbar(f)
        self.bar.grid(row=8, column=0, columnspan=2, sticky="ew")
        self.status = ttk.Label(f, text="Ready", wraplength=660, justify="left")
        self.status.grid(row=9, column=0, columnspan=2, sticky="w", pady=6)

        self.before, self.after = (tk.Label(f, bg=BG, fg=DIM, compound="bottom", font=("Segoe UI", 9)) for _ in "ab")
        self.before.grid(row=10, column=0)
        self.after.grid(row=10, column=1)
        f.rowconfigure(10, weight=1, minsize=230)

    # ---- choices
    def pick(self, combo, key):
        return P[key][combo.current()]

    def small(self):
        return self.size.current() == 1

    def get_scale(self):
        if self.scale.current() == 0:
            return core.auto_scale(self.pick(self.console, "consoles")["height"],
                                   self.pick(self.target, "targets")["height"], self.small())
        return int(self.scale.get()[:-1])

    def console_changed(self):
        want = self.pick(self.console, "consoles")["style"]
        self.style.current([s["id"] for s in P["styles"]].index(want))
        self.update_scale()

    def update_scale(self):
        n = self.get_scale()
        self.info["text"] = f"Each texture becomes {n}x wider and taller: 64x64 becomes {64 * n}x{64 * n}."

    def choose_zip(self):
        if not self.running():
            p = filedialog.askopenfilename(title="Choose textures", filetypes=[
                ("Zip files and 3DS games", " ".join(["*.zip"] + ["*" + e for e in sorted(core.rom.EXTS)])), ("Images", " ".join("*" + e for e in sorted(core.IMAGE_EXTS))), ("All files", "*.*")])
            self.set_src(p)

    def choose_folder(self):
        self.set_src(filedialog.askdirectory(title="Choose a folder of textures"))

    def dropped(self, e):
        if not self.running():
            self.set_src(self.root.tk.splitlist(e.data)[0])

    def set_src(self, p):
        if p:
            self.src = Path(p)
            self.drop["text"] = f"{self.src.name}\n{self.src.parent}"
            self.status["text"] = "Ready"
            if self.src.suffix.lower() in core.rom.EXTS:
                self.console.current([c["id"] for c in P["consoles"]].index("3ds"))
                self.console_changed()

    # ---- job
    def running(self):
        return self.worker is not None and self.worker.is_alive()

    def start(self):
        if self.running():
            self.cancel.set()
            self.go.configure(text="Stopping...", state="disabled")
            return
        if not self.src:
            self.choose_zip()
            if not self.src:
                return
        scale = self.get_scale()
        dst = filedialog.asksaveasfilename(title="Save the upscaled zip as", defaultextension=".zip",
                                           filetypes=[("Zip files", "*.zip")], initialdir=self.src.parent,
                                           initialfile=f"{self.src.stem if self.src.is_file() else self.src.name}_{scale}x.zip")
        if not dst:
            return
        self.dst = Path(dst)
        i = self.device.current()
        device = "auto" if i == 0 else -1 if i > len(self.gpus) else self.gpus[i - 1][0]
        self.cancel.clear()
        self.controls(False)
        self.bar.configure(value=0, maximum=1)
        self.worker = threading.Thread(target=self.job, daemon=True, args=(
            self.src, self.dst, scale, self.pick(self.style, "styles")["id"], device, self.small()))
        self.worker.start()

    def controls(self, on):
        for c in (self.console, self.target, self.style, self.scale, self.device, self.size):
            c["state"] = "readonly" if on else "disabled"
        self.folder_btn["state"] = "normal" if on else "disabled"
        self.show["state"] = "normal" if on and self.dst and self.dst.exists() else "disabled"
        self.go.configure(text="Upscale" if on else "Cancel", state="normal")

    def job(self, src, dst, scale, style, device, small):
        try:
            if style != "pixel" and self.engine_key != device:
                self.q.put(("status", "Finding the fastest processor..."))
                self.engine = core.pick_engine(device, lambda s: self.q.put(("status", s)))
                self.engine_key = device
            t0, last = time.time(), [0.0]

            def progress(done, total, name, before, after):
                pics = None
                if before is not None and time.time() - last[0] > .4:
                    last[0] = time.time()
                    pics = [self.thumb(before, True), self.thumb(after, False)]
                self.q.put(("progress", done, total, name, time.time() - t0, pics))

            r = core.process(src, dst, scale, style, self.engine, progress, self.cancel, lambda s: self.q.put(("status", s)), small)
            r["rom"] = src.suffix.lower() in core.rom.EXTS
            self.q.put(("done", r, time.time() - t0))
        except core.Cancelled:
            self.q.put(("end", "Cancelled. No file was saved."))
        except Exception as exc:
            traceback.print_exc()
            self.q.put(("error", str(exc) or type(exc).__name__))

    @staticmethod
    def thumb(rgba, small):
        im = Image.fromarray(rgba)
        k = min(220 / im.width, 220 / im.height)
        im = im.resize((max(1, round(im.width * k)), max(1, round(im.height * k))),
                       Image.Resampling.NEAREST if small else Image.Resampling.LANCZOS)
        base = Image.new("RGBA", im.size, "#2a2e38")
        return Image.alpha_composite(base, im), f"{rgba.shape[1]}x{rgba.shape[0]}"

    def poll(self):
        try:
            while True:
                m = self.q.get_nowait()
                if m[0] == "status":
                    self.status["text"] = m[1]
                elif m[0] == "progress":
                    _, done, total, name, secs, pics = m
                    self.bar.configure(value=done, maximum=total)
                    left = secs / done * (total - done)
                    self.status["text"] = f"{done} of {total}, about {self.clock(left)} left\n{name}"
                    if pics:
                        for lab, (im, size), title in zip((self.before, self.after), pics, ("Before", "After")):
                            lab.photo = ImageTk.PhotoImage(im)
                            lab.configure(image=lab.photo, text=f"{title} {size}")
                elif m[0] == "done":
                    r = m[1]
                    text = f"Done in {self.clock(m[2])}. {r['upscaled']} upscaled, {r['copied']} other files copied."
                    if r["rom"]:
                        text = (f"Done in {self.clock(m[2])}. {r['upscaled']} upscaled. To use them, unzip into Azahar's "
                                "load\\textures folder and turn on Custom Textures in its graphics settings.")
                    if r["problems"]:
                        text += f" {len(r['problems'])} need a look."
                        shown = "\n".join(r["problems"][:15])
                        more = len(r["problems"]) - 15
                        self.controls(True)
                        messagebox.showwarning("Some files need a look", shown + (f"\n...and {more} more" if more > 0 else ""))
                    self.status["text"] = text
                    self.controls(True)
                else:
                    self.status["text"] = m[1] if m[0] == "end" else "Stopped: " + m[1]
                    self.controls(True)
                    if m[0] == "error":
                        messagebox.showerror("Could not finish", m[1])
        except queue.Empty:
            pass
        if self.closing and not self.running():
            core.shutdown(self.engine)
            self.root.destroy()
            return
        self.root.after(50, self.poll)

    @staticmethod
    def clock(s):
        s = int(s + .5)
        return f"{s // 3600}h {s % 3600 // 60}m" if s >= 3600 else f"{s // 60}m {s % 60}s" if s >= 60 else f"{s}s"

    def reveal(self):
        if self.dst and self.dst.exists():
            import subprocess
            subprocess.Popen(f'explorer /select,"{self.dst}"')

    def close(self):
        self.closing = True
        self.cancel.set()
        self.root.withdraw()


def main():
    if len(sys.argv) > 1 and sys.argv[1] == "--cli":
        return cli(sys.argv[2:])
    if os.name == "nt":
        import ctypes
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    root = TkinterDnD.Tk() if TkinterDnD else tk.Tk()
    root.tk.call("tk", "scaling", root.winfo_fpixels("1i") / 72)
    App(root)
    root.mainloop()


def cli(args):
    """--cli in.zip out.zip console [target] [style] [auto|cpu|gpu number] [small]"""
    src, dst, console, *rest = args
    target, style, device, size = (rest + [None] * 4)[:4]
    small = size == "small"
    c = next(c for c in P["consoles"] if c["id"] == console)
    t = next(t for t in P["targets"] if t["name"] == (target or P["default_target"]))
    device = {"auto": "auto", None: "auto", "cpu": -1}.get(device, device)
    engine = core.pick_engine(device if device == "auto" else int(device), print)
    r = core.process(src, dst, core.auto_scale(c["height"], t["height"], small), style or c["style"], engine, small=small)
    print(r)
    core.shutdown(engine)


if __name__ == "__main__":
    main()
