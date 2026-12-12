param(
    [double]$MaxHours = 6.0,
    [switch]$Resume,
    [switch]$Smoke
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
Set-Location $Root

# Locate JDK 17 (PATH or Eclipse Adoptium default install dir)
$Javac = Get-Command javac -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
$Java  = Get-Command java  -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
if (-not $Javac -or -not $Java) {
    $JdkDir = Get-ChildItem "C:\Program Files\Eclipse Adoptium" -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
    if ($JdkDir) {
        $Javac = Join-Path $JdkDir "bin\javac.exe"
        $Java  = Join-Path $JdkDir "bin\java.exe"
    }
}
if (-not $Javac -or -not (Test-Path $Javac)) {
    throw "JDK 17 not found. Install Eclipse Temurin JDK 17 first."
}

# Prevent Windows from sleeping while training
$SleepHelper = @"
using System;
using System.Runtime.InteropServices;
public static class PowerKeepAwake {
    [DllImport("kernel32.dll", SetLastError = true)]
    public static extern uint SetThreadExecutionState(uint esFlags);
    public const uint ES_CONTINUOUS = 0x80000000;
    public const uint ES_SYSTEM_REQUIRED = 0x00000001;
}
"@
Add-Type -TypeDefinition $SleepHelper -ErrorAction SilentlyContinue
[PowerKeepAwake]::SetThreadExecutionState([PowerKeepAwake]::ES_CONTINUOUS -bor [PowerKeepAwake]::ES_SYSTEM_REQUIRED) | Out-Null

try {
    $OutDir = Join-Path $Root "java-trainer\build"
    if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Force -Path $OutDir | Out-Null }

    Write-Host "=== [1/3] Compiling Java 17 solver + simulator + marathon trainer ===" -ForegroundColor Cyan
    & $Javac -encoding UTF-8 -d $OutDir `
        "android-app\src\com\blockblast\bot\SolverWeights.java" `
        "android-app\src\com\blockblast\bot\WeightSet.java" `
        "android-app\src\com\blockblast\bot\V9Weights.java" `
        "android-app\src\com\blockblast\bot\V9WeightSet.java" `
        "android-app\src\com\blockblast\bot\BlockBlastSolver.java" `
        "android-app\src\com\blockblast\bot\DeviceCalibration.java" `
        "android-app\src\com\blockblast\bot\BoardVision.java" `
        "android-app\src\com\blockblast\bot\SyncMonitor.java" `
        "android-app\tests\SolverParityTest.java" `
        "java-trainer\LibtaskSimulator.java" `
        "java-trainer\LibtaskSimulatorParityTest.java" `
        "java-trainer\JavaMarathonTrainer.java"
    if ($LASTEXITCODE -ne 0) { throw "javac compilation failed!" }

    Write-Host "=== [2/3] Running SolverParityTest & LibtaskSimulatorParityTest ===" -ForegroundColor Cyan
    & $Java -cp $OutDir com.blockblast.bot.SolverParityTest
    if ($LASTEXITCODE -ne 0) { throw "SolverParityTest failed!" }
    & $Java -cp $OutDir com.blockblast.bot.LibtaskSimulatorParityTest
    if ($LASTEXITCODE -ne 0) { throw "LibtaskSimulatorParityTest failed!" }

    Write-Host "=== [3/3] Starting Java 17 Marathon Trainer ===" -ForegroundColor Green
    $JavaArgs = @("-server", "-Xmx4G", "-cp", $OutDir, "com.blockblast.bot.JavaMarathonTrainer", "--root", $Root, "--max-hours", "$MaxHours")
    if ($Resume) { $JavaArgs += "--resume" }
    if ($Smoke)  { $JavaArgs += "--smoke" }
    & $Java @JavaArgs
} finally {
    [PowerKeepAwake]::SetThreadExecutionState([PowerKeepAwake]::ES_CONTINUOUS) | Out-Null
}
