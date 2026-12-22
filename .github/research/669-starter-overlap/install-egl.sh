#!/usr/bin/env bash
# Exact canonical step body at a92022c.
set -euo pipefail
[ "$(uname -m)" = "aarch64" ] && [ "$RUNNER_ARCH" = "ARM64" ]
sudo apt-get update
sudo apt-get install -y --no-install-recommends libegl1
ldconfig -p | grep -F libEGL.so.1
