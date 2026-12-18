#requires -Version 7.0
[CmdletBinding()]
param([string]$OutputDirectory='build/benchmark-20261217')
$ErrorActionPreference = 'Stop'
$lease = $null
try {
    while ($null -eq $lease) {
        try {
            $lease = [System.IO.File]::Open((Join-Path $env:TEMP 'portfolio-20261216-docker.lock'), [System.IO.FileMode]::OpenOrCreate, [System.IO.FileAccess]::ReadWrite, [System.IO.FileShare]::None)
        } catch [System.IO.IOException] { Start-Sleep -Seconds 2 }
    }
    Push-Location (Split-Path $PSScriptRoot -Parent)
    try {
        py -3.11 scripts/benchmark.py --output $OutputDirectory
        if ($LASTEXITCODE -ne 0) { throw "Benchmark failed: $LASTEXITCODE" }
    } finally { Pop-Location }
} finally { if ($null -ne $lease) { $lease.Dispose() } }
