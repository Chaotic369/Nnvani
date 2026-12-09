param(
    [switch]$SkipBuild,
    [string]$Category = "",
    [string]$FilterId = ""
)

$ErrorActionPreference = 'Stop'
$repoRoot   = 'C:\DevCore\workspace\Nnvani'
$appRoot    = Join-Path $repoRoot 'vani'
$evalDir    = Join-Path $repoRoot 'eval'
$artDir     = Join-Path $evalDir 'artifacts'
$suiteFile  = Join-Path $evalDir 'eval_suite.json'
$reportFile = Join-Path $evalDir 'eval_report.json'
$digestFile = Join-Path $evalDir 'eval_digest.txt'
$pkg        = 'com.vani.app'

New-Item -ItemType Directory -Force -Path $artDir | Out-Null

$device = (adb devices | Select-String -Pattern "`tdevice$" | Select-Object -First 1)
if (-not $device) { throw "No authorized ADB device connected." }

cmd /c "adb shell svc power stayon usb >nul 2>&1"
cmd /c "adb shell input keyevent 224 >nul 2>&1"

if (-not $SkipBuild) {
    Push-Location $appRoot
    try {
        Write-Host "[EVAL] Building personalDebug..." -ForegroundColor Cyan
        .\gradlew.bat assemblePersonalDebug --parallel --build-cache
        if ($LASTEXITCODE -ne 0) { throw "Gradle build failed." }

        $apk = Get-Item ".\app\build\outputs\apk\personal\debug\app-personal-debug.apk"
        $verLine = (adb shell dumpsys package $pkg 2>$null | Select-String -Pattern 'versionCode=(\d+)' | Select-Object -First 1)
        if ($verLine -and [int64]$verLine.Matches[0].Groups[1].Value -gt 1) {
            adb uninstall $pkg | Out-Null
        }
        adb install -r -g "$($apk.FullName)"
        if ($LASTEXITCODE -ne 0) { throw "adb install failed." }

        adb shell appops set $pkg SYSTEM_ALERT_WINDOW allow
        adb shell appops set $pkg WRITE_SETTINGS allow
        adb shell appops set $pkg GET_USAGE_STATS allow
        adb shell appops set $pkg PROJECT_MEDIA allow
        adb shell appops set $pkg RUN_IN_BACKGROUND allow
        adb shell appops set $pkg RUN_ANY_IN_BACKGROUND allow
        adb shell dumpsys deviceidle whitelist "+$pkg"

        $services = @(
            "$pkg/com.vani.app.executor.VaniAccessibilityService",
            "$pkg/com.vani.app.selfpatch.MyAccessibilityService"
        )
        $existing = (adb shell settings get secure enabled_accessibility_services).Trim()
        $accList = if ($existing -eq "null" -or [string]::IsNullOrWhiteSpace($existing)) { @() } else { @($existing -split ':') }
        foreach ($svc in $services) { if ($accList -notcontains $svc) { $accList += $svc } }
        adb shell settings put secure enabled_accessibility_services ($accList -join ':')
        adb shell settings put secure accessibility_enabled 1

        adb shell settings put global window_animation_scale 0
        adb shell settings put global transition_animation_scale 0
        adb shell settings put global animator_duration_scale 0

        adb shell monkey -p $pkg -c android.intent.category.LAUNCHER 1 | Out-Null
        Start-Sleep -Milliseconds 1800
    } finally {
        Pop-Location
    }
}

$parsed = Get-Content -Path $suiteFile -Raw -Encoding UTF8 | ConvertFrom-Json
$cases = @()
foreach ($item in $parsed) {
    if ($item -is [System.Array]) { foreach ($sub in $item) { $cases += $sub } }
    else { $cases += $item }
}
$totalInSuite = $cases.Count
if ($Category) { $cases = @($cases | Where-Object { $_.cat -eq $Category }) }
if ($FilterId) { $cases = @($cases | Where-Object { $_.id -like "*$FilterId*" }) }

Write-Host "[EVAL] Loaded $totalInSuite suite cases; running $($cases.Count) (Category='$Category')" -ForegroundColor Cyan
if ($cases.Count -eq 0) {
    throw "0 test cases matched (Category='$Category', FilterId='$FilterId')."
}

$results = @()
$passedCount = 0
$ErrorActionPreference = 'Continue'

foreach ($c in $cases) {
    $id    = $c.id
    $cat   = if ($c.cat) { $c.cat } else { "general" }
    $mode  = if ($c.mode) { $c.mode } else { "local" }
    $cmd   = $c.cmd
    $maxMs = if ($c.maxMs) { [int]$c.maxMs } else { 10000 }

    Write-Host "[RUN] $id [$cat/$mode]: $cmd" -ForegroundColor Cyan
    adb logcat -c
    $sw = [System.Diagnostics.Stopwatch]::StartNew()

    $escCmd = $cmd.Replace('"', '\"')
    adb shell "am broadcast -a com.vani.app.EVAL -n $pkg/.assistant.EvalReceiver --es id `"$id`" --es mode `"$mode`" --es cmd `"$escCmd`"" | Out-Null

    if ($c.bargeInCmd) {
        $delayMs = if ($c.bargeInAfterMs) { [int]$c.bargeInAfterMs } else { 600 }
        Start-Sleep -Milliseconds $delayMs
        $escBarge = $c.bargeInCmd.Replace('"', '\"')
        adb shell "am broadcast -a com.vani.app.EVAL -n $pkg/.assistant.EvalReceiver --es id `"${id}_barge`" --es mode `"$mode`" --es cmd `"$escBarge`"" | Out-Null
    }

    $done = $false
    $doneId = if ($c.bargeInCmd) { "${id}_barge" } else { $id }
    $logs = ""
    while ($sw.ElapsedMilliseconds -lt $maxMs) {
        Start-Sleep -Milliseconds 250
        $logs = (adb logcat -d -s VaniEval:D Vani:D LocalLive:D VaniWindowOps:D AndroidRuntime:E 2>$null | Out-String)
        if ($logs -match "VANI_EVAL_DONE\s+id=$([regex]::Escape($doneId))\b") {
            $done = $true
            break
        }
    }
    $sw.Stop()
    $elapsed = [int]$sw.ElapsedMilliseconds
    $logs = (adb logcat -d -s VaniEval:D Vani:D LocalLive:D VaniWindowOps:D AndroidRuntime:E 2>$null | Out-String)

    $fgPkg = ""
    $winLines = (cmd /c "adb shell dumpsys window displays 2>nul" | Select-String -Pattern 'mCurrentFocus|mFocusedApp' | Out-String)
    if ($winLines -match '([a-zA-Z0-9_]+\.[a-zA-Z0-9_\.]+)/') { $fgPkg = $Matches[1] }
    if (-not $fgPkg) {
        $actLines = (cmd /c "adb shell dumpsys activity activities 2>nul" | Select-String -Pattern 'topResumedActivity|mResumedActivity|ResumedActivity' | Out-String)
        if ($actLines -match '([a-zA-Z0-9_]+\.[a-zA-Z0-9_\.]+)/') { $fgPkg = $Matches[1] }
    }

    $reasons = @()
    if (-not $done) { $reasons += "timeout(${elapsed}ms>${maxMs}ms)" }
    if ($logs -match 'FATAL EXCEPTION') { $reasons += "app_crash" }
    if ($c.expectLog -and ($logs -notmatch $c.expectLog)) { $reasons += "missing_expectLog($($c.expectLog))" }
    if ($c.forbidLog -and ($logs -match $c.forbidLog)) { $reasons += "hit_forbidLog($($c.forbidLog))" }
    if ($c.expectPkg -and ($fgPkg -ne $c.expectPkg)) { $reasons += "wrong_pkg(got=$fgPkg,want=$($c.expectPkg))" }

    $ok = ($reasons.Count -eq 0)
    if ($ok) {
        $passedCount++
        Write-Host "  [PASS] ${elapsed}ms (fg=$fgPkg)" -ForegroundColor Green
    } else {
        Write-Host "  [FAIL] ${elapsed}ms -> $($reasons -join '; ')" -ForegroundColor Red
        $pngPath = Join-Path $artDir "${id}_fail.png"
        $xmlPath = Join-Path $artDir "${id}_ui.xml"
        $logPath = Join-Path $artDir "${id}_logcat.txt"
        cmd /c "adb exec-out screencap -p > `"$pngPath`""
        cmd /c "adb shell uiautomator dump /sdcard/vani_eval_ui.xml >nul 2>&1"
        cmd /c "adb pull /sdcard/vani_eval_ui.xml `"$xmlPath`" >nul 2>&1"
        Set-Content -Path $logPath -Value $logs -Encoding UTF8
    }

    $results += [PSCustomObject]@{
        id      = $id
        cat     = $cat
        mode    = $mode
        cmd     = $cmd
        passed  = $ok
        ms      = $elapsed
        fgPkg   = $fgPkg
        reasons = $reasons
        tailLog = (($logs -split "`n" | Where-Object { $_ -match 'VaniEval|LocalLive|Vani:|FATAL' } | Select-Object -Last 8) -join "`n")
    }
}

$total = $results.Count
$passRate = if ($total -gt 0) { [math]::Round(($passedCount * 100.0) / $total, 1) } else { 0 }
$avgMs = if ($total -gt 0) { [int](($results | Measure-Object -Property ms -Average).Average) } else { 0 }

$report = [PSCustomObject]@{
    timestamp = (Get-Date).ToString("o")
    passed    = $passedCount
    total     = $total
    passRate  = $passRate
    avgMs     = $avgMs
    results   = $results
}
$report | ConvertTo-Json -Depth 6 | Set-Content -Path $reportFile -Encoding UTF8

$sb = New-Object System.Text.StringBuilder
[void]$sb.AppendLine("=== VANI EVAL REPORT: $passedCount/$total ($passRate%) | avg=${avgMs}ms ===")
foreach ($r in $results) {
    $tag = if ($r.passed) { "PASS" } else { "FAIL" }
    [void]$sb.AppendLine("[$tag] $($r.id) [$($r.cat)/$($r.mode)] ($($r.ms)ms, fg=$($r.fgPkg)) :: $($r.cmd)")
    if (-not $r.passed) {
        [void]$sb.AppendLine("  Reasons: $($r.reasons -join '; ')")
        [void]$sb.AppendLine("  Artifacts: eval\artifacts\$($r.id)_fail.png, eval\artifacts\$($r.id)_ui.xml, eval\artifacts\$($r.id)_logcat.txt")
        if ($r.tailLog) { [void]$sb.AppendLine("  Log tail:`n$($r.tailLog)") }
    }
}
$digest = $sb.ToString()
Set-Content -Path $digestFile -Value $digest -Encoding UTF8
$digest | Set-Clipboard

Write-Host "`n==========================================" -ForegroundColor Cyan
Write-Host "RESULT: $passedCount / $total PASSED ($passRate%) | avg=${avgMs}ms" -ForegroundColor $(if ($passedCount -eq $total) { 'Green' } else { 'Yellow' })
if ($passedCount -ne $total) { exit 1 } else { exit 0 }
