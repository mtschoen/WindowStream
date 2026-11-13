<#
.SYNOPSIS
Restores this checkout to a working state after `git clean -ffxd`.

.DESCRIPTION
A deep clean removes everything not tracked, which is safe by design - but two
things do not come back on their own: the NuGet package restore, and the agent
instruction files that the aislop installer generates. This script does both,
and reports any missing prerequisite it cannot install for you.

Intended use:

    git clean -ffxd && .\init.ps1

Safe to run at any time; every step is idempotent.

.PARAMETER Build
Also build the solution after restoring. Off by default to keep the script fast.

.EXAMPLE
.\init.ps1

.EXAMPLE
git clean -ffxd && .\init.ps1 -Build
#>
[CmdletBinding()]
param(
    [switch]$Build
)

$ErrorActionPreference = 'Stop'

$repositoryRoot = $PSScriptRoot
$missingPrerequisites = [System.Collections.Generic.List[string]]::new()
$completedSteps = [System.Collections.Generic.List[string]]::new()

# Project-scoped commands (aislop, the provisioner) act on the current directory, so run
# everything from this checkout and restore the caller's location on every exit path.
Push-Location $repositoryRoot
try {
    function Test-CommandAvailable {
        param([Parameter(Mandatory)][string]$Name)
        return $null -ne (Get-Command $Name -ErrorAction SilentlyContinue)
    }

    Write-Host 'Checking prerequisites...' -ForegroundColor Cyan

    $dotnetAvailable = $false
    if (Test-CommandAvailable 'dotnet') {
        $sdkVersion = (& dotnet --version 2>$null)
        if ($LASTEXITCODE -eq 0 -and $sdkVersion) {
            Write-Host "  dotnet SDK          $sdkVersion"
            $dotnetAvailable = $true
        }
    }
    if (-not $dotnetAvailable) {
        $missingPrerequisites.Add('dotnet SDK (10.x matching global.json) - https://dotnet.microsoft.com/download')
        Write-Host '  dotnet SDK          MISSING' -ForegroundColor Red
    }

    $aislopAvailable = Test-CommandAvailable 'aislop'
    if ($aislopAvailable) {
        $aislopVersion = (& aislop --version 2>$null)
        Write-Host "  aislop              $aislopVersion"
    }
    else {
        $missingPrerequisites.Add('aislop - see the quality gate section of AGENTS.md for the pinned install command')
        Write-Host '  aislop              MISSING' -ForegroundColor Yellow
    }

    Write-Host ''

    if (-not $dotnetAvailable) {
        Write-Host 'Cannot continue without the dotnet SDK.' -ForegroundColor Red
        if ($missingPrerequisites.Count -gt 0) {
            Write-Host ''
            Write-Host 'Missing prerequisites (install manually):' -ForegroundColor Yellow
            foreach ($prerequisite in $missingPrerequisites) {
                Write-Host "  - $prerequisite"
            }
        }
        exit 1
    }

    Write-Host 'Restoring NuGet packages...' -ForegroundColor Cyan
    # -r win-x64 fetches the Microsoft.NETCore.App.Runtime.win-x64 runtime pack required
    # by WindowStreamServer (MAUI/WindowsAppSDK) so subsequent --no-restore builds succeed
    # even on a cold NuGet cache. tools/frame-delivery-probe is outside WindowStream.sln
    # and needs its own restore so build-backed aislop C# linting finds project.assets.json.
    & dotnet restore (Join-Path $repositoryRoot 'WindowStream.sln') -r win-x64
    if ($LASTEXITCODE -ne 0) {
        Write-Host 'Restore failed.' -ForegroundColor Red
        exit 1
    }
    & dotnet restore (Join-Path $repositoryRoot 'tools/frame-delivery-probe/FrameDeliveryProbe.csproj')
    if ($LASTEXITCODE -ne 0) {
        Write-Host 'Restore failed for tools/frame-delivery-probe.' -ForegroundColor Red
        exit 1
    }
    $completedSteps.Add('NuGet packages restored')

    if ($aislopAvailable) {
        Write-Host ''
        Write-Host 'Restoring agent instruction files...' -ForegroundColor Cyan
        & aislop hook install claude --project
        if ($LASTEXITCODE -ne 0) {
            Write-Host 'aislop hook install failed.' -ForegroundColor Red
            exit 1
        }
        $completedSteps.Add('.claude/AISLOP.md and .claude/CLAUDE.md restored')

        # The installer rewrites the tracked .claude/settings.json with LF endings, which can
        # leave git status reporting it modified with no content diff. Restore the file only in
        # that exact case - never when there is a real staged or unstaged content change.
        $settingsPath = '.claude/settings.json'
        & git -C $repositoryRoot ls-files --error-unmatch -- $settingsPath *> $null
        if ($LASTEXITCODE -eq 0) {
            & git -C $repositoryRoot diff --quiet -- $settingsPath
            $unstagedClean = $LASTEXITCODE -eq 0
            & git -C $repositoryRoot diff --cached --quiet -- $settingsPath
            $stagedClean = $LASTEXITCODE -eq 0
            $status = & git -C $repositoryRoot status --porcelain -- $settingsPath
            if ($unstagedClean -and $stagedClean -and $status) {
                & git -C $repositoryRoot restore -- $settingsPath
                Write-Host 'Normalized line endings the installer left in .claude/settings.json.'
            }
        }
    }
    else {
        Write-Host ''
        Write-Host 'Skipping agent instruction files: aislop is not installed.' -ForegroundColor Yellow
        Write-Host 'Install the pinned fork binary (see AGENTS.md), then run: aislop hook install claude --project'
    }

    # Optional. A clean removes .claude/settings.local.json, which can hold project-scope
    # settings written by external provisioning tooling rather than by hand. If that tooling
    # is on PATH, let it re-apply its own settings; otherwise this is skipped and nothing
    # here depends on it. Never probe the bare `onboard` name, which collides with the GNOME
    # on-screen keyboard binary on Debian and Ubuntu.
    $provisioner = @('schoen-lab-onboard', 'schoen-lab') |
        Where-Object { Test-CommandAvailable $_ } |
        Select-Object -First 1

    if ($provisioner) {
        Write-Host ''
        Write-Host 'Re-applying provisioned project settings...' -ForegroundColor Cyan
        & $provisioner apply auto-memory
        if ($LASTEXITCODE -eq 0) {
            $completedSteps.Add('Project-scope provisioned settings re-applied')
        }
        else {
            Write-Host "$provisioner apply auto-memory exited with $LASTEXITCODE; continuing." -ForegroundColor Yellow
        }
    }

    if ($Build) {
        Write-Host ''
        Write-Host 'Building solution (Release)...' -ForegroundColor Cyan
        & dotnet build (Join-Path $repositoryRoot 'WindowStream.sln') -c Release --no-restore
        if ($LASTEXITCODE -ne 0) {
            Write-Host 'Build failed.' -ForegroundColor Red
            exit 1
        }
        $completedSteps.Add('Solution built (Release)')
    }

    Write-Host ''
    Write-Host 'Done.' -ForegroundColor Green
    foreach ($step in $completedSteps) {
        Write-Host "  $step"
    }

    if ($missingPrerequisites.Count -gt 0) {
        Write-Host ''
        Write-Host 'Missing prerequisites (install manually):' -ForegroundColor Yellow
        foreach ($prerequisite in $missingPrerequisites) {
            Write-Host "  - $prerequisite"
        }
    }

    if (-not $Build) {
        Write-Host ''
        Write-Host 'Next: .\init.ps1 -Build (.\init.bat -Build from cmd.exe),'
        Write-Host '      or dotnet test for the unit and integration test suites.'
    }

    exit 0
}
finally {
    Pop-Location
}
