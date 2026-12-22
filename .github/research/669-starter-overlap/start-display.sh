#!/usr/bin/env bash
# Exact canonical step body at a92022c.
set -euo pipefail
Xvfb :99 -screen 0 1920x1080x24 >"$RUNNER_TEMP/markflow-starter-driver-xvfb.log" 2>&1 &
printf 'DISPLAY=:99\n' >> "$GITHUB_ENV"
