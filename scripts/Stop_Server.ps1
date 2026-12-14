<#
.SYNOPSIS
Gracefully stop running Deposit servers on this Windows machine.
.PARAMETER List
Show the running installations without stopping them.
.PARAMETER PackageRoot
Also look for the launcher in this directory. Use this for a Windows service
whose Deposit package is stored separately from its Neo4j installation.
#>
[CmdletBinding()]
param(
    [switch]$List,
    [string]$PackageRoot
)

$ErrorActionPreference = 'Stop'
if ($PackageRoot) {
    $PackageRoot = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($PackageRoot)
}
$runtimeHelpers = Join-Path $PSScriptRoot '..\runtime\distribution\helpers'
. (Join-Path $runtimeHelpers 'LauncherState.ps1')

# Use live process and service records to find Neo4j homes without scanning drives.
$processes = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='powershell.exe'")
$localServers = foreach ($process in $processes) {
    if ($process.Name -ne 'java.exe' -or
        $process.CommandLine -notmatch 'org\.neo4j\.server\.(Neo4jCommunity|CommunityEntryPoint)|Neo4jBoot') {
        continue
    }
    if ($process.CommandLine -match '(?:^|\s)(?:"--home-dir=(?<home>[^"]+)"|--home-dir(?:=|\s+)(?:"(?<home>[^"]+)"|(?<home>[^\s"]+)))(?:\s|$)') {
        [pscustomobject]@{ Home = $Matches.home; ProcessId = $process.ProcessId; ServiceName = $null }
    }
}
$services = foreach ($service in Get-CimInstance Win32_Service -Filter "State <> 'Stopped'") {
    $serviceName = [regex]::Escape($service.Name)
    if ($service.PathName -match ('^"?(?<home>.+?)\\bin\\tools\\prunsrv-amd64\.exe"?\s+//RS//' + $serviceName + '$')) {
        [pscustomobject]@{ Home = $Matches.home; ProcessId = $service.ProcessId; ServiceName = $service.Name }
    }
}

$found = $false
$failed = $false
foreach ($server in (@($localServers) + @($services) | Where-Object { $_ })) {
    $neo4jHome = [IO.Path]::GetFullPath($server.Home).TrimEnd('\')
    if (!(Test-Path -LiteralPath (Join-Path $neo4jHome 'conf\deposit.properties') -PathType Leaf)) {
        continue
    }
    $found = $true
    try {
        $parent = Split-Path -Parent $neo4jHome
        $candidates = @($PackageRoot, (Get-Location).Path, $parent, (Join-Path $parent 'server'), (Join-Path $parent 'distribution'))

        if (!$server.ServiceName) {
            # The worker launched by Deposit identifies the package even when
            # the package and Neo4j are installed in different directories.
            $record = Get-Content -LiteralPath (Join-Path $neo4jHome 'deposit-process.json') -Raw | ConvertFrom-Json
            if ($record.pid -ne $server.ProcessId) {
                throw 'The Deposit process record does not match the running JVM.'
            }
            $worker = $processes | Where-Object ProcessId -eq $record.workerPid
            $workerScript = [regex]::Match([string]$worker.CommandLine, '(?i)(?:^|\s)-File\s+(?:"(?<path>[^"]+)"|(?<path>[^\s"]+))').Groups['path'].Value
            if ($workerScript -match '[\\/]helpers[\\/]deposit-worker\.ps1$') {
                $candidates = @((Split-Path -Parent (Split-Path -Parent $workerScript))) + $candidates
            }
        }

        $launcher = $null
        foreach ($candidate in ($candidates | Where-Object { $_ } | Select-Object -Unique)) {
            $directory = [IO.Path]::GetFullPath($candidate).TrimEnd('\')
            $statePath = Join-Path $directory 'deposit.install.json'
            $script = Join-Path $directory 'deposit.ps1'
            if (!(Test-Path -LiteralPath $statePath -PathType Leaf) -or
                !(Test-Path -LiteralPath $script -PathType Leaf)) {
                continue
            }
            $state = Read-State $statePath
            if ($state.neo4jHome.TrimEnd('\') -ine $neo4jHome -or
                ([string]$state.distributionHome).TrimEnd('\') -ine $directory) {
                continue
            }
            if ($server.ServiceName) {
                if ($state.mode -ne 'service' -or $state.serviceName -ine $server.ServiceName) { continue }
            } elseif ($state.mode -ne 'local') {
                continue
            }
            $launcher = $script
            break
        }
        if (!$launcher) {
            throw 'Cannot locate the matching Deposit launcher. Supply its directory with -PackageRoot.'
        }
        if ($List) {
            Write-Output "Running Deposit server at $neo4jHome (PID $($server.ProcessId)), launcher $launcher"
            continue
        }
        Write-Output "Stopping Deposit server at $neo4jHome (PID $($server.ProcessId))..."
        & powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File $launcher stop
        if ($LASTEXITCODE -ne 0) {
            throw "Deposit stop exited with code $LASTEXITCODE."
        }
        Write-Output "Stopped Deposit server at $neo4jHome."
    } catch {
        Write-Warning "Deposit at ${neo4jHome}: $($_.Exception.Message)"
        $failed = $true
    }
}
if (!$found) { Write-Output 'No running Deposit server found.' }
if ($failed) { exit 1 }
