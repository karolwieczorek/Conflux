# Runs the probe once: registers a scheduled task of the system account that
# starts it, waits until the watch is over, and removes the task again.
#
# Start it from a PowerShell that runs as administrator. FFMPEG is the full
# path of ffmpeg, because the system account does not have the PATH of the user.
#
#   .\run-probe.ps1 -Ffmpeg C:\path\to\ffmpeg.exe -Seconds 180
#
# What happened is in logs\probe-DATE-TIME.log, and what this script did is in
# the file of the same name that ends in .task.txt.

param(
    [Parameter(Mandatory = $true)][string]$Ffmpeg,
    [int]$Seconds = 180
)

$ErrorActionPreference = 'Stop'
$task = 'ConfluxSecureDesktopProbe'
$probe = Join-Path $PSScriptRoot 'target\release\secure-desktop-probe.exe'
$logs = Join-Path $PSScriptRoot 'logs'
New-Item -ItemType Directory -Force $logs | Out-Null
$log = Join-Path $logs ("probe-{0}.log" -f (Get-Date -Format 'yyyyMMdd-HHmmss'))
$notes = "$log.task.txt"

try {
    $action = New-ScheduledTaskAction -Execute $probe -Argument "launch `"$log`" `"$Ffmpeg`" $Seconds"
    $principal = New-ScheduledTaskPrincipal -UserId 'SYSTEM' -RunLevel Highest
    Register-ScheduledTask -TaskName $task -Action $action -Principal $principal -Force | Out-Null
    Start-ScheduledTask -TaskName $task
    "started $(Get-Date -Format o) log=$log" | Out-File $notes -Encoding utf8
    Start-Sleep -Seconds ($Seconds + 15)
    "watch time is over $(Get-Date -Format o)" | Out-File $notes -Encoding utf8 -Append
}
catch {
    "FAILED $(Get-Date -Format o): $_" | Out-File $notes -Encoding utf8 -Append
}
finally {
    Unregister-ScheduledTask -TaskName $task -Confirm:$false -ErrorAction SilentlyContinue
    "task removed $(Get-Date -Format o)" | Out-File $notes -Encoding utf8 -Append
}
