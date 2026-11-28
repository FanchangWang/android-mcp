# Install AndroidMcpBridge and turn on everything it needs.
#
#   pwsh scripts/install_bridge.ps1                        # single attached device
#   pwsh scripts/install_bridge.ps1 -Serial emulator-5554
#   pwsh scripts/install_bridge.ps1 -NoEnable               # install only
#
# After this, open the app once to read the LAN token (it is never printed by adb,
# because it lives in the app's private storage).
param(
    [string]$Serial = $env:ANDROID_SERIAL,
    [string]$Adb = $env:ANDROID_ADB_PATH,
    [switch]$NoEnable,
    [switch]$KeepAwake
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$apk = Join-Path $root "android\app\build\outputs\apk\debug\app-debug.apk"
$pkg = "com.androidmcp.bridge"
$a11y = "$pkg/$pkg.BridgeAccessibilityService"
$notif = "$pkg/$pkg.NotificationRelayService"

if (-not $Adb) {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { $Adb = $cmd.Source }
}
if (-not $Adb) {
    $sdk = $env:ANDROID_HOME
    if (-not $sdk -and (Test-Path (Join-Path $root "android\local.properties"))) {
        $line = (Get-Content (Join-Path $root "android\local.properties") | Where-Object { $_ -like "sdk.dir=*" })[0]
        $sdk = ($line -replace "sdk.dir=", "") -replace "\\\\", "\"
    }
    if ($sdk) { $Adb = Join-Path $sdk "platform-tools\adb.exe" }
}
if (-not $Adb -or -not (Test-Path $Adb)) { throw "adb not found. Set ANDROID_ADB_PATH." }
if (-not (Test-Path $apk)) { throw "APK not built: $apk (run scripts/build_apk.ps1 first)" }

function Invoke-Adb([string[]]$argv) {
    $prefix = @()
    if ($Serial) { $prefix = @("-s", $Serial) }
    & $Adb @prefix @argv
    if ($LASTEXITCODE -ne 0) { throw "adb $($argv -join ' ') failed" }
}

Write-Output "== install"
Invoke-Adb @("install", "-r", "-d", $apk)

if (-not $NoEnable) {
    Write-Output "== grant WRITE_SECURE_SETTINGS (lets the bridge turn adb off/on itself)"
    & $Adb @($(if ($Serial) { @("-s", $Serial) } else { @() })) shell "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS" 2>&1 | Out-Null

    Write-Output "== enable the accessibility service"
    Invoke-Adb @("shell", "settings put secure enabled_accessibility_services $a11y")
    Invoke-Adb @("shell", "settings put secure accessibility_enabled 1")

    Write-Output "== allow the notification listener"
    & $Adb @($(if ($Serial) { @("-s", $Serial) } else { @() })) shell "cmd notification allow_listener $notif" 2>&1 | Out-Null
}

if ($KeepAwake) {
    Write-Output "== keep the screen awake while powered (wireless adb drops when some ROMs sleep)"
    Invoke-Adb @("shell", "svc power stayon true")
    Invoke-Adb @("shell", "settings put system screen_off_timeout 3600000")
}

Write-Output "== show the bridge token on the phone"
Invoke-Adb @("shell", "am start -n $pkg/.MainActivity")
Write-Output "Done. Copy the token from the phone screen into ANDROID_BRIDGE_TOKEN."
