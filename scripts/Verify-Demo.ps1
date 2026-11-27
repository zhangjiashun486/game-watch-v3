param(
    [string]$BaseUrl,
    [ValidateRange(1, 600)][int]$TimeoutSeconds = 90
)

$ErrorActionPreference = 'Stop'
if (-not $BaseUrl) {
    $appPort = if ($env:WATCH_PORT) { $env:WATCH_PORT } else { '8769' }
    $BaseUrl = "http://127.0.0.1:$appPort"
}
$BaseUrl = $BaseUrl.TrimEnd('/')

function Invoke-DemoStep([string]$step) {
    $replayUrl = "$BaseUrl/api/demo/replay?step=$step"
    $submitted = Invoke-RestMethod -Method Post -Uri $replayUrl -TimeoutSec $TimeoutSeconds
    if (-not $submitted.id) { throw "Replay step '$step' returned no import ID." }

    $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
    do {
        $job = Invoke-RestMethod -Uri "$BaseUrl/api/imports/$($submitted.id)" -TimeoutSec $TimeoutSeconds
        if ($job.status -eq 'FAILED') { throw "Replay step '$step' failed for import $($job.id)." }
        if ($job.status -eq 'APPLIED') { break }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $deadline)
    if ($job.status -ne 'APPLIED') { throw "Replay step '$step' timed out for import $($submitted.id)." }

    $repeated = Invoke-RestMethod -Method Post -Uri $replayUrl -TimeoutSec $TimeoutSeconds
    if ($repeated.id -ne $job.id) { throw "Repeating '$step' returned a different import ID." }
    Write-Host "$step applied (import $($job.id), accepted $($job.accepted), late $($job.lateGames), alerts $($job.createdAlerts))."
    return $job
}

# This posts the three demo imports and records a review on a demo alert.
$baseline = Invoke-DemoStep 'baseline'
if ($baseline.accepted -lt 2) { throw 'The baseline should include at least two games.' }
Invoke-DemoStep 'followup' | Out-Null
$late = Invoke-DemoStep 'late'
if ($late.lateGames -ne 1 -or $late.createdAlerts -ne 0) {
    throw 'The late snapshot should retain one historical game without creating an alert.'
}

$demoGameId = 100289
$allAlerts = Invoke-RestMethod -Uri "$BaseUrl/api/alerts?state=ALL"
$gameAlerts = @($allAlerts | Where-Object gameId -eq $demoGameId)
foreach ($rule in @('RATING_DROP', 'REVIEW_SURGE', 'TAGS_CHANGED')) {
    if ($gameAlerts.rule -notcontains $rule) { throw "Missing $rule alert for game $demoGameId." }
}

$reviewer = 'Demo smoke test'
$note = 'Verified both snapshots and the review audit record.'
$reviewBody = @{ reviewer = $reviewer; note = $note } | ConvertTo-Json -Compress
$openAlerts = Invoke-RestMethod -Uri "$BaseUrl/api/alerts?state=OPEN"
$alert = $openAlerts | Where-Object { $_.gameId -eq $demoGameId -and $_.rule -eq 'RATING_DROP' } | Select-Object -First 1
if (-not $alert) {
    $alert = $gameAlerts | Where-Object rule -eq 'RATING_DROP' | Select-Object -First 1
}
$alertUrl = "$BaseUrl/api/alerts/$($alert.id)"
$detail = Invoke-RestMethod -Uri $alertUrl
if ($detail.previous.rating -ne 8.9 -or $detail.current.rating -ne 8.1 -or
    $detail.previous.reviewCount -ne 98 -or $detail.current.reviewCount -ne 132) {
    throw 'Rating-drop details should contain the baseline and follow-up evidence.'
}

$timeline = Invoke-RestMethod -Uri "$BaseUrl/api/games/$demoGameId/timeline"
if ($timeline.Count -lt 3 -or $timeline[0].asOf -ne $detail.current.asOf) {
    throw 'The timeline should show the follow-up as the latest observation and retain the late snapshot.'
}

$review = Invoke-RestMethod -Method Post -Uri "$alertUrl/review" -ContentType 'application/json' -Body $reviewBody
if ($review.alert.state -ne 'REVIEWED' -or $review.review.reviewer -ne $reviewer -or $review.review.note -ne $note) {
    throw 'The review did not return the expected audit record.'
}
$persisted = Invoke-RestMethod -Uri $alertUrl
if ($persisted.alert.state -ne 'REVIEWED' -or $persisted.review.note -ne $note) {
    throw 'The saved review is missing from the alert details.'
}
$remaining = Invoke-RestMethod -Uri "$BaseUrl/api/alerts?state=OPEN"
if ($remaining.id -contains $alert.id) { throw 'The reviewed alert still appears among open alerts.' }

$overview = Invoke-RestMethod -Uri "$BaseUrl/api/overview"
if ($overview.games -lt 2 -or $overview.batches -lt 3) { throw 'The overview is missing the applied demo data.' }
Write-Output "Demo checks passed (game $demoGameId, reviewed alert $($alert.id), $($overview.games) games, $($overview.batches) batches)."
