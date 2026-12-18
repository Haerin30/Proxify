$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectRoot = Split-Path -Parent $scriptDir
$srcFile = Join-Path $scriptDir "wasapi_capture.cpp"
$outDir = Join-Path $projectRoot "src\main\resources\natives\windows-x64"
$outExe = Join-Path $outDir "proxify-wasapi-capture.exe"

New-Item -ItemType Directory -Force -Path $outDir | Out-Null

Write-Host "Compiling Proxify Windows WASAPI Process Loopback capture helper..."
& g++ -O2 -std=c++17 `
    -static -static-libgcc -static-libstdc++ `
    "$srcFile" `
    -o "$outExe" `
    -lole32 -lavrt -lksuser -luuid

if ($LASTEXITCODE -ne 0) {
    throw "g++ compilation failed with exit code $LASTEXITCODE"
}

Write-Host "Built: $outExe ($((Get-Item $outExe).Length) bytes)"
