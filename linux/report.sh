#!/bin/sh
# Prints what helps to find a problem with SteamVR and the PC client: report.sh [path of opencardboardlink]
# Changes nothing and sends nothing. The home directory and the user's name are left out.
here=$(dirname "$0")
client=${1:-$here/../build/server/opencardboardlink}

section() { printf '\n== %s\n' "$1"; }

report() {
    section System
    sed -n 's/^PRETTY_NAME=//p' /etc/os-release
    uname -r
    git -C "$here" log -1 --format='source %h %cs' 2>/dev/null

    section Graphics
    lspci 2>/dev/null | grep -Ei 'vga|3d|display'
    vulkaninfo --summary 2>/dev/null | grep -E 'deviceName|driverName|driverInfo'

    section status-check
    if [ -x "$client" ]; then "$client" status-check 2>&1; else echo "not found: $client"; fi

    # Errors of the graphics drivers since the PC started.
    section "Kernel, graphics"
    journalctl -k -b --no-pager -o short-iso 2>/dev/null | grep -Ei 'amdgpu.*(error|timeout|reset|fault|hang)|xid|i915.*(error|hang)' |
        cut -d' ' -f1,3- | tail -n 30

    section "Kernel, USB"
    journalctl -k -b --no-pager -o short-iso 2>/dev/null | grep -Ei 'usb [0-9]' | grep -vi serialnumber |
        cut -d' ' -f1,3- | tail -n 40

    # Whether Android follows the request to switch to accessory mode. Needs USB debugging.
    section "Phone's USB"
    if command -v adb >/dev/null; then
        timeout 10 adb shell getprop sys.usb.config 2>&1
        timeout 10 adb logcat -d -s UsbDeviceManager UsbSettingsManager 2>&1 | tail -n 40
    else echo "adb is not installed"; fi

    # What the app found out about the phone's video decoder. Needs USB debugging.
    section "Phone's video sizes"
    if command -v adb >/dev/null; then timeout 10 adb logcat -d -s PcVideo 2>&1 | tail -n 40; else echo "adb is not installed"; fi

    for logs in "$HOME/.local/share/Steam/logs" "$HOME/.steam/steam/logs"; do
        [ -d "$logs" ] && break
    done
    section "vrserver.txt, this driver"
    grep -i opencardboardlink "$logs/vrserver.txt" 2>/dev/null | tail -n 80
    for file in vrserver vrcompositor vrclient_vrcompositor; do
        section "$file.txt, errors and games"
        grep -Ei 'error|fail|crash|exit|unknown|launch|scene|vulkan image' "$logs/$file.txt" 2>/dev/null |
            grep -Evi 'driver_opencardboardlink|SystemBehaviorFlag' | tail -n 50
    done
    # The newest logs of programs that used SteamVR, such as a game or SteamVR Home.
    ls -t "$logs"/vrclient_*.txt 2>/dev/null | grep -Ev 'vrcompositor|vrserver|vrmonitor|vrweb|vrdashboard' | head -n 3 |
        while IFS= read -r file; do
            section "$(basename "$file")"
            tail -n 40 "$file"
        done
}

report | sed -e "s|$HOME|~|g" -e "s|\b$(id -un)\b|USER|g"
