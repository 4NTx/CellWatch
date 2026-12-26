#requires -Version 5.1
<#
.SYNOPSIS
    ADB utility CLI for installing, managing, and testing CellWatch on Android devices.
.DESCRIPTION
    Compatible with Windows PowerShell 5.1 (no && or || operators).
.PARAMETER Action
    Action to run: Status, Install, AllowRestricted, StartDaemon, StopDaemon,
    ApplyCloudflareDns, ApplyGoogleDns, RestoreAutoDns, TestResetData, TestAirplane,
    TestNetworkMode, Menu.
.PARAMETER ApkPath
    Optional path to an .apk file for Install. Defaults to the newest *-release.apk under releases\.
#>
[CmdletBinding()]
param(
    [ValidateSet(
        "Status",
        "Install",
        "AllowRestricted",
        "StartDaemon",
        "StopDaemon",
        "ApplyCloudflareDns",
        "ApplyGoogleDns",
        "RestoreAutoDns",
        "TestResetData",
        "TestAirplane",
        "TestNetworkMode",
        "Menu"
    )]
    [string]$Action = "Menu",
    [string]$ApkPath = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$PackageName = "com.signalguard.s24"
$CloudflareDnsHost = "1dot1dot1dot1.cloudflare-dns.com"
$GoogleDnsHost = "dns.google"
$DaemonClass = "com.signalguard.s24.platform.daemon.DaemonMain"
$DaemonLog = "/data/local/tmp/cellwatch_daemon.log"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectRoot = Split-Path -Parent $ScriptDir

function Resolve-Adb {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) {
        return $cmd.Source
    }
    $sdkAdb = "C:\Users\artur\AppData\Local\Android\Sdk\platform-tools\adb.exe"
    if (Test-Path -LiteralPath $sdkAdb) {
        return $sdkAdb
    }
    throw "adb not found on PATH or at $sdkAdb"
}

$AdbExe = Resolve-Adb

function Invoke-Native {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [Parameter(Mandatory = $true)][string[]]$Arguments,
        [switch]$AllowFailure
    )
    $prevPref = $ErrorActionPreference
    $lines = New-Object System.Collections.Generic.List[string]
    $exitCode = 1
    try {
        $ErrorActionPreference = "Continue"
        & $FilePath @Arguments 2>&1 | ForEach-Object {
            if ($_ -is [System.Management.Automation.ErrorRecord]) {
                if ($null -ne $_.Exception -and -not [string]::IsNullOrEmpty($_.Exception.Message)) {
                    $lines.Add($_.Exception.Message)
                } else {
                    $lines.Add("$_")
                }
            } else {
                $lines.Add("$_")
            }
        }
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevPref
    }
    $arr = $lines.ToArray()
    $text = ($arr -join "`n").Trim()
    if (-not $AllowFailure -and $exitCode -ne 0) {
        throw "Command failed: $FilePath $($Arguments -join ' ') (exit=$exitCode): $text"
    }
    return [pscustomobject]@{
        ExitCode = $exitCode
        Lines    = $arr
        Output   = $text
    }
}

function Invoke-Adb {
    param(
        [Parameter(Mandatory = $true)][string[]]$Arguments,
        [switch]$AllowFailure
    )
    return Invoke-Native -FilePath $AdbExe -Arguments $Arguments -AllowFailure:$AllowFailure
}

function Assert-DeviceConnected {
    $res = Invoke-Adb -Arguments @("get-state") -AllowFailure
    $lastLine = @($res.Lines | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Last 1)
    $state = if ($lastLine.Count -gt 0) { $lastLine[0].Trim() } else { "" }

    if ($res.ExitCode -ne 0 -or $state -ne "device") {
        if ($res.Output -match "no devices/emulators found" -or [string]::IsNullOrWhiteSpace($state)) {
            Write-Host "No ADB device connected." -ForegroundColor Yellow
            Write-Host "Connect your phone via USB or wireless debugging and authorize the RSA prompt." -ForegroundColor Gray
        } elseif ($res.Output -match "unauthorized" -or $state -eq "unauthorized") {
            Write-Host "ADB device detected but not authorized." -ForegroundColor Yellow
            Write-Host "Unlock the device and accept the USB debugging prompt." -ForegroundColor Gray
        } elseif ($res.Output -match "offline" -or $state -eq "offline") {
            Write-Host "ADB device is offline. Reconnect the cable or restart the ADB server." -ForegroundColor Yellow
        } else {
            Write-Host "No ADB device ready (state: '$state'). Output: $($res.Output)" -ForegroundColor Yellow
        }
        $global:LASTEXITCODE = 0
        return $false
    }
    return $true
}

function Find-LatestReleaseApk {
    $releasesDir = Join-Path $ProjectRoot "releases"
    if (-not (Test-Path -LiteralPath $releasesDir)) {
        return $null
    }
    $found = Get-ChildItem -Path $releasesDir -Recurse -Filter "*-release.apk" -File |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if ($found) {
        return $found.FullName
    }
    return $null
}

function Invoke-Status {
    if (-not (Assert-DeviceConnected)) { return }
    Write-Host "`n=== CellWatch Device Status ===" -ForegroundColor Cyan

    $manufacturer = (Invoke-Adb -Arguments @("shell", "getprop ro.product.manufacturer") -AllowFailure).Output
    $model = (Invoke-Adb -Arguments @("shell", "getprop ro.product.model") -AllowFailure).Output
    $androidVer = (Invoke-Adb -Arguments @("shell", "getprop ro.build.version.release") -AllowFailure).Output
    $sdkVer = (Invoke-Adb -Arguments @("shell", "getprop ro.build.version.sdk") -AllowFailure).Output
    Write-Host "Device: $manufacturer $model | Android $androidVer (SDK $sdkVer)"

    $pkgDump = Invoke-Adb -Arguments @("shell", "dumpsys package $PackageName | grep -E 'versionCode=|versionName=' | head -n 4") -AllowFailure
    if ([string]::IsNullOrWhiteSpace($pkgDump.Output)) {
        Write-Host "CellWatch: NOT INSTALLED" -ForegroundColor Yellow
    } else {
        Write-Host "CellWatch: $($pkgDump.Output -replace '\r?\n', ' | ')" -ForegroundColor Green
    }

    $restricted = (Invoke-Adb -Arguments @("shell", "appops get $PackageName ACCESS_RESTRICTED_SETTINGS") -AllowFailure).Output
    Write-Host "ACCESS_RESTRICTED_SETTINGS: $restricted"

    $a11y = (Invoke-Adb -Arguments @("shell", "settings get secure enabled_accessibility_services") -AllowFailure).Output
    $a11yActive = $a11y -match "com\.signalguard\.s24"
    Write-Host "Accessibility Service: $(if ($a11yActive) { 'ACTIVE' } else { 'INACTIVE' })"

    $daemonPs = (Invoke-Adb -Arguments @("shell", ('ps -ef | grep {0} | grep -v grep' -f $DaemonClass)) -AllowFailure).Output
    if ([string]::IsNullOrWhiteSpace($daemonPs)) {
        Write-Host "ADB Daemon (app_process): STOPPED" -ForegroundColor Yellow
    } else {
        Write-Host "ADB Daemon (app_process): ACTIVE" -ForegroundColor Green
        Write-Host "  $daemonPs" -ForegroundColor Gray
    }

    $dnsMode = (Invoke-Adb -Arguments @("shell", "settings get global private_dns_mode") -AllowFailure).Output
    $dnsHost = (Invoke-Adb -Arguments @("shell", "settings get global private_dns_specifier") -AllowFailure).Output
    Write-Host "Private DNS: mode=$dnsMode | host=$dnsHost"

    $airplane = (Invoke-Adb -Arguments @("shell", "cmd connectivity airplane-mode") -AllowFailure).Output
    $mobileData = (Invoke-Adb -Arguments @("shell", "settings get global mobile_data") -AllowFailure).Output
    $dataSubId = (Invoke-Adb -Arguments @("shell", "settings get global multi_sim_data_call") -AllowFailure).Output
    $prefMode = (Invoke-Adb -Arguments @("shell", "settings get global preferred_network_mode") -AllowFailure).Output
    $prefSubMode = if ($dataSubId -match '^\d+$') {
        (Invoke-Adb -Arguments @("shell", "settings get global preferred_network_mode$dataSubId") -AllowFailure).Output
    } else {
        "n/a"
    }
    Write-Host "Radio: airplane=$airplane | data=$mobileData | subId=$dataSubId | global_mode=$prefMode | sub_mode=$prefSubMode"
}

function Invoke-Install {
    param([string]$RequestedApkPath)
    if (-not (Assert-DeviceConnected)) { return }

    $targetApk = $RequestedApkPath
    if ([string]::IsNullOrWhiteSpace($targetApk)) {
        $targetApk = Find-LatestReleaseApk
    }
    if ([string]::IsNullOrWhiteSpace($targetApk) -or -not (Test-Path -LiteralPath $targetApk)) {
        Write-Host "APK not found. Pass -ApkPath or run scripts\build_release.ps1 first." -ForegroundColor Red
        return
    }

    Write-Host "`nInstalling in place (preserving data and settings): $targetApk" -ForegroundColor Cyan
    $res = Invoke-Adb -Arguments @("install", "-r", $targetApk) -AllowFailure
    Write-Host $res.Output
    if ($res.ExitCode -eq 0) {
        Write-Host "In-place install completed." -ForegroundColor Green
    } else {
        Write-Host "Install failed. If signatures differ, back up settings before reinstalling." -ForegroundColor Red
    }
}

function Invoke-AllowRestricted {
    if (-not (Assert-DeviceConnected)) { return }
    Write-Host "`nAllowing restricted settings for $PackageName..." -ForegroundColor Cyan
    $res = Invoke-Adb -Arguments @("shell", "appops", "set", $PackageName, "ACCESS_RESTRICTED_SETTINGS", "allow") -AllowFailure
    if ($res.ExitCode -eq 0) {
        Write-Host "ACCESS_RESTRICTED_SETTINGS set to allow." -ForegroundColor Green
        $verify = Invoke-Adb -Arguments @("shell", "appops", "get", $PackageName, "ACCESS_RESTRICTED_SETTINGS") -AllowFailure
        Write-Host $verify.Output -ForegroundColor Gray
    } else {
        Write-Host "Failed to set ACCESS_RESTRICTED_SETTINGS: $($res.Output)" -ForegroundColor Red
    }
}

function Invoke-StartDaemon {
    if (-not (Assert-DeviceConnected)) { return }
    Write-Host "`nStarting CellWatch ADB Daemon (no root, app_process)..." -ForegroundColor Cyan

    $pmRes = Invoke-Adb -Arguments @("shell", "pm", "path", $PackageName) -AllowFailure
    if ($pmRes.ExitCode -ne 0 -or [string]::IsNullOrWhiteSpace($pmRes.Output)) {
        Write-Host "Package $PackageName is not installed on the device." -ForegroundColor Red
        return
    }

    # Runs directly from the read-only installed APK (Android 14/15/16 W^X compliant).
    # Avoid nested double quotes so PowerShell 5.1 preserves quoting passed to adb.exe.
    $startCmd = 'P=$(pm path {0} | head -n1 | cut -d: -f2); nohup env CLASSPATH=$P app_process /system/bin {1} </dev/null >{2} 2>&1 &' -f $PackageName, $DaemonClass, $DaemonLog

    Invoke-Adb -Arguments @("shell", $startCmd) | Out-Null
    Start-Sleep -Seconds 2

    $psRes = Invoke-Adb -Arguments @("shell", ('ps -ef | grep {0} | grep -v grep' -f $DaemonClass)) -AllowFailure
    $logRes = Invoke-Adb -Arguments @("shell", ('cat {0} 2>/dev/null' -f $DaemonLog)) -AllowFailure

    if (-not [string]::IsNullOrWhiteSpace($psRes.Output)) {
        Write-Host "ADB Daemon: ACTIVE" -ForegroundColor Green
        Write-Host $psRes.Output -ForegroundColor Gray
    } else {
        Write-Host "ADB Daemon did not stay running. Check log below:" -ForegroundColor Red
    }
    if (-not [string]::IsNullOrWhiteSpace($logRes.Output)) {
        Write-Host "--- Log ($DaemonLog) ---" -ForegroundColor Yellow
        Write-Host $logRes.Output -ForegroundColor Gray
    }
}

function Invoke-StopDaemon {
    if (-not (Assert-DeviceConnected)) { return }
    Write-Host "`nStopping CellWatch ADB Daemon..." -ForegroundColor Cyan
    $pmRes = Invoke-Adb -Arguments @("shell", "pm", "path", $PackageName) -AllowFailure
    if ($pmRes.ExitCode -ne 0 -or [string]::IsNullOrWhiteSpace($pmRes.Output)) {
        Write-Host "Package $PackageName is not installed on the device." -ForegroundColor Yellow
        return
    }
    $stopCmd = 'P=$(pm path {0} | head -n1 | cut -d: -f2); env CLASSPATH=$P app_process /system/bin {1} --stop' -f $PackageName, $DaemonClass
    $res = Invoke-Adb -Arguments @("shell", $stopCmd) -AllowFailure
    if (-not [string]::IsNullOrWhiteSpace($res.Output)) {
        Write-Host $res.Output -ForegroundColor Gray
    }
    Start-Sleep -Seconds 1
    $psRes = Invoke-Adb -Arguments @("shell", ('ps -ef | grep {0} | grep -v grep' -f $DaemonClass)) -AllowFailure
    if ([string]::IsNullOrWhiteSpace($psRes.Output)) {
        Write-Host "ADB Daemon stopped." -ForegroundColor Green
    } else {
        Write-Host "Process still listed:" -ForegroundColor Yellow
        Write-Host $psRes.Output -ForegroundColor Gray
    }
}

function Invoke-ApplyPrivateDns {
    param(
        [Parameter(Mandatory = $true)][string]$Label,
        [Parameter(Mandatory = $true)][string]$DnsHost
    )
    if (-not (Assert-DeviceConnected)) { return }
    Write-Host "`nApplying $Label Private DNS ($DnsHost)..." -ForegroundColor Cyan
    Invoke-Adb -Arguments @("shell", "settings", "put", "global", "private_dns_specifier", $DnsHost) | Out-Null
    Invoke-Adb -Arguments @("shell", "settings", "put", "global", "private_dns_mode", "hostname") | Out-Null
    $mode = (Invoke-Adb -Arguments @("shell", "settings", "get", "global", "private_dns_mode") -AllowFailure).Output
    $spec = (Invoke-Adb -Arguments @("shell", "settings", "get", "global", "private_dns_specifier") -AllowFailure).Output
    Write-Host "Private DNS updated: mode=$mode | host=$spec" -ForegroundColor Green
}

function Invoke-RestoreAutoDns {
    if (-not (Assert-DeviceConnected)) { return }
    Write-Host "`nRestoring Private DNS to Automatic (opportunistic)..." -ForegroundColor Cyan
    Invoke-Adb -Arguments @("shell", "settings", "put", "global", "private_dns_mode", "opportunistic") | Out-Null
    Invoke-Adb -Arguments @("shell", "settings", "delete", "global", "private_dns_specifier") -AllowFailure | Out-Null
    $mode = (Invoke-Adb -Arguments @("shell", "settings", "get", "global", "private_dns_mode") -AllowFailure).Output
    Write-Host "Private DNS restored: mode=$mode" -ForegroundColor Green
}

function Invoke-TestResetData {
    if (-not (Assert-DeviceConnected)) { return }
    Write-Host "`nTesting L1: disabling Mobile Data for 4s..." -ForegroundColor Cyan
    try {
        Invoke-Adb -Arguments @("shell", "svc", "data", "disable") | Out-Null
        Start-Sleep -Seconds 4
    } finally {
        Invoke-Adb -Arguments @("shell", "svc", "data", "enable") | Out-Null
        Write-Host "Mobile Data re-enabled." -ForegroundColor Green
    }
}

function Invoke-TestAirplane {
    if (-not (Assert-DeviceConnected)) { return }
    Write-Host "`nTesting L3: enabling Airplane Mode for 8s..." -ForegroundColor Cyan
    try {
        Invoke-Adb -Arguments @("shell", "cmd", "connectivity", "airplane-mode", "enable") | Out-Null
        Start-Sleep -Seconds 8
    } finally {
        Invoke-Adb -Arguments @("shell", "cmd", "connectivity", "airplane-mode", "disable") | Out-Null
        $state = (Invoke-Adb -Arguments @("shell", "cmd", "connectivity", "airplane-mode") -AllowFailure).Output
        Write-Host "Airplane Mode disabled (state=$state)." -ForegroundColor Green
    }
}

function Invoke-TestNetworkMode {
    if (-not (Assert-DeviceConnected)) { return }
    $subId = (Invoke-Adb -Arguments @("shell", "settings", "get", "global", "multi_sim_data_call") -AllowFailure).Output
    $prefGlobal = (Invoke-Adb -Arguments @("shell", "settings", "get", "global", "preferred_network_mode") -AllowFailure).Output
    $prefSub = if ($subId -match '^\d+$') {
        (Invoke-Adb -Arguments @("shell", "settings", "get", "global", "preferred_network_mode$subId") -AllowFailure).Output
    } else {
        "n/a"
    }
    Write-Host "`nCurrent network mode: subId=$subId | global=$prefGlobal | sub=$prefSub" -ForegroundColor Cyan
    Write-Host "Target profiles:"
    Write-Host "  1) LTE_ONLY (legacyMode=11) -- LTE Only (4G)"
    Write-Host "  2) NR_LTE_AUTO (legacyMode=24) -- 5G + LTE (No 3G)"
    Write-Host "  3) NR_LTE_3G (legacyMode=26) -- 5G / 4G / 3G Auto"
    Write-Host "  0) Cancel"
    $choice = Read-Host "Select profile"
    $legacyMode = switch ($choice) {
        "1" { 11 }
        "2" { 24 }
        "3" { 26 }
        default { $null }
    }
    if ($null -eq $legacyMode) {
        Write-Host "Cancelled." -ForegroundColor Gray
        return
    }
    if ($subId -match '^\d+$') {
        Invoke-Adb -Arguments @("shell", "settings", "put", "global", "preferred_network_mode$subId", "$legacyMode") | Out-Null
    }
    Invoke-Adb -Arguments @("shell", "settings", "put", "global", "preferred_network_mode", "$legacyMode") | Out-Null
    Write-Host "preferred_network_mode updated to $legacyMode (an airplane mode cycle may be needed for the modem to apply)." -ForegroundColor Green
}

function Invoke-Menu {
    while ($true) {
        Write-Host ""
        Write-Host "=======================================" -ForegroundColor Cyan
        Write-Host "  CellWatch -- ADB Tools (PowerShell)  " -ForegroundColor Cyan
        Write-Host "=======================================" -ForegroundColor Cyan
        Write-Host "  1) Status (device / daemon / DNS / radio)"
        Write-Host "  2) Install or upgrade APK in place (adb install -r)"
        Write-Host "  3) Allow restricted settings (ACCESS_RESTRICTED_SETTINGS)"
        Write-Host "  4) Start ADB Daemon"
        Write-Host "  5) Stop ADB Daemon"
        Write-Host "  6) Apply Cloudflare Private DNS (1dot1dot1dot1.cloudflare-dns.com)"
        Write-Host "  7) Apply Google Private DNS (dns.google)"
        Write-Host "  8) Restore Automatic Private DNS"
        Write-Host "  9) Test L1 (Mobile Data off/on 4s)"
        Write-Host " 10) Test L3 (Airplane Mode 8s)"
        Write-Host " 11) Read / set preferred network mode"
        Write-Host "  0) Exit"
        $sel = Read-Host "Choose an option"
        switch ($sel) {
            "1"  { Invoke-Status }
            "2"  { Invoke-Install -RequestedApkPath $ApkPath }
            "3"  { Invoke-AllowRestricted }
            "4"  { Invoke-StartDaemon }
            "5"  { Invoke-StopDaemon }
            "6"  { Invoke-ApplyPrivateDns -Label "Cloudflare" -DnsHost $CloudflareDnsHost }
            "7"  { Invoke-ApplyPrivateDns -Label "Google" -DnsHost $GoogleDnsHost }
            "8"  { Invoke-RestoreAutoDns }
            "9"  { Invoke-TestResetData }
            "10" { Invoke-TestAirplane }
            "11" { Invoke-TestNetworkMode }
            "0"  { return }
            default { Write-Host "Invalid option." -ForegroundColor Yellow }
        }
    }
}

switch ($Action) {
    "Status"             { Invoke-Status }
    "Install"            { Invoke-Install -RequestedApkPath $ApkPath }
    "AllowRestricted"    { Invoke-AllowRestricted }
    "StartDaemon"        { Invoke-StartDaemon }
    "StopDaemon"         { Invoke-StopDaemon }
    "ApplyCloudflareDns" { Invoke-ApplyPrivateDns -Label "Cloudflare" -DnsHost $CloudflareDnsHost }
    "ApplyGoogleDns"     { Invoke-ApplyPrivateDns -Label "Google" -DnsHost $GoogleDnsHost }
    "RestoreAutoDns"     { Invoke-RestoreAutoDns }
    "TestResetData"      { Invoke-TestResetData }
    "TestAirplane"       { Invoke-TestAirplane }
    "TestNetworkMode"    { Invoke-TestNetworkMode }
    "Menu"               { Invoke-Menu }
}
