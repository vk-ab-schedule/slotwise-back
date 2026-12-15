param(
    [string]$Csv = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$bundle = $PSScriptRoot
$csvPath = if ($Csv) { $Csv } else { Join-Path $bundle "results\demo\results.csv" }
if (-not (Test-Path $csvPath) -or (Get-Item $csvPath).Length -eq 0) {
    Write-Error "CSV not found or empty: $csvPath. Run experiments/run.ps1 first."
    exit 1
}
$csvFull = (Resolve-Path $csvPath).Path

$venvDir = Join-Path $bundle ".venv"
$venvPython = Join-Path $venvDir "Scripts\python.exe"
if (-not (Test-Path $venvPython)) {
    if (Get-Command python -ErrorAction SilentlyContinue) {
        & python -m venv $venvDir
    } elseif (Get-Command py -ErrorAction SilentlyContinue) {
        & py -3 -m venv $venvDir
    } else {
        throw "Python 3 not found in PATH"
    }
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to create Python virtual environment"
    }
}

$prevEap = $ErrorActionPreference
$ErrorActionPreference = "Continue"
& $venvPython -m pip show matplotlib *> $null
$hasMatplotlib = $LASTEXITCODE -eq 0
$ErrorActionPreference = $prevEap

if (-not $hasMatplotlib) {
    & $venvPython -m pip install matplotlib==3.10.9
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to install matplotlib"
    }
}

& $venvPython (Join-Path $bundle "plot.py") $csvFull
if ($LASTEXITCODE -ne 0) {
    throw "plot.py failed with exit code $LASTEXITCODE"
}

$outDir = Split-Path -Parent $csvFull
Write-Output "Charts: $(Join-Path $outDir 'runtime.png') and $(Join-Path $outDir 'runtime.svg')"
