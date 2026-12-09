param(
    [int]$MaxIterations = 10,
    [string]$Category = "",
    [string]$Model = ""
)

$ErrorActionPreference = 'Stop'
Set-Location 'C:\DevCore\workspace\Nnvani'

$agyBin = Join-Path $env:LOCALAPPDATA 'agy\bin'
if ((Test-Path $agyBin) -and ($env:Path -notlike "*$agyBin*")) { $env:Path = "$agyBin;$env:Path" }

$agentCli = if (Get-Command agy -ErrorAction SilentlyContinue) { 'agy' }
            elseif (Get-Command gemini -ErrorAction SilentlyContinue) { 'gemini' }
            else { throw "Neither 'agy' nor 'gemini' found in PATH." }

Write-Host "[LOOP] Using coding agent CLI: $agentCli" -ForegroundColor Cyan

# Isolate autonomous edits on a dedicated branch so main stays clean
$curBranch = (git rev-parse --abbrev-ref HEAD).Trim()
if ($curBranch -eq 'main') {
    git checkout -B auto-eval-loop | Out-Null
    Write-Host "[GIT] Switched to branch: auto-eval-loop" -ForegroundColor Cyan
}

if (git status --porcelain) {
    git add -A
    git commit -m "chore(eval): baseline checkpoint before auto-eval loop" | Out-Null
}
$bestCommit = (git rev-parse HEAD).Trim()
$bestPassed = -1
$historyFile = '.\eval\history.jsonl'

for ($iter = 1; $iter -le $MaxIterations; $iter++) {
    Write-Host "`n==================== ITERATION $iter / $MaxIterations ====================" -ForegroundColor Magenta

    $evalArgs = @()
    if ($Category) { $evalArgs += @('-Category', $Category) }

    $evalOk = $false
    try {
        & '.\eval\eval_runner.ps1' @evalArgs
        if ($LASTEXITCODE -eq 0) { $evalOk = $true }
    } catch {
        Write-Host "[EVAL ERROR] $($_.Exception.Message)" -ForegroundColor Red
    }

    $rep = if (Test-Path '.\eval\eval_report.json') {
        Get-Content '.\eval\eval_report.json' -Raw | ConvertFrom-Json
    } else { $null }

    $passed = if ($rep) { [int]$rep.passed } else { 0 }
    $total  = if ($rep) { [int]$rep.total }  else { 0 }
    $avgMs  = if ($rep) { [int]$rep.avgMs }  else { 0 }
    if ($total -le 0) {
        throw "eval_runner.ps1 reported 0 total tests. Aborting loop."
    }

    (@{ iter = $iter; ts = (Get-Date).ToString("o"); passed = $passed; total = $total; avgMs = $avgMs; best = $bestPassed } | ConvertTo-Json -Compress) |
        Add-Content -Path $historyFile -Encoding UTF8

    if ($evalOk -and $total -gt 0) {
        if (git status --porcelain) {
            git add -A
            git commit -m "feat(eval): 100% pass ($passed/$total, avg ${avgMs}ms) at iter $iter" | Out-Null
        }
        Write-Host "`n[SUCCESS] 100% pass rate ($passed/$total, avg ${avgMs}ms) reached at iteration $iter!" -ForegroundColor Green
        exit 0
    }

    $regressionNote = ""
    if ($bestPassed -ge 0 -and $passed -lt $bestPassed) {
        Write-Host "[REGRESSION] Dropped from $bestPassed -> $passed. Reverting to $bestCommit." -ForegroundColor Yellow
        $badDiff = (git diff $bestCommit --stat | Out-String)
        git reset --hard $bestCommit | Out-Null
        git clean -fd -- vani/ | Out-Null
        $regressionNote = "PREVIOUS ATTEMPT REGRESSED ($passed/$total vs best $bestPassed/$total) and was reverted. Avoid repeating that broken approach. Reverted diff summary:`n$badDiff"
    } elseif ($passed -gt $bestPassed) {
        $bestPassed = $passed
        if (git status --porcelain) {
            git add -A
            git commit -m "checkpoint(eval): improved to $passed/$total (avg ${avgMs}ms) at iter $iter" | Out-Null
        }
        $bestCommit = (git rev-parse HEAD).Trim()
        Write-Host "[CHECKPOINT] New best: $bestPassed/$total at $bestCommit" -ForegroundColor Green
    }

    $fixPrompt = @"
Iteration $iter of autonomous Nnvani optimization. Current score: $passed/$total (best: $bestPassed/$total, avg latency: ${avgMs}ms).
$regressionNote

Steps:
1. Read eval/eval_digest.txt and eval/eval_report.json.
2. For the highest-priority failing tests (crashes -> local_ctl -> intent/barge_in -> native_ui -> web_dom), inspect eval/artifacts/*_logcat.txt and eval/artifacts/*_ui.xml.
3. Fix 1 to 3 root causes cleanly in Kotlin inside vani/app/src/main/java/com/vani/app/ following AGENTS.md and GEMINI.md.
4. Run `cd vani && .\gradlew.bat :app:compilePersonalDebugKotlin --parallel --build-cache` and fix any Kotlin compile errors before finishing.
5. Do NOT modify eval/eval_suite.json and do NOT run eval_runner.ps1 yourself.
"@

    Write-Host "[$agentCli] Running autonomous diagnosis & patch pass..." -ForegroundColor Cyan
    if ($agentCli -eq 'agy') {
        $cliArgs = @('-p', $fixPrompt, '--dangerously-skip-permissions', '--add-dir', '.')
        if ($Model) { $cliArgs += @('--model', $Model) }
        & agy @cliArgs
    } else {
        $cliArgs = @('-p', $fixPrompt, '--approval-mode=yolo')
        if ($Model) { $cliArgs += @('-m', $Model) }
        & gemini @cliArgs
    }
}

Write-Host "`n[DONE] Finished $MaxIterations iterations. Best score: $bestPassed/$total ($bestCommit). See eval\eval_digest.txt." -ForegroundColor Yellow
