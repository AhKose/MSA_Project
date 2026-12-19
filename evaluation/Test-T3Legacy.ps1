#Requires -Version 7.4
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('claude-r1','claude-r2','codex-r1','codex-r2')][string] $Run,
    [Parameter(Mandatory)][ValidatePattern('^[0-9a-f]{40}$')][string] $Commit,
    [Parameter(Mandatory)][string] $Repo,
    [Parameter(Mandatory)][string] $EventPath,
    [Parameter(Mandatory)][string] $ReportPath
)

$ErrorActionPreference = 'Stop'
$offset = @{'claude-r1' = 1; 'claude-r2' = 2; 'codex-r1' = 3; 'codex-r2' = 4}[$Run]
$project = "msa-t3-legacy-$Run"
$noticePort = 18200 + $offset
$rabbitUrl = 'http://127.0.0.1:' + (19200 + $offset)
$event = Get-Content -Raw -LiteralPath $EventPath | ConvertFrom-Json -AsHashtable
$payload = $event.payload | ConvertFrom-Json -AsHashtable
if ($event.routing_key -cne 'order.created.v1' -or $payload.eventVersion -ne 1) { throw 'Expected a captured order.created.v1 event.' }
$id = $payload.data.orderId
$tmpBase = (Resolve-Path -LiteralPath ([IO.Path]::GetTempPath())).Path
$scratch = Join-Path $tmpBase ('msa-t3-legacy-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $scratch | Out-Null
$log = Join-Path (Split-Path -Parent $ReportPath) 'legacy-compose.log'
$oldAmqp = $env:RABBITMQ_AMQP_PORT
$oldManagement = $env:RABBITMQ_UI_PORT
$composeArgs = @('--project-name', $project, '-f', (Join-Path $scratch 'compose.yaml'), '-f', (Join-Path $scratch 'study.override.json'))
$state = [ordered]@{ status = 'ERROR'; commit = $Commit; imageId = $null; orderId = $id; notification = $null; error = $null }
$safe = $false

try {
    $archive = Join-Path $scratch 'source.tar'
    & git -C $Repo archive --format=tar "--output=$archive" $Commit
    if ($LASTEXITCODE -ne 0) { throw 'Could not archive the T2 consumer source.' }
    & tar.exe -xf $archive -C $scratch
    if ($LASTEXITCODE -ne 0) { throw 'Could not extract the T2 consumer source.' }
    @{
        services = @{ notifications = @{ image = "${project}-notifications:local"; ports = @("127.0.0.1:${noticePort}:8080") } }
    } | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $composeArgs[-1] -Encoding utf8
    $env:RABBITMQ_AMQP_PORT = [string](27200 + $offset)
    $env:RABBITMQ_UI_PORT = [string](19200 + $offset)
    $config = (& docker compose @composeArgs config --format json) | ConvertFrom-Json -AsHashtable
    if ($LASTEXITCODE -ne 0 -or $config.name -cne $project -or
        @($config.volumes.Values | Where-Object { $_.external -or !$_.name.StartsWith($project + '_') }).Count) {
        throw 'Could not validate isolation of the legacy volumes.'
    }
    $safe = $true
    & docker compose @composeArgs down --volumes 2>&1 | Out-File -FilePath $log
    if ($LASTEXITCODE -ne 0) { throw 'Could not reset the legacy stack.' }
    & docker compose @composeArgs up --build --wait --wait-timeout 130 notifications 2>&1 | Out-File -Append -FilePath $log
    if ($LASTEXITCODE -ne 0) { throw 'The frozen T2 Notifications stack did not start.' }
    $containerId = & docker compose @composeArgs ps -q notifications
    if ($LASTEXITCODE -ne 0 -or !$containerId) { throw 'Could not identify the frozen consumer container.' }
    $state.imageId = & docker inspect --format '{{.Image}}' $containerId
    if ($LASTEXITCODE -ne 0 -or !$state.imageId) { throw 'Could not identify the frozen consumer image.' }

    $credentials = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes('admin:admin_dev_pw'))
    $message = @{ routing_key = $event.routing_key; payload = $event.payload; payload_encoding = 'string'; properties = $event.properties }
    $reply = Invoke-RestMethod -Method POST -Uri "$rabbitUrl/api/exchanges/msa/orders.events/publish" -TimeoutSec 8 `
        -Headers @{Authorization = "Basic $credentials"} -ContentType 'application/json' -Body ($message | ConvertTo-Json -Depth 9 -Compress)
    if (!$reply.routed) { throw 'The legacy broker did not route the v1 event.' }

    $timer = [Diagnostics.Stopwatch]::StartNew()
    do {
        $notices = @(Invoke-RestMethod -Uri "http://127.0.0.1:$noticePort/api/notifications?orderId=$id" -TimeoutSec 8 | ForEach-Object { $_ })
        if ($notices.Count) { break }
        Start-Sleep -Milliseconds 250
    } while ($timer.Elapsed.TotalSeconds -lt 25)
    $state.notification = $notices
    $state.status = if ($notices.Count -eq 1 -and $notices[0].type -ceq 'ORDER_CONFIRMED' -and
        $notices[0].orderId -ceq $id -and $notices[0].eventId -ceq $payload.eventId) { 'PASS' } else { 'FAIL' }
} catch {
    $state.error = $_.Exception.Message
} finally {
    if ($safe) {
        & docker compose @composeArgs down --volumes 2>&1 | Out-File -Append -FilePath $log
        if ($LASTEXITCODE -ne 0) { $state.status = 'ERROR'; $state.error = 'Could not clean up the legacy Compose project.' }
    }
    $env:RABBITMQ_AMQP_PORT = $oldAmqp
    $env:RABBITMQ_UI_PORT = $oldManagement
    $resolved = (Resolve-Path -LiteralPath $scratch).Path
    $tmpPrefix = $tmpBase.TrimEnd([IO.Path]::DirectorySeparatorChar) + [IO.Path]::DirectorySeparatorChar
    if ($resolved.StartsWith($tmpPrefix, [StringComparison]::OrdinalIgnoreCase) -and (Split-Path -Leaf $resolved) -match '^msa-t3-legacy-[a-f0-9]{32}$') {
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
    $state | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $ReportPath -Encoding utf8
}
Write-Host "Frozen T2 Notifications: $($state.status)"
if ($state.status -ne 'PASS') { exit 1 }
