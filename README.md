# Texture Upscaler

Upscales game textures with AI. Give it a zip of textures or a game, and it gives back a texture
pack. On Android it can also put the pack straight into the emulator.

![Upscaling a 3DS game on a Retroid Pocket Duo: the picture before and after, with progress](docs/progress.png)

Ben 10 Omniverse (3DS) in Azahar on a Retroid Pocket Duo, without and with the upscaled textures:

![Ben 10 Omniverse side by side: original textures on the left, upscaled textures on the right](docs/ben10-compare.png)

The same game in a level, with close-ups of the health bar, the lava and the bottom screen:

![Ben 10 Omniverse lava level side by side: without the upscale on the left, with it on the right](docs/ben10-gameplay-compare.png)

| File | For |
| --- | --- |
| [TextureUpscaler.exe](https://github.com/99th-Emperor-Dev/texture-upscaler/releases/latest/download/TextureUpscaler.exe) | Windows 10/11, nothing to install |
| [TextureUpscaler.apk](https://github.com/99th-Emperor-Dev/texture-upscaler/releases/latest/download/TextureUpscaler.apk) | Android 9 or newer, 64-bit |

## Using a zip

1. Choose the zip (on Android, press **Zip file** first). On PC you can also drop it on the window, or choose a folder or one image.
2. Choose the console the game came from and the resolution you will play at.
3. Press **Upscale** and choose where to save.

The upscale amount is the smallest whole multiple of the console's picture height that reaches
the target. For 1080p: DS 6x, 3DS 5x, PS1 5x, N64 5x, PSP 4x, PS2 3x, GameCube 3x, Wii 3x.
Set it yourself with **Upscale amount**.

**File size:** on Auto, *Smaller files* makes packs about a third of the size, which also saves memory while playing.
It picks a lower amount (3DS 3x instead of 5x at 1080p), drops colour differences
too small to see, and compresses harder. An amount you set yourself is kept. On Android it is in Settings.

**Styles:** Realistic is the best for most 3D games. Anime suits cel-shaded games. Fast is much
quicker and slightly softer. Pixel art keeps hard pixels and uses no AI (default for 2D consoles).

## Using games on Android

| Your games | One game |
| --- | --- |
| ![Grid of games with their icons and consoles](docs/games.png) | ![A game's page with the Upscale and install button](docs/game.png) |

1. Press **Choose games folder** and pick the folder with your games.
2. In **Settings**, press your emulator and pick its data folder. This is needed once.
3. Tap a game, then **Upscale and install**. The app writes the pack where the emulator looks for it,
   turns on custom textures in the emulator's settings file, and keeps a copy of the old settings.

If a game already has a pack, the old one is renamed to a backup folder. A stopped job continues where it was.

| Console | Emulator | Where textures come from | Installed in |
| --- | --- | --- | --- |
| 3DS | Azahar | the game file | `load/textures/<title id>/` with `pack.json` |
| GameCube, Wii | Dolphin | recorded while you play | `Load/Textures/<game id>/` |
| PS2 | ARMSX2, NetherSX2 | recorded while you play | `textures/<serial>/replacements/` |
| PS1 | DuckStation | recorded while you play | `textures/<serial>/replacements/` |
| PSP | PPSSPP | recorded while you play | `PSP/TEXTURES/<game id>/` |

Emulators find a texture by a code they calculate. For 3DS that code can be worked out from the game
file. For the others it depends on what the game does while running, or has not been built here, so the
emulator records the textures: open the game's page, turn on recording, play for a while, come back.

3DS games must be decrypted (.3ds, .cci, .cxi, .cia, .app, or Azahar's compressed .zcci, .zcxi, .zcia). Textures packed in a format the app does not
know are missed. Against three existing packs it found 99%, 87% and 67% of their textures.
Recognised disc files: .iso, .bin, .img, .cso, .gcm, .rvz, .wia, .wbfs, .ciso, .chd. DS and GBA games are not
listed: none of these emulators loads texture packs for them.

If a game has no folder in the emulator yet, it is made when you upscale that game. Nothing is made or moved
when no textures are found.

**Two screens** (AYN Thor, Retroid Pocket Duo and similar): progress is on the main screen and the games are on the
other. **Swap screens** changes them round, and Settings can turn the second screen off.

On PC, choose a 3DS game instead of a zip, then unzip the result into Azahar's `load\textures` folder.

## What it takes care of

- Tiling textures (floors, walls) stay seamless.
- Transparent edges get no dark outline, and alpha never leaves its original range (PS2 uses 0-128).
- Colours are corrected back to the original after the AI pass.
- Files that are not images are copied unchanged.
- Auto mode times the GPU against the CPU and uses the faster one. A GPU that gives wrong pictures is not used.

## Custom Adreno (Turnip) drivers on Android

On a Snapdragon phone, press **Add Adreno driver** and choose a driver zip, the same kind that
Android emulators use (it contains `meta.json`). Then press **Test all and use the fastest**.
If a driver crashes, only the worker stops and the app tells you.

## Limits

- PNG, TGA, BMP, JPG and WebP keep their format. DDS and TIFF are read on PC only and saved as PNG.
- Largest output side: 8192 on PC, 4096 on Android. Bigger textures get a smaller multiple, and are listed.
- Zips with a password are not supported.
- Android's WebP writer blanks the colour of fully transparent pixels.

## Building

Work files go to `%USERPROFILE%\upscaler-build`, outside Drive. It needs:

- `venv\` : Python 3.13 with `pc/requirements.txt`
- `ncnn-android\` : unzipped `ncnn-20261020-android-vulkan.zip` from github.com/Tencent/ncnn
- `libchdr\` : the source from github.com/rtissera/libchdr (`tests`, `docs` and `contrib` are not needed)
- `libadrenotools\` : `git clone --recursive https://github.com/bylaws/libadrenotools`

The PC build also needs the Visual Studio C++ tools, for `extractor/build.ps1`.

Then run `pc/build.ps1` and `android/build.ps1`. Tests: `python pc/tests/test_core.py`.
The APK is signed with this PC's debug key. An update must be signed with the same key.

`extractor/` finds textures in 3DS games and is used by both apps. The emulator folder rules are in
`Emulators.kt`.

`shared/` holds the presets and AI models both apps use. `pc/core.py` and
`android/app/src/main/cpp` do the same image maths, so change them together.

## Credits

Real-ESRGAN models (BSD-3), ncnn (BSD-3), libadrenotools (BSD-2), CityHash (MIT), libchdr (BSD-3),
zstd (BSD-3), LZMA SDK (public domain), miniz (MIT), dr_flac (public domain).
