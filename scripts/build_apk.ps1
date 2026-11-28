# Build the AndroidMcpBridge debug APK.
#
#   pwsh scripts/build_apk.ps1
#   pwsh scripts/build_apk.ps1 -ProxyHost 127.0.0.1 -ProxyPort 7890   # first build behind a proxy
#
# Requires: JDK 17+ (set JAVA_HOME or let the script find one), Android SDK with platform-tools.
param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$ProxyHost = "",
    [int]$ProxyPort = 7890
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$project = Join-Path $root "android"
$apk = Join-Path $project "app\build\outputs\apk\debug\app-debug.apk"

if (-not $JavaHome) {
    $candidates = @(
        "C:\Program Files\Java\latest\jdk-21",
        "C:\Program Files\Java\latest\jdk-17",
        "C:\Program Files\Android\Android Studio\jbr"
    ) | Where-Object { Test-Path $_ }
    if ($candidates) { $JavaHome = $candidates[0] }
}
if (-not $JavaHome) {
    throw "JAVA_HOME is not set and no JDK was found. Install JDK 17+ or pass -JavaHome."
}
$env:JAVA_HOME = $JavaHome

if (-not $env:ANDROID_HOME -and -not (Test-Path (Join-Path $project "local.properties"))) {
    throw "Set ANDROID_HOME or create android/local.properties with sdk.dir=..."
}

$gradleArgs = @("assembleDebug", "--console=plain")
if ($ProxyHost) {
    $env:GRADLE_OPTS = "-Dhttps.proxyHost=$ProxyHost -Dhttps.proxyPort=$ProxyPort -Dhttp.proxyHost=$ProxyHost -Dhttp.proxyPort=$ProxyPort"
}

Push-Location $project
try {
    & ".\gradlew.bat" @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw "gradle assembleDebug failed with exit code $LASTEXITCODE" }
}
finally {
    Pop-Location
}

if (-not (Test-Path $apk)) { throw "APK not produced: $apk" }
Write-Output "APK: $apk"
