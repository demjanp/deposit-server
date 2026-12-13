# The Windows user who provisions the data owns the driver credential.
function Initialize-ManagedPassword($Root,$Neo4j,$Java) {
    $random=New-Object byte[] 32
    $rng=[Security.Cryptography.RandomNumberGenerator]::Create()
    try{$rng.GetBytes($random)}finally{$rng.Dispose()}
    $password=ConvertTo-SecureString ([Convert]::ToBase64String($random)) -AsPlainText -Force
    try {
        $path=Join-Path $Root 'neo4j.dpapi'
        $file=[IO.File]::Open($path,'CreateNew','Write','None')
        try {
            $bytes=[Text.Encoding]::ASCII.GetBytes((ConvertFrom-SecureString $password))
            $file.Write($bytes,0,$bytes.Length)
        }finally{$file.Dispose()}
        Set-InitialNeo4jPassword $Neo4j $Java $password | Out-Null
    }finally{$password.Dispose()}
}

function Assert-ManagedFiles($Root,$Neo4j,$Java,$PackageRoot) {
    $deposit=Join-Path $Root 'deposit.properties'
    foreach($setting in @{resourceRoot='resources';secretRoot='secrets';exportRoot='exports'}.GetEnumerator()){
        if([IO.Path]::GetFullPath((Read-SetupSetting $deposit $setting.Key)) -ine (Join-Path $Root $setting.Value)){
            throw "Incompatible managed $($setting.Key)"
        }
    }
    $config=Join-Path $Root 'neo4j.conf'
    $database=Join-Path $Root 'data'
    if([IO.Path]::GetFullPath((Read-SetupSetting $config 'server.directories.data')) -ine $database -or
       [IO.Path]::GetFullPath((Read-SetupSetting $config 'server.directories.transaction.logs.root')) -ine (Join-Path $database 'transactions') -or
       (Read-SetupSetting $config 'dbms.security.auth_enabled') -ine 'true'){
        throw 'Incompatible managed Neo4j configuration'
    }
    $owner=[Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    Assert-DepositControlPath $Root @($owner)
    $credential=Join-Path $Root 'neo4j.dpapi'
    Assert-DepositControlPath $credential @($owner) -File
    $password=ConvertTo-SecureString ([IO.File]::ReadAllText($credential))
    $password.Dispose()
    foreach($part in 'resources','resources\staging','resources\ocfl','resources\ocfl-work','exports','secrets','data','data\dbms','data\dbms\auth.ini','deposit.properties'){
        $item=Get-Item -LiteralPath (Join-Path $Root $part) -Force -ErrorAction Stop
        if($item.Attributes -band [IO.FileAttributes]::ReparsePoint){throw "Unsafe managed path $part"}
    }
    # Before the first launch only the initial Neo4j password has been provisioned.
    if(!(Test-Path -LiteralPath "$database\databases") -and !(Test-Path -LiteralPath "$database\transactions") -and
       !(Test-Path -LiteralPath "$Root\resources\operational") -and !(Test-Path -LiteralPath "$Root\secrets\deposit-control")){return}
    foreach($part in 'data\databases\system\neostore','data\databases\neo4j\neostore','resources\operational\operational.sqlite','resources\ocfl\0=ocfl_1.1','secrets\deposit-control\run.json'){
        if(!(Test-Path -LiteralPath (Join-Path $Root $part) -PathType Leaf)){throw "Incomplete managed data root, missing $part"}
    }
    foreach($db in 'system','neo4j'){
        if(!(Get-ChildItem -LiteralPath "$database\transactions\$db" -File -Filter 'neostore.transaction.db.*')){throw "Missing $db transaction logs"}
    }
    $run=Get-Content -LiteralPath "$Root\secrets\deposit-control\run.json" -Raw -Encoding UTF8|ConvertFrom-Json
    if(!(Test-Path -LiteralPath "$Root\secrets\deposit-$($run.databaseId)-cursor.key" -PathType Leaf)){throw 'Missing database cursor key'}
    & "$Java\bin\java.exe" -cp "$Neo4j\lib\*;$PackageRoot\plugins\*" deposit.common.CheckDataRoot $Root
    if($LASTEXITCODE){throw 'Managed data is busy or incompatible. Check the Neo4j and operational stores.'}
}

function Open-ManagedRoot($Root,$Neo4j,$Java,$PackageRoot,$Manifest) {
    foreach($homePath in $Neo4j,$Java,$PackageRoot){
        $prefix=$homePath.TrimEnd('\')+'\'
        if(($Root+'\').StartsWith($prefix,[StringComparison]::OrdinalIgnoreCase) -or
           $prefix.StartsWith(($Root+'\'),[StringComparison]::OrdinalIgnoreCase)){throw 'Managed data must be separate from the runtime'}
    }
    for($path=$Root;$path;$path=Split-Path $path -Parent){
        if((Test-Path -LiteralPath $path) -and ((Get-Item -LiteralPath $path -Force).Attributes -band [IO.FileAttributes]::ReparsePoint)){
            throw 'Managed data cannot traverse reparse points'
        }
    }
    if(!(Test-Path -LiteralPath $Root)){New-Item -Path $Root -ItemType Directory|Out-Null}
    if(!(Get-ChildItem -LiteralPath $Root -Force)){
        Set-OwnerOnlyDirectory $Root
        return $false
    }
    $previous=Read-State (Join-Path $Root 'deposit.install.json')
    if($previous.persistentRoot -ine $Root -or $previous.neo4jVersion -ne $Manifest.neo4jVersion){throw 'Incompatible managed data location or Neo4j version'}
    if(Get-Service -Name $previous.serviceName -ErrorAction SilentlyContinue){throw 'Remove the previous managed service before relocating this data'}
    Assert-ManagedFiles $Root $Neo4j $Java $PackageRoot
    return $true
}

function Test-ManagedStart($State,$PackageRoot) {
    if(!$State.PSObject.Properties['persistentRoot']){return}
    $root=$State.persistentRoot
    $current=Read-State (Join-Path $root 'deposit.install.json')
    if($current.serviceName -ne $State.serviceName -or $current.neo4jHome -ine $State.neo4jHome -or
       $current.distributionHome -ine $PackageRoot){throw 'This installation no longer owns the selected managed data'}
    $config=Join-Path $State.neo4jHome 'conf\neo4j.conf'
    foreach($name in 'server.directories.data','server.directories.transaction.logs.root','dbms.security.auth_enabled'){
        if((Read-SetupSetting $config $name) -ine (Read-SetupSetting "$root\neo4j.conf" $name)){throw "Managed runtime differs from persistent configuration for $name"}
    }
    foreach($name in 'resourceRoot','exportRoot','secretRoot'){
        if((Read-SetupSetting "$($State.neo4jHome)\conf\deposit.properties" $name) -ine (Read-SetupSetting "$root\deposit.properties" $name)){throw "Managed runtime differs from persistent configuration for $name"}
    }
    if($State.mode -eq 'service'){return} # Only the service identity can read its private SQLite directory.
    Assert-ManagedFiles $root $State.neo4jHome $State.javaHome $PackageRoot
}
