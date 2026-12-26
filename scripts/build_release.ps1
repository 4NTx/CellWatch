#requires -Version 5.1
<#
.SYNOPSIS
    Builds, tests, signs, and verifies Debug and Release APKs for CellWatch.
.DESCRIPTION
    Compatible with Windows PowerShell 5.1 (no && or || operators).
    Uses JDK 21, supports optional version bumping, runs unit tests, builds APKs,
    verifies signatures and badging, and writes SHA256SUMS.txt and RELEASE_NOTES.md.
.PARAMETER BumpPatch
    Increments the patch version (e.g., 2.0.0 -> 2.0.1) and versionCode (+1) in app/build.gradle.kts.
.PARAMETER BumpMinor
    Increments the minor version (e.g., 2.0.0 -> 2.1.0) and versionCode (+1) in app/build.gradle.kts.
.PARAMETER SkipTests
    Skips .\gradlew.bat testDebugUnitTest --no-daemon.
#>
[CmdletBinding()]
param(
    [switch]$BumpPatch,
    [switch]$BumpMinor,
    [switch]$SkipTests
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if ($BumpPatch -and $BumpMinor) {
    Write-Error "Do not pass -BumpPatch and -BumpMinor together."
    exit 1
}

$JdkHome = "C:\Program Files\Java\jdk-21.0.12"
if (-not (Test-Path -LiteralPath (Join-Path $JdkHome "bin\java.exe"))) {
    Write-Error "JDK 21 not found at: $JdkHome"
    exit 1
}
$env:JAVA_HOME = $JdkHome
# Strip stray quotes from system PATH that can break -Djava.library.path in Gradle Test Executor.
$cleanPath = ($env:PATH -replace '"', '')
$env:PATH = "$JdkHome\bin;$cleanPath"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectRoot = Split-Path -Parent $ScriptDir
$GradleFile = Join-Path $ProjectRoot "app\build.gradle.kts"
$GradleWrapper = Join-Path $ProjectRoot "gradlew.bat"
$BuildToolsDir = "C:\Users\artur\AppData\Local\Android\Sdk\build-tools\34.0.0"
$ApkSigner = Join-Path $BuildToolsDir "apksigner.bat"
$Aapt2 = Join-Path $BuildToolsDir "aapt2.exe"

if (-not (Test-Path -LiteralPath $GradleFile)) {
    Write-Error "File not found: $GradleFile"
    exit 1
}
if (-not (Test-Path -LiteralPath $GradleWrapper)) {
    Write-Error "Gradle wrapper not found: $GradleWrapper"
    exit 1
}
if (-not (Test-Path -LiteralPath $ApkSigner)) {
    Write-Error "apksigner.bat not found: $ApkSigner"
    exit 1
}
if (-not (Test-Path -LiteralPath $Aapt2)) {
    Write-Error "aapt2.exe not found: $Aapt2"
    exit 1
}

function Write-Utf8NoBom {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][string]$Content
    )
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Path, $Content, $utf8NoBom)
}

function Read-VersionFromGradle {
    param([Parameter(Mandatory = $true)][string]$Path)
    $content = [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8)
    $codeMatch = [regex]::Match($content, '(?m)^\s*versionCode\s*=\s*(\d+)\s*$')
    $nameMatch = [regex]::Match($content, '(?m)^\s*versionName\s*=\s*"([^"]+)"\s*$')
    if (-not $codeMatch.Success -or -not $nameMatch.Success) {
        throw "Could not read versionCode or versionName from $Path"
    }
    return [pscustomobject]@{
        VersionCode = [int]$codeMatch.Groups[1].Value
        VersionName = $nameMatch.Groups[1].Value
        RawContent  = $content
    }
}

function Invoke-Native {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [Parameter(Mandatory = $true)][string[]]$Arguments,
        [switch]$AllowFailure,
        [switch]$Echo
    )
    $prevPref = $ErrorActionPreference
    $lines = New-Object System.Collections.Generic.List[string]
    $exitCode = 1
    try {
        $ErrorActionPreference = "Continue"
        & $FilePath @Arguments 2>&1 | ForEach-Object {
            $text = if ($_ -is [System.Management.Automation.ErrorRecord]) {
                if ($null -ne $_.Exception -and -not [string]::IsNullOrEmpty($_.Exception.Message)) {
                    $_.Exception.Message
                } else {
                    "$_"
                }
            } else {
                "$_"
            }
            $lines.Add($text)
            if ($Echo) {
                Write-Host $text
            }
        }
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevPref
    }
    $arr = $lines.ToArray()
    $joined = ($arr -join "`n").Trim()
    if (-not $AllowFailure -and $exitCode -ne 0) {
        throw "Command failed: $FilePath $($Arguments -join ' ') (exit=$exitCode)`n$joined"
    }
    return [pscustomobject]@{
        ExitCode = $exitCode
        Lines    = $arr
        Output   = $joined
    }
}

$versionInfo = Read-VersionFromGradle -Path $GradleFile
$versionCode = $versionInfo.VersionCode
$versionName = $versionInfo.VersionName

if ($BumpPatch -or $BumpMinor) {
    $semverMatch = [regex]::Match($versionName, '^(\d+)\.(\d+)\.(\d+)$')
    if (-not $semverMatch.Success) {
        Write-Error "Current versionName is not in X.Y.Z semver format: $versionName"
        exit 1
    }
    $major = [int]$semverMatch.Groups[1].Value
    $minor = [int]$semverMatch.Groups[2].Value
    $patch = [int]$semverMatch.Groups[3].Value

    if ($BumpMinor) {
        $minor = $minor + 1
        $patch = 0
    } else {
        $patch = $patch + 1
    }

    $newVersionCode = $versionCode + 1
    $newVersionName = "$major.$minor.$patch"

    $updatedContent = [regex]::Replace(
        $versionInfo.RawContent,
        '(?m)^(\s*versionCode\s*=\s*)\d+(\s*)$',
        ('${1}' + $newVersionCode + '${2}'),
        1
    )
    $updatedContent = [regex]::Replace(
        $updatedContent,
        '(?m)^(\s*versionName\s*=\s*)"[^"]+"(\s*)$',
        ('${1}"' + $newVersionName + '"${2}'),
        1
    )

    Write-Utf8NoBom -Path $GradleFile -Content $updatedContent
    Write-Host "Updated version: v$versionName ($versionCode) -> v$newVersionName ($newVersionCode)" -ForegroundColor Cyan
    $versionCode = $newVersionCode
    $versionName = $newVersionName
} else {
    Write-Host "Current version: v$versionName (versionCode=$versionCode)" -ForegroundColor Cyan
}

Push-Location $ProjectRoot
try {
    Write-Host "`n[1/5] Checking Java version..." -ForegroundColor Yellow
    $javaExe = Join-Path $JdkHome "bin\java.exe"
    $javaRes = Invoke-Native -FilePath $javaExe -Arguments @("-version") -AllowFailure -Echo
    if ($javaRes.ExitCode -ne 0) {
        throw "Failed to run java -version (exit=$($javaRes.ExitCode))"
    }

    if (-not $SkipTests) {
        Write-Host "`n[2/5] Running unit tests (testDebugUnitTest)..." -ForegroundColor Yellow
        $testRes = Invoke-Native -FilePath $GradleWrapper -Arguments @("testDebugUnitTest", "--no-daemon") -AllowFailure -Echo
        if ($testRes.ExitCode -ne 0) {
            throw "Unit tests failed (exit=$($testRes.ExitCode))"
        }
    } else {
        Write-Host "`n[2/5] Skipping unit tests (-SkipTests)." -ForegroundColor DarkYellow
    }

    Write-Host "`n[3/5] Building Debug and Release APKs..." -ForegroundColor Yellow
    $buildRes = Invoke-Native -FilePath $GradleWrapper -Arguments @("assembleDebug", "assembleRelease", "--no-daemon") -AllowFailure -Echo
    if ($buildRes.ExitCode -ne 0) {
        throw "Gradle build failed (exit=$($buildRes.ExitCode))"
    }

    $debugApkSrc = Join-Path $ProjectRoot "app\build\outputs\apk\debug\app-debug.apk"
    $releaseApkSrc = Join-Path $ProjectRoot "app\build\outputs\apk\release\app-release.apk"
    if (-not (Test-Path -LiteralPath $debugApkSrc)) {
        throw "Debug APK not found: $debugApkSrc"
    }
    if (-not (Test-Path -LiteralPath $releaseApkSrc)) {
        throw "Release APK not found (check signing/keystore.properties): $releaseApkSrc"
    }

    $releaseDir = Join-Path $ProjectRoot "releases\v$versionName"
    if (-not (Test-Path -LiteralPath $releaseDir)) {
        New-Item -ItemType Directory -Path $releaseDir -Force | Out-Null
    }

    $debugApkDst = Join-Path $releaseDir "CellWatch-v$versionName-debug.apk"
    $releaseApkDst = Join-Path $releaseDir "CellWatch-v$versionName-release.apk"
    Copy-Item -LiteralPath $debugApkSrc -Destination $debugApkDst -Force
    Copy-Item -LiteralPath $releaseApkSrc -Destination $releaseApkDst -Force

    Write-Host "`n[4/5] Verifying APK signatures and badging..." -ForegroundColor Yellow
    $badgingSummary = @()
    $certSummary = @()
    foreach ($apk in @($releaseApkDst, $debugApkDst)) {
        $apkName = Split-Path -Leaf $apk
        Write-Host "  -> apksigner verify: $apkName" -ForegroundColor Gray
        $apksignerArgs = if ($apk -eq $releaseApkDst) {
            @("verify", "--verbose", "--print-certs", "--min-sdk-version", "21", $apk)
        } else {
            @("verify", "--verbose", "--print-certs", $apk)
        }
        $sigRes = Invoke-Native -FilePath $ApkSigner -Arguments $apksignerArgs -AllowFailure
        if ($sigRes.ExitCode -ne 0) {
            throw "Signature verification failed for $apkName`n$($sigRes.Output)"
        }
        $certLines = @($sigRes.Lines | Where-Object { $_ -match "Verified using|Signer #1 certificate SHA-256 digest|Signer #1 certificate DN" })
        $certSummary += "### $apkName"
        foreach ($line in $certLines) {
            $certSummary += "- $($line.Trim())"
        }

        Write-Host "  -> aapt2 dump badging: $apkName" -ForegroundColor Gray
        $badgingRes = Invoke-Native -FilePath $Aapt2 -Arguments @("dump", "badging", $apk) -AllowFailure
        if ($badgingRes.ExitCode -ne 0) {
            throw "aapt2 badging failed for $apkName`n$($badgingRes.Output)"
        }
        $pkgLine = $badgingRes.Lines | Where-Object { $_ -match "^package:" } | Select-Object -First 1
        $sdkLine = $badgingRes.Lines | Where-Object { $_ -match "^sdkVersion:" } | Select-Object -First 1
        $targetLine = $badgingRes.Lines | Where-Object { $_ -match "^targetSdkVersion:" } | Select-Object -First 1
        if (-not $pkgLine -or $pkgLine -notmatch "name='com\.signalguard\.s24'") {
            throw "Unexpected applicationId in $apkName`: $pkgLine"
        }
        $badgingSummary += "### $apkName"
        $badgingSummary += "- $pkgLine"
        if ($sdkLine) { $badgingSummary += "- $sdkLine" }
        if ($targetLine) { $badgingSummary += "- $targetLine" }
    }

    Write-Host "`n[5/5] Generating SHA256SUMS.txt and RELEASE_NOTES.md..." -ForegroundColor Yellow
    $hashLines = @()
    $sizeInfo = @()
    foreach ($apk in @($releaseApkDst, $debugApkDst)) {
        $fileItem = Get-Item -LiteralPath $apk
        $hashObj = Get-FileHash -LiteralPath $apk -Algorithm SHA256
        $hashLines += "$($hashObj.Hash.ToLowerInvariant())  $($fileItem.Name)"
        $sizeMb = [math]::Round($fileItem.Length / 1MB, 2)
        $sizeInfo += "- ``$($fileItem.Name)`` ($sizeMb MB)"
    }
    $shaPath = Join-Path $releaseDir "SHA256SUMS.txt"
    Write-Utf8NoBom -Path $shaPath -Content (($hashLines -join "`r`n") + "`r`n")

    $dateUtc = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd HH:mm:ss 'UTC'")
    $notesLines = @(
        "# CellWatch v$versionName",
        "",
        "- **Build date:** $dateUtc",
        "- **applicationId:** ``com.signalguard.s24`` (kept fixed for in-place upgrades)",
        "- **versionCode:** ``$versionCode``",
        "- **versionName:** ``$versionName``",
        "- **Compatibility:** Android 10-16+ (``minSdk 29``, ``targetSdk 35``), carrier-agnostic",
        "",
        "## Assets",
        ""
    )
    $notesLines += $sizeInfo
    $notesLines += @(
        "- ``SHA256SUMS.txt``",
        "",
        "## Summary",
        "",
        "- Rebranded to CellWatch with English UI, logs, diagnostic reports, and documentation.",
        "- Clean layered architecture (``domain/``, ``data/``, ``platform/``, ``di/``, ``ui/``) with zero root and zero Shizuku dependencies.",
        "- Three-tier radio execution: optional ADB Daemon (``app_process``), multi-OEM Accessibility Service (Samsung One UI, Xiaomi HyperOS/MIUI Control Center with vertical scroll and ``miui.systemui.plugin``, and Pixel/AOSP; EN/PT/ES/DE/FR tile matching), and Manual mode.",
        "- Conditional Xiaomi / Redmi / POCO setup card with direct shortcuts for Autostart, Battery Saver (PowerKeeper), and Other Permissions, plus ``*#*#4636#*#*`` Testing menu fallback.",
        "- Fixed Dual-SIM Xiaomi MIUI/HyperOS Accessibility toggle reliability: prioritizes ``TelephonyManager.isDataEnabled`` over stale ``Settings.Global`` keys, reuses the already-open Control Center shade during L1/L3 cycles, and supports additional PT/EN confirmation labels.",
        "- Escalation ladder: L0.5 Private DNS fallback (Cloudflare or Google), L1 Mobile Data cycle with PDN IP/PCI checks, L2 network mode switch (default ``LTE Only``), optional L2.5 15s 3G test with rollback, L3 Airplane Mode cycle, and exponential backoff.",
        "- Global 3GPP LTE and 5G NR band decoder with low-band congestion detection.",
        "- Bounded resource usage: 500-entry / 512 KB rotating event log and 32-entry LRU PCI health tracker.",
        "- Synchronous ``commit()`` crash-recovery store for pending radio state rollbacks.",
        "- In-place updater targeting ``4NTx/CellWatch`` GitHub Releases over HTTPS plus local APK validation.",
        "",
        "## Signature verification",
        ""
    )
    $notesLines += $certSummary
    $notesLines += @(
        "",
        "## Badging (aapt2)",
        ""
    )
    $notesLines += $badgingSummary
    $notesLines += @(
        "",
        "## In-place install via ADB",
        "",
        "``````powershell",
        ".\scripts\adb_tools.ps1 -Action Install -ApkPath `"releases\v$versionName\CellWatch-v$versionName-release.apk`"",
        "``````",
        ""
    )

    $notesPath = Join-Path $releaseDir "RELEASE_NOTES.md"
    Write-Utf8NoBom -Path $notesPath -Content (($notesLines -join "`r`n") + "`r`n")

    Write-Host "`nRelease v$versionName built successfully." -ForegroundColor Green
    Write-Host "Output directory: $releaseDir" -ForegroundColor Green
    foreach ($line in $hashLines) {
        Write-Host "  $line" -ForegroundColor Gray
    }
} finally {
    Pop-Location
}
