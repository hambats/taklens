# TAK Lens server launcher.
#   .\run_server.ps1 [-Sim] [-CotPort 8088] [-WebPort 8098] [extra takserver.py arguments]
#   e.g.  .\run_server.ps1 -Sim --center=35.7796,-78.6382 --quiet
param(
    [switch]$Sim,
    [int]$CotPort = 8088,
    [int]$WebPort = 8098,
    [Parameter(ValueFromRemainingArguments = $true)]$Rest
)
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$ips = @(Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
    Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' } |
    Select-Object -ExpandProperty IPAddress)

Write-Host "TAK Lens server" -ForegroundColor Cyan
Write-Host "  This PC   web map  http://127.0.0.1:$WebPort/"
foreach ($ip in $ips) {
    Write-Host "  LAN $ip   web map  http://${ip}:$WebPort/   TAK clients -> ${ip}:$CotPort (TCP)"
}
if (-not $ips) { Write-Host "  (no LAN IPv4 address found: only this PC can connect)" }
Write-Host "  Ctrl+C stops it. Windows Firewall may ask once to allow Python on private networks."
Write-Host ""

$pyArgs = @((Join-Path $here 'takserver.py'), '--cot-port', $CotPort, '--web-port', $WebPort)
if ($Sim) { $pyArgs += '--sim' }
if ($Rest) { $pyArgs += $Rest }
& python @pyArgs
exit $LASTEXITCODE
