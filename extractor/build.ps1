# Builds extract.dll for the PC app into %USERPROFILE%\upscaler-build\dll
$ErrorActionPreference = 'Stop'
$out = "$env:USERPROFILE\upscaler-build\dll"; New-Item -ItemType Directory -Force $out | Out-Null
$vc = Get-ChildItem "C:\Program Files*\Microsoft Visual Studio\*\*\VC\Auxiliary\Build\vcvars64.bat" | Select-Object -First 1
$deps = "$env:USERPROFILE\upscaler-build\libchdr\deps"; $zstd = "$deps\zstd-1.6.0"; $miniz = "$deps\miniz-3.1.2"
if (-not (Test-Path "$zstd\zstddeclib.c")) { throw 'zstd is missing. See Building in README.md' }
if (-not $vc) { throw 'Visual Studio C++ tools are missing' }
Set-Content "$out\b.cmd" "@call `"$($vc.FullName)`" >nul`r`n@cd /d `"$out`"`r`n@cl /nologo /O2 /DNDEBUG /EHsc /std:c++17 /utf-8 /MT /LD /I `"$zstd`" /I `"$miniz`" `"$PSScriptRoot\extract.cpp`" `"$PSScriptRoot\cityhash.cpp`" `"$zstd\zstddeclib.c`" `"$miniz\miniz.c`" /Fe:extract.dll"
& cmd /c "$out\b.cmd"
if ($LASTEXITCODE) { throw 'The extractor did not compile' }
