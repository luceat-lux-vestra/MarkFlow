#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

die() {
  echo "gradle-cache-seed: $*" >&2
  exit 1
}

assert_trusted_main_cache_seed() {
  local workflow="$1"
  [ -f "$workflow" ] || die "main Gradle cache seed workflow is missing"
  grep -Fxq '  push:' "$workflow" || die "seed must run on main pushes"
  grep -Fxq '    branches:' "$workflow" || die "seed push branch selector is missing"
  grep -Fxq '      - main' "$workflow" || die "seed must select main"
  grep -Fxq '  workflow_dispatch:' "$workflow" || die "seed manual recovery is missing"
  # A protected-main cache write is only useful when the build's dependency or
  # toolchain inputs change. On unchanged inputs, do not schedule an ARM64 runner
  # just to rebuild product sources already checked by the PR Merge Gate.
  grep -Fxq '    paths:' "$workflow" || die "seed push path filter is missing"
  local actual_paths expected_paths
  actual_paths="$(awk '
    /^    paths:[[:space:]]*$/ { inside=1; next }
    inside && /^  [^ ]/ { exit }
    inside && /^      - / { print }
  ' "$workflow" | LC_ALL=C sort)"
  expected_paths="$(printf '%s\n' \
    "      - '.github/workflows/gradle-cache-seed.yml'" \
    "      - '.nvmrc'" \
    "      - '.github/workflows/java-lts.yml'" \
    "      - 'build.gradle.kts'" \
    "      - 'settings.gradle.kts'" \
    "      - 'gradle.properties'" \
    "      - 'gradle/**'" \
    "      - 'webview/package.json'" \
    "      - 'webview/package-lock.json'" | LC_ALL=C sort)"
  [ "$actual_paths" = "$expected_paths" ] ||
    die "cache-seed push paths drifted: source edits must not trigger ARM64 cache writes"
  if grep -Eq '^  (pull_request|pull_request_target|workflow_run|repository_dispatch):' "$workflow"; then
    die "seed must not run on untrusted PR/webhook events"
  fi
  grep -Fxq '  contents: read' "$workflow" || die "seed must use read-only repository permission"
  grep -Fxq "    if: github.repository == 'luceat-lux-vestra/MarkFlow' && github.ref == 'refs/heads/main'" "$workflow" || die "seed main-only writer guard changed"
  grep -Fxq '    runs-on: ubuntu-26.04-arm' "$workflow" || die "seed must use ARM64"
  grep -Fxq '          cache-read-only: false' "$workflow" || die "seed must write cache on main"
  grep -Fq '          persist-credentials: false' "$workflow" || die "checkout credentials must not persist"
  grep -Fq '          ref: ${{ github.sha }}' "$workflow" || die "seed must checkout exact trigger SHA"
  grep -Fq '        run: test "$(git rev-parse HEAD)" = "$EXPECTED_SHA"' "$workflow" || die "exact SHA verification missing"
  grep -Fxq '        run: ./gradlew buildPlugin resolveStarterDependencies' "$workflow" || die "seed must build actual plugin and resolve Starter dependency artifacts"
}

seed=".github/workflows/gradle-cache-seed.yml"
assert_trusted_main_cache_seed "$seed"

fixtures="$(mktemp -d)"
trap 'rm -rf "$fixtures"' EXIT

sed "s/github.ref == 'refs\/heads\/main'/github.ref == 'refs\/heads\/feature'/" "$seed" > "$fixtures/wrong-ref.yml"
if ( assert_trusted_main_cache_seed "$fixtures/wrong-ref.yml" ) 2>/dev/null; then
  die "wrong-ref negative fixture was accepted"
fi

sed 's/cache-read-only: false/cache-read-only: true/' "$seed" > "$fixtures/read-only.yml"
if ( assert_trusted_main_cache_seed "$fixtures/read-only.yml" ) 2>/dev/null; then
  die "read-only negative fixture was accepted"
fi

# Regression: the wrapper launcher is validated by PR CI but does not own
# reusable Gradle User Home state. gradle/** already covers wrapper properties.
sed "/^      - 'gradle\/\*\*'$/a\\      - 'gradlew'" "$seed" > "$fixtures/launcher-only.yml"
if ( assert_trusted_main_cache_seed "$fixtures/launcher-only.yml" ) 2>/dev/null; then
  die "launcher-only gradlew unexpectedly allowed to trigger cache seed"
fi

# Regression: never restore a broad source glob to the post-merge seed trigger.
sed "/^      - 'webview\\/package-lock.json'$/a\\      - 'src/**'" "$seed" > "$fixtures/broad-source.yml"
if ( assert_trusted_main_cache_seed "$fixtures/broad-source.yml" ) 2>/dev/null; then
  die "source-only pushes unexpectedly allowed to trigger cache seed"
fi

sed "/^      - 'webview\\/package-lock.json'$/d" "$seed" > "$fixtures/missing-lockfile.yml"
if ( assert_trusted_main_cache_seed "$fixtures/missing-lockfile.yml" ) 2>/dev/null; then
  die "dependency lockfile change no longer triggers cache seed"
fi

sed "s#webview/package.json#webview/**#" "$seed" > "$fixtures/broad-webview.yml"
if ( assert_trusted_main_cache_seed "$fixtures/broad-webview.yml" ) 2>/dev/null; then
  die "webview source-only pushes unexpectedly allowed to trigger cache seed"
fi

sed '\|\.github/workflows/java-lts.yml|d' "$seed" > "$fixtures/missing-java-input.yml"
if ( assert_trusted_main_cache_seed "$fixtures/missing-java-input.yml" ) 2>/dev/null; then die "Java selector no longer triggers cache seed"; fi

sed 's/ buildPlugin resolveStarterDependencies$/ buildPlugin/' "$seed" > "$fixtures/missing-starter-resolution.yml"
if ( assert_trusted_main_cache_seed "$fixtures/missing-starter-resolution.yml" ) 2>/dev/null; then
  die "seed unexpectedly accepted without Starter artifact resolution"
fi

sed 's/ buildPlugin resolveStarterDependencies$/ resolveStarterDependencies/' "$seed" > "$fixtures/missing-product-build.yml"
if ( assert_trusted_main_cache_seed "$fixtures/missing-product-build.yml" ) 2>/dev/null; then
  die "seed unexpectedly accepted without production plugin build"
fi

# Enhanced caching prefers same-job parent entries over other jobs' newer
# seeds. An implicit default-branch writer can therefore shadow the seed
# indefinitely. Check each Gradle action step, not a workflow-wide grep.
# This contract deliberately requires the repository's canonical block
# step/input layout; actionlint independently validates workflow YAML.
assert_gradle_cache_step_policy() {
  local workflow="$1" writer="$2"
  awk -v writer="$writer" '
    function fail(message) {
      print FILENAME ":" action_line ": " message > "/dev/stderr"
      bad=1
    }
    function finish() {
      if (action_count == 0) return
      seen++
      if (action_count != 1 || !canonical_action) fail("unsupported Gradle action step layout")
      if (with_count != 1) fail("expected exactly one canonical with mapping")
      if (read_count > 1 || disabled_count > 1 || write_count > 1) fail("duplicate cache inputs")
      if (write_count && write_value != "false") fail("cache-write-only must not enable writes")
      if (writer == "yes") {
        if (action != "setup-gradle" || read_count != 1 || read_value != "false" || disabled_count) fail("seed must be the explicit enabled writer")
      } else if (!((read_count == 1 && read_value == "true") || (disabled_count == 1 && disabled_value == "true"))) {
        fail("Gradle consumer must explicitly be read-only or cache-disabled")
      }
    }
    function reset() {
      action_count=canonical_action=read_count=disabled_count=write_count=with_count=in_with=0
      action=read_value=disabled_value=write_value=""
    }
    /^[[:space:]]*#/ { next }
    /^      - / || /^  [^ ]/ { finish(); reset() }
    /gradle\/actions\/(setup-gradle|dependency-submission)@/ {
      action_count++; action_line=NR
      if ($0 ~ /^        uses: gradle\/actions\/(setup-gradle|dependency-submission)@[^[:space:]]+/ ||
          $0 ~ /^      - uses: gradle\/actions\/(setup-gradle|dependency-submission)@[^[:space:]]+/) canonical_action=1
      action=($0 ~ /gradle\/actions\/setup-gradle@/ ? "setup-gradle" : "dependency-submission")
    }
    /^        [^ ]/ { in_with=0 }
    /^        with:[[:space:]]*$/ { with_count++; in_with=1 }
    in_with && /^          [^ ]/ && /cache-(read-only|disabled|write-only)["\047]?[[:space:]]*:/ {
      if ($0 ~ /cache-read-only["\047]?[[:space:]]*:/) { read_count++; read_value=($0 ~ /^          cache-read-only: true[[:space:]]*$/ && with_count == 1 ? "true" : ($0 ~ /^          cache-read-only: false[[:space:]]*$/ && with_count == 1 ? "false" : "invalid")) }
      if ($0 ~ /cache-disabled["\047]?[[:space:]]*:/) { disabled_count++; disabled_value=($0 ~ /^          cache-disabled: true[[:space:]]*$/ && with_count == 1 ? "true" : "invalid") }
      if ($0 ~ /cache-write-only["\047]?[[:space:]]*:/) { write_count++; write_value=($0 ~ /^          cache-write-only: false[[:space:]]*$/ && with_count == 1 ? "false" : "invalid") }
    }
    END { finish(); if (writer == "yes" && seen != 1) fail("expected exactly one seed writer action"); exit bad ? 1 : 0 }
  ' "$workflow" || die "Gradle cache writer policy violation: $workflow"
}

for workflow in .github/workflows/*.yml .github/workflows/*.yaml; do
  [ -f "$workflow" ] || continue
  writer=no
  if [ "$workflow" = "$seed" ]; then writer=yes; fi
  assert_gradle_cache_step_policy "$workflow" "$writer"
done

# Fixtures exercise implicit main writes, explicit writes and accidental
# cross-step matching, including the dependency-submission action.
cat > "$fixtures/cache-consumer.yml" <<'EOF'
jobs:
  build:
    steps:
      - name: Setup Gradle
        uses: gradle/actions/setup-gradle@fixture
        with:
          cache-read-only: true
      - name: Other step
        uses: actions/setup-java@fixture
        with:
          cache-read-only: false
      - uses: gradle/actions/dependency-submission@fixture
        with:
          cache-read-only: true
      - name: Release
        uses: gradle/actions/setup-gradle@fixture
        with:
          cache-disabled: true
EOF
assert_gradle_cache_step_policy "$fixtures/cache-consumer.yml" no

# Use the actual protected seed as positive control; add a second writer
# within its steps for the cardinality negative control.
for mutation in missing false write-only wrong-step expression duplicate seed-extra; do
  fixture="$fixtures/cache-$mutation.yml"
  writer=no
  case "$mutation" in
    missing) sed '/cache-read-only: true/d' "$fixtures/cache-consumer.yml" > "$fixture" ;;
    false) sed 's/cache-read-only: true/cache-read-only: false/' "$fixtures/cache-consumer.yml" > "$fixture" ;;
    write-only) sed '/cache-read-only: true/a\          cache-write-only: true' "$fixtures/cache-consumer.yml" > "$fixture" ;;
    wrong-step) sed '/cache-read-only: true/d; s/cache-read-only: false/cache-read-only: true/' "$fixtures/cache-consumer.yml" > "$fixture" ;;
    expression) sed 's/cache-read-only: true/cache-read-only: conditional/' "$fixtures/cache-consumer.yml" > "$fixture" ;;
    duplicate) sed '/cache-read-only: true/a\          cache-read-only: false' "$fixtures/cache-consumer.yml" > "$fixture" ;;
    seed-extra)
      writer=yes
      { cat "$seed"; printf '\n      - uses: gradle/actions/setup-gradle@fixture\n        with:\n          cache-read-only: false\n'; } > "$fixture"
      ;;
  esac
  if ( assert_gradle_cache_step_policy "$fixture" "$writer" ) 2>/dev/null; then
    die "Gradle cache writer guard accepted $mutation"
  fi
done

# Only direct children of the action's with mapping are input values.
# Sibling env and nested scalar content must not masquerade as cache inputs.
cat > "$fixtures/cache-env-read.yml" <<'EOF'
jobs:
  build:
    steps:
      - uses: gradle/actions/setup-gradle@fixture
        with:
          gradle-version: wrapper
        env:
          cache-read-only: true
EOF
sed 's/cache-read-only: true/cache-disabled: true/' "$fixtures/cache-env-read.yml" > "$fixtures/cache-env-disabled.yml"
sed 's/cache-read-only: true/cache-read-only: false/' "$fixtures/cache-env-read.yml" > "$fixtures/cache-env-seed.yml"
sed 's/^        env:$/        with:/' "$fixtures/cache-env-read.yml" > "$fixtures/cache-duplicate-with.yml"
sed '/^        env:$/d; s/gradle-version: wrapper/gradle-version: |/; s/^          cache-read-only:/            cache-read-only:/' "$fixtures/cache-env-read.yml" > "$fixtures/cache-nested-value.yml"
for mutation in env-read env-disabled env-seed duplicate-with nested-value; do
  writer=no
  if [ "$mutation" = env-seed ]; then writer=yes; fi
  if ( assert_gradle_cache_step_policy "$fixtures/cache-$mutation.yml" "$writer" ) 2>/dev/null; then
    die "Gradle cache writer guard accepted $mutation"
  fi
done

# A real read-only input stays authoritative even when a sibling env
# mapping contains similarly named variables.
sed 's/gradle-version: wrapper/cache-read-only: true/; /^        env:$/,$s/cache-read-only: true/cache-read-only: false/' "$fixtures/cache-env-read.yml" > "$fixtures/cache-env-positive.yml"
assert_gradle_cache_step_policy "$fixtures/cache-env-positive.yml" no

echo "trusted protected-main Gradle cache seed and sole-writer contract passed (21 negative controls)"
