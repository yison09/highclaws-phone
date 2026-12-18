# Build HighClaws Phone on Windows: Go AAR + Android APK
# Usage: powershell -ExecutionPolicy Bypass -File scripts\build.ps1 [-SkipAar] [-SkipApk]
param([switch]$SkipAar, [switch]$SkipApk)
$ErrorActionPreference = "Continue"
$root = Split-Path -Parent $PSScriptRoot
# AGP/AIDL fail on non-ASCII project paths on Windows: build through an ASCII junction.
if ($root -match '[^\x00-\x7F]') {
  $link = "C:\hcphone"
  if (-not (Test-Path $link)) { New-Item -ItemType Junction -Path $link -Target $root | Out-Null }
  $args2 = @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", (Join-Path $link "scripts\build.ps1"))
  if ($SkipAar) { $args2 += "-SkipAar" }
  if ($SkipApk) { $args2 += "-SkipApk" }
  & powershell @args2
  exit $LASTEXITCODE
}
$tools = Join-Path $root ".tools"
$sdk = Join-Path $tools "android-sdk"
$env:JAVA_HOME = Join-Path $tools "jdk"
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk
$env:PATH = "$($env:JAVA_HOME)\bin;$sdk\cmdline-tools\latest\bin;$tools\go\bin;$tools\gradle\bin;$env:USERPROFILE\go\bin;$env:PATH"

function Log($m) { Write-Output ("[{0}] {1}" -f (Get-Date -Format "HH:mm:ss"), $m) }

if (-not $SkipAar) {
  Log "gomobile bind -> android/app/libs/hcnode.aar"
  $aar = Join-Path $root "android\app\libs\hcnode.aar"
  Push-Location (Join-Path $root "node")
  # -ldflags "-s -w": strip the Go symbol table + DWARF out of libgojni.so
  # (AGP's own strip step fails on it; 26.4 MB -> 13.5 MB). -trimpath: shorten
  # embedded paths (~40 KB) and make stack traces path-independent.
  & "$env:USERPROFILE\go\bin\gomobile.exe" bind -target=android/arm64 -androidapi 30 -tags with_utls -ldflags "-s -w" -trimpath -o "$aar" . 2>&1 | ForEach-Object { Write-Output $_ }
  $code = $LASTEXITCODE
  Pop-Location
  if ($code -ne 0) { throw "gomobile bind failed ($code)" }
  Log ("aar: " + (Get-Item $aar).Length + " bytes")

  # Safety net: if the .so is still unstripped (e.g. the ldflags flag was
  # dropped or a gomobile upgrade ignores it), strip it with the NDK
  # llvm-strip and repack the AAR. Skipped when stripping saves less than 1 MB,
  # so the normal ldflags path leaves the AAR untouched.
  $ndkStrip = Get-ChildItem (Join-Path $sdk "ndk\*\toolchains\llvm\prebuilt\*\bin\llvm-strip.exe") -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName
  if ($ndkStrip) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $tmpAar = Join-Path ([IO.Path]::GetTempPath()) ("hcnode-aar-" + [Guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Path $tmpAar | Out-Null
    try {
      $ex = Join-Path $tmpAar "src"
      [IO.Compression.ZipFile]::ExtractToDirectory($aar, $ex)
      $before = 0; $after = 0
      Get-ChildItem $ex -Recurse -Filter "libgojni.so" | ForEach-Object {
        $b = $_.Length
        & $ndkStrip --strip-unneeded $_.FullName | Out-Null
        $before += $b; $after += $_.Length
      }
      if ($before -gt 0 -and ($before - $after) -gt 1MB) {
        Log ("post-stripping libgojni.so: $before -> $after bytes")
        $new = "$aar.new"
        if (Test-Path $new) { Remove-Item $new -Force }
        $zip = [IO.Compression.ZipFile]::Open($new, [IO.Compression.ZipArchiveMode]::Create)
        try {
          $files = Get-ChildItem $ex -Recurse -File | ForEach-Object { @{ path = $_.FullName; rel = $_.FullName.Substring($ex.Length + 1).Replace("\", "/") } }
          # AndroidManifest.xml must be the first entry of an AAR.
          $ordered = @($files | Where-Object { $_.rel -eq "AndroidManifest.xml" }) + @($files | Where-Object { $_.rel -like "jni/*" }) + @($files | Where-Object { $_.rel -ne "AndroidManifest.xml" -and $_.rel -notlike "jni/*" })
          foreach ($f in $ordered) {
            [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $f.path, $f.rel, [IO.Compression.CompressionLevel]::Optimal) | Out-Null
          }
        } finally { $zip.Dispose() }
        Move-Item $new $aar -Force
        Log ("aar post-strip: " + (Get-Item $aar).Length + " bytes")
      }
    } finally {
      Remove-Item $tmpAar -Recurse -Force -ErrorAction SilentlyContinue
    }
  } else {
    Log "ndk llvm-strip not found; skip AAR post-strip"
  }
}

if (-not $SkipApk) {
  Log "gradle assembleRelease"
  Push-Location (Join-Path $root "android")
  & gradle assembleRelease --no-daemon --console=plain 2>&1 | ForEach-Object { Write-Output $_ }
  $code = $LASTEXITCODE
  Pop-Location
  if ($code -ne 0) { throw "gradle failed with exit code $code" }
  Log ("apk: " + (Get-ChildItem "$root\android\app\build\outputs\apk\release\*.apk" | Select-Object -ExpandProperty FullName))
}
Log "BUILD DONE"
