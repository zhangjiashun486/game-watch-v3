param([ValidateSet('REPLAY','LIVE')][string]$Mode = 'REPLAY')

$projectRoot = Split-Path -Parent $PSScriptRoot
$config = Join-Path $projectRoot '.runtime\mysql-local.json'
if (-not (Test-Path -LiteralPath $config)) {
    throw 'Run scripts\Start-LocalMySql.ps1 to initialize the project database.'
}
$localDb = Get-Content -LiteralPath $config -Raw | ConvertFrom-Json
$schema = if ($Mode -eq 'LIVE') { 'game_watch_live' } else { 'game_watch' }
$env:WATCH_WORKSPACE = $Mode.ToUpperInvariant()
$env:WATCH_JDBC_URL = "jdbc:mysql://127.0.0.1:$($localDb.port)/${schema}?allowPublicKeyRetrieval=true&sslMode=DISABLED"
$env:WATCH_TEST_JDBC_URL = "jdbc:mysql://127.0.0.1:$($localDb.port)/game_watch_test?allowPublicKeyRetrieval=true&sslMode=DISABLED"
$env:WATCH_DB_USER = 'watch'
$env:WATCH_DB_PASSWORD = $localDb.appPassword
