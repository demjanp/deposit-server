function Set-RuntimeEnvironment($State) {
    $env:JAVA_HOME=$State.javaHome;$env:NEO4J_HOME=$State.neo4jHome;$env:NEO4J_CONF=Join-Path $State.neo4jHome 'conf'
    $env:PATH=(Join-Path $State.javaHome 'bin')+';'+$env:PATH
}
function New-DepositOperationId {
    $time = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds().ToString('x12')
    $random = [guid]::NewGuid().ToString('D')
    # The timestamp replaces the first 48 bits. Preserve the random UUID's variant.
    '{0}-{1}-7{2}-{3}' -f $time.Substring(0, 8), $time.Substring(8), $random.Substring(15, 3), $random.Substring(19)
}

function Invoke-DepositShell($State, [string]$Address = 'bolt://127.0.0.1:7687', [string]$Username = 'neo4j', [string]$Database = 'neo4j') {
    $shell = Join-Path $State.neo4jHome 'bin\cypher-shell.bat'
    $java = Join-Path $State.javaHome 'bin\java.exe'
    if (!(Test-Path -LiteralPath $shell -PathType Leaf) -or !(Test-Path -LiteralPath $java -PathType Leaf)) {
        throw 'The recorded Cypher Shell or Java installation is missing its launcher.'
    }
    $previousJava = $env:JAVACMD
    try {
        # The upstream batch launcher expands JAVACMD without adding quotes.
        $env:JAVACMD = '"' + $java + '"'
        & $shell -a $Address -u $Username -d $Database --history disable
    } finally {
        $env:JAVACMD = $previousJava
    }
}
function Start-Local($State,[string]$PackageRoot,[string[]]$Arguments=@()) {
    Test-NoConflictingRuntime $State.neo4jHome
    if(Get-Service -Name $State.serviceName -ErrorAction SilentlyContinue){Fail 'This installation has a registered Windows service. Use its service mode or remove the service first.'}
    Test-ManagedStart $State $PackageRoot
    if($Arguments.Count){
        if(!$State.PSObject.Properties['persistentRoot'] -or $Arguments.Count -ne 1 -or $Arguments[0] -notmatch '^\d{1,5}$' -or
           [int]$Arguments[0] -lt 1 -or [int]$Arguments[0] -gt 65535){Fail 'Expected a managed local Bolt port in 1..65535'}
        $address='127.0.0.1:'+([int]$Arguments[0])
        foreach($config in "$($State.persistentRoot)\neo4j.conf","$($State.neo4jHome)\conf\neo4j.conf"){
            Set-Neo4jSetting $config 'server.bolt.listen_address' $address
            Set-Neo4jSetting $config 'server.bolt.advertised_address' $address
        }
    }
    $worker=Join-Path $PackageRoot 'helpers\deposit-worker.ps1';$logs=Join-Path $State.neo4jHome 'logs';New-Item -ItemType Directory -Path $logs -Force|Out-Null
    $out=Join-Path $logs 'deposit-console.out.log';$err=Join-Path $logs 'deposit-console.err.log'
    $workerArguments="-NoLogo -NoProfile -ExecutionPolicy Bypass -File `"$worker`" -Neo4jHome `"$($State.neo4jHome)`" -JavaHome `"$($State.javaHome)`""
    $proc=Start-Process powershell.exe -ArgumentList $workerArguments -WindowStyle Hidden -PassThru -RedirectStandardOutput $out -RedirectStandardError $err
    while($true){
        $proc.Refresh()
        if($proc.HasExited){Fail "Neo4j exited during startup. Inspect $err and $logs\neo4j.log"}
        $server=Get-LocalNeo4jRuntime $State.neo4jHome | Select-Object -First 1
        if($server){
            $identity=@{pid=[int]$server.ProcessId;created=$server.CreationDate.ToUniversalTime().ToString('o');workerPid=$proc.Id;mode='local'}
            $identity|ConvertTo-Json|Set-Content -LiteralPath (Join-Path $State.neo4jHome 'deposit-process.json') -Encoding UTF8
            Wait-DepositStartup $State $server
            Write-Output 'Deposit started.'
            return
        }
        Start-Sleep -Milliseconds 500
    }
}
function Wait-DepositStartup($State,$Server) {
    $descriptor=Join-Path $State.secretRoot 'deposit-control\run.json'
    $start=([DateTimeOffset]$Server.CreationDate.ToUniversalTime()).ToUnixTimeMilliseconds()
    $process=Get-Process -Id $Server.ProcessId -ErrorAction Stop
    $port=$null
    if($State.PSObject.Properties['persistentRoot']){
        $address=Read-SetupSetting "$($State.neo4jHome)\conf\neo4j.conf" 'server.bolt.listen_address'
        $port=[int]($address.Split(':')[-1])
    }
    $deadline=[DateTime]::UtcNow.AddMinutes(5)
    while(!$process.HasExited){
        if([DateTime]::UtcNow -gt $deadline){Fail 'Deposit startup is unconfirmed. Inspect the installation logs before retrying.'}
        if(Test-Path -LiteralPath $descriptor){
            try{$run=Get-Content -LiteralPath $descriptor -Encoding UTF8 -Raw|ConvertFrom-Json}
            catch [IO.IOException]{continue}
            if($run.pid -eq $Server.ProcessId -and $run.startMillis -eq $start -and $run.installation -ieq $State.neo4jHome){
                if($run.startup -eq 'failed'){Fail 'Deposit initialization failed. Stop this installation and inspect its logs.'}
                if($run.startup -eq 'ready' -and (!$port -or (Get-NetTCPConnection -State Listen -LocalPort $port -OwningProcess $Server.ProcessId -ErrorAction SilentlyContinue))){return}
            }
        }
        Start-Sleep -Milliseconds 500
    }
    Fail "Deposit exited during startup. Check for another running server and inspect $($State.neo4jHome)\logs"
}
function Stop-Local($State,[string]$PackageRoot,[switch]$Force) {
    $file=Join-Path $State.neo4jHome 'deposit-process.json';if(!(Test-Path -LiteralPath $file)){Write-Output 'Deposit local process is not running.';return}
    $identity=Get-Content -LiteralPath $file -Raw|ConvertFrom-Json
    $proc=Get-LocalNeo4jRuntime $State.neo4jHome | Where-Object ProcessId -eq $identity.pid
    if(!$proc -or !$proc.CreationDate -or $proc.CreationDate.ToUniversalTime().ToString('o') -ne $identity.created){Fail 'The recorded PID does not identify this installation; refusing to stop it'}
    $process=Get-Process -Id $identity.pid
    [void]$process.Handle
    if($Force){Stop-Process -Id $identity.pid -Force}
    else {$drain=Drain-Installation $State;$identityBase64=[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes(($drain|ConvertTo-Json -Compress)));& (Join-Path $PackageRoot 'helpers\Stop-Console.ps1') -IdentityBase64 $identityBase64}
    # Neo4j can spend several minutes checkpointing on a busy volume after Deposit drains.
    $process.WaitForExit()
    Remove-Item -LiteralPath $file -Force
}
function Status($State,[string]$StatePath,[string]$PackageRoot) {
    if($State.mode -eq 'service'){Service 'status' $State $StatePath $PackageRoot @();return}
    $file=Join-Path $State.neo4jHome 'deposit-process.json';if(!(Test-Path -LiteralPath $file)){Write-Output 'Deposit local process is stopped.';exit 3}
    $identity=Get-Content -LiteralPath $file -Raw|ConvertFrom-Json;$process=Get-CimInstance Win32_Process -Filter "ProcessId=$($identity.pid)"
    if(!$process -or !$process.CommandLine -or !$process.CommandLine.Contains([IO.Path]::GetFullPath($State.neo4jHome)) -or $process.CreationDate.ToUniversalTime().ToString('o') -ne $identity.created){Write-Output 'Recorded Deposit local process is not running.';exit 3}
    Write-Output "Deposit local process is running (PID $($identity.pid))."
}
function Diagnose($State,[string]$PackageRoot) {
    $report=[ordered]@{version=$State.neo4jVersion;mode=$State.mode;neo4jHome=$State.neo4jHome;javaHome=$State.javaHome;dataRoot=$State.dataRoot;exportRoot=$State.exportRoot;serviceName=$State.serviceName;runtimeManifest=(Get-FileHash (Join-Path $PackageRoot 'artifacts.json') -Algorithm SHA256).Hash.ToLowerInvariant();pluginCount=@(Get-ChildItem (Join-Path $State.neo4jHome 'plugins') -Filter '*deposit*.jar' -ErrorAction SilentlyContinue).Count;logs=Join-Path $State.neo4jHome 'logs'}
    $report|ConvertTo-Json -Depth 5
}
