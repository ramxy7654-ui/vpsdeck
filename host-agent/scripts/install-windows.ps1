# VPSDeck Host Agent — Windows Administrator Service Installer (Scheduled Task as SYSTEM)
# Usage (Run PowerShell as Administrator):
#   .\install-windows.ps1 -Bin .\vpsdeck-agent-windows-amd64.exe -Relay relay.example.com:8443 -Secret YOUR_SECRET [-Password YOUR_PIN] [-Direct :9443] [-TLS]

param(
    [Parameter(Mandatory=$false)][string]$Bin,
    [string]$Relay = "",
    [string]$Secret = "",
    [string]$Password = "",
    [string]$Direct = ":9443",
    [switch]$TLS,
    [switch]$Uninstall
)

$ErrorActionPreference = "Stop"
$TaskName = "VPSDeckHostAgent"
$InstallDir = "$env:ProgramFiles\VPSDeck"
$InstallBin = "$InstallDir\vpsdeck-agent.exe"
$ConfigPath = "$env:ProgramData\VPSDeck\agent.json"

if ($Uninstall) {
    Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue
    Stop-Process -Name "vpsdeck-agent" -Force -ErrorAction SilentlyContinue
    Remove-Item $InstallBin -Force -ErrorAction SilentlyContinue
    Write-Host "Uninstalled $TaskName. Config preserved at $ConfigPath."
    exit 0
}

if (-not $Bin -or -not (Test-Path $Bin)) {
    throw "Provide a valid binary path via -Bin"
}

New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
New-Item -ItemType Directory -Force -Path (Split-Path $ConfigPath) | Out-Null
Copy-Item -Path $Bin -Destination $InstallBin -Force

$initArgs = @("-config", $ConfigPath, "-direct-listen", $Direct)
if ($Relay)    { $initArgs += @("-relay", $Relay) }
if ($Secret)   { $initArgs += @("-relay-secret", $Secret) }
if ($TLS)      { $initArgs += "-relay-tls" }
if ($Password) { $initArgs += @("-set-password", $Password) }
$initArgs += "-print-uri"

$pairUri = & $InstallBin @initArgs

$action    = New-ScheduledTaskAction -Execute $InstallBin -Argument "-config `"$ConfigPath`""
$trigger   = New-ScheduledTaskTrigger -AtStartup
$principal = New-ScheduledTaskPrincipal -UserId "SYSTEM" -LogonType ServiceAccount -RunLevel Highest
$settings  = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -RestartCount 999 -RestartInterval (New-TimeSpan -Minutes 1) -ExecutionTimeLimit (New-TimeSpan -Days 0)

Register-ScheduledTask -TaskName $TaskName -Action $action -Trigger $trigger -Principal $principal -Settings $settings -Force | Out-Null
Start-ScheduledTask -TaskName $TaskName

Write-Host "Installed and started $TaskName (running as SYSTEM / Admin)."
Write-Host "Config  : $ConfigPath"
Write-Host "Pair URI: $pairUri"
