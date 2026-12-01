#Requires -Version 5.1
[CmdletBinding()]
param([switch]$Apply)

$ErrorActionPreference = 'Stop'
$origin = 'https://rose-server.demo.test:8443'
$container = 'rose-roots-showcase-db'
$roles = [ordered]@{ chef1='CHEF'; chef2='CHEF'; chef3='CHEF'; waiter1='WAITER'; waiter2='WAITER'; supervisor1='SUPERVISOR' }
$stationsWanted = [ordered]@{ 'Hot Kitchen'='chef1'; 'Cold Preparation'='chef2'; 'Beverages'='chef3' }
$waitersWanted = [ordered]@{ waiter1=@('01','02','03'); waiter2=@('04','05') }
$numbers = @('01','02','03','04','05')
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
    if ($response.Content -and $Route -ne 'admin/csrf') { return ($response.Content | ConvertFrom-Json) }
    $response.Content
}
function Read-Password([string]$Prompt) {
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
$staff=@(Request 'admin/staff')
$catalog=Request 'admin/catalog'
Confirm-DatabaseConnection
if ($catalog.currency -ne 'KES') { throw 'Expected the showcase catalog currency to be KES.' }
$tables=@(Request 'admin/tables')
$stations=@(Request 'admin/stations')
$waiters=@(Request 'admin/service-duty')
$workstations=@(Request 'admin/kitchen-workstations' | Where-Object { !$_.revokedAt -and [DateTimeOffset]$_.expiresAt -gt [DateTimeOffset]::Now })
$terminals=@(Request 'admin/terminals' | Where-Object enabled)

$accountByName=@{}
foreach($entry in $roles.GetEnumerator()){
    $row=$staff | Where-Object username -eq $entry.Key
    if ($row -and ($row.role -ne $entry.Value -or $row.state -ne 'ACTIVE' -or $row.needsPasswordSetup)){
        throw "Existing $($entry.Key) conflicts with the plan. Resolve it in Staff & Security before continuing."
    }
    if($row){$accountByName[$entry.Key]=$row.id}
    else {Write-Host "Create $($entry.Key) as $($entry.Value)"}
}
foreach($number in $numbers){
    $row=$tables | Where-Object displayNumber -eq $number
    if(!$row){Write-Host "Create table $number"}
    elseif(!$row.enabled){Write-Host "Enable existing table $number"}
}
$categoryIds=@{}
foreach($dish in $menu){
    $category=@($catalog.categories | Where-Object name -eq $dish.category)
    if($category.Count -ne 1 -or $category[0].status -ne 'VISIBLE'){throw "Expected one visible category named $($dish.category)."}
    $categoryIds[$dish.category]=$category[0].id
    $matches=@($catalog.items | Where-Object name -eq $dish.name)
    if($matches.Count -gt 1 -or ($matches.Count -eq 1 -and
        ($matches[0].archived -or $matches[0].categoryId -ne $category[0].id -or $matches[0].availability -ne 'AVAILABLE' -or !$matches[0].preparation))){
        throw "Existing dish '$($dish.name)' conflicts with the plan. Review in Menu Management."
    }
    if(!$matches.Count){Write-Host "Add $($dish.name) in $($dish.category)"}
}
foreach($name in $stationsWanted.Keys){
    $station=@($stations | Where-Object name -eq $name)
    if($station.Count -ne 1){throw "Expected one existing station named $name."}
    if(!$station[0].active -or $station[0].parallelSlots -lt 1 -or
        $accountByName[$stationsWanted[$name]] -notin @($station[0].chefIds)){
        Write-Host "Enable capacity and add $($stationsWanted[$name]) to $name as needed"
    }
}
foreach($name in $waitersWanted.Keys){
    $saved=$waiters | Where-Object username -eq $name
    $missing=@($waitersWanted[$name] | Where-Object {
        $number=$_
        $id=($tables | Where-Object displayNumber -eq $number).id
        !$id -or $id -notin @($saved.tableIds)
    })
    if($missing.Count){Write-Host "Add service tables $($missing -join ', ') to $name"}
}
Write-Host "Registered active workstation grants: $($workstations.Count); enabled terminals: $($terminals.Count). Device credentials are managed in Manager."
if(!$Apply){Write-Host 'Dry run complete. No restaurant records changed.'; return}
if((Read-Host "Type PROVISION SHOWCASE to write to $origin / PostgreSQL 127.0.0.1:55434") -cne 'PROVISION SHOWCASE'){
    throw 'Confirmation not received. No restaurant records changed.'
}
Confirm-DatabaseConnection
$confirmed=$true
$tableIds=@{}
foreach($number in $numbers){
    $row=$tables | Where-Object displayNumber -eq $number
    if(!$row){$row=Request 'admin/tables' 'POST' @{displayNumber=$number}}
    elseif(!$row.enabled){Request "admin/tables/$($row.id)" 'PATCH' @{displayNumber=$number;enabled=$true;expectedVersion=$row.version}|Out-Null}
    $tableIds[$number]=$row.id
}
foreach($entry in $roles.GetEnumerator()){
    if($accountByName.ContainsKey($entry.Key)){continue}
    $password=Read-Password "Temporary password for $($entry.Key)"
    try {
        if($password.Length -lt 12){throw 'At least 12 characters are required.'}
        $accountByName[$entry.Key]=(Request 'admin/staff' 'POST' @{username=$entry.Key;role=$entry.Value;password=$password}).account.id
    } finally {Remove-Variable password}
}
$stationIds=@{}
foreach($name in $stationsWanted.Keys){
    $row=$stations | Where-Object name -eq $name
    $stationIds[$name]=$row.id
    $chef=$accountByName[$stationsWanted[$name]]
    $existing=@($row.chefIds)
    if(!$row.active -or $row.parallelSlots -lt 1 -or $chef -notin $existing){
        Request "admin/stations/$($row.id)" 'PATCH' @{active=$true;parallelSlots=[Math]::Max(1,[int]$row.parallelSlots);
            expectedVersion=$row.version;chefIds=@(($existing+@($chef))|Select-Object -Unique)}|Out-Null
    }
}
$waiters=@(Request 'admin/service-duty')
foreach($name in $waitersWanted.Keys){
    $row=$waiters | Where-Object username -eq $name
    $wanted=@($waitersWanted[$name] | ForEach-Object {$tableIds[$_]})
    $new=@($wanted | Where-Object {$_ -notin @($row.tableIds)})
    if($new.Count){Request "admin/service-duty/$($row.id)" 'PATCH' @{expectedVersion=$row.version;tableIds=@($row.tableIds)+$new}|Out-Null}
}
foreach($dish in $menu){
    if($catalog.items | Where-Object name -eq $dish.name){continue}
    Request 'admin/menu-items' 'POST' @{categoryId=$categoryIds[$dish.category];name=$dish.name;description=$dish.description;
        cuisine='INTERNATIONAL';price=$dish.price;servingSize=$dish.servingSize;availability='AVAILABLE';displayOrder=$dish.displayOrder;
        ingredients=@($dish.ingredients);allergens=@($dish.allergens);dietaryTags=@($dish.dietaryTags);
        customizationGroups=@($dish.customizationGroups);preparation=@{stationId=$stationIds[$dish.station];
        durationSeconds=$dish.durationSeconds;upperDurationSeconds=$dish.upperDurationSeconds;options=@($dish.optionWorkloads)}}|Out-Null
}
$published=Request 'menu'
foreach($dish in $menu){if($dish.name -notin @($published.items.name)){throw "Dish '$($dish.name)' is not visible on the public menu."}}
Write-Host "Verified $($menu.Count) showcase dishes on the published menu. Staff should start their own shifts."
