#!/usr/bin/env bash
# 从本目录 SVG 源稿重新导出 Android 应用图标与自适应图标前景/背景/单色层。
# 依赖：chromium（或 google-chrome）与 ImageMagick convert。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SRC="$ROOT/design/mascot"
RES="$ROOT/app/src/main/res"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
CHROME="${CHROME:-$(command -v chromium || command -v chromium-browser || command -v google-chrome)}"

render() { # svg tsug_png
  "$CHROME" --headless --no-sandbox --disable-gpu --hide-scrollbars \
    --default-background-color=00000000 --window-size=1024,1024 \
    --screenshot="$2" "file://$1" >/dev/null 2>&1
}
render "$SRC/icon-square.svg" "$TMP/square.png"
render "$SRC/icon-round.svg" "$TMP/round.png"
render "$SRC/icon-background.svg" "$TMP/background.png"
render "$SRC/icon-foreground.svg" "$TMP/foreground.png"
render "$SRC/icon-monochrome.svg" "$TMP/monochrome.png"

for spec in mdpi:48:108 hdpi:72:162 xhdpi:96:216 xxhdpi:144:324 xxxhdpi:192:432; do
  IFS=: read -r bucket legacy adaptive <<<"$spec"
  dir="$RES/mipmap-$bucket"
  mkdir -p "$dir"
  convert "$TMP/square.png" -filter Lanczos -resize "${legacy}x${legacy}" -strip "PNG32:$dir/ic_launcher.png"
  convert "$TMP/round.png" -filter Lanczos -resize "${legacy}x${legacy}" -strip "PNG32:$dir/ic_launcher_round.png"
  convert "$TMP/background.png" -filter Lanczos -resize "${adaptive}x${adaptive}" -strip "PNG32:$dir/ic_launcher_background.png"
  convert "$TMP/foreground.png" -filter Lanczos -resize "${adaptive}x${adaptive}" -strip "PNG32:$dir/ic_launcher_foreground.png"
  convert "$TMP/monochrome.png" -filter Lanczos -resize "${adaptive}x${adaptive}" -strip "PNG32:$dir/ic_launcher_monochrome.png"
done
echo "已导出应用图标到 $RES/mipmap-*"
