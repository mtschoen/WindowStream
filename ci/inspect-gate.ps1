<#
CI gate for a jb inspectcode SARIF report, scoped to authored code.

Usage: pwsh -NoProfile -File ci/inspect-gate.ps1 -ReportPath <report.sarif>

Authored scope is everything under src/ and tests/ (bin/ and obj/ excluded).
The gate passes when every authored finding fits inside $Baseline (the
documented residuals); any new rule or a count above its allowance fails the
job. Tighten the baseline in the same commit that fixes a residual.

This runs in PowerShell, not Python, because the Windows runner this solution
needs (MAUI plus the windows target frameworks) has no python on PATH.

Naming rules are configured in WindowStream.sln.DotSettings and honored by
InspectCode. InconsistentNaming is not unconditionally ignored; any justified
residuals must be represented in $Baseline.

Degraded-analysis guards reject reports where the project model collapsed:
missing/null/empty results collections, or reports where all diagnostics are
generated, out-of-scope, or ignored, while the baseline expects authored residuals.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [string]$ReportPath,

    [Parameter(Mandatory = $false)]
    [hashtable]$Baseline = @{
        'CSharpWarnings::CA2254'                      = 3  # WindowStreamFileLoggingTests passes a variable as the Serilog message template
        'AccessToModifiedClosure'                     = 1  # NalReassemblerTests captures a reassembler variable assigned after the closure
        'ParameterOnlyUsedForPreconditionCheck.Local' = 1  # CapturedFrame.ValidateCommon checks heightPixels for the constructors
    },

    [Parameter(Mandatory = $false)]
    [string[]]$IgnoredRules = @()
)

$ErrorActionPreference = 'Stop'

function Test-AuthoredPath {
    param([string]$Uri)
    if ([string]::IsNullOrEmpty($Uri)) { return $false }
    $normalized = $Uri.Replace('\', '/')
    if ($normalized -match '/(bin|obj)/') { return $false }
    return $normalized -match '(^|/)(src|tests)/'
}

if (-not (Test-Path -LiteralPath $ReportPath -PathType Leaf)) {
    throw "inspect-gate: report not found: $ReportPath"
}

$report = Get-Content -LiteralPath $ReportPath -Raw | ConvertFrom-Json
if (-not $report.runs -or $report.runs.Count -eq 0 -or $null -eq $report.runs[0]) {
    throw 'inspect-gate: the report has no runs; jb did not produce a usable SARIF file.'
}

$rawResults = $report.runs[0].results
$results = if ($null -eq $rawResults) { @() } else { @($rawResults | Where-Object { $null -ne $_ }) }

$baselineTotal = ($Baseline.Values | Measure-Object -Sum).Sum
if ($null -eq $baselineTotal) { $baselineTotal = 0 }

# Guard against a silently degraded analysis: a collapsed project model yields a
# plausible but empty report that would pass as clean. While the baseline lists
# known residuals, a report without any raw results means the model collapsed.
if ($results.Count -eq 0 -and $baselineTotal -gt 0) {
    throw 'inspect-gate: the report has zero results although the baseline lists known residuals; suspected degraded project model.'
}

$counts = @{}
$examples = @{}
$ignoredCounts = @{}
foreach ($result in $results) {
    if ($null -eq $result) { continue }
    $location = $result.locations | Select-Object -First 1
    if ($null -eq $location) { continue }
    $uri = $location.physicalLocation.artifactLocation.uri
    if (-not (Test-AuthoredPath $uri)) { continue }
    $ruleId = $result.ruleId
    if ([string]::IsNullOrEmpty($ruleId)) { continue }
    if ($IgnoredRules -contains $ruleId) {
        $ignoredCounts[$ruleId] = 1 + [int]$ignoredCounts[$ruleId]
        continue
    }
    $counts[$ruleId] = 1 + [int]$counts[$ruleId]
    if (-not $examples.ContainsKey($ruleId)) { $examples[$ruleId] = @() }
    $line = $location.physicalLocation.region.startLine
    $message = if ($result.message) { $result.message.text } else { '' }
    $examples[$ruleId] += "$($uri.Replace('\', '/')):$line $message"
}

# Apply the nonempty-analysis safeguard to usable, nonignored authored findings after filtering.
# An out-of-scope-only, generated-only, or ignored-only report does not provide usable authored analysis.
$usableAuthoredTotal = ($counts.Values | Measure-Object -Sum).Sum
if ($null -eq $usableAuthoredTotal) { $usableAuthoredTotal = 0 }
if ($usableAuthoredTotal -eq 0 -and $baselineTotal -gt 0) {
    throw 'inspect-gate: the report has zero usable authored findings although the baseline lists known residuals; suspected degraded project model.'
}

Write-Host '=== inspect-gate: authored findings (src/, tests/) ==='
$failures = @()
foreach ($ruleId in ($counts.Keys | Sort-Object { -$counts[$_] })) {
    $count = $counts[$ruleId]
    $allowed = if ($Baseline.ContainsKey($ruleId)) { $Baseline[$ruleId] } else { 0 }
    $verdict = if ($count -le $allowed) { 'OK' } else { 'FAIL' }
    Write-Host "  [$verdict] ${ruleId}: $count (allowed $allowed)"
    if ($count -gt $allowed) {
        $failures += $ruleId
        foreach ($example in $examples[$ruleId]) { Write-Host "         $example" }
    }
}
foreach ($ruleId in ($ignoredCounts.Keys | Sort-Object)) {
    Write-Host "  [ignored] ${ruleId}: $($ignoredCounts[$ruleId]) (CLI-unreliable; enforced in Rider, see header)"
}
if ($counts.Count -eq 0 -and $ignoredCounts.Count -eq 0) { Write-Host '  (none)' }

if ($failures.Count -gt 0) {
    Write-Host ''
    Write-Host "GATE FAIL: $($failures.Count) inspection rule(s) above baseline: $($failures -join ', ')"
    Write-Host 'Fix the findings, or if a residual is newly documented, update $Baseline in ci/inspect-gate.ps1 in the same commit.'
    exit 1
}
Write-Host ''
Write-Host 'GATE PASS: all authored findings within the documented baseline.'
exit 0
