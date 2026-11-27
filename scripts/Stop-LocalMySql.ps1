param([string]$MySqlBin = 'C:\Program Files\MySQL\MySQL Server 9.7\bin')

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$config = Join-Path $projectRoot '.runtime\mysql-local.json'
if (-not (Test-Path -LiteralPath $config)) { return }
$database = Get-Content -LiteralPath $config -Raw | ConvertFrom-Json
$previous = $env:MYSQL_PWD
try {
    $env:MYSQL_PWD = $database.rootPassword
    & (Join-Path $MySqlBin 'mysqladmin.exe') --no-defaults --protocol=TCP --host=127.0.0.1 "--port=$($database.port)" --user=root shutdown
    if ($LASTEXITCODE -ne 0) { throw 'Game Watch MySQL shutdown failed. Check .runtime/mysql.log.' }
} finally {
    $env:MYSQL_PWD = $previous
}
