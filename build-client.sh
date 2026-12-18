#!/usr/bin/env bash
# Build the experimental lightweight Windows x64 client and package a release zip.
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$(pwd)"
VER="${1:-1.2.0}"
DOTNET="${DOTNET:-dotnet}"
if ! command -v "$DOTNET" >/dev/null 2>&1 && [ -x /home/user/.dotnet/dotnet ]; then
  DOTNET=/home/user/.dotnet/dotnet
fi
export DOTNET_CLI_TELEMETRY_OPTOUT=1
if [ -z "${DOTNET_CLI_HOME:-}" ] && [ -d /home/user/.dotnet_home ]; then
  export DOTNET_CLI_HOME=/home/user/.dotnet_home
fi
OUT="$ROOT/build/win-client/publish"
PKG="$ROOT/build/win-client/pkg"
rm -rf "$ROOT/build/win-client"
mkdir -p "$OUT" "$PKG" "$ROOT/dist"
"$DOTNET" publish "$ROOT/client-windows/LanMirrorClient.csproj" \
  -c Release -r win-x64 --self-contained true -o "$OUT" -v q
for f in LanMirrorClient.exe SDL2.dll avcodec-62.dll avutil-60.dll swscale-9.dll swresample-6.dll vcruntime140_cor3.dll; do
  cp "$OUT/$f" "$PKG/"
done
cp "$ROOT/client-windows/packaging/使用说明.txt" "$PKG"/
ZIP="$ROOT/dist/LanMirrorClient-v${VER}-win64.zip"
rm -f "$ZIP"
(cd "$PKG" && zip -9 -q -r "$ZIP" .)
echo "Built: $ZIP"
ls -lh "$ZIP"
sha256sum "$ZIP"
