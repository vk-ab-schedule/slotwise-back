param(
    [string]$Repo = "",
    [string]$Ref = "HEAD",
    [string]$Out = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$bundle = $PSScriptRoot
$repoPath = if ($Repo) { (Resolve-Path $Repo).Path } else { Split-Path -Parent $bundle }
$outDir = if ($Out) { $Out } else { Join-Path $bundle "results\demo" }
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$outPath = (Resolve-Path $outDir).Path

$seeds = if ($env:SEEDS) { $env:SEEDS } else { "42" }
$limits = if ($env:LIMITS) { $env:LIMITS } else { "1,10" }
$datasets = if ($env:DATASETS) { $env:DATASETS } else { "all" }

$javaExe = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }
$pythonCmd = if (Get-Command python -ErrorAction SilentlyContinue) { "python" }
    elseif (Get-Command py -ErrorAction SilentlyContinue) { "py" }
    else { throw "Python 3 not found in PATH" }

$commit = (& git -C $repoPath rev-parse "$Ref^{commit}").Trim()
if ($LASTEXITCODE -ne 0) {
    throw "Failed to resolve git ref: $Ref"
}

$prevEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
$javaVersion = (& $javaExe -version 2>&1 | Out-String).Trim()
$ErrorActionPreference = $prevEap

$envText = @(
    $commit
    "$([System.Environment]::OSVersion.VersionString) $([System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture)"
    $javaVersion
    "Seeds: $seeds"
    "Limits (s): $limits"
    "Datasets: $datasets"
) -join [Environment]::NewLine
Set-Content -Path (Join-Path $outPath "environment.txt") -Value $envText -Encoding UTF8
Write-Output $envText

$snapshot = Join-Path ([System.IO.Path]::GetTempPath()) ("slotwise-bench-" + [Guid]::NewGuid().ToString("N"))
$archive = "$snapshot.tar"
New-Item -ItemType Directory -Force -Path $snapshot | Out-Null

$prevDir = $env:SLOTWISE_BENCHMARK_DIR
$prevCsv = $env:SLOTWISE_BENCHMARK_CSV
try {
    & git -C $repoPath archive --format=tar --output="$archive" "$Ref"
    if ($LASTEXITCODE -ne 0) {
        throw "git archive failed for ref $Ref"
    }
    & tar -xf "$archive" -C "$snapshot"
    if ($LASTEXITCODE -ne 0) {
        throw "tar extraction failed"
    }
    Remove-Item -Force $archive

    $csvPath = Join-Path $outPath "results.csv"
    $logPath = Join-Path $outPath "run.log"
    $env:SLOTWISE_BENCHMARK_DIR = $bundle
    $env:SLOTWISE_BENCHMARK_CSV = $csvPath

    Push-Location $snapshot
    try {
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        & .\gradlew.bat :app:slotwiseBenchmark --console=plain --init-script (Join-Path $bundle "benchmark.init.gradle") 2>&1 |
            Tee-Object -FilePath $logPath
        $gradleExit = $LASTEXITCODE
        $ErrorActionPreference = $prevEap
        if ($gradleExit -ne 0) {
            throw "Gradle benchmark task failed with exit code $gradleExit"
        }
    } finally {
        Pop-Location
    }

    if ($pythonCmd -eq "py") {
        & py -3 (Join-Path $bundle "plot.py") $csvPath --table-only
    } else {
        & $pythonCmd (Join-Path $bundle "plot.py") $csvPath --table-only
    }
    if ($LASTEXITCODE -ne 0) {
        throw "plot.py failed with exit code $LASTEXITCODE"
    }

    Write-Output "CSV: $csvPath"
    Write-Output "Quality table: $(Join-Path $outPath 'quality.md')"
} finally {
    $env:SLOTWISE_BENCHMARK_DIR = $prevDir
    $env:SLOTWISE_BENCHMARK_CSV = $prevCsv
    if (Test-Path $archive) {
        Remove-Item -Force $archive -ErrorAction SilentlyContinue
    }
    if (Test-Path $snapshot) {
        Remove-Item -Recurse -Force $snapshot -ErrorAction SilentlyContinue
    }
}
