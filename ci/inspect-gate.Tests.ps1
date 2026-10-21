<#
Regression test suite for ci/inspect-gate.ps1.

Usage: pwsh -NoProfile -File ci/inspect-gate.Tests.ps1

Covers:
1. Omitted, null, and empty results collections (degraded-model guard).
2. Generated-only, out-of-scope-only, and ignored-only reports (nonempty authored guard).
3. Baseline compliance and baseline overflow.
4. Unbaselined rules, including InconsistentNaming overflow.
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$GateScript = Join-Path $ScriptDir 'inspect-gate.ps1'

function New-SarifResult {
    param(
        [Parameter(Mandatory = $true)][string]$RuleId,
        [Parameter(Mandatory = $true)][string]$Uri,
        [Parameter(Mandatory = $false)][int]$Line = 1,
        [Parameter(Mandatory = $false)][string]$Message = 'Diagnostic message'
    )
    return @{
        ruleId = $RuleId
        locations = @(
            @{
                physicalLocation = @{
                    artifactLocation = @{ uri = $Uri }
                    region = @{ startLine = $Line }
                }
            }
        )
        message = @{ text = $Message }
    }
}

function Invoke-GateTest {
    param(
        [Parameter(Mandatory = $true)][string]$TestName,
        [Parameter(Mandatory = $true)][hashtable]$SarifPayload,
        [Parameter(Mandatory = $true)][int]$ExpectedExitCode,
        [Parameter(Mandatory = $false)][hashtable]$Baseline = $null,
        [Parameter(Mandatory = $false)][string[]]$IgnoredRules = $null
    )

    $tempFile = [System.IO.Path]::GetTempFileName()
    try {
        $SarifPayload | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath $tempFile -Encoding utf8
        $arguments = @('-NoProfile', '-File', $GateScript, '-ReportPath', $tempFile)
        if ($null -ne $IgnoredRules) {
            $arguments += @('-IgnoredRules', ($IgnoredRules -join ','))
        }

        $output = & pwsh @arguments 2>&1
        $actualExitCode = $LASTEXITCODE

        if ($actualExitCode -eq $ExpectedExitCode) {
            Write-Host "  [PASS] $TestName (exit code $actualExitCode)"
            return $true
        } else {
            Write-Host "  [FAIL] $TestName (expected $ExpectedExitCode, got $actualExitCode)"
            $output | ForEach-Object { Write-Host "         $_" }
            return $false
        }
    } finally {
        if (Test-Path -LiteralPath $tempFile) {
            Remove-Item -LiteralPath $tempFile -Force -ErrorAction SilentlyContinue
        }
    }
}

Write-Host "=== Running inspect-gate regression tests ==="
$passCount = 0
$failCount = 0

# Baseline fixture matching documented residuals
$documentedResults = @(
    (New-SarifResult 'CSharpWarnings::CA2254' 'tests/WindowStream.Core.Tests/Observability/WindowStreamFileLoggingTests.cs' 10),
    (New-SarifResult 'CSharpWarnings::CA2254' 'tests/WindowStream.Core.Tests/Observability/WindowStreamFileLoggingTests.cs' 20),
    (New-SarifResult 'CSharpWarnings::CA2254' 'tests/WindowStream.Core.Tests/Observability/WindowStreamFileLoggingTests.cs' 30),
    (New-SarifResult 'AccessToModifiedClosure' 'tests/WindowStream.Core.Tests/Transport/NalReassemblerTests.cs' 50),
    (New-SarifResult 'ParameterOnlyUsedForPreconditionCheck.Local' 'src/WindowStream.Core/Capture/CapturedFrame.cs' 100)
)

$testCases = @(
    # Parameterized degraded-model checks: missing, null, and empty results
    @{
        Name = 'Degraded model: omitted results property'
        Sarif = @{ runs = @( @{} ) }
        ExpectedExit = 1
    },
    @{
        Name = 'Degraded model: null results property'
        Sarif = @{ runs = @( @{ results = $null } ) }
        ExpectedExit = 1
    },
    @{
        Name = 'Degraded model: empty results array'
        Sarif = @{ runs = @( @{ results = @() } ) }
        ExpectedExit = 1
    },

    # Post-filtering nonempty-analysis safeguard: generated, out-of-scope, and ignored findings
    @{
        Name = 'Nonempty safeguard: generated-only diagnostics (/obj/ path)'
        Sarif = @{ runs = @( @{ results = @( (New-SarifResult 'AnyRule' 'src/WindowStream.Core/obj/Generated.cs') ) } ) }
        ExpectedExit = 1
    },
    @{
        Name = 'Nonempty safeguard: out-of-scope-only diagnostics (external build path)'
        Sarif = @{ runs = @( @{ results = @( (New-SarifResult 'AnyRule' 'build/ExternalModule.cs') ) } ) }
        ExpectedExit = 1
    },
    @{
        Name = 'Nonempty safeguard: ignored-only diagnostics'
        Sarif = @{ runs = @( @{ results = @( (New-SarifResult 'SuppressedRule' 'src/WindowStream.Core/Capture/CapturedFrame.cs') ) } ) }
        IgnoredRules = @('SuppressedRule')
        ExpectedExit = 1
    },

    # Baseline compliance and overflow
    @{
        Name = 'Baseline compliance: exact documented residuals pass'
        Sarif = @{ runs = @( @{ results = $documentedResults } ) }
        ExpectedExit = 0
    },
    @{
        Name = 'Baseline overflow: count exceeds documented residual allowance'
        Sarif = @{ runs = @( @{ results = ($documentedResults + (New-SarifResult 'CSharpWarnings::CA2254' 'tests/WindowStream.Core.Tests/Logging.cs' 40)) } ) }
        ExpectedExit = 1
    },
    @{
        Name = 'Baseline overflow: unbaselined InconsistentNaming finding fails'
        Sarif = @{ runs = @( @{ results = ($documentedResults + (New-SarifResult 'InconsistentNaming' 'src/WindowStream.Core/Transport/NalReassembler.cs' 12)) } ) }
        ExpectedExit = 1
    }
)

foreach ($tc in $testCases) {
    $baselineParam = if ($tc.ContainsKey('Baseline')) { $tc.Baseline } else { $null }
    $ignoredParam = if ($tc.ContainsKey('IgnoredRules')) { $tc.IgnoredRules } else { $null }
    $passed = Invoke-GateTest -TestName $tc.Name -SarifPayload $tc.Sarif -ExpectedExitCode $tc.ExpectedExit -Baseline $baselineParam -IgnoredRules $ignoredParam
    if ($passed) {
        $passCount++
    } else {
        $failCount++
    }
}

Write-Host ""
Write-Host "Results: $passCount passed, $failCount failed."

if ($failCount -gt 0) {
    exit 1
}
exit 0
