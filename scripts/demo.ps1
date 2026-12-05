#requires -Version 7.0
param([string]$AppUrl = 'http://localhost:5631', [string]$ProviderUrl = 'http://localhost:5632')
$ErrorActionPreference = 'Stop'
function Assert-Journal([string]$Expected) {
    $sql = "SELECT count(*)::text || ':' || COALESCE(sum(amount_minor),0)::text FROM credits;"
    $actual = docker compose exec -T app-db psql -U demo -d payments -Atc $sql
    if ($LASTEXITCODE -ne 0 -or $actual.Trim() -ne $Expected) { throw "Unexpected journal: $actual; expected $Expected" }
    Write-Host "Verified SQL: credits:sum_minor=$($actual.Trim())"
}
function Assert-Summary($Summary, [int]$Credited, [int]$Already) {
    if ($Summary.scanned -ne 2 -or $Summary.credited -ne $Credited -or $Summary.already_credited -ne $Already -or $Summary.exceptions -ne 0) {
        throw "Unexpected reconciliation summary: $($Summary | ConvertTo-Json -Compress)"
    }
}
function Request([string]$Method, [string]$Url, [string]$Body, [int]$Expected) {
    $params = @{ Method=$Method; Uri=$Url; SkipHttpErrorCheck=$true; ContentType='application/json' }
    if ($Body) { $params.Body = $Body }
    $response = Invoke-WebRequest @params
    if ([int]$response.StatusCode -ne $Expected) { throw "$Method $Url expected $Expected, got $($response.StatusCode): $($response.Content)" }
    Write-Host "$Method $Url -> $($response.StatusCode) $($response.Content)"
    if ($response.Content) { return ($response.Content | ConvertFrom-Json) }
}
foreach ($url in @("$AppUrl/exceptions", "$ProviderUrl/provider/settlements")) {
    $ready = $false
    for ($i=0; $i -lt 60; $i++) {
        try { $null = Invoke-RestMethod $url; $ready=$true; break } catch { Start-Sleep -Seconds 1 }
    }
    if (-not $ready) { throw "Service is not ready: $url" }
}
# Require fresh fixture IDs; never erase journal data automatically.
$existing = Invoke-WebRequest "$AppUrl/payments/p-100" -SkipHttpErrorCheck
if ([int]$existing.StatusCode -ne 404) { throw 'p-100 already exists. Use a fresh Compose project for the initial-state demo.' }
$body = '{"amount_minor":1250,"currency":"EUR"}'
$p = Request PUT "$AppUrl/payments/p-100" $body 201
if ($p.state -ne 'pending' -or $null -ne $p.credit) { throw 'Expected pending without credit' }
$null = Request PUT "$AppUrl/payments/p-101" $body 201
$null = Request PUT "$AppUrl/payments/p-100" $body 200
$null = Request PUT "$AppUrl/payments/p-100" '{"amount_minor":1251,"currency":"EUR"}' 409
$null = Request PUT "$ProviderUrl/demo/settlements/cap-100" '{"payment_id":"p-100","amount_minor":1250,"currency":"EUR"}' 201
$null = Request PUT "$ProviderUrl/demo/settlements/cap-101" '{"payment_id":"p-101","amount_minor":1250,"currency":"EUR"}' 201
$delivery = Request POST "$ProviderUrl/demo/settlements/cap-100/deliver" '{"event_id":"evt-100"}' 200
if ($delivery.result -ne 'credited') { throw 'Expected credited' }
$p = Request GET "$AppUrl/payments/p-100" '' 200
if ($p.state -ne 'settled' -or $p.credit.amount_minor -ne 1250 -or $p.credit.source -ne 'webhook') { throw 'Unexpected settled payment' }
$p = Request GET "$AppUrl/payments/p-101" '' 200
if ($p.state -ne 'pending' -or $null -ne $p.credit) { throw 'Expected second payment pending' }
$repeat = Request POST "$ProviderUrl/demo/settlements/cap-100/deliver" '{"event_id":"evt-100"}' 200
if ($repeat.result -ne 'duplicate') { throw 'Expected duplicate' }
Assert-Journal '1:1250'
$run = Request POST "$AppUrl/reconciliation-runs" '' 200
Assert-Summary $run 1 1
Assert-Journal '2:2500'
$p = Request GET "$AppUrl/payments/p-101" '' 200
if ($p.state -ne 'settled' -or $p.credit.amount_minor -ne 1250 -or $p.credit.source -ne 'reconciliation' -or $p.credit.provider_ref -ne 'cap-101') {
    throw 'Expected second payment recovered by reconciliation'
}
$p = Request GET "$AppUrl/payments/p-100" '' 200
if ($p.credit.source -ne 'webhook') { throw 'First credit source changed' }
$run = Request POST "$AppUrl/reconciliation-runs" '' 200
Assert-Summary $run 0 2
Assert-Journal '2:2500'
Write-Host 'P2 passed: 1250 -> 2500 -> 2500.'
