param(
    [string]$MySqlBin = 'C:\Program Files\MySQL\MySQL Server 9.7\bin',
    [ValidateRange(1024, 65535)][int]$Port = 13319,
    [switch]$IncludeLive
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$runtime = Join-Path $projectRoot '.runtime'
$data = Join-Path $runtime 'mysql'
$config = Join-Path $runtime 'mysql-local.json'
$init = Join-Path $runtime 'bootstrap.sql'
$server = Join-Path $MySqlBin 'mysqld.exe'
$client = Join-Path $MySqlBin 'mysql.exe'
if (-not (Test-Path -LiteralPath $server) -or -not (Test-Path -LiteralPath $client)) {
    throw 'Set -MySqlBin to the bin directory containing mysqld.exe and mysql.exe.'
}
New-Item -ItemType Directory -Path $runtime -Force | Out-Null

if (Test-Path -LiteralPath $config) {
    $database = Get-Content -LiteralPath $config -Raw | ConvertFrom-Json
    if ($Port -ne $database.port) { throw "This data directory is configured for port $($database.port)." }
} else {
    if (Test-Path -LiteralPath $data) { throw 'The data directory already exists. Check .runtime/mysql-local.json.' }
    $database = [pscustomobject]@{
        port = $Port
        appPassword = [guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N')
        rootPassword = [guid]::NewGuid().ToString('N') + [guid]::NewGuid().ToString('N')
    }
    $database | ConvertTo-Json | Set-Content -LiteralPath $config -Encoding utf8
}

function Test-WatchDatabase {
    $previous = $env:MYSQL_PWD
    try {
        $env:MYSQL_PWD = $database.appPassword
        $ErrorActionPreference = 'Continue'
        foreach ($schema in @('game_watch', 'game_watch_test')) {
            & $client --no-defaults --protocol=TCP --host=127.0.0.1 "--port=$Port" --user=watch --connect-timeout=1 --batch --skip-column-names $schema -e 'SELECT 1' 2>$null | Out-Null
            if ($LASTEXITCODE -ne 0) { return $false }
        }
        return $true
    } finally {
        $env:MYSQL_PWD = $previous
    }
}

function Initialize-LiveDatabase {
    if (-not $IncludeLive) { return }
    $previous = $env:MYSQL_PWD
    try {
        $env:MYSQL_PWD = $database.rootPassword
        $sql = "CREATE DATABASE IF NOT EXISTS game_watch_live CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci; GRANT ALL PRIVILEGES ON game_watch_live.* TO 'watch'@'localhost';"
        & $client --no-defaults --protocol=TCP --host=127.0.0.1 "--port=$Port" --user=root -e $sql
        if ($LASTEXITCODE -ne 0) { throw 'Could not initialize the separate live workspace database.' }
    } finally {
        $env:MYSQL_PWD = $previous
    }
}

if (Test-WatchDatabase) {
    if (Test-Path -LiteralPath $init) { Remove-Item -LiteralPath $init }
    Write-Output "Game Watch MySQL is ready at 127.0.0.1:$Port."
    Initialize-LiveDatabase
    return
}

if (-not (Test-Path -LiteralPath (Join-Path $data 'mysql.ibd'))) {
    @"
ALTER USER 'root'@'localhost' IDENTIFIED BY '$($database.rootPassword)';
CREATE DATABASE IF NOT EXISTS game_watch CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS game_watch_test CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER IF NOT EXISTS 'watch'@'localhost' IDENTIFIED BY '$($database.appPassword)';
GRANT ALL PRIVILEGES ON game_watch.* TO 'watch'@'localhost';
GRANT ALL PRIVILEGES ON game_watch_test.* TO 'watch'@'localhost';
"@ | Set-Content -LiteralPath $init -Encoding ascii
    $prepare = Start-Process -FilePath $server -WorkingDirectory $runtime -ArgumentList @('--no-defaults','--initialize-insecure','--datadir=./mysql','--log-error=../mysql.log') -Wait -PassThru -WindowStyle Hidden
    if ($prepare.ExitCode -ne 0) { throw 'MySQL initialization failed. Check .runtime/mysql.log.' }
}

$argsForServer = @(
    '--no-defaults','--bind-address=127.0.0.1',"--port=$Port",'--mysqlx=OFF',
    '--skip-log-bin','--innodb-buffer-pool-size=64M','--local-infile=OFF',
    '--datadir=./mysql','--log-error=../mysql.log'
)
if (Test-Path -LiteralPath $init) { $argsForServer += '--init-file=../bootstrap.sql' }
$process = Start-Process -FilePath $server -WorkingDirectory $runtime -ArgumentList $argsForServer -PassThru -WindowStyle Hidden
for ($attempt = 0; $attempt -lt 30; $attempt++) {
    if (Test-WatchDatabase) {
        if (Test-Path -LiteralPath $init) { Remove-Item -LiteralPath $init }
        Write-Output "Game Watch MySQL started at 127.0.0.1:$Port (PID $($process.Id))."
        Initialize-LiveDatabase
        return
    }
    if ($process.HasExited) { break }
    Start-Sleep -Seconds 1
}
throw 'MySQL startup or schema connection failed. Check .runtime/mysql.log.'
