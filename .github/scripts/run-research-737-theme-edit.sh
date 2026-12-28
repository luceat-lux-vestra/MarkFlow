#!/usr/bin/env bash
# Each retained proof owns a fresh worktree, IDE process, sandbox and display.
# Only Gradle User Home/immutable SDK resolution is shared.
set -Eeuo pipefail
phase=inputs
fail() {
  printf '::error::Owned FileEditor preflight phase=%s: %s\n' "$phase" "$1" >&2
  exit 1
}
trap 'rc=$?; printf "::error::Owned FileEditor phase=%s line=%s status=%s\n" "$phase" "$LINENO" "$rc" >&2; exit "$rc"' ERR

mode="${1:?owned FileEditor mode required}"
[[ "${GITHUB_EVENT_NAME:?}" = push ]] || fail "research requires exact branch push"
[[ "${GITHUB_REF:?}" = refs/heads/research/737-theme-edit-proof-v1 ]] || fail "wrong research branch"
case "$mode" in
  jcef-enabled)
    task=runIdeForOwnedNativeFileEditorRuntimeProbe
    evidence=build/owned-native-file-editor-runtime/evidence-jcef.json
    expect_jcef=true
    ;;
  jcef-plugin-absent)
    task=runIdeForOwnedNativeFileEditorRuntimeNoJcefProbe
    evidence=build/owned-native-file-editor-runtime/evidence-no-jcef.json
    expect_jcef=false
    ;;
  *) echo "Unknown owned FileEditor mode: $mode" >&2; exit 1 ;;
esac

[[ "${SOURCE_SHA:?}" =~ ^[0-9a-f]{40}$ ]] || fail 'invalid source SHA'
[[ "${NATIVE_FLOOR_PLATFORM:?}" =~ ^[0-9]+(\.[0-9]+)+$ ]] || fail 'invalid SDK version'
[[ "${NATIVE_EXPECTED_IDE_BUILD:?}" =~ ^IU-[0-9]+(\.[0-9]+)+$ ]] || fail 'invalid expected IDE build'
actual_source=$(git -C "$GITHUB_WORKSPACE" rev-parse HEAD) || fail 'source checkout lookup failed'
[[ "$actual_source" = "$SOURCE_SHA" ]] || fail 'source checkout mismatch'
case "$GITHUB_EVENT_NAME" in
  pull_request|push|workflow_dispatch) ;;
  *) echo "Unsupported owned FileEditor event: $GITHUB_EVENT_NAME" >&2; exit 1 ;;
esac

# Manual recovery can use an older exact source with the current authoritative
# helper. Reject a producer that predates the required history proof before
# starting either IDE; a historical baseline is not current qualification.
if [[ "$GITHUB_EVENT_NAME" = workflow_dispatch ]]; then
  phase=historical-contract
  probe_source_path=src/main/kotlin/com/algorist/markflow/editor/native/OwnedNativeFileEditorRuntimeProbe.kt
  if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e '"history-state-reopen"' "$SOURCE_SHA" -- "$probe_source_path"; then
    fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires history-state-reopen evidence; the historical producer is missing that case or could not be inspected"
  fi
  if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e '"reference-link-resolution-editor-lifecycle"' "$SOURCE_SHA" -- "$probe_source_path"; then
    fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires reference-link-resolution-editor-lifecycle evidence; the historical producer is missing that case or could not be inspected"
  fi
  if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e '"empty-ragged-table-editor-lifecycle"' "$SOURCE_SHA" -- "$probe_source_path"; then
    fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires empty-ragged-table-editor-lifecycle evidence; the historical producer is missing that case or could not be inspected"
  fi
  if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e '"literal-code-editor-lifecycle"' "$SOURCE_SHA" -- "$probe_source_path"; then
    fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires literal-code-editor-lifecycle evidence; the historical producer is missing that case or could not be inspected"
  fi
  if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e '"derived-runtime-completion-recovery"' "$SOURCE_SHA" -- "$probe_source_path"; then
    fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires derived-runtime-completion-recovery evidence; the historical producer is missing that case or could not be inspected"
  fi
  if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e '"screen-reader-transition-two-editors"' "$SOURCE_SHA" -- "$probe_source_path"; then
    fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires screen-reader-transition-two-editors evidence; the historical producer is missing that case or could not be inspected"
  fi
  if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e 'foldingLeaseSourceSafety=true foldingLeaseBundledControl=true foldingLeasePriorStateRestored=true' "$SOURCE_SHA" -- "$probe_source_path"; then
    fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires owned folding lease source safety evidence; the historical producer is missing that evidence or could not be inspected"
  fi
  if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e 'foldingLeaseCaretGeometry=true foldingLeaseFormerFoldKeyboardEditUndo=true formerFoldNavigationReflow=true' "$SOURCE_SHA" -- "$probe_source_path"; then
    fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires scoped former-fold navigation, edit and Undo evidence"
  fi
  if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e 'foldingLeaseConflictDeferred=true foldingLeaseSafeActivityRestored=true foldingLeaseTerminalConflictDisposed=true' "$SOURCE_SHA" -- "$probe_source_path"; then
    fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires conflicting-fold deferred restoration and owner disposal evidence"
  fi
  if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e 'deferredRichOwnerIsolation=true deferredLiveDetachSafety=true' "$SOURCE_SHA" -- "$probe_source_path"; then
    fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires deferred rich-owner isolation and live-detach evidence"
  fi
  if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e 'realBackendDecodeHeldBoth=true lateDecodedBothRejected=true lateDecodeOffRich=true' "$SOURCE_SHA" -- "$probe_source_path"; then
    fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires actual held backend artifact evidence"
  fi
fi

root="$RUNNER_TEMP/markflow-owned-native"
mkdir -p "$root"
workspace="$root/$mode"
phase=worktree
[[ ! -e "$workspace" && ! -L "$workspace" ]] || fail 'worktree path already exists'
git -C "$GITHUB_WORKSPACE" worktree add --detach "$workspace" "$SOURCE_SHA"
cd "$workspace"
actual_source=$(git rev-parse HEAD) || fail 'worktree HEAD lookup failed'
[[ "$actual_source" = "$SOURCE_SHA" ]] || fail 'worktree HEAD mismatch'
checkout_status=$(git status --porcelain=v1 --untracked-files=all) || fail 'git status command failed'
if [[ -n "$checkout_status" ]]; then
  if [[ "$GITHUB_EVENT_NAME" = workflow_dispatch && "$checkout_status" = ' M gradlew.bat' ]]; then
    # Historical main ancestors may have CRLF blob bytes under text/eol=crlf.
    # Accept only the exact tracked bytes; never change the recovery source.
    [[ -f gradlew.bat && ! -L gradlew.bat ]] || fail 'historical wrapper is not a regular file'
    expected_wrapper=$(git rev-parse HEAD:gradlew.bat) || fail 'historical wrapper blob lookup failed'
    actual_wrapper=$(git hash-object --no-filters -- gradlew.bat) || fail 'historical wrapper hash failed'
    wrapper_attrs=$(git check-attr text eol -- gradlew.bat) || fail 'historical wrapper attributes lookup failed'
    wrapper_summary=$(git diff --summary -- gradlew.bat) || fail 'historical wrapper mode check failed'
    [[ "$actual_wrapper" = "$expected_wrapper" && -z "$wrapper_summary" ]] || fail 'historical wrapper bytes or mode changed'
    [[ "$wrapper_attrs" = $'gradlew.bat: text: set\ngradlew.bat: eol: crlf' ]] || fail 'historical wrapper attributes mismatch'
    printf 'MARKFLOW_OWNED_NATIVE_HISTORICAL_EOL mode=%s exact_blob=PASS\n' "$mode"
  else
    printf '%s\n' "$checkout_status" >&2
    fail 'worktree is not clean'
  fi
fi
for generated in build .intellijPlatform .gradle; do
  [[ ! -e "$generated" && ! -L "$generated" ]] || fail "unexpected generated path: $generated"
done
printf 'MARKFLOW_OWNED_NATIVE_PREFLIGHT mode=%s phase=worktree status=PASS\n' "$mode"

# Reverify the original exact source, platform, run, attempt and ZIP digest
# independently for each mode. Do not reuse its sibling's extracted plugin,
# project, IDE configuration, system directory, or evidence.
if [[ "$GITHUB_EVENT_NAME" = pull_request || "$GITHUB_EVENT_NAME" = push || -n "${EXPECTED_PACKAGE_SHA256:-}" ]]; then
  phase=package-staging
  mkdir -p build/runtime-package
  cp "$GITHUB_WORKSPACE/build/runtime-package/"{plugin.zip,manifest.json} build/runtime-package/
  [[ "${EXPECTED_PACKAGE_SHA256:?}" =~ ^[0-9a-f]{64}$ ]] || fail 'invalid expected ZIP digest'
  [[ "${EXPECTED_MANIFEST_SHA256:?}" =~ ^[0-9a-f]{64}$ ]] || fail 'invalid expected manifest digest'
  actual_zip=$(sha256sum build/runtime-package/plugin.zip | cut -d ' ' -f1) || fail 'ZIP digest command failed'
  actual_manifest=$(sha256sum build/runtime-package/manifest.json | cut -d ' ' -f1) || fail 'manifest digest command failed'
  [[ "$actual_zip" = "$EXPECTED_PACKAGE_SHA256" ]] || fail 'ZIP digest mismatch'
  [[ "$actual_manifest" = "$EXPECTED_MANIFEST_SHA256" ]] || fail 'manifest digest mismatch'
  printf 'MARKFLOW_OWNED_NATIVE_PREFLIGHT mode=%s phase=package-staging status=PASS\n' "$mode"
  phase=package-consume
  package_env="$(mktemp "$root/package-env.XXXXXX")"
  GITHUB_ENV="$package_env" python3 .github/scripts/runtime-package.py consume \
    --consumer native --source "$SOURCE_SHA" --platform "$NATIVE_FLOOR_PLATFORM"
  phase=package-environment
  [[ "$(wc -l < "$package_env")" -eq 4 ]] || fail 'unexpected package environment field count'
  unset ORG_GRADLE_PROJECT_nativePackagedPlugin MARKFLOW_EXPECTED_CANONICAL_PLATFORM NATIVE_PACKAGE_SHA256 NATIVE_PACKAGE_MAIN_JAR
  while IFS= read -r entry; do
    case "$entry" in
      ORG_GRADLE_PROJECT_nativePackagedPlugin=true|MARKFLOW_EXPECTED_CANONICAL_PLATFORM=*|NATIVE_PACKAGE_SHA256=*|NATIVE_PACKAGE_MAIN_JAR=*) export "$entry" ;;
      *) echo "Unexpected package environment field" >&2; exit 1 ;;
    esac
  done < "$package_env"
  rm -f "$package_env"
  [[ "$ORG_GRADLE_PROJECT_nativePackagedPlugin" = true ]]
  [[ "$MARKFLOW_EXPECTED_CANONICAL_PLATFORM" = "$NATIVE_FLOOR_PLATFORM" ]]
  [[ "$NATIVE_PACKAGE_SHA256" = "$EXPECTED_PACKAGE_SHA256" ]] || fail 'consumed ZIP digest mismatch'
  [[ "$NATIVE_PACKAGE_MAIN_JAR" =~ ^[A-Za-z0-9_.+-]+\.jar$ ]] || fail 'invalid consumed main JAR name'
  printf 'MARKFLOW_OWNED_NATIVE_PREFLIGHT mode=%s phase=package-consume status=PASS\n' "$mode"
fi

# Independent display and single-use Gradle daemon. Keep the worktree and
# logs until its separate artifact has been uploaded.
phase=daemon-boundary
# The JCEF mode can leave a user-scoped JetBrains daemon after IDE exit.
# Run no-JCEF first and fail closed if any such process/state precedes a mode.
runner_uid=$(id -u)
if pgrep -u "$runner_uid" -x jetbrainsd >/dev/null; then
  fail 'JetBrains daemon already running before isolated mode'
else
  pgrep_rc=$?
  [[ "$pgrep_rc" = 1 ]] || fail 'JetBrains daemon process lookup failed'
fi
for daemon_dir in "$HOME/.local/share/JetBrains/Daemon" "${XDG_DATA_HOME:-$HOME/.local/share}/JetBrains/Daemon"; do
  [[ ! -e "$daemon_dir" && ! -L "$daemon_dir" ]] || fail 'JetBrains daemon state already exists before isolated mode'
done
printf 'MARKFLOW_OWNED_NATIVE_DAEMON_BOUNDARY mode=%s status=PASS\n' "$mode"

phase=display
display_file="$workspace/display-number.txt"
Xvfb -displayfd 3 -screen 0 1920x1080x24 \
  3>"$display_file" >"$workspace/markflow-owned-native-file-editor-runtime-xvfb.log" 2>&1 &
display_pid=$!
cleanup_display() {
  kill "$display_pid" 2>/dev/null || true
  wait "$display_pid" 2>/dev/null || true
}
trap cleanup_display EXIT
for ((attempt=0; attempt<100; attempt++)); do
  [[ -s "$display_file" ]] && break
  kill -0 "$display_pid"
  sleep 0.1
done
display_number="$(cat "$display_file")"
[[ "$display_number" =~ ^[0-9]+$ ]]
kill -0 "$display_pid"
export DISPLAY=":$display_number"
printf 'MARKFLOW_OWNED_NATIVE_ISOLATION mode=%s source=%s workspace=%s display=%s\n' \
  "$mode" "$SOURCE_SHA" "$workspace" "$DISPLAY"

run_owned_ide() {
  local duration=$1 history_phase=${2-}
  local -a phase_env=(-u MARKFLOW_OWNED_HISTORY_PHASE)
  if [[ -n "$history_phase" ]]; then
    phase_env=("MARKFLOW_OWNED_HISTORY_PHASE=$history_phase")
  fi
  env "${phase_env[@]}" timeout --signal=TERM --kill-after=15s "$duration" \
    ./gradlew --no-daemon "$task" -PplatformVersion="$NATIVE_FLOOR_PLATFORM" --stacktrace
}

phase=runtime
# Research-only recipe runs one actual IDE in each matrix job. Do not confuse
# the distinct RESEARCH_ONLY_PASS ledger with canonical native evidence.
export MARKFLOW_737_THEME_EDIT_ONLY=1
run_owned_ide 12m
phase=focused-evidence
[[ -f "$evidence" && ! -L "$evidence" ]] || fail 'missing focused research ledger'
[[ -f "$(dirname "$evidence")/research737-theme-edit/observation.json" ]] || fail 'missing focused observation'
