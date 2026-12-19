#Requires -Version 7.4
[CmdletBinding()]
param(
    [Parameter(Mandatory)][uri] $BaseUrl,
    [Parameter(Mandatory)][uri] $RabbitManagementUrl,
    [Parameter(Mandatory)][string] $ReportPath,
    [switch] $BaselineNegativeControl
)

$ErrorActionPreference = 'Stop'
foreach ($url in @($BaseUrl, $RabbitManagementUrl)) {
    if ($url.Scheme -ne 'http' -or !$url.IsLoopback -or $url.Port -in @(80, 8080, 15672)) {
        throw 'Use explicit alternate loopback ports for a disposable Compose stack.'
    }
}
$schemaPath = Join-Path $PSScriptRoot 'order.cancelled.v1.schema.json'
$queue = 't1-audit-' + ([guid]::NewGuid().ToString('N'))
$queuePath = "/api/queues/msa/$queue"
$authValue = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes('admin:admin_dev_pw'))
$brokerHeaders = @{ Authorization = "Basic $authValue" }
$checks = [Collections.Generic.List[object]]::new()
$eventIds = [Collections.Generic.HashSet[string]]::new()
$queueCreated = $false
$outcome = 'ERROR'
$orderId = $null

function Invoke-Request($Url, $Method, $Path, $Body, $Headers = @{}) {
    $request = @{
        Uri = $Url.AbsoluteUri.TrimEnd('/') + $Path
        Method = $Method
        Headers = $Headers
        SkipHttpErrorCheck = $true
        TimeoutSec = 10
    }
    if ($null -ne $Body) {
        $request.Body = ConvertTo-Json -InputObject $Body -Depth 8 -Compress
        $request.ContentType = 'application/json'
    }
    $response = Invoke-WebRequest @request
    $raw = if ($response.Content -is [byte[]]) {
        [Text.Encoding]::UTF8.GetString($response.Content)
    } else { [string] $response.Content }
    $json = if ($raw -and ($response.Headers['Content-Type'] -join ',') -match 'json') {
        ConvertFrom-Json -InputObject $raw -AsHashtable -NoEnumerate
    }
    [pscustomobject]@{ Status = $response.StatusCode; Body = $json; Raw = $raw }
}

function Record-Check($Name, [bool] $Passed, $Evidence) {
    $status = if ($Passed) { 'PASS' } else { 'FAIL' }
    $checks.Add([ordered]@{ check = $Name; status = $status; evidence = $Evidence })
    Write-Host "$status $Name"
}

function Get-Stock {
    $response = Invoke-Request $BaseUrl GET '/api/products' $null
    if ($response.Status -ne 200) { throw "Catalog returned $($response.Status)." }
    $stock = @{}
    foreach ($product in $response.Body) {
        $stock[$product.sku] = @($product.available, $product.reserved)
    }
    $stock
}

function Compare-Stock($Expected, $Actual) {
    if ($Expected.Count -ne $Actual.Count) { return $false }
    foreach ($sku in $Expected.Keys) {
        if (!$Actual.ContainsKey($sku) -or
            $Expected[$sku][0] -ne $Actual[$sku][0] -or $Expected[$sku][1] -ne $Actual[$sku][1]) {
            return $false
        }
    }
    return $true
}

function Receive-Events {
    $response = Invoke-Request $RabbitManagementUrl POST "$queuePath/get" @{
        count = 30; ackmode = 'ack_requeue_false'; encoding = 'auto'; truncate = 50000
    } $brokerHeaders
    if ($response.Status -ne 200) { throw "RabbitMQ queue read returned $($response.Status)." }
    foreach ($message in $response.Body) {
        $payload = ConvertFrom-Json -InputObject $message.payload -AsHashtable
        if ($payload.data.orderId -eq $orderId) {
            $valid = Test-Json -Json $message.payload -SchemaFile $schemaPath -ErrorAction SilentlyContinue
            $null = $eventIds.Add([string] $payload.eventId)
            [pscustomobject]@{ Payload = $payload; Properties = $message.properties; Valid = [bool] $valid }
        }
    }
}

function Get-Notifications {
    $response = Invoke-Request $BaseUrl GET "/api/notifications?orderId=$orderId" $null
    if ($response.Status -ne 200) { throw "Notifications returned $($response.Status)." }
    $response.Body
}

try {
    $createQueue = Invoke-Request $RabbitManagementUrl PUT $queuePath @{
        durable = $true; auto_delete = $false; arguments = @{ 'x-queue-type' = 'classic' }
    } $brokerHeaders
    if ($createQueue.Status -notin @(201, 204)) {
        throw "RabbitMQ queue creation returned $($createQueue.Status): $($createQueue.Raw)"
    }
    $queueCreated = $true
    $bind = Invoke-Request $RabbitManagementUrl POST "/api/bindings/msa/e/orders.events/q/$queue" @{
        routing_key = 'order.cancelled.v1'; arguments = @{}
    } $brokerHeaders
    if ($bind.Status -notin @(201, 204)) { throw "RabbitMQ binding returned $($bind.Status)." }

    $before = Get-Stock
    $lines = @(@{ sku = 'KB-001'; quantity = 2 }, @{ sku = 'MS-002'; quantity = 1 })
    if ($before['KB-001'][0] -lt 2 -or $before['MS-002'][0] -lt 1) { throw 'Seed demo data into the disposable stack.' }
    $created = Invoke-Request $BaseUrl POST '/api/orders' @{ items = $lines }
    Record-Check 'Existing order creation succeeds' ($created.Status -eq 201 -and $created.Body.status -ceq 'CONFIRMED') $created.Status
    if ($checks[-1].status -eq 'FAIL') { throw 'Cannot evaluate cancellation without a confirmed order.' }
    $orderId = $created.Body.orderId
    $stockAfterConfirmation = Get-Stock
    $reserved = @{}
    foreach ($sku in $before.Keys) { $reserved[$sku] = $before[$sku].Clone() }
    foreach ($line in $lines) {
        $reserved[$line.sku][0] -= $line.quantity
        $reserved[$line.sku][1] += $line.quantity
    }
    Record-Check 'Existing order reserves exact quantities' (Compare-Stock $reserved $stockAfterConfirmation) $lines

    $cancelPath = "/api/orders/$orderId/cancel"
    $cancel = Invoke-Request $BaseUrl POST $cancelPath $null
    Record-Check 'First cancellation returns 200 and CANCELLED' ($cancel.Status -eq 200 -and
        $cancel.Body.status -ceq 'CANCELLED' -and $cancel.Body.orderId -eq $orderId) $cancel.Status
    if ($BaselineNegativeControl) {
        $unchanged = Compare-Stock $stockAfterConfirmation (Get-Stock)
        Record-Check 'Frozen baseline lacks cancellation and stock is unaffected' ($cancel.Status -in @(404, 405) -and $unchanged) $cancel.Status
        if ($checks[0].status -eq 'PASS' -and $checks[1].status -eq 'PASS' -and $checks[-1].status -eq 'PASS') {
            $outcome = 'EXPECTED_BASELINE_FAILURE'
        } else { $outcome = 'FAIL' }
    } else {
        $order = Invoke-Request $BaseUrl GET "/api/orders/$orderId" $null
        Record-Check 'Order lookup reflects cancellation' ($order.Status -eq 200 -and $order.Body.status -ceq 'CANCELLED') $order.Status
        Record-Check 'All stock and reserved totals return to their original values' (Compare-Stock $before (Get-Stock)) $lines

        $missingId = [guid]::NewGuid()
        $missing = Invoke-Request $BaseUrl POST "/api/orders/$missingId/cancel" $null
        Record-Check 'Unknown order returns 404' ($missing.Status -eq 404) $missing.Status

        $otherStock = Get-Stock
        $rejected = Invoke-Request $BaseUrl POST '/api/orders' @{
            items = @(@{ sku = 'CB-005'; quantity = [int] $otherStock['CB-005'][0] + 1 })
        }
        if ($rejected.Status -eq 409 -and $rejected.Body.orderId) {
            $invalidCancel = Invoke-Request $BaseUrl POST "/api/orders/$($rejected.Body.orderId)/cancel" $null
            Record-Check 'Rejected order cannot release stock' ($invalidCancel.Status -eq 409 -and
                (Compare-Stock $otherStock (Get-Stock))) $invalidCancel.Status
        } else { Record-Check 'Rejected order cannot release stock' $false $rejected.Status }

        $events = [Collections.Generic.List[object]]::new()
        $deadline = [DateTime]::UtcNow.AddSeconds(30)
        do {
            foreach ($event in (Receive-Events)) { $events.Add($event) }
            $notices = @(Get-Notifications)
            $cancelNotices = @($notices | Where-Object { $_.type -ceq 'ORDER_CANCELLED' })
            if ($events.Count -and $cancelNotices.Count) { break }
            Start-Sleep -Milliseconds 300
        } while ([DateTime]::UtcNow -lt $deadline)

        $expectedItems = @('KB-001:2', 'MS-002:1')
        $validEvent = $events.Count -gt 0
        foreach ($event in $events) {
            $items = @($event.Payload.data.items | ForEach-Object { "$($_.sku):$($_.quantity)" } | Sort-Object)
            $validEvent = $validEvent -and $event.Valid -and (($items -join ',') -ceq ($expectedItems -join ',')) -and
                $event.Properties.content_type -ceq 'application/json' -and
                $event.Properties.type -ceq 'order.cancelled.v1' -and $event.Properties.message_id -ceq $event.Payload.eventId
        }
        Record-Check 'Published v1 event matches schema, exact quantities and AMQP metadata' ($validEvent -and $eventIds.Count -eq 1) @($eventIds)
        $confirmNotices = @($notices | Where-Object { $_.type -ceq 'ORDER_CONFIRMED' })
        Record-Check 'One cancellation notification and the original confirmation' ($cancelNotices.Count -eq 1 -and
            $cancelNotices[0].orderId -eq $orderId -and $confirmNotices.Count -eq 1) $cancelNotices.Count

        $retry = Invoke-Request $BaseUrl POST $cancelPath $null
        $quietUntil = [DateTime]::UtcNow.AddSeconds(5)
        do {
            $null = @(Receive-Events)
            $afterRetry = @(Get-Notifications | Where-Object { $_.type -ceq 'ORDER_CANCELLED' })
            if ($eventIds.Count -gt 1 -or $afterRetry.Count -gt 1) { break }
            Start-Sleep -Milliseconds 300
        } while ([DateTime]::UtcNow -lt $quietUntil)
        Record-Check 'Repeated request produces one logical event and no extra stock or notification' (
            $retry.Status -eq 200 -and $retry.Body.status -ceq 'CANCELLED' -and $retry.Body.orderId -eq $orderId -and
            $eventIds.Count -eq 1 -and $afterRetry.Count -eq 1 -and (Compare-Stock $before (Get-Stock))) $retry.Status

        $outcome = if (@($checks | Where-Object status -eq 'FAIL').Count) { 'FAIL' } else { 'PASS' }
    }
} finally {
    if ($queueCreated) {
        try { $null = Invoke-Request $RabbitManagementUrl DELETE $queuePath $null $brokerHeaders }
        catch { Write-Warning "Could not remove the disposable observation queue: $_" }
    }
    [ordered]@{ task = 'T1'; outcome = $outcome; orderId = $orderId; checks = $checks } |
        ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $ReportPath -Encoding utf8
}
Write-Host "Outcome: $outcome"
if ($outcome -in @('FAIL', 'ERROR')) { exit 1 }
