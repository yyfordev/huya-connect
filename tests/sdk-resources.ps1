param(
    [string]$BaselineDirectory,
    [string]$OutputDirectory,
    [switch]$GiftOnly,
    [ValidateRange(1,20)][int]$Runs=3,
    [ValidateRange(128,4096)][int]$HeapMiB=1024,
    [string]$MavenRepository=(Join-Path $HOME '.m2/repository')
)
$ErrorActionPreference='Stop'
$project=Split-Path -Parent $PSScriptRoot
if (-not $OutputDirectory) { $OutputDirectory=Join-Path $project ('target/sdk-resources-'+[guid]::NewGuid().ToString('N')) }
$work=(New-Item -ItemType Directory -Path $OutputDirectory).FullName
$java=(Get-Command java.exe).Source
$javac=(Get-Command javac.exe).Source
$tests=Join-Path $project 'sdk/src/test/java/dev/huya/connect/sdk'
$roots=[ordered]@{}
if ($BaselineDirectory) { $roots.before=(Resolve-Path -LiteralPath $BaselineDirectory).Path }
$roots.after=$project
[xml]$pom=Get-Content -LiteralPath (Join-Path $project 'sdk/pom.xml') -Raw
$jackson=($pom.project.dependencies.dependency | Where-Object artifactId -eq 'jackson-databind').version
$lib=(New-Item -ItemType Directory -Path (Join-Path $work 'lib')).FullName
foreach ($id in 'jackson-core','jackson-annotations','jackson-databind') {
    Copy-Item -LiteralPath (Join-Path $MavenRepository "com/fasterxml/jackson/core/$id/$jackson/$id-$jackson.jar") -Destination $lib
}
foreach ($name in $roots.Keys) {
    $src=Join-Path $roots[$name] 'sdk/src/main'
    $dest=Join-Path $work $name
    Copy-Item -LiteralPath (Join-Path $src 'resources') -Destination $dest -Recurse
    $files=(Get-ChildItem -LiteralPath (Join-Path $src 'java') -Filter '*.java' -File -Recurse).FullName
    & $javac --release 17 -encoding UTF-8 -cp "$lib/*" -d $dest @files "$tests/LocalWebSocket.java" "$tests/ResourceProbe.java"
    if ($LASTEXITCODE -ne 0) {throw "Compilation failed for $name"}
}
function Measure-SdkCase([string]$Build,[string]$Mode,[int]$Bytes,[int]$Count,[int]$Run,[string]$Data) {
    $label="$Build-$Mode-$Bytes-$Run"
    $stdout=Join-Path $work "$label.txt"
    $stderr=Join-Path $work "$label.err"
    $arguments=@('-Xms32m',"-Xmx$($HeapMiB)m",'-XX:+UseG1GC','-cp',"$Build;lib/*",'dev.huya.connect.sdk.ResourceProbe',$Mode,$Data,$Bytes,$Count)
    $p=Start-Process -FilePath $java -ArgumentList $arguments -WorkingDirectory $work -WindowStyle Hidden -PassThru -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    $peak=[long]0
    try {
        do {
            $p.Refresh()
            if (-not $p.HasExited) {
                try { $peak=[Math]::Max($peak,$p.PeakWorkingSet64) } catch [InvalidOperationException] {}
            }
            Start-Sleep -Milliseconds 20
        } while (-not $p.HasExited)
        $p.WaitForExit()
        if ($p.ExitCode -ne 0) { throw "$label failed: $(Get-Content -LiteralPath $stderr -Raw)" }
    } finally { $p.Dispose() }
    $line=(Get-Content -LiteralPath $stdout -Raw).Trim()
    if (-not $peak -or $line -notmatch '^\d+,\d+,\d+,\d+$') {throw "Incomplete sample $label"}
    $wall,$cpu,$gc,$retained=$line.Split(',')
    $sample=[pscustomobject]@{build=$Build;mode=$Mode;bytes=$Bytes;frames=$Count;run=$Run;heapLimitMiB=$HeapMiB
        peakMiB=[Math]::Round($peak/1MB,1);elapsedMs=$wall;cpuMs=$cpu;gc=$gc;retainedMiB=[Math]::Round([long]$retained/1MB,1)}
    $sample | Export-Csv -LiteralPath (Join-Path $work 'results.csv') -Append
    Write-Host "$label peak=$($sample.peakMiB) MiB elapsed=$wall ms CPU=$cpu ms retained=$($sample.retainedMiB) MiB"
}
for ($run=1;$run -le $Runs;$run++) {
    $order=@($roots.Keys)
    if ($run % 2 -eq 0) { [array]::Reverse($order) }
    if ($GiftOnly) {
        foreach ($name in $order) { Measure-SdkCase $name gift-record 4KB 1000 $run "gift-$name-$run" }
        $fixture="gift-$(@($roots.Keys)[0])-$run"
        foreach ($name in $order) { Measure-SdkCase $name gift-replay 4KB 1000 $run $fixture }
        continue
    }
    foreach ($size in 4KB,64MB) {
        $count=if ($size -eq 4KB) {1000} else {1}
        foreach ($name in $order) { Measure-SdkCase $name record $size $count $run "record-$name-$size-$run" }
        $fixture="record-$(@($roots.Keys)[0])-$size-$run"
        foreach ($name in $order) { Measure-SdkCase $name replay $size $count $run $fixture }
    }
    foreach ($name in $order) { Measure-SdkCase $name live 64MB 1 $run "live-$name-$run" }
}
Write-Host "Synthetic recordings and CSV saved to $work"
