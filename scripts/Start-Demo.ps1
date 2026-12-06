param(
    [string]$MySqlBin = 'C:\Program Files\MySQL\MySQL Server 9.7\bin',
    [ValidateRange(1024, 65535)][int]$DatabasePort = 13319,
    [string]$BaselineFile,
    [ValidateSet('REPLAY','LIVE')][string]$Mode = 'REPLAY',
    [switch]$Offline,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$previousEnv = @{}
foreach ($var in @('WATCH_BASELINE_FILE','WATCH_WORKSPACE','WATCH_JDBC_URL','WATCH_TEST_JDBC_URL','WATCH_DB_USER','WATCH_DB_PASSWORD','WATCH_PORT')) {
    $previousEnv[$var] = [Environment]::GetEnvironmentVariable($var, 'Process')
}
$previousBaseline = $previousEnv['WATCH_BASELINE_FILE']
$hasBaselineArgument = $PSBoundParameters.ContainsKey('BaselineFile')
$selectedBaseline = if ($hasBaselineArgument) { $BaselineFile } else { $previousBaseline }
if ($Mode -eq 'LIVE') {
    if ($hasBaselineArgument) { throw 'BaselineFile is only used by the replay workspace.' }
    $selectedBaseline = $null
} elseif ($hasBaselineArgument -or $previousBaseline) {
    if ([string]::IsNullOrWhiteSpace($selectedBaseline) -or
        -not (Test-Path -LiteralPath $selectedBaseline -PathType Leaf)) {
        throw "The baseline file does not exist: $selectedBaseline"
    }
    $selectedBaseline = (Resolve-Path -LiteralPath $selectedBaseline).ProviderPath
} else {
    $workspaceRoot = Split-Path -Parent (Split-Path -Parent $projectRoot)
    $archivedBaseline = Join-Path $workspaceRoot '_归档-20261127\旧拷贝-项目\HunuProjec2\data\raw\taptap_details.jsonl'
    if (Test-Path -LiteralPath $archivedBaseline -PathType Leaf) {
        $selectedBaseline = $archivedBaseline
    }
}

Push-Location -LiteralPath $projectRoot
try {
    $env:WATCH_BASELINE_FILE = $selectedBaseline
    & "$PSScriptRoot\Start-LocalMySql.ps1" -MySqlBin $MySqlBin -Port $DatabasePort -IncludeLive:($Mode -eq 'LIVE')
    . "$PSScriptRoot\Use-LocalEnv.ps1" -Mode $Mode
    if (-not $SkipBuild) {
        $buildArgs = @('-DskipTests', 'package')
        if ($Offline) { $buildArgs = @('-o') + $buildArgs }
        & mvn @buildArgs
        if ($LASTEXITCODE -ne 0) { throw 'Game Watch packaging failed.' }
    }
    $jar = '.\target\game-watch-v3-1.0.0.jar'
    if (-not (Test-Path -LiteralPath $jar)) { throw 'Build the Game Watch jar before using -SkipBuild.' }
    if (-not $env:WATCH_PORT) { $env:WATCH_PORT = if ($Mode -eq 'LIVE') { '8770' } else { '8769' } }
    Write-Output "Open http://127.0.0.1:$($env:WATCH_PORT) for the $Mode workspace."
    & java -jar $jar
    if ($LASTEXITCODE -ne 0) { throw 'Game Watch exited with an error.' }
} finally {
    foreach ($var in $previousEnv.Keys) {
        [Environment]::SetEnvironmentVariable($var, $previousEnv[$var], 'Process')
    }
    Pop-Location
}
