#!/usr/bin/env bash
# Exact canonical step body at a92022c.
set -euo pipefail
manifest="build/e2e-package/manifest.txt"
[ -f "$manifest" ] || { echo "::error::Starter package manifest missing"; exit 1; }
[ -f build/e2e-package/plugin.zip ] || { echo "::error::Starter plugin artifact missing"; exit 1; }

manifest_value() {
  local key="$1"
  sed -n "s/^${key}=//p" "$manifest"
}

source_sha="$(manifest_value source_sha)"
archive_name="$(manifest_value plugin_archive)"
expected_digest="$(manifest_value plugin_sha256)"
platform_version="$(manifest_value platform_version)"
scenario_sets="$(manifest_value scenario_sets)"

[ "$source_sha" = "$STARTER_SOURCE_SHA" ] || {
  echo "::error::Starter artifact source drifted: expected=$STARTER_SOURCE_SHA actual=$source_sha"
  exit 1
}
[ "$platform_version" = "$STARTER_PLATFORM_VERSION" ] || {
  echo "::error::Starter artifact platform drifted: expected=$STARTER_PLATFORM_VERSION actual=$platform_version"
  exit 1
}
[[ "$scenario_sets" == *"$STARTER_SHARD"* ]] || {
  echo "::error::Starter artifact manifest does not declare shard $STARTER_SHARD"
  exit 1
}
[[ "$expected_digest" =~ ^[0-9a-f]{64}$ ]] || {
  echo "::error::Starter artifact digest is malformed"
  exit 1
}
actual_digest="$(sha256sum build/e2e-package/plugin.zip | awk '{print $1}')"
[ "$actual_digest" = "$expected_digest" ] || {
  echo "::error::Downloaded Starter artifact digest mismatch"
  exit 1
}

mkdir -p build/distributions
cp build/e2e-package/plugin.zip "build/distributions/$archive_name"
echo "E2E_PLUGIN_PATH=build/distributions/$archive_name" >> "$GITHUB_ENV"
echo "E2E_PLUGIN_SHA256=$expected_digest" >> "$GITHUB_ENV"
