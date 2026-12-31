#!/bin/sh
# Collects everything a PC without MSYS2 needs in one folder. Run it in MSYS2's UCRT64 shell.
# package.sh BUILD_FOLDER FOLDER_OF_THE_MSVC_DRIVER NEW_FOLDER
set -e
here=$(dirname "$0")
build=$1
driver=$2
out=$3
mkdir "$out" "$out/licenses" "$out/driver"
cp "$build/server/opencardboardlink.exe" "$build/server/ocl-phone-sim.exe" "$build/gui/opencardboardlink-gui.exe" "$out/"
cp "$here/report.ps1" "$here/README.md" "$out/"
cp -r "$driver/opencardboardlink" "$out/driver/"
cp "$here/../LICENSE" "$out/licenses/OpenCardboardLink.txt"
cp "$here/../linux/driver/third_party/openvr/LICENSE" "$out/licenses/OpenVR.txt"

windeployqt6 --no-translations --no-system-d3d-compiler --no-opengl-sw "$out/opencardboardlink-gui.exe"
# ldd follows the libraries of libraries. What lies in Windows' own folders stays there.
find "$out" -name '*.exe' -o -name '*.dll' | xargs ldd | awk '/\/ucrt64\/bin\// {print $3}' | sort -u >"$out/licenses/files"
xargs -a "$out/licenses/files" cp -t "$out/"

# The libraries come from MSYS2. FFmpeg there is under the GPL, so this whole folder may only be passed on under it.
xargs -a "$out/licenses/files" pacman -Qqo | sort -u >"$out/licenses/packages"
{
    echo "The programs of OpenCardboardLink are under the MIT license (OpenCardboardLink.txt)."
    echo "They come with the unchanged libraries of these MSYS2 packages, each under its own license. FFmpeg and x264 are"
    echo "under the GNU GPL, so the folder as a whole may be passed on under the GPL's terms."
    echo "Sources and build scripts: https://packages.msys2.org and https://github.com/msys2/MINGW-packages"
    echo
    xargs -a "$out/licenses/packages" pacman -Q
} >"$out/licenses/README.txt"
while read -r package; do
    name=${package#mingw-w64-ucrt-x86_64-}
    if [ -d "/ucrt64/share/licenses/$name" ]; then cp -r "/ucrt64/share/licenses/$name" "$out/licenses/"; fi
done <"$out/licenses/packages"
rm "$out/licenses/files" "$out/licenses/packages"
du -sh "$out"
