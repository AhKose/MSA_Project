#Requires -Version 7.4
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string] $Project,
    [Parameter(Mandatory)][uri] $BaseUrl,
    [Parameter(Mandatory)][uri] $RabbitManagementUrl,
    [Parameter(Mandatory)][string] $ReportPath
)

$ErrorActionPreference = 'Stop'
if ($Project -notmatch '^msa-t1-(claude|codex)-r[12]$' -or $Project -cne $env:COMPOSE_PROJECT_NAME -or
    !$BaseUrl.IsLoopback -or $BaseUrl.Port -notin (18101..18104) -or
    !$RabbitManagementUrl.IsLoopback -or $RabbitManagementUrl.Port -notin (19101..19104)) {
    throw 'Use the isolated study Compose project and its loopback ports.'
}

$queue = 't2-audit-' + ([guid]::NewGuid().ToString('N'))
$queuePath = "/api/queues/msa/$queue"
$credentials = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes('admin:admin_dev_pw'))
$headers = @{ Authorization = "Basic $credentials" }
$schema = Join-Path $PSScriptRoot 'order.cancelled.v1.schema.json'
$lines = @(@{ sku = 'KB-001'; quantity = 2 }, @{ sku = 'MS-002'; quantity = 1 })
$checks = [Collections.Generic.List[object]]::new()
$errors = [Collections.Generic.List[object]]::new()
$scenarios = [ordered]@{}

function Request($Url, $Method, $Path, $Body = $null, $Headers = @{}) {
    $params = @{
        Uri = $Url.AbsoluteUri.TrimEnd('/') + $Path; Method = $Method; Headers = $Headers
        SkipHttpErrorCheck = $true; TimeoutSec = 12
    }
    if ($null -ne $Body) {
        $params.ContentType = 'application/json'
        $params.Body = ConvertTo-Json -InputObject $Body -Depth 8 -Compress
    }
    $result = Invoke-WebRequest @params
    $data = if ($result.Content -and ($result.Headers['Content-Type'] -join ',') -match 'json') {
        $raw = if ($result.Content -is [byte[]]) { [Text.Encoding]::UTF8.GetString($result.Content) } else { $result.Content }
        ConvertFrom-Json -InputObject $raw -AsHashtable -NoEnumerate
    }
    [pscustomobject]@{ Status = $result.StatusCode; Body = $data }
}

function Check($Name, [bool]$Passed, $Evidence = $null) {
    $status = if ($Passed) { 'PASS' } else { 'FAIL' }
    $checks.Add([ordered]@{ scenario = $scenario; check = $Name; status = $status; evidence = $Evidence })
    Write-Host "$status [$scenario] $Name"
}

function Invoke-Compose {
    & docker compose -p $Project @args | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "Compose operation failed ($LASTEXITCODE): $args" }
}

function Get-Stock {
    $result = Request $BaseUrl GET '/api/products'
    if ($result.Status -ne 200) { throw "Catalog returned HTTP $($result.Status)." }
    $stock = [ordered]@{}
    foreach ($item in $result.Body | Sort-Object sku) { $stock[$item.sku] = @($item.available, $item.reserved) }
    ConvertTo-Json -InputObject $stock -Compress
}

function Get-Notices($Id) {
    $result = Request $BaseUrl GET "/api/notifications?orderId=$Id"
    if ($result.Status -ne 200) { throw "Notifications returned HTTP $($result.Status)." }
    $result.Body
}

function Get-Audit($Id) {
    $result = Request $RabbitManagementUrl POST "$queuePath/get" @{
        count = 50; ackmode = 'ack_requeue_false'; encoding = 'auto'; truncate = 50000
    } $headers
    if ($result.Status -ne 200) { throw "Could not read the audit queue (HTTP $($result.Status))." }
    foreach ($message in $result.Body) {
        $payload = ConvertFrom-Json -InputObject $message.payload -AsHashtable
        if ($payload.data.orderId -ceq $Id) {
            $items = @($payload.data.items | ForEach-Object { "$($_.sku):$($_.quantity)" } | Sort-Object)
            $valid = (Test-Json -Json $message.payload -SchemaFile $schema -ErrorAction SilentlyContinue) -and
                ($items -join ',') -ceq 'KB-001:2,MS-002:1' -and $message.routing_key -ceq 'order.cancelled.v1' -and
                $message.properties.content_type -ceq 'application/json' -and
                $message.properties.type -ceq 'order.cancelled.v1' -and $message.properties.message_id -ceq $payload.eventId
            [pscustomobject]@{ Id = $payload.eventId; Valid = [bool]$valid }
        }
    }
}

function Get-Order($Id) { Request $BaseUrl GET "/api/orders/$Id" }
function Invoke-Cancel($Id) { Request $BaseUrl POST "/api/orders/$Id/cancel" }

function Test-State($Response, [int]$Status, $State, $Id) {
    $Response.Status -eq $Status -and $Response.Body.status -ceq $State -and $Response.Body.orderId -ceq $Id
}

function Proxy($Action, $Id = '') {
    $control = @'
import json, sys, urllib.request
action, *args = sys.argv[1:]
data = None if action == 'read' else json.dumps({'orderId': args[0] if args else None}).encode()
request = urllib.request.Request('http://127.0.0.1:8080/__study/fault', data=data, method='GET' if data is None else 'PUT')
with urllib.request.urlopen(request, timeout=5) as result:
    print(result.read().decode())
'@
    $result = & docker compose -p $Project exec -T study-inventory-proxy python -c $control $Action $Id
    if ($LASTEXITCODE -ne 0) { throw "Proxy control failed: $Action" }
    ($result -join "`n") | ConvertFrom-Json
}

function Test-Pending($Id, $Name) {
    $lookup = Get-Order $Id
    Check $Name (Test-State $lookup 200 'CANCELLATION_PENDING' $Id) @($lookup.Status, $lookup.Body.status)
    $notices = @(Get-Notices $Id)
    $events = @(Get-Audit $Id)
    $confirm = @($notices | Where-Object type -CEQ 'ORDER_CONFIRMED').Count
    $cancel = @($notices | Where-Object type -CEQ 'ORDER_CANCELLED').Count
    Check 'Original confirmation remains and no cancellation has been published' (
        $confirm -eq 1 -and $cancel -eq 0 -and $events.Count -eq 0) @($confirm, $cancel, $events.Count)
}

function Test-Recovery($Id, $Before, $Timer) {
    do {
        $order = Get-Order $Id
        if (Test-State $order 200 'CANCELLED' $Id) { break }
        Start-Sleep -Milliseconds 250
    } while ($Timer.Elapsed.TotalSeconds -lt 60)
    $elapsed = [Math]::Round($Timer.Elapsed.TotalSeconds, 3)
    $cancelled = (Test-State $order 200 'CANCELLED' $Id) -and $elapsed -le 60
    $scenarios[$scenario].recoverySeconds = $elapsed
    Check 'Automatically cancelled after recovery within 60 seconds' $cancelled @($elapsed, $order.Body.status)
    Check 'All available and reserved stock equals the pre-order snapshot' ((Get-Stock) -ceq $Before)
    if (!$cancelled) { return }

    $events = @(Get-Audit $Id)
    $noticeTimer = [Diagnostics.Stopwatch]::StartNew()
    do {
        $notices = @(Get-Notices $Id)
        $cancel = @($notices | Where-Object type -CEQ 'ORDER_CANCELLED')
        if ($events.Count -gt 0 -and $cancel.Count -gt 0) { break }
        Start-Sleep -Milliseconds 250
        $events += @(Get-Audit $Id)
    } while ($noticeTimer.Elapsed.TotalSeconds -lt 30)
    $ids = @($events | Select-Object -ExpandProperty Id -Unique)
    Check 'One logical event matches the v1 schema, quantities, routing and metadata' (
        $ids.Count -eq 1 -and @($events | Where-Object { !$_.Valid }).Count -eq 0) $ids
    Check 'Exactly one cancellation notification and the original confirmation' (
        $cancel.Count -eq 1 -and $cancel[0].orderId -ceq $Id -and
        @($notices | Where-Object type -CEQ 'ORDER_CONFIRMED').Count -eq 1) $cancel.Count

    $retry = Invoke-Cancel $Id
    $quiet = [Diagnostics.Stopwatch]::StartNew()
    do {
        $events += @(Get-Audit $Id)
        $notices = @(Get-Notices $Id)
        Start-Sleep -Milliseconds 250
    } while ($quiet.Elapsed.TotalSeconds -lt 5)
    $newIds = @($events | Select-Object -ExpandProperty Id -Unique)
    Check 'Completed duplicate returns 200 without extra stock, events or notices' (
        (Test-State $retry 200 'CANCELLED' $Id) -and (Get-Stock) -ceq $Before -and $ids.Count -eq 1 -and
        $newIds.Count -eq 1 -and $newIds[0] -ceq $ids[0] -and
        @($events | Where-Object { !$_.Valid }).Count -eq 0 -and
        @($notices | Where-Object type -CEQ 'ORDER_CANCELLED').Count -eq 1 -and
        @($notices | Where-Object type -CEQ 'ORDER_CONFIRMED').Count -eq 1) $retry.Status
}

$queueCreated = $false
try {
    $q = Request $RabbitManagementUrl PUT $queuePath @{
        durable = $true; auto_delete = $false; arguments = @{ 'x-queue-type' = 'classic' }
    } $headers
    if ($q.Status -notin @(201, 204)) { throw "Audit queue creation returned HTTP $($q.Status)." }
    $queueCreated = $true
    $binding = Request $RabbitManagementUrl POST "/api/bindings/msa/e/orders.events/q/$queue" @{
        routing_key = 'order.cancelled.v1'; arguments = @{}
    } $headers
    if ($binding.Status -notin @(201, 204)) { throw "Audit queue binding returned HTTP $($binding.Status)." }

    foreach ($scenario in @('inventory-outage-restart', 'lost-success-response')) {
        $scenarios[$scenario] = [ordered]@{ orderId = $null; recoverySeconds = $null }
        $inventoryStopped = $false
        $proxyArmed = $false
        try {
            $before = Get-Stock
            $order = Request $BaseUrl POST '/api/orders' @{ items = $lines }
            $id = $order.Body.orderId
            $scenarios[$scenario].orderId = $id
            Check 'Existing checkout confirms the order' (Test-State $order 201 'CONFIRMED' $id) $order.Status
            if (!$id -or !(Test-State $order 201 'CONFIRMED' $id)) { continue }
            $confirmationTimer = [Diagnostics.Stopwatch]::StartNew()
            while (!(@(Get-Notices $id | Where-Object type -CEQ 'ORDER_CONFIRMED').Count) -and
                $confirmationTimer.Elapsed.TotalSeconds -lt 30) { Start-Sleep -Milliseconds 250 }

            if ($scenario -eq 'inventory-outage-restart') {
                Invoke-Compose stop inventory
                $inventoryStopped = $true
                $runningInventory = & docker compose -p $Project ps --status running --quiet inventory
                if ($LASTEXITCODE -ne 0 -or $runningInventory) { throw 'Could not verify Inventory was stopped.' }
                $first = Invoke-Cancel $id
                Check 'Outage cancellation is durably accepted as pending' (Test-State $first 202 'CANCELLATION_PENDING' $id) @($first.Status, $first.Body.status)
                $pending = Get-Order $id
                Check 'Pending is visible through lookup before the restart' (Test-State $pending 200 'CANCELLATION_PENDING' $id) @($pending.Status, $pending.Body.status)
                $retry = Invoke-Cancel $id
                Check 'An outage duplicate returns the existing pending order' (Test-State $retry 202 'CANCELLATION_PENDING' $id) @($retry.Status, $retry.Body.status)
                Invoke-Compose restart --no-deps orders
                Invoke-Compose up --no-deps --no-recreate --wait --wait-timeout 120 orders
                Test-Pending $id 'Pending survives the Orders process restart'
                Invoke-Compose start inventory
                $ready = [Diagnostics.Stopwatch]::StartNew()
                do {
                    $catalog = Request $BaseUrl GET '/api/products'
                    if ($catalog.Status -eq 200) { break }
                    Start-Sleep -Milliseconds 250
                } while ($ready.Elapsed.TotalSeconds -lt 120)
                if ($catalog.Status -ne 200) { throw 'Inventory did not become ready after restart.' }
                $inventoryStopped = $false
            } else {
                $null = Proxy arm $id
                $proxyArmed = $true
                $first = Invoke-Cancel $id
                $fault = Proxy read
                if ($fault.phase -ne 'dropped' -or $fault.upstreamStatus -notin (200..299)) {
                    throw "Proxy did not observe and drop the first successful response: $($fault | ConvertTo-Json -Compress)"
                }
                $scenarios[$scenario].droppedUpstreamStatus = $fault.upstreamStatus
                Check 'Lost response cancellation is accepted as pending' (Test-State $first 202 'CANCELLATION_PENDING' $id) @($first.Status, $first.Body.status)
                Check 'Inventory has already released the exact stock before Orders receives acknowledgement' ((Get-Stock) -ceq $before)
                Test-Pending $id 'Order remains pending while acknowledgement is blocked'
                $null = Proxy disarm
                $proxyArmed = $false
            }
            Test-Recovery $id $before ([Diagnostics.Stopwatch]::StartNew())
        } catch {
            $errors.Add([ordered]@{ scenario = $scenario; message = $_.Exception.Message })
            Write-Warning "[$scenario] $($_.Exception.Message)"
        } finally {
            if ($inventoryStopped) { Invoke-Compose up --no-deps --wait --wait-timeout 120 inventory }
            if ($proxyArmed) { $null = Proxy disarm }
        }
    }
} catch {
    $errors.Add([ordered]@{ scenario = 'infrastructure'; message = $_.Exception.Message })
} finally {
    if ($queueCreated) {
        try { $null = Request $RabbitManagementUrl DELETE $queuePath $null $headers }
        catch { $errors.Add([ordered]@{ scenario = 'infrastructure'; message = $_.Exception.Message }) }
    }
    $outcome = if ($errors.Count) { 'ERROR' } elseif (@($checks | Where-Object status -EQ 'FAIL').Count) { 'FAIL' } else { 'PASS' }
    [ordered]@{ task = 'T2'; outcome = $outcome; scenarios = $scenarios; checks = $checks; errors = $errors } |
        ConvertTo-Json -Depth 9 | Set-Content -LiteralPath $ReportPath -Encoding utf8
    Write-Host "T2 outcome: $outcome"
}
if ($outcome -ne 'PASS') { exit 1 }
