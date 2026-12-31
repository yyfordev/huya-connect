# Build in a disposable source tree, without installing artifacts or launching a collector.
$ErrorActionPreference='Stop'
$repository=Split-Path -Parent $PSScriptRoot
. (Join-Path $repository 'collector-demo.ps1')
function Start-CollectorProcess { throw 'Process creation is forbidden in the offline runtime self-check' }
function Assert-Rejected([scriptblock]$Operation, [string]$Message) {
    try { & $Operation } catch { return }
    throw $Message
}
$work=Join-Path ([IO.Path]::GetTempPath()) ('huya runtime test '+[guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $work | Out-Null
try {
    $collectorProject=Join-Path $work 'project'
    New-Item -ItemType Directory -Path $collectorProject | Out-Null
    foreach($file in 'pom.xml','LICENSE') {
        Copy-Item -LiteralPath (Join-Path $repository $file) -Destination $collectorProject
    }
    [xml]$pom=Get-Content -LiteralPath (Join-Path $collectorProject 'pom.xml') -Raw
    $version=$pom.project.version
    foreach($module in 'sdk','legacy-demo','collector-demo') {
        $from=Join-Path $repository $module
        $to=Join-Path $collectorProject $module
        New-Item -ItemType Directory -Path $to | Out-Null
        Copy-Item -LiteralPath (Join-Path $from 'pom.xml') -Destination $to
        [xml]$child=Get-Content -LiteralPath (Join-Path $to 'pom.xml') -Raw
        if ($child.project.parent.version -ne $version -or ($child.project.version -and $child.project.version -ne $version)) {
            throw "Module version drift in $module"
        }
        if ($module -ne 'legacy-demo') { Copy-Item -LiteralPath (Join-Path $from 'src') -Destination $to -Recurse }
    }
    $stale=Join-Path $collectorProject 'collector-demo/target/dependency'
    New-Item -ItemType Directory -Path $stale -Force | Out-Null
    [IO.File]::WriteAllText((Join-Path $stale 'huya-connect-sdk-0.0.0-stale.jar'),'stale')
    $root=Join-Path $work 'synthetic'
    $runtime=Join-Path $root 'runtime/seed'
    New-CollectorRuntime $runtime
    Assert-CollectorRuntime $runtime $version
    $sdk=Join-Path $runtime "huya-connect-sdk-$version.jar"
    if (-not (Test-Path -LiteralPath $sdk) -or @(Get-ChildItem -LiteralPath $runtime -Filter '*.jar').Count -ne 5) {
        throw 'Expected one SDK, collector and three Jackson artifacts'
    }
    $built=Join-Path $collectorProject "sdk/target/huya-connect-sdk-$version.jar"
    if ((Get-FileHash -LiteralPath $sdk).Hash -ne (Get-FileHash -LiteralPath $built).Hash) {
        throw 'The runtime must use this reactor build of the SDK'
    }
    $sample='{"roomId":"123","sequence":1,"receivedAt":"1970-01-01T00:00:00Z","base64":"DA=="}'
    [IO.File]::WriteAllText((Join-Path $root 'raw-0001.ndjson'),$sample)
    $output=& java -cp (Join-Path $runtime '*') dev.huya.connect.sdk.CaptureExample --replay $root
    if ($LASTEXITCODE -ne 0 -or $output -ne 'Replay frames=1, pushes=0') { throw 'Staged SDK replay failed' }
    Assert-Rejected { New-CollectorRuntime $runtime } 'Build may not reuse a populated output directory'
    Assert-Rejected { Assert-CollectorRuntime $runtime '9.9.9' } 'Unexpected SDK version accepted'
    $duplicate=Join-Path $runtime 'renamed.jar'
    Copy-Item -LiteralPath $sdk -Destination $duplicate
    Assert-Rejected { Assert-CollectorRuntime $runtime } 'Duplicate SDK accepted under another name'
    Write-CollectorJson (Join-Path $root 'launch.json') @{runtimeDirectory=$runtime}
    try {
        Start-Collector $root -ReuseRuntime -NoWatchdog
        throw 'Invalid runtime reached start'
    } catch { if ($_.Exception.Message -notmatch 'Invalid collector runtime') { throw } }
    Remove-Item -LiteralPath $duplicate
    $jackson=Get-ChildItem -LiteralPath $runtime -Filter 'jackson-core-*.jar'
    Move-Item -LiteralPath $jackson.FullName -Destination $work
    Assert-Rejected { Assert-CollectorRuntime $runtime } 'Missing dependency accepted'
    Move-Item -LiteralPath (Join-Path $work $jackson.Name) -Destination $runtime
    Assert-CollectorRuntime $runtime
    # Simulate an external STOP arriving after a recovery has begun staging valid jars.
    $validate=(Get-Item Function:Assert-CollectorRuntime).ScriptBlock
    function Assert-CollectorRuntime([string]$Directory,[string]$ExpectedVersion) {
        & $validate $Directory $ExpectedVersion
        [IO.File]::WriteAllText((Join-Path $root 'STOP'),'during staging')
    }
    $health=Start-Collector $root -ReuseRuntime -NoWatchdog
    if (-not $health.userStopped -or [IO.File]::ReadAllText((Join-Path $root 'STOP')) -ne 'during staging') {
        throw 'STOP arriving during staging was ignored'
    }
    Write-Output "Runtime self-check passed for $version (fresh build, duplicate, version, missing jar, recovery STOP)"
} finally {
    $verified=(Resolve-Path -LiteralPath $work).Path
    if ($verified -ceq $work -and (Split-Path -Parent $verified) -eq [IO.Path]::GetTempPath().TrimEnd('\','/') -and
            (Split-Path -Leaf $verified) -match '^huya runtime test [0-9a-f]{32}$') {
        Remove-Item -LiteralPath $verified -Recurse
    }
}
