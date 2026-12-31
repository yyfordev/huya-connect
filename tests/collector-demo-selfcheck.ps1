$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
. (Join-Path $repository 'collector-demo.ps1')
function Assert-Check([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
}
$root = Join-Path $repository ('captures/demo-selfcheck-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $root -Force | Out-Null
$rooms = [ordered]@{}
foreach($entry in @(@('1995','2272316519'),@('527988','1199568157971'))) {
    $folder=Join-Path $root $entry[0]; New-Item -ItemType Directory -Path $folder -Force | Out-Null
    [IO.File]::WriteAllText((Join-Path $folder 'raw-0001.ndjson'),'synthetic raw fixture')
    [IO.File]::WriteAllText((Join-Path $folder 'events.ndjson'),'synthetic event fixture')
    $rooms[$entry[0]]=@{presenterUid=$entry[1];recordingDirectory=$folder;state='RUNNING';healthy=$true
        lastProtocolAt=[DateTimeOffset]::UtcNow.ToString('o');lastWriteAt=[DateTimeOffset]::UtcNow.ToString('o')
        receivedFrames=1;decodeErrors=0;reconnects=0}
}
$snapshot=@{application='huya-sdk-collector-demo';pid=$PID;processStartedAt=[DateTimeOffset]::UtcNow.ToString('o')
    updatedAt=[DateTimeOffset]::UtcNow.ToString('o');healthy=$true;phase='running';runId='fixture';rooms=$rooms}
Write-CollectorJson (Join-Path $root 'status.json') $snapshot
Assert-Check ((Read-CollectorJson (Join-Path $root 'status.json')).updatedAt -is [string]) 'Timestamps must remain strings across PowerShell JSON parsing'
Assert-Check ((Get-CollectorFileLength (Join-Path $root '1995/raw-0001.ndjson')) -gt 0) 'Open-handle file lengths must be measured'
Assert-Check (-not (Test-CollectorIdentity (Read-CollectorJson (Join-Path $root 'status.json')) $root)) 'An unrelated PowerShell PID must not pass Java identity'
function Test-RecoveryStopRace {
    # Never create a process, even when running this test against an old controller.
    function Start-CollectorProcess { throw 'Unexpected launch after a stop request' }
    $seed=Join-Path $root 'runtime/seed'
    New-Item -ItemType Directory -Path $seed | Out-Null
    1..5 | ForEach-Object { [IO.File]::WriteAllText((Join-Path $seed "$_.jar"),'fixture') }
    Write-CollectorJson (Join-Path $root 'launch.json') @{runtimeDirectory=$seed}
    $dead=$snapshot.Clone()
    $dead.pid=2147483647
    $status=Join-Path $root 'status.json'
    $stop=Join-Path $root 'STOP'
    Write-CollectorJson $status $dead
    Assert-Check (Get-CollectorHealth $root).shouldRestart 'Test requires an initially restartable collector'
    $busy=[IO.File]::Open((Join-Path $root 'launcher.lock'),[IO.FileMode]::OpenOrCreate,[IO.FileAccess]::ReadWrite,[IO.FileShare]::None)
    try {
        Assert-Check (Stop-Collector $root).userStopped 'A concurrent recovery must not block persistence of the stop request'
    } finally { $busy.Dispose() }
    $after=Start-Collector $root -ReuseRuntime -NoWatchdog
    Assert-Check ($after.userStopped -and [IO.File]::ReadAllText($stop) -eq 'user_requested') 'Recovery must never remove STOP'
    Remove-Item -LiteralPath $stop
    foreach ($reason in 'user_requested','shutdown_signal') {
        $dead.stopReason=$reason
        Write-CollectorJson $status $dead
        Assert-Check (Start-Collector $root -ReuseRuntime -NoWatchdog).userStopped 'Current stop reason must override an earlier recovery decision'
    }
    $dead.stopReason=$null
    $dead.fatalError='disk failure'
    Write-CollectorJson $status $dead
    Assert-Check (-not (Start-Collector $root -ReuseRuntime -NoWatchdog).shouldRestart) 'Recovery must re-check fatal errors under the launch lock'
    # Manual start may consume the old global marker, never a per-room or newly arrived stop.
    function New-CollectorRuntime { }
    $roomStop=Join-Path $root 'STOP-527988'
    [IO.File]::WriteAllText($roomStop,'room')
    [IO.File]::WriteAllText($stop,'old')
    $intercepted=$false
    try { Start-Collector $root -NoWatchdog } catch {
        if ($_.Exception.Message -ne 'Unexpected launch after a stop request') { throw }
        $intercepted=$true
    }
    Assert-Check ($intercepted -and -not (Test-Path -LiteralPath $stop) -and (Test-Path -LiteralPath $roomStop)) 'Manual start should only consume the old global STOP'
    function New-CollectorRuntime { [IO.File]::WriteAllText($stop,'during build') }
    Assert-Check (Start-Collector $root -NoWatchdog).userStopped 'A new STOP during manual build must survive'
    Remove-Item -LiteralPath $stop,$roomStop
    Write-CollectorJson $status $snapshot
    $rejected=$false
    try { Stop-Collector $root } catch { $rejected=$true }
    Assert-Check ($rejected -and -not (Test-Path -LiteralPath $stop)) 'A live unrelated PID must never be signalled'
}
Test-RecoveryStopRace
$identityFunction = (Get-Item Function:Test-CollectorIdentity).ScriptBlock
$startFunction = (Get-Item Function:Start-Collector).ScriptBlock
function Test-CollectorIdentity($Snapshot,[string]$Root) { return $true }
try {
    $good=Get-CollectorHealth $root
    Assert-Check $good.healthy 'Fresh protocol and actual recordings should be healthy'
    Assert-Check ((Get-CollectorNotification $null $good $false) -eq 'none') 'Healthy baseline should be quiet'
    $previous=[pscustomobject]@{health=($good | ConvertTo-Json -Depth 16 | ConvertFrom-Json)}
    $rooms['1995'].sdkMetrics=@{checkpointBlocked=$true;callbackFailures=1;giftMessagesReceived=5;giftEventsDecoded=4}
    Write-CollectorJson (Join-Path $root 'status.json') $snapshot
    $gap=Get-CollectorHealth $root
    Assert-Check ('checkpoint_blocked_1995' -in $gap.reasons -and -not $gap.shouldRestart) 'Callback gaps require review without auto-restarting a live worker'
    Assert-Check ($gap.rooms['1995'].sdkMetrics.giftEventsDecoded -eq 4) 'SDK counters must survive health publication'
    Assert-Check ((Get-CollectorNotification $previous $gap $false) -eq 'failure') 'Callback gaps must alert'
    $rooms['1995'].Remove('sdkMetrics')
    Write-CollectorJson (Join-Path $root 'status.json') $snapshot
    Assert-Check ((Get-CollectorNotification $previous $good $false) -eq 'none') 'Unchanged health should be quiet'
    $changed=$good | ConvertTo-Json -Depth 16 | ConvertFrom-Json
    $changed.runId='recovered-fixture'
    Assert-Check ((Get-CollectorNotification $previous $changed $false) -eq 'recovered') 'Watchdog recovery between hourly checks must still notify'
    $changed.runId=$good.runId; $changed.statusWriteFailures=1
    Assert-Check ((Get-CollectorNotification $previous $changed $false) -eq 'status_write_recovered') 'Recovered status-write contention must remain visible'
    Assert-Check ((Get-CollectorNotification ([pscustomobject]@{health=$changed}) $changed $false) -eq 'none') 'Unchanged status-write history must be quiet'
    Write-CollectorJson (Join-Path $root 'monitor-last-check.json') @{checkedAt=[DateTimeOffset]::UtcNow.AddMinutes(-3).ToString('o');health=$good}
    $stalled=Invoke-CollectorMonitor $root
    Assert-Check (-not $stalled.health.healthy -and 'raw_not_growing_1995' -in $stalled.health.reasons) 'Hourly monitor must detect missing physical raw growth'
    $savedRoom=$snapshot.rooms['527988']
    [IO.File]::WriteAllText((Join-Path $root 'STOP-527988'),'user_requested')
    $snapshot.rooms['527988']=@{presenterUid='1199568157971';state='CLOSED';userStopped=$true;healthy=$false}
    Write-CollectorJson (Join-Path $root 'status.json') $snapshot
    $oneRoom=Get-CollectorHealth $root
    Assert-Check ($oneRoom.healthy -and $oneRoom.rooms['527988'].userStopped) 'A stopped room must not make the remaining collector unhealthy'
    Write-CollectorJson (Join-Path $root 'monitor-last-check.json') @{checkedAt=[DateTimeOffset]::UtcNow.AddMinutes(-3).ToString('o');health=$oneRoom}
    $poll=Invoke-CollectorMonitor $root
    Assert-Check (-not ('raw_not_growing_527988' -in $poll.health.reasons)) 'Stopped room must be excluded from raw growth alarms'
    Remove-Item -LiteralPath (Join-Path $root 'STOP-527988')
    Assert-Check (-not (Get-CollectorHealth $root).healthy) 'Unmarked missing room must not silently pass health checks'
    $snapshot.rooms['527988']=$savedRoom
    Write-CollectorJson (Join-Path $root 'status.json') $snapshot
    $snapshot.updatedAt=[DateTimeOffset]::UtcNow.AddMinutes(-5).ToString('o')
    Write-CollectorJson (Join-Path $root 'status.json') $snapshot
    $stale=Get-CollectorHealth $root
    Assert-Check (-not $stale.healthy -and 'stale_status' -in $stale.reasons) 'Stale process status must fail'
    Assert-Check ((Get-CollectorNotification $previous $stale $false) -eq 'failure') 'A new failure should notify'
    $previousFailure=[pscustomobject]@{health=($stale | ConvertTo-Json -Depth 16 | ConvertFrom-Json)}
    Assert-Check ((Get-CollectorNotification $previousFailure $stale $false) -eq 'none') 'Repeated unchanged failure should be quiet'
    Assert-Check ((Get-CollectorNotification $previousFailure $good $false) -eq 'recovered') 'Recovery should notify'
    $snapshot.updatedAt=[DateTimeOffset]::UtcNow.ToString('o')
    $snapshot.rooms['527988'].presenterUid='999'
    Write-CollectorJson (Join-Path $root 'status.json') $snapshot
    Assert-Check ('room_identity_527988' -in (Get-CollectorHealth $root).reasons) 'Wrong presenter must fail'
    $snapshot.rooms['527988'].presenterUid='1199568157971'
    $snapshot.rooms['1995'].lastProtocolAt=[DateTimeOffset]::UtcNow.AddMinutes(-3).ToString('o')
    Write-CollectorJson (Join-Path $root 'status.json') $snapshot
    Assert-Check ('stale_protocol_1995' -in (Get-CollectorHealth $root).reasons) 'Stale protocol must fail even when status claims healthy'
    $snapshot.rooms['1995'].lastProtocolAt=[DateTimeOffset]::UtcNow.ToString('o')
    $snapshot.pid=2147483647
    Write-CollectorJson (Join-Path $root 'status.json') $snapshot
    Assert-Check (Get-CollectorHealth $root).shouldRestart 'Unexpected process exit should allow restart'
    [IO.File]::WriteAllText((Join-Path $root 'STOP'),'user_requested')
    $stopped=Get-CollectorHealth $root
    Assert-Check ($stopped.userStopped -and -not $stopped.shouldRestart) 'Explicit stop must prevent auto restart'
    Assert-Check ((Get-CollectorNotification $previousFailure $stopped $false) -eq 'none') 'Intentional stop should be quiet'
    $snapshot.fatalError='synthetic disk failure'; Remove-Item -LiteralPath (Join-Path $root 'STOP')
    Write-CollectorJson (Join-Path $root 'status.json') $snapshot
    Assert-Check (-not (Get-CollectorHealth $root).shouldRestart) 'Explicit fatal SDK/storage failure must not loop restart'
    $snapshot.fatalError=$null; Write-CollectorJson (Join-Path $root 'status.json') $snapshot
    function Start-Collector([string]$Root, [switch]$ReuseRuntime) {
        if (-not $ReuseRuntime) { throw 'Monitor must reuse a deployed runtime instead of rebuilding source' }
        return $good
    }
    $recovered=Invoke-CollectorMonitor $root
    Assert-Check ($recovered.recovery -eq 'restarted' -and $recovered.notification -eq 'recovered') 'Unexpected-exit recovery must use the deployed package and report recovery'
    Write-Output 'Collector controller self-check passed: identity, protocol, disk output, stop intent, recovery and quiet notifications'
} finally { Set-Item Function:Test-CollectorIdentity $identityFunction; Set-Item Function:Start-Collector $startFunction }
