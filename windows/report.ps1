# Prints what helps to find a problem with SteamVR and the PC client: report.ps1 [path of opencardboardlink.exe]
# Changes nothing and sends nothing. The home directory and the user's name are left out.
param([string]$Client = "")
$ErrorActionPreference = "SilentlyContinue"
[Console]::OutputEncoding = [Text.Encoding]::UTF8

if (-not $Client) {
    $Client = @("$PSScriptRoot\opencardboardlink.exe", "$PSScriptRoot\..\build\server\opencardboardlink.exe") |
        Where-Object { Test-Path $_ } | Select-Object -First 1
}

function Section($name) { ""; "== $name" }

function Tail-Matches($file, $pattern, $not, $count) {
    if (-not (Test-Path $file)) { return "no $(Split-Path $file -Leaf)" }
    Get-Content $file | Where-Object { $_ -match $pattern -and (-not $not -or $_ -notmatch $not) } |
        Select-Object -Last $count
}

function Report {
    Section "System"
    $os = Get-CimInstance Win32_OperatingSystem
    "$($os.Caption) $($os.Version)"

    Section "Graphics"
    Get-CimInstance Win32_VideoController | ForEach-Object { "$($_.Name), driver $($_.DriverVersion)" }

    Section "status-check"
    if ($Client) { & $Client status-check 2>&1 | ForEach-Object { "$_" } } else { "opencardboardlink.exe was not found" }

    # Which driver Windows gave each device. The serial number at the end of the id is left out.
    Section "USB"
    Get-PnpDevice -PresentOnly | Where-Object { $_.InstanceId -like "USB\VID_*" } | ForEach-Object {
        $id = ($_.InstanceId -split "\\")[0..1] -join "\"
        "$id  $($_.Status)  $($_.Service)  $($_.FriendlyName)"
    }

    # Both need USB debugging.
    $adb = Get-Command adb
    Section "Phone's USB"
    if ($adb) {
        & adb shell getprop sys.usb.config 2>&1 | ForEach-Object { "$_" }
        & adb logcat -d -s UsbDeviceManager UsbSettingsManager 2>&1 | Select-Object -Last 40 | ForEach-Object { "$_" }
    } else { "adb is not installed" }
    Section "Phone's video sizes"
    if ($adb) { & adb logcat -d -s PcVideo 2>&1 | Select-Object -Last 40 | ForEach-Object { "$_" } }
    else { "adb is not installed" }

    $steam = (Get-ItemProperty "HKCU:\Software\Valve\Steam").SteamPath
    if (-not $steam) { Section "SteamVR"; return "Steam was not found" }
    $logs = "$steam\logs"
    Section "vrserver.txt, this driver"
    Tail-Matches "$logs\vrserver.txt" "opencardboardlink" $null 80
    foreach ($name in "vrserver", "vrcompositor", "vrclient_vrcompositor") {
        Section "$name.txt, errors and games"
        Tail-Matches "$logs\$name.txt" "error|fail|crash|exit|unknown|launch|scene" `
            "driver_opencardboardlink|SystemBehaviorFlag" 50
    }
    # The newest logs of programs that used SteamVR, such as a game or SteamVR Home.
    Get-ChildItem "$logs\vrclient_*.txt" |
        Where-Object { $_.Name -notmatch "vrcompositor|vrserver|vrmonitor|vrweb|vrdashboard" } |
        Sort-Object LastWriteTime -Descending | Select-Object -First 3 | ForEach-Object {
            Section $_.Name
            Get-Content $_.FullName -Tail 40
        }
}

$home_ = [regex]::Escape($env:USERPROFILE)
$user = "\b" + [regex]::Escape($env:USERNAME) + "\b"
Report | ForEach-Object { "$_" -replace $home_, "~" -replace ($home_ -replace "\\\\", "/"), "~" -replace $user, "USER" }
