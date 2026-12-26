#!/usr/bin/env bash
# 从 icon-raster 栅格源稿重新导出 Android 应用图标（前景/背景/单色/旧式圆角与圆形）。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
python3 "$ROOT/design/mascot/gen_app_icon.py"
