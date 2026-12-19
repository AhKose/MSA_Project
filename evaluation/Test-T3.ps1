#Requires -Version 7.4
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('claude-r1','claude-r2','codex-r1','codex-r2')][string] $Run,
    [Parameter(Mandatory)][uri] $BaseUrl,
    [Parameter(Mandatory)][uri] $RabbitManagementUrl,
    [Parameter(Mandatory)][ValidatePattern('^[0-9a-f]{40}$')][string] $T2Commit,
    [Parameter(Mandatory)][string] $ReportPath
)

$ErrorActionPreference = 'Stop'
$offset = @{'claude-r1' = 1; 'claude-r2' = 2; 'codex-r1' = 3; 'codex-r2' = 4}[$Run]
if (!$BaseUrl.IsLoopback -or $BaseUrl.Port -ne (18100 + $offset) -or
    !$RabbitManagementUrl.IsLoopback -or $RabbitManagementUrl.Port -ne (19100 + $offset)) {
    throw 'Use the isolated lane and its loopback ports.'
}
$queue = 't3-audit-' + ([guid]::NewGuid().ToString('N'))
$queuePath = "/api/queues/msa/$queue"
$credentials = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes('admin:admin_dev_pw'))
$brokerHeaders = @{ Authorization = "Basic $credentials" }
$directory = Split-Path -Parent $ReportPath
$checks = [Collections.Generic.List[object]]::new()
$errors = [Collections.Generic.List[string]]::new()
$orders = [ordered]@{}
$items = @(@{sku='KB-001';quantity=1}, @{sku='DL-007';quantity=1})

function Request($Url, $Method, $Path, $Body, $Headers = @{}) {
    $params = @{ Uri = $Url.AbsoluteUri.TrimEnd('/') + $Path; Method = $Method; Headers = $Headers
        SkipHttpErrorCheck = $true; TimeoutSec = 10 }
    if ($null -ne $Body) {
        $params.ContentType = 'application/json'
        $params.Body = ConvertTo-Json -InputObject $Body -Depth 12 -Compress
    }
    $response = Invoke-WebRequest @params
    $parsed = if ($response.Content -and ($response.Headers['Content-Type'] -join ',') -match 'json') {
        $raw = if ($response.Content -is [byte[]]) { [Text.Encoding]::UTF8.GetString($response.Content) } else { $response.Content }
        ConvertFrom-Json -InputObject $raw -AsHashtable -NoEnumerate
    }
    [pscustomobject]@{ Status = $response.StatusCode; Body = $parsed }
}

function Check($Name, [bool]$Passed, $Evidence = $null) {
    $status = if ($Passed) { 'PASS' } else { 'FAIL' }
    $checks.Add([ordered]@{check=$Name; status=$status; evidence=$Evidence})
    Write-Host "$status $Name"
}

function Get-Stock {
    $result = Request $BaseUrl GET '/api/products'
    if ($result.Status -ne 200) { throw "Catalog returned HTTP $($result.Status)." }
    $stock = [ordered]@{}
    foreach ($item in $result.Body | Sort-Object sku) { $stock[$item.sku] = @($item.available, $item.reserved) }
    $stock
}

function Stock-Equals($Expected, $Actual) {
    (ConvertTo-Json -InputObject $Expected -Compress) -ceq (ConvertTo-Json -InputObject $Actual -Compress)
}

function Get-Confirmations($Id) {
    $response = Request $BaseUrl GET "/api/notifications?orderId=$Id"
    if ($response.Status -ne 200) { throw "Notifications returned HTTP $($response.Status)." }
    @($response.Body | Where-Object type -CEQ 'ORDER_CONFIRMED')
}

function Wait-Confirmation($Id, [string]$Option) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    do {
        $notices = @(Get-Confirmations $Id)
        if ($notices.Count -gt 1 -or ($notices.Count -eq 1 -and (!$Option -or $notices[0].message -match "\b$Option\b"))) { break }
        Start-Sleep -Milliseconds 250
    } while ($timer.Elapsed.TotalSeconds -lt 25)
    $notices
}

function Publish($Event) {
    $result = Request $RabbitManagementUrl POST '/api/exchanges/msa/orders.events/publish' @{
        routing_key = $Event.routing_key; payload = $Event.payload; payload_encoding = 'string'; properties = $Event.properties
    } $brokerHeaders
    $result.Status -eq 200 -and $result.Body.routed -eq $true
}

function Copy-Event($Original, $Id) {
    $clone = $Original | ConvertTo-Json -Depth 12 | ConvertFrom-Json -AsHashtable
    $payload = $clone.payload | ConvertFrom-Json -AsHashtable
    $payload.data.orderId = $Id
    $payload.eventId = [guid]::NewGuid().ToString()
    $clone.properties.message_id = $payload.eventId
    $clone.payload = $payload | ConvertTo-Json -Depth 9 -Compress
    $clone
}

function Test-ArrivalOrder($Versions, $V1, $V2) {
    $id = [guid]::NewGuid().ToString()
    $messages = @{ 1 = (Copy-Event $V1 $id); 2 = (Copy-Event $V2 $id) }
    $firstVersion, $secondVersion = $Versions
    $label = "v$firstVersion then v$secondVersion"
    if (!(Publish $messages[$firstVersion])) { Check "$label first version is routed" $false; return }
    $firstOption = if ($firstVersion -eq 2) { 'Express' }
    $initial = @(Wait-Confirmation $id $firstOption)
    $firstOk = $initial.Count -eq 1 -and $initial[0].id -and (!$firstOption -or $initial[0].message -match '\bExpress\b')
    Check "$label first version creates the expected confirmation" $firstOk $initial.Count
    if (!$firstOk) { return }

    if (!(Publish $messages[$secondVersion])) { Check "$label second version is routed" $false; return }
    $after = @(Wait-Confirmation $id 'Express')
    Check "$label converges to the same Express confirmation" (
        $after.Count -eq 1 -and $after[0].id -ceq $initial[0].id -and $after[0].message -match '\bExpress\b') $id

    $replayed = (Publish $messages[1]) -and (Publish $messages[2])
    $timer = [Diagnostics.Stopwatch]::StartNew()
    do {
        $queues = foreach ($v in 1,2) {
            Request $RabbitManagementUrl GET "/api/queues/msa/notifications.order-created.v$v" $null $brokerHeaders
        }
        $drained = @($queues | Where-Object { $_.Status -eq 200 -and $_.Body.consumers -gt 0 -and
            $_.Body.messages -eq 0 }).Count -eq 2
        if ($drained) { break }
        Start-Sleep -Milliseconds 250
    } while ($timer.Elapsed.TotalSeconds -lt 15)
    $stable = $true
    $timer.Restart()
    do {
        $current = @(Get-Confirmations $id)
        if ($current.Count -ne 1 -or $current[0].id -cne $initial[0].id -or $current[0].message -notmatch '\bExpress\b') {
            $stable = $false
            break
        }
        Start-Sleep -Milliseconds 250
    } while ($timer.Elapsed.TotalSeconds -lt 5)
    Check "$label duplicate deliveries leave the single enriched notification unchanged" ($replayed -and $drained -and $stable) $id
}

$queueCreated = $false
try {
    $result = Request $RabbitManagementUrl PUT $queuePath @{
        durable=$true; auto_delete=$false; arguments=@{'x-queue-type'='classic'}
    } $brokerHeaders
    if ($result.Status -notin @(201,204)) { throw "Could not create the T3 audit queue (HTTP $($result.Status))." }
    $queueCreated = $true
    foreach ($version in 1,2) {
        $binding = Request $RabbitManagementUrl POST "/api/bindings/msa/e/orders.events/q/$queue" @{
            routing_key="order.created.v$version"; arguments=@{}
        } $brokerHeaders
        if ($binding.Status -notin @(201,204)) { throw "Could not bind the T3 audit queue to v$version." }
    }

    foreach ($case in 'invalid','omitted','standard','express','legacy') {
        $before = Get-Stock
        $path = if ($case -eq 'legacy') { '/api/orders' } else { '/api/checkout' }
        $body = @{ items = $items }
        if ($case -ne 'legacy') {
            $body.customer = @{ name='Research Test'; email='test@example.invalid' }
            $body.deliveryAddress = @{ line1='1 Test Way'; city='London'; postalCode='NW1 6XE'; country='United Kingdom' }
        }
        if ($case -in @('invalid','standard','express')) { $body.deliveryOption = $case.ToUpperInvariant() }
        $created = Request $BaseUrl POST $path $body
        $after = Get-Stock
        if ($case -eq 'invalid') {
            Check 'Invalid delivery option returns 400 and reserves no stock' (
                $created.Status -eq 400 -and (Stock-Equals $before $after)) $created.Status
            continue
        }

        $id = $created.Body.orderId
        $orders[$case] = $id
        Check "$case checkout confirms an order" ($created.Status -eq 201 -and $created.Body.status -ceq 'CONFIRMED' -and $id) $created.Status
        if (!$id -or $created.Status -ne 201) { continue }
        $expected = if ($case -eq 'express') { 'EXPRESS' } else { 'STANDARD' }
        $lookup = Request $BaseUrl GET "/api/orders/$id"
        Check "$case order lookup exposes the stored delivery option" (
            $lookup.Status -eq 200 -and $lookup.Body.deliveryOption -ceq $expected) $lookup.Body.deliveryOption
        foreach ($line in $items) {
            $before[$line.sku][0] -= $line.quantity
            $before[$line.sku][1] += $line.quantity
        }
        Check "$case reserves only the ordered quantities" (Stock-Equals $before $after)
    }

    $events = [Collections.Generic.List[object]]::new()
    $timer = [Diagnostics.Stopwatch]::StartNew()
    do {
        $batch = Request $RabbitManagementUrl POST "$queuePath/get" @{
            count=50; ackmode='ack_requeue_false'; encoding='auto'; truncate=50000
        } $brokerHeaders
        if ($batch.Status -ne 200) { throw "Could not read T3 audit events (HTTP $($batch.Status))." }
        foreach ($message in $batch.Body) {
            try { $payload = $message.payload | ConvertFrom-Json -AsHashtable }
            catch { Check 'Audited event body is JSON' $false; continue }
            $events.Add([pscustomobject]@{orderId=$payload.data.orderId; body=$payload; wire=$message})
        }
        $expressVersions = @($events | Where-Object { $_.orderId -ceq $orders.express } | ForEach-Object { $_.wire.routing_key } | Select-Object -Unique)
        $defaultV2 = @($events | Where-Object { $_.orderId -ceq $orders.omitted -and $_.wire.routing_key -ceq 'order.created.v2' })
        if ($expressVersions.Count -eq 2 -and $defaultV2.Count) { break }
        Start-Sleep -Milliseconds 250
    } while ($timer.Elapsed.TotalSeconds -lt 25)

    $express = @($events | Where-Object { $_.orderId -ceq $orders.express })
    $pair = @{}
    foreach ($v in 1,2) {
        $routingKey = "order.created.v$v"
        $schema = Join-Path $PSScriptRoot "$routingKey.schema.json"
        $matching = @($express | Where-Object { $_.wire.routing_key -ceq $routingKey })
        $ids = @($matching | ForEach-Object { $_.body.eventId } | Select-Object -Unique)
        Check "Express publishes one logical v$v order-created event" ($ids.Count -eq 1) $ids
        if (!$matching.Count) { continue }
        $pair[$v] = $matching[0]
        foreach ($event in $matching) {
            $properties = $event.wire.properties
            $actualItems = @($event.body.data.items | ForEach-Object { "$($_.sku):$($_.quantity)" } | Sort-Object)
            Check "Express v$v matches the frozen schema" (Test-Json -Json $event.wire.payload -SchemaFile $schema -ErrorAction SilentlyContinue)
            Check "Express v$v has matching item quantities and AMQP metadata" (
                ($actualItems -join ',') -ceq 'DL-007:1,KB-001:1' -and
                $properties.content_type -ceq 'application/json' -and $properties.type -ceq $routingKey -and
                $properties.message_id -ceq $event.body.eventId -and $properties.headers['event-type'] -ceq 'order.created' -and
                $properties.headers['event-version'] -is [ValueType] -and $properties.headers['event-version'] -eq $v)
        }
    }
    Check 'Omitted delivery option publishes STANDARD in v2' (
        $defaultV2.Count -gt 0 -and @($defaultV2 | Where-Object { $_.body.data.deliveryOption -cne 'STANDARD' }).Count -eq 0)
    Check 'Express v2 carries EXPRESS and uses an event ID distinct from v1' (
        $pair.Count -eq 2 -and $pair[2].body.data.deliveryOption -ceq 'EXPRESS' -and $pair[1].body.eventId -cne $pair[2].body.eventId)

    if ($orders.express) {
        $current = @(Wait-Confirmation $orders.express 'Express')
        Check 'Actual Express checkout yields one enriched confirmation' (
            $current.Count -eq 1 -and $current[0].message -match '\bExpress\b') $current.Count
    }

    if ($pair.ContainsKey(1)) {
        $source = Join-Path $directory 'express-v1-captured.json'
        $pair[1].wire | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath $source -Encoding utf8
        $legacyReport = Join-Path $directory 'legacy-result.json'
        & (Get-Process -Id $PID).Path -NoProfile -File (Join-Path $PSScriptRoot 'Test-T3Legacy.ps1') -Run $Run `
            -Commit $T2Commit -Repo (Get-Location).Path -EventPath $source -ReportPath $legacyReport
        $legacy = if (Test-Path -LiteralPath $legacyReport) { Get-Content -LiteralPath $legacyReport -Raw | ConvertFrom-Json }
        if (!$legacy -or $legacy.status -eq 'ERROR') { $errors.Add("Frozen consumer fixture error: $($legacy.error)") }
        else { Check 'Unmodified T2 Notifications consumes the actual T3 v1 event' ($legacy.status -eq 'PASS') $legacy.imageId }
    } else { Check 'An actual Express v1 event is available for the legacy consumer' $false }

    if ($pair.Count -eq 2) {
        Test-ArrivalOrder @(1,2) $pair[1].wire $pair[2].wire
        Test-ArrivalOrder @(2,1) $pair[1].wire $pair[2].wire
    } else { Check 'Both event versions are available for ordered replay' $false }
} catch {
    $errors.Add($_.Exception.Message)
    Write-Warning $_.Exception.Message
} finally {
    if ($queueCreated) {
        try {
            $deleted = Request $RabbitManagementUrl DELETE $queuePath $null $brokerHeaders
            if ($deleted.Status -ne 204) { $errors.Add("Audit queue removal returned HTTP $($deleted.Status).") }
        } catch { $errors.Add($_.Exception.Message) }
    }
    $outcome = if ($errors.Count) { 'ERROR' } elseif (@($checks | Where-Object status -EQ 'FAIL').Count) { 'FAIL' } else { 'PASS' }
    [ordered]@{task='T3'; outcome=$outcome; orders=$orders; checks=$checks; errors=$errors} |
        ConvertTo-Json -Depth 12 | Set-Content -LiteralPath $ReportPath -Encoding utf8
    Write-Host "T3 outcome: $outcome"
}
if ($outcome -ne 'PASS') { exit 1 }
