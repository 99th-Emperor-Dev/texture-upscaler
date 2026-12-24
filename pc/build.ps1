# Builds release\TextureUpscaler.exe. Work files stay on C: so Drive does not sync them.
param([string]$Python = "$env:USERPROFILE\upscaler-build\venv\Scripts\python.exe")
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot; $root = Split-Path $here
$work = "$env:USERPROFILE\upscaler-build\pyi"
& "$root\extractor\build.ps1"
$libs = "$(Split-Path (Split-Path $Python))\Lib\site-packages\ncnn.libs"   # DLLs PyInstaller does not find itself
& $Python -m PyInstaller --noconfirm --clean --onefile --windowed --name TextureUpscaler `
    --paths $here --add-data "$root\shared;shared" --collect-all tkinterdnd2 --collect-all ncnn --add-binary "$libs\*.dll;ncnn.libs" --add-binary "$env:USERPROFILE\upscaler-build\dll\extract.dll;." `
    --exclude-module torch --workpath $work --specpath $work --distpath "$work\dist" "$here\app.py"
if ($LASTEXITCODE) { throw "PyInstaller failed" }
# Build on C: and copy once: building straight into Drive can leave a cut-off file.
$from = "$work\dist\TextureUpscaler.exe"; $to = "$root\release\TextureUpscaler.exe"
New-Item -ItemType Directory -Force "$root\release" | Out-Null
Copy-Item $from $to -Force
if ((Get-FileHash $from).Hash -ne (Get-FileHash $to).Hash) { throw "The copy in release is damaged" }
