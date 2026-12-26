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
expect_process_restart=false
if [[ "$mode" = jcef-plugin-absent && "$GITHUB_EVENT_NAME" != workflow_dispatch ]]; then
  expect_process_restart=true
  run_owned_ide 12m seed
else
  run_owned_ide 12m
fi
phase=evidence
export EVIDENCE_PATH="$evidence" EXPECT_JCEF="$expect_jcef" EXPECT_PROCESS_RESTART="$expect_process_restart"
python3 - <<'PY'
import json
import os
from pathlib import Path

path = Path(os.environ['EVIDENCE_PATH'])
if not path.is_file():
    raise SystemExit(f'owned FileEditor runtime evidence did not produce {path}')
evidence = json.loads(path.read_text(encoding='utf-8'))
expected_jcef = os.environ['EXPECT_JCEF'] == 'true'
expect_process_restart = os.environ['EXPECT_PROCESS_RESTART'] == 'true'

# Always emit the raw proof ledger before enforcing PASS so an INCOMPLETE/FAIL
# remains diagnosable from the Actions log without downloading the artifact.
print(
    f"owned FileEditor raw evidence: verdict={evidence.get('verdict')} "
    f"mode={'JCEF' if expected_jcef else 'NO_JCEF'} "
    f"ideBuild={evidence.get('ideBuild')}"
)
for case in evidence.get('cases') or []:
    print(
        f"case {case.get('id')}: outcome={case.get('outcome')} "
        f"detail={case.get('detail')}"
    )
for snapshot in evidence.get('resourceSnapshots') or []:
    print(f"resource: {snapshot}")

if evidence.get('ideBuild') != os.environ['NATIVE_EXPECTED_IDE_BUILD']:
    raise SystemExit(f"unexpected owned FileEditor IDE build: {evidence.get('ideBuild')}")
if evidence.get('schemaVersion') != 1:
    raise SystemExit(f"unexpected owned FileEditor runtime evidence schema: {evidence.get('schemaVersion')}")
if evidence.get('selectedShell') != 'MARKFLOW_OWNED_NATIVE_FILE_EDITOR_PRODUCTION':
    raise SystemExit(f"unexpected owned FileEditor production shell: {evidence.get('selectedShell')}")
if evidence.get('expectJcef') is not expected_jcef:
    raise SystemExit(f"owned FileEditor JCEF mode mismatch: {evidence.get('expectJcef')} vs {expected_jcef}")
if evidence.get('verdict') != 'PASS':
    raise SystemExit(f"owned FileEditor runtime verdict is not PASS: {evidence.get('verdict')}")

required = {
    'runtime-boundary',
    'provider-coexistence-and-ordering',
    'same-authoritative-document',
    'provider-selection-and-default-order',
    'presentation-ownership-isolation',
    'bidirectional-native-editing',
    'native-keymap-clipboard-multicaret',
    'owned-split-lifecycle-isolation',
    'file-editor-state',
    'ime-undo-redo-save',
    'save-close-reopen',
    'reference-link-resolution-editor-lifecycle',
    'empty-ragged-table-editor-lifecycle',
    'literal-code-editor-lifecycle',
    'history-state-reopen',
    'provider-selection-persistence-finding',
    'lazy-derived-runtime-boundary',
    'derived-runtime-completion-recovery',
    'resource-sweep-1-5-20',
    'final-lifecycle',
}
if expect_process_restart:
    required.add('history-platform-navigation-and-restart-seed')
cases = evidence.get('cases') or []
by_id = {case.get('id'): case for case in cases}
if set(by_id) != required:
    raise SystemExit(
        f"owned FileEditor runtime case contract mismatch: missing={sorted(required - set(by_id))}, "
        f"unexpected={sorted(set(by_id) - required)}"
    )
failed = [case_id for case_id in required if by_id[case_id].get('outcome') != 'PASS']
if failed:
    raise SystemExit(f"owned FileEditor runtime cases failed: {failed}")

same_doc = str(by_id['same-authoritative-document'].get('detail', ''))
if 'sameDocument=true' not in same_doc or 'distinctEditors=true' not in same_doc:
    raise SystemExit(f'owned FileEditor same-Document evidence incomplete: {same_doc}')
isolation = str(by_id['presentation-ownership-isolation'].get('detail', ''))
if 'ownedControllers=1' not in isolation or 'leakedControllers=0' not in isolation:
    raise SystemExit(f'owned FileEditor presentation isolation incomplete: {isolation}')
bidirectional = str(by_id['bidirectional-native-editing'].get('detail', ''))
if 'customSyncProtocol=false' not in bidirectional:
    raise SystemExit(f'owned FileEditor source-authority evidence incomplete: {bidirectional}')
references = str(by_id['reference-link-resolution-editor-lifecycle'].get('detail', ''))
reference_tokens = set(references.split())
if not all(marker in reference_tokens for marker in (
    'resolvedControls=4', 'literalControls=6', 'literalCodeContexts=true', 'hostReferenceAuthority=true', 'activeReveal=true',
    'independentSplit=true', 'editorSchemes=light,dark', 'definitionAddRemove=true', 'undoRedo=true',
    'automaticRefresh=true', 'saveReopen=true', 'sourceStable=true',
)):
    raise SystemExit(f'owned FileEditor reference-resolution evidence incomplete: {references}')
tables = str(by_id['empty-ragged-table-editor-lifecycle'].get('detail', ''))
table_tokens = set(tables.split())
if not all(marker in table_tokens for marker in (
    'tableRows=5', 'tableColumns=3', 'alignment=true', 'explicitEmptyAnchors=true', 'virtualPadding=true', 'overflowIgnored=true',
    'unrelatedMarkdown=true', 'parserReferencePreserved=true', 'activeReveal=true', 'halfOpenEnd=true', 'independentEditors=true',
    'realWideNarrowViewport=true', 'editorSchemes=light,dark', 'gridPaint=true', 'editUndoRedo=true', 'automaticRefresh=true',
    'tableSaveReopen=true', 'tableSourceStable=true',
)):
    raise SystemExit(f'owned FileEditor empty/ragged table evidence incomplete: {tables}')
literal_code = str(by_id['literal-code-editor-lifecycle'].get('detail', ''))
literal_code_tokens = set(literal_code.split())
if not all(marker in literal_code_tokens for marker in (
    'literalContexts=indent,quote,list,fence,inline', 'ordinaryMixed=true', 'editorSchemes=light,dark',
    'standaloneReveal=true', 'zeroLiteralDerivedRequests=true', 'zeroLiteralImageWork=true',
    'ordinaryMathReferencePreserved=true', 'imageDescriptionLiteral=true', 'outerImageHostPreserved=true',
    'enclosingLinkHostPreserved=true', 'parserDestinationAgreement=true', 'noNavigation=true', 'editUndoRedo=true',
    'saveReopen=true', 'sourceStable=true', 'automaticRefresh=true',
)):
    raise SystemExit(f'owned FileEditor literal code evidence incomplete: {literal_code}')
history = str(by_id['history-state-reopen'].get('detail', ''))
if not all(marker in history for marker in (
    'platformHistoryXml=true', 'caretSelectionRestored=true', 'persistedScroll=true', 'sourceStable=true',
    'outOfRangeCaretSelectionClamped=true', 'outOfRangeScrollClamped=true',
)):
    raise SystemExit(f'owned FileEditor persistent history evidence incomplete: {history}')
derived = str(by_id['lazy-derived-runtime-boundary'].get('detail', ''))
if expected_jcef:
    if 'renderRequests=0' in derived:
        raise SystemExit(f'owned FileEditor JCEF-enabled derived path never requested renderer: {derived}')
else:
    for marker in ('renderRequests=0', 'rendererFactories=0', 'sourceEditingAlive=true'):
        if marker not in derived:
            raise SystemExit(f'owned FileEditor no-JCEF degradation missing {marker}: {derived}')

derived_completion = str(by_id['derived-runtime-completion-recovery'].get('detail', ''))
derived_completion_tokens = set(derived_completion.split())
if not all(marker in derived_completion_tokens for marker in (
    'mixedFragments=2', 'initialGenerationComplete=true', 'editedGenerationComplete=true',
    'undoGenerationComplete=true', 'derivedAutomaticRefresh=true', 'derivedSourceRestored=true',
    'derivedOwnerDisposed=true',
)):
    raise SystemExit(f'owned FileEditor mixed renderer completion evidence incomplete: {derived_completion}')
expected_completion_mode = 'jcefArtifacts=2' if expected_jcef else 'noJcefSourceFallback=true'
unexpected_completion_mode = 'noJcefSourceFallback=true' if expected_jcef else 'jcefArtifacts=2'
if expected_completion_mode not in derived_completion_tokens or unexpected_completion_mode in derived_completion_tokens:
    raise SystemExit(f'owned FileEditor mixed renderer completion mode mismatch: {derived_completion}')

snapshots = evidence.get('resourceSnapshots') or []
names = {snapshot.get('name') for snapshot in snapshots}
for name in ('baseline', 'production-owned-one'):
    if name not in names:
        raise SystemExit(f'owned FileEditor resource snapshot missing {name}: {sorted(names)}')
if not expected_jcef:
    for name in ('production-owned-1', 'production-owned-5', 'production-owned-20', 'after-resource-cleanup'):
        if name not in names:
            raise SystemExit(f'owned FileEditor no-JCEF resource sweep missing {name}: {sorted(names)}')
    cleanup = next(snapshot for snapshot in snapshots if snapshot.get('name') == 'after-resource-cleanup')
    if cleanup.get('ownedEditors') != 0 or cleanup.get('ownedPresentationOwners') != 0:
        raise SystemExit(f'owned FileEditor resource cleanup leaked owned state: {cleanup}')

final = str(by_id['final-lifecycle'].get('detail', ''))
for marker in ('ownedEditors=0', 'ownedPresentationOwners=0', 'leakedEvidenceEditors=0'):
    if marker not in final:
        raise SystemExit(f'owned FileEditor final lifecycle missing {marker}: {final}')

print(f"owned FileEditor mode={'JCEF' if expected_jcef else 'NO_JCEF'} PASS")
for case_id in sorted(required):
    print(f"{case_id}: {by_id[case_id].get('detail')}")
for snapshot in snapshots:
    print('resource:', snapshot)
PY

if [[ "$expect_process_restart" = true ]]; then
  phase=history-process-restart
  # The first run exited normally after writing the isolated workspace. Reuse
  # only this mode's sandbox/project and immutable plugin in a fresh IDE JVM.
  restart_evidence="${evidence%/*}/evidence-history-restart.json"
  [[ ! -e "$restart_evidence" && ! -L "$restart_evidence" ]] || fail 'restart report already exists'
  [[ "$(sha256sum build/runtime-package/plugin.zip | cut -d ' ' -f1)" = "$EXPECTED_PACKAGE_SHA256" ]] || fail 'restart ZIP digest mismatch'
  # Observe only the generated fixture's persisted editor coordinates after the
  # seed JVM exits. Missing or unreadable diagnostic data is never a PASS.
  python3 - "$evidence" "$NATIVE_FLOOR_PLATFORM" "$task" <<'PY'
import json
import re
import sys
from pathlib import Path
import xml.etree.ElementTree as ET

root = Path(sys.argv[1]).parent
try:
    expected = json.loads((root / 'history-restart-expected.json').read_text(encoding='utf-8'))
    if not isinstance(expected, dict):
        raise ValueError('invalid seed diagnostic shape')
    print('owned FileEditor restart seed expected:', {
        key: expected.get(key) for key in ('pid', 'caret', 'anchor', 'scroll')
        if type(expected.get(key)) is int
    })
    config_root = Path('.intellijPlatform/sandbox')
    candidates = sorted(config_root.glob(f'*/IU-{sys.argv[2]}/config_{sys.argv[3]}/workspace/*.xml'))
    candidates += [root / 'project-no-jcef/.idea/workspace.xml']
    fields = ('version', 'caret-offset', 'selection-start', 'selection-end', 'vertical-scroll-offset', 'caret-line')
    found_provider = False
    fixture_path = (root / 'project-no-jcef/markflow-restart-fixture.md').resolve()
    fixture_urls = {f'file://{fixture_path}', 'file://$PROJECT_DIR$/markflow-restart-fixture.md'}
    for path in candidates[:16]:
        if path.is_symlink() or not path.is_file() or path.stat().st_size > 2 * 1024 * 1024:
            continue
        try:
            tree = ET.parse(path)
        except (OSError, ET.ParseError):
            continue
        for component in tree.getroot().iter('component'):
            if component.get('name') not in ('FileEditorManager', 'editorHistoryManager'):
                continue
            parents = {child: node for node in component.iter() for child in node}
            for entry in component.iter('entry'):
                if entry.get('file') not in fixture_urls:
                    continue
                tab = parents.get(entry)
                for provider in entry.findall('provider'):
                    if provider.get('editor-type-id') != 'markflow-owned-native':
                        continue
                    found_provider = True
                    states = provider.findall('state/markflow-editor-state')
                    state = states[0] if len(states) == 1 else None
                    coordinates = {} if state is None else {
                        key: state.get(key) for key in fields
                        if re.fullmatch(r'[+-]?[0-9]{1,10}', state.get(key, ''))
                    }
                    # Mirror the v1 provider's coordinate validation before calling
                    # the seed payload persisted. This is diagnostic only: the real
                    # restarted IDE must still restore the exact expected state.
                    status = 'state-missing' if not states else 'state-invalid'
                    if state is not None and coordinates.get('version') == '1' and all(
                        key in coordinates for key in fields[1:]
                    ):
                        values = [int(coordinates[key]) for key in fields[1:]]
                        caret, start, end, scroll, line = values
                        if all(-(2**31) <= value <= 2**31 - 1 for value in values) and (
                            caret >= 0 and scroll >= 0 and line >= -1
                            and ((start == -1 and end == -1) or (0 <= start < end))
                        ):
                            status = 'persisted'
                    print(f'owned FileEditor restart seed {status}:', {
                        'component': component.get('name'),
                        'workspaceKind': 'project' if path.parent.name == '.idea' else 'config',
                        'currentInTab': tab.get('current-in-tab') == 'true' if tab is not None and tab.tag == 'file' else None,
                        'selectedProvider': provider.get('selected') == 'true',
                        'coordinates': coordinates,
                    })
    if not found_provider:
        print('owned FileEditor restart seed unavailable: no matching provider in readable fixture workspace')
except (OSError, ValueError, TypeError) as error:
    print('owned FileEditor restart seed diagnostic unavailable:', type(error).__name__)
PY
  run_owned_ide 5m verify
  python3 - "$evidence" "$restart_evidence" <<'PY'
import json
import re
import sys
from pathlib import Path

seed, restart = (json.loads(Path(path).read_text(encoding='utf-8')) for path in sys.argv[1:])
# A failure can legitimately contain the failed case plus an internal-failure
# record. Emit the runtime verdict/details before checking strict cardinality.
print(f"owned FileEditor cold restart raw evidence: verdict={restart.get('verdict')} ideBuild={restart.get('ideBuild')}")
for case in restart.get('cases') or []:
    print(f"case {case.get('id')}: outcome={case.get('outcome')} detail={case.get('detail')}")
seed_cases = [case for case in seed['cases'] if case['id'] == 'history-platform-navigation-and-restart-seed']
restart_cases = restart.get('cases') or []
if len(seed_cases) != 1 or len(restart_cases) != 1:
    raise SystemExit('owned FileEditor distinct-process history evidence incomplete: expected exactly one seed and restart case')
seed_case, = seed_cases
restart_case, = restart_cases
seed_info = re.fullmatch(
    r'seedPid=([1-9][0-9]*) platformBackForward=true nearbyCoalesced=true sourceStable=true', seed_case['detail']
)
restart_info = re.fullmatch(
    r'seedPid=([1-9][0-9]*) restoredPid=([1-9][0-9]*) selectedTab=true caretSelectionRestored=true '
    r'persistedScroll=true sourceStable=true', restart_case['detail']
)
if not (
    seed_case['outcome'] == 'PASS' and restart_case['id'] == 'history-process-restart'
    and restart_case['outcome'] == 'PASS' and restart['verdict'] == 'PASS'
    and restart['schemaVersion'] == seed['schemaVersion']
    and restart['selectedShell'] == seed['selectedShell']
    and restart['ideBuild'] == seed['ideBuild'] and restart['expectJcef'] is False
    and seed_info and restart_info
    and seed_info[1] == restart_info[1] and restart_info[1] != restart_info[2]
):
    raise SystemExit(f'owned FileEditor distinct-process history evidence incomplete: {restart}')
print(f"owned FileEditor cold restart: {restart_case['detail']}")
PY
fi
