#Requires -Version 5.1
[CmdletBinding()]
param([switch]$Apply, [switch]$CredentialDialog)

$ErrorActionPreference = 'Stop'
$origin = 'https://rose-server.demo.test:8443'
$container = 'rose-roots-showcase-db'
$menu = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'showcase-menu.json') -Raw | ConvertFrom-Json

# Fail closed before asking for credentials. No caller-supplied origin, port or database.
$addresses = @([Net.Dns]::GetHostAddresses('rose-server.demo.test') | ForEach-Object IPAddressToString)
$local = @((Get-NetIPAddress).IPAddress) + @('127.0.0.1','::1')
if (!$addresses.Count -or @($addresses | Where-Object { $_ -notin $local }).Count) {
    throw 'Run on the showcase Server PC. The showcase hostname must resolve only to this machine.'
}
$backend = @(Get-NetTCPConnection -State Listen -LocalPort 8443 | Select-Object -ExpandProperty OwningProcess -Unique)
if ($backend.Count -ne 1) { throw 'Expected one local HTTPS listener on 8443.' }
$binding = @(docker --context desktop-linux port $container 5432/tcp 2>$null)
if ($LASTEXITCODE -or $binding.Count -ne 1 -or $binding[0] -cne '127.0.0.1:55434') {
    throw 'Expected the dedicated showcase Docker container to publish PostgreSQL only on 127.0.0.1:55434.'
}
$identity = @("SELECT current_database(), current_setting('server_version_num'), current_setting('transaction_read_only'), (SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1);" |
    docker --context desktop-linux exec -i $container psql -X -qAt -v ON_ERROR_STOP=1 -U rose_roots -d rose_roots -c 'SET default_transaction_read_only=on' -f - 2>$null)
if ($LASTEXITCODE -or $identity.Count -ne 1 -or $identity[0] -notmatch '^rose_roots\|17\d{4}\|on\|26$') {
    throw 'Expected a readable showcase rose_roots database on PostgreSQL 17 at Flyway V26.'
}
$session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
$csrf = $null
$confirmed = $false
function Request([string]$Route, [string]$Method = 'GET', $Body = $null) {
    if ($Method -ne 'GET' -and !$confirmed -and $Route -ne 'admin/login') { throw 'Writes require confirmation.' }
    $requestParams = @{ Uri="$origin/api/v1/$Route"; Method=$Method; WebSession=$session; UseBasicParsing=$true; MaximumRedirection=0; TimeoutSec=15 }
    if ($Method -ne 'GET') { $requestParams.Headers = @{ 'X-CSRF-TOKEN'=$csrf } }
    if ($Route -eq 'admin/login') {
        $requestParams.Body=$Body; $requestParams.ContentType='application/x-www-form-urlencoded'
    } elseif ($Body -is [byte[]]) {
        $requestParams.Body=$Body; $requestParams.ContentType='application/octet-stream'
    } elseif ($null -ne $Body) {
        $requestParams.Body=[Text.Encoding]::UTF8.GetBytes(($Body | ConvertTo-Json -Depth 16 -Compress))
        $requestParams.ContentType='application/json; charset=utf-8'
    }
    try {
        $response=Invoke-WebRequest @requestParams
    } catch {
        $status=$_.Exception.Response
        if ($status) { throw "$Method $Route failed with HTTP $([int]$status.StatusCode). Existing completed changes are preserved." }
        throw "$Method $Route failed. Check the showcase HTTPS trust and connection."
    }
    if ($Route -match '^menu-images/') { return $response }
    if ($response.Content -and $Route -ne 'admin/csrf') { return ($response.Content | ConvertFrom-Json) }
    $response.Content
}
function Read-Password([string]$Prompt) {
    if ($CredentialDialog) {
        $entered = Get-Credential -UserName 'demo-manager' -Message 'Sign in to Rose & Roots showcase photography'
        if (!$entered -or $entered.UserName -cne 'demo-manager') { throw 'Showcase Manager sign-in cancelled.' }
        return $entered.GetNetworkCredential().Password
    }
    $secure=Read-Host $Prompt -AsSecureString
    $ptr=[Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try { [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr) }
    finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr); $secure.Dispose() }
}
function Confirm-DatabaseConnection {
    $peers = @(Get-NetTCPConnection -OwningProcess $backend[0] -State Established -ErrorAction SilentlyContinue)
    if (!@($peers | Where-Object { $_.RemoteAddress -in @('127.0.0.1','::ffff:127.0.0.1') -and $_.RemotePort -eq 55434 }).Count -or
        @($peers | Where-Object RemotePort -eq 5434).Count) {
        throw 'The HTTPS listener was not proven to use the showcase PostgreSQL endpoint exclusively of port 5434.'
    }
}
$csrf=(Request 'admin/csrf').Trim()
$password=Read-Password 'Password for existing showcase Manager demo-manager'
try { Request 'admin/login' 'POST' @{ username='demo-manager'; password=$password } | Out-Null }
finally { Remove-Variable password }
$csrf=(Request 'admin/csrf').Trim()

$catalog=Request 'admin/catalog'
Confirm-DatabaseConnection
$publicItems=@((Request 'menu').items)
$assetRoot=Join-Path $PSScriptRoot 'showcase-photos'
$planned=@()
Add-Type -AssemblyName System.Drawing
function Check-Photo($reference){
    if($reference -notmatch '^/api/v1/menu-images/[0-9a-fA-F-]{36}$'){throw 'Unexpected menu image reference.'}
    $result=Request ($reference.Substring('/api/v1/'.Length))
    if($result.Headers['Content-Type'] -notmatch '^image/jpeg'){throw 'Expected a server JPEG.'}
    $stream=[IO.MemoryStream]::new([byte[]]$result.Content)
    try{
        $img=[Drawing.Image]::FromStream($stream,$true,$true)
        try{if($img.Width -lt 300 -or $img.Height -lt 200){throw 'Menu photo is too small.'}; "$($img.Width)x$($img.Height)"}
        finally{$img.Dispose()}
    }finally{$stream.Dispose()}
}
$fields='categoryId','name','description','cuisine','price','servingSize','displayOrder','availability','ingredients','allergens','dietaryTags','customizationGroups'
function Snapshot($row){
    $same=[ordered]@{}
    foreach($f in $fields+'id'+'archived'+'preparation'+'customerSourceId'+'sourceDetails'){$same[$f]=$row.$f}
    $same|ConvertTo-Json -Depth 20 -Compress
}
foreach($dish in $menu){
    $rows=@($catalog.items|Where-Object name -ceq $dish.name)
    $published=@($publicItems|Where-Object name -ceq $dish.name)
    if($rows.Count -ne 1 -or $published.Count -ne 1 -or $rows[0].id -ne $published[0].id){throw "Expected one existing published dish for $($dish.name)."}
    $row=$rows[0]
    if($row.imageReference){
        if($row.imageReference -ne $published[0].imageReference){throw "Image publication mismatch for $($dish.name)."}
        $size=Check-Photo $row.imageReference
        Write-Host "Keep verified photo for $($dish.name) ($size)"
        continue
    }
    $slug=$dish.name.ToLowerInvariant() -replace ' +','-'
    $path=Join-Path $assetRoot "$slug.jpg"
    if(!(Test-Path -LiteralPath $path -PathType Leaf)){throw "Missing photo for $($dish.name)."}
    if((Get-Item -LiteralPath $path).Length -gt 4000000){throw "Oversized upload for $($dish.name)."}
    $img=[Drawing.Image]::FromFile($path)
    try{if($img.Width -lt 480 -or $img.Height -lt 300){throw "Insufficient resolution for $($dish.name)."}}
    finally{$img.Dispose()}
    $planned+=@([pscustomobject]@{Dish=$row;Path=$path})
    Write-Host "Attach photo to $($dish.name) [$($row.id)]"
}
if(!$Apply){Write-Host "Dry run complete. $($planned.Count) photo uploads planned.";return}
Confirm-DatabaseConnection
$confirmed=$true
foreach($entry in $planned){
    $old=$entry.Dish
    $upload=Request 'admin/menu-images' 'POST' ([IO.File]::ReadAllBytes($entry.Path))
    $size=Check-Photo $upload.imageReference
    $body=@{expectedVersion=$old.version;imageReference=$upload.imageReference}
    foreach($f in $fields){$body[$f]=$old.$f}
    $saved=Request "admin/menu-items/$($old.id)" 'PATCH' $body
    if((Snapshot $saved) -cne (Snapshot $old) -or $saved.imageReference -ne $upload.imageReference){throw "Unexpected saved fields on $($old.name)."}
    Write-Host "Attached $($old.name) ($size)"
}
$final=@((Request 'menu').items)
foreach($dish in $menu){
    $initial=$catalog.items|Where-Object name -ceq $dish.name
    $item=@($final|Where-Object id -eq $initial.id)
    if($item.Count -ne 1 -or !$item[0].imageReference){throw "Published photo absent on $($dish.name)."}
    Check-Photo $item[0].imageReference|Out-Null
}
Write-Host "Verified all $($menu.Count) published photos and their JPEG endpoints."
