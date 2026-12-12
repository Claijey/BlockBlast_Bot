# Universal Android APK build script for Windows PowerShell
$ErrorActionPreference = "Stop"

$ProjectDir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $ProjectDir

# Auto-discover Android SDK
$SdkCandidates = @(
    $env:ANDROID_SDK_ROOT,
    $env:ANDROID_HOME,
    (Join-Path $env:LOCALAPPDATA "Android\Sdk")
) | Where-Object { $_ -and (Test-Path $_) }

if (-not $SdkCandidates) {
    throw "Android SDK not found. Set ANDROID_HOME or install Android SDK (or use GitHub Actions CI)."
}
$SdkRoot = $SdkCandidates[0]

$PlatformJar = Get-ChildItem -Path (Join-Path $SdkRoot "platforms") -Filter "android.jar" -Recurse |
    Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
$BuildToolsDir = Get-ChildItem -Path (Join-Path $SdkRoot "build-tools") -Directory |
    Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName

if (-not $PlatformJar -or -not $BuildToolsDir) {
    throw "Could not locate android.jar or build-tools inside $SdkRoot"
}

$Aapt = Join-Path $BuildToolsDir "aapt.exe"
$D8 = Join-Path $BuildToolsDir "d8.bat"
$Zipalign = Join-Path $BuildToolsDir "zipalign.exe"
$Apksigner = Join-Path $BuildToolsDir "apksigner.bat"

Write-Host "=== [1/7] Cleaning build directory ==="
if (Test-Path "build") { Remove-Item -Recurse -Force "build" }
New-Item -ItemType Directory -Force -Path "build\gen","build\obj","build\dex","build\apk" | Out-Null

Write-Host "=== [2/7] Generating R.java (aapt) ==="
& $Aapt package -f -m -J build\gen -M AndroidManifest.xml -S res -I $PlatformJar

Write-Host "=== [3/7] Compiling Java sources (javac) ==="
$JavaFiles = Get-ChildItem -Path build\gen, src -Filter "*.java" -Recurse | Select-Object -ExpandProperty FullName
javac -encoding UTF-8 -source 1.8 -target 1.8 -cp "$PlatformJar;build\gen" -d build\obj $JavaFiles

Write-Host "=== [4/7] Converting bytecode to DEX (d8) ==="
$ClassFiles = Get-ChildItem -Path build\obj -Filter "*.class" -Recurse | Select-Object -ExpandProperty FullName
& $D8 --min-api 30 --output build\dex --lib $PlatformJar $ClassFiles

Write-Host "=== [5/7] Packaging unsigned APK (aapt) ==="
& $Aapt package -f -M AndroidManifest.xml -S res -A assets -I $PlatformJar -F build\apk\BlockBlastBot.unsigned.apk
Push-Location build\dex
& $Aapt add (Join-Path $ProjectDir "build\apk\BlockBlastBot.unsigned.apk") classes.dex
Pop-Location

Write-Host "=== [6/7] Aligning APK (zipalign) ==="
& $Zipalign -f -p 4 build\apk\BlockBlastBot.unsigned.apk build\apk\BlockBlastBot.aligned.apk

Write-Host "=== [7/7] Signing & verifying APK (apksigner) ==="
if (-not (Test-Path "debug.keystore")) {
    keytool -genkeypair -v -keystore debug.keystore -storepass android -alias androiddebugkey `
        -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=BlockBlastBot, O=BlockBlast, C=TR"
}
& $Apksigner sign --ks debug.keystore --ks-pass pass:android --ks-key-alias androiddebugkey `
    --out BlockBlastBot.apk build\apk\BlockBlastBot.aligned.apk
& $Apksigner verify --verbose BlockBlastBot.apk

Write-Host "SUCCESS: $(Join-Path $ProjectDir 'BlockBlastBot.apk')"
