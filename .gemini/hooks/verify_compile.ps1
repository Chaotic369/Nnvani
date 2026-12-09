# Gemini CLI Hook Golden Rule: STDOUT must contain ONLY valid JSON.
$ErrorActionPreference = 'SilentlyContinue'
$stdinRaw = [Console]::In.ReadToEnd()
$hookInput = $null
try { $hookInput = $stdinRaw | ConvertFrom-Json } catch {}

# Prevent infinite retry loop inside a single turn
if ($hookInput -and $hookInput.stop_hook_active -eq $true) {
    '{"decision":"allow"}'
    exit 0
}

$repoRoot = if ($env:GEMINI_PROJECT_DIR) { $env:GEMINI_PROJECT_DIR } else { 'C:\DevCore\workspace\Nnvani' }
$vaniDir = Join-Path $repoRoot 'vani'

# Skip Gradle if no Kotlin/Java/XML files were modified
$dirty = git -C $repoRoot status --porcelain 2>$null | Where-Object { $_ -match '\.(kt|java|xml|gradle|kts)$' }
if (-not $dirty) {
    '{"decision":"allow"}'
    exit 0
}

Push-Location $vaniDir
$out = & .\gradlew.bat :app:compilePersonalDebugKotlin --parallel --build-cache 2>&1 | Out-String
$code = $LASTEXITCODE
Pop-Location

if ($code -eq 0) {
    '{"decision":"allow"}'
} else {
    $errLines = ($out -split "`n" | Where-Object { $_ -match '^e:|FAILURE:|error:' } | Select-Object -First 20) -join "`n"
    if (-not $errLines) { $errLines = $out.Substring([math]::Max(0, $out.Length - 1500)) }
    @{
        decision      = 'deny'
        reason        = "Kotlin compilation failed (:app:compilePersonalDebugKotlin). Fix these errors before finishing:`n$errLines"
        systemMessage = 'Compile hook caught Kotlin build errors; retrying fix.'
    } | ConvertTo-Json -Compress
}
