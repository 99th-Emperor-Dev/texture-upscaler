# Builds release\TextureUpscaler.apk. Work files stay on C: so Drive does not sync them.
$ErrorActionPreference = 'Stop'
$out = "$env:USERPROFILE\upscaler-build\android"
if (-not $env:ANDROID_HOME) { $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk" }
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
$gradle = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-9.6.0-bin\*\gradle-9.6.0\bin\gradle.bat" | Select-Object -First 1
if (-not $gradle) { throw 'Gradle 9.6.0 is missing. Open this folder once in Android Studio to get it.' }
& $gradle.FullName -p $PSScriptRoot --project-cache-dir "$out\gradle-cache" --console=plain assembleRelease
if ($LASTEXITCODE) { throw 'The Android build failed' }
New-Item -ItemType Directory -Force "$PSScriptRoot\..\release" | Out-Null
$from = "$out\app\outputs\apk\release\app-release.apk"; $to = "$PSScriptRoot\..\release\TextureUpscaler.apk"
Copy-Item $from $to -Force
if ((Get-FileHash $from).Hash -ne (Get-FileHash $to).Hash) { throw 'The copy in release is damaged' }
