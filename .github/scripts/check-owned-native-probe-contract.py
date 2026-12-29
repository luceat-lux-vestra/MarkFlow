#!/usr/bin/env python3
"""Check the direct and delegated native package verification topology."""

import copy
import json
import re
import subprocess
import sys
import tempfile
from pathlib import Path

# Resolve the exact repository sibling even when Python uses isolated mode.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from owned_native_evidence_markers import (validate_marker_case, validate_report,
                                           SCOPED_SCREEN_READER_STAGES, IMMEDIATE_WRAP_STAGE, JCEF_LATE_STAGES)

DIRECT = {
    "derived_renderer": "primary",
    "native_derived_presentation": "primary",
    "native_editing": "primary",
    "native_host_resources": "primary",
    "native_image_import": "primary",
    "native_projection": "primary",
    "no_jcef_native_editing": "primary",
}

DIRECT_VALIDATORS = {
    "derived_renderer": ("Validate evidence completeness", "derived-renderer"),
    "native_derived_presentation": ("Validate native derived presentation evidence completeness", "native-derived-presentation"),
    "native_editing": ("Validate native editing evidence completeness", "native-editing"),
    "native_host_resources": ("Validate native host resources evidence completeness", "native-host-resources"),
    "native_image_import": ("Validate native image import evidence completeness", "native-image-import"),
    "native_projection": ("Validate native projection evidence completeness", "native-projection"),
    "no_jcef_native_editing": ("Validate no-JCEF evidence completeness", "no-jcef-native-editing"),
}

CONSUME = 'python3 .github/scripts/runtime-package.py consume --consumer native'
HELPER_CONSUME = 'python3 .github/scripts/runtime-package.py consume'
GATE = '[ "$JCEF_OUTCOME" = success ] && [ "$NO_JCEF_OUTCOME" = success ] || {'


def require(condition, message):
    if not condition:
        raise ValueError(message)


def one(text, token):
    require(text.count(token) == 1, f"Expected exactly one {token!r}")


def reject_error_suppression(text):
    require(
        not re.search(r"""(?m)^ +(?:continue-on-error|'continue-on-error'|"continue-on-error")\s*:""", text),
        'owned proof gate/job must not suppress errors',
    )


def job_blocks(text):
    matches = list(re.finditer(r'^  ([A-Za-z0-9_-]+):\s*$', text, re.M))
    require(len({m.group(1) for m in matches}) == len(matches), "duplicate job key")
    return {
        m.group(1): text[
            m.end():
            matches[i+1].start() if i+1 < len(matches) else len(text)
        ]
        for i, m in enumerate(matches)
    }


def step_blocks(job):
    matches = list(re.finditer(r'^      - name: (.+)$', job, re.M))
    require(len({m.group(1) for m in matches}) == len(matches), "duplicate step name")
    return {
        m.group(1): job[
            m.end():
            matches[i+1].start() if i+1 < len(matches) else len(job)
        ]
        for i, m in enumerate(matches)
    }


def validate(workflow, helper):
    jobs = job_blocks(workflow)

    require(set(DIRECT) <= jobs.keys(), "missing direct native package route")
    require(workflow.count(CONSUME) == len(DIRECT), "unexpected direct consume count")

    # The previously separate floor package/SDK is no longer supported. All
    # native probes must independently consume the canonical primary package.
    require('floor_package_id' not in workflow and 'runtime-floor-' not in workflow,
            'retired compatibility SDK package route')
    one(workflow, "  NATIVE_FLOOR_PLATFORM: '2026.3'")
    one(workflow, "  NATIVE_EXPECTED_IDE_BUILD: 'IU-263.7307.200'")
    target = step_blocks(jobs['target'])
    one(target['Require the maintained IDE runtime at the exact source'],
        '[ "$platform" = "$NATIVE_FLOOR_PLATFORM" ] || {')
    one(target['Require canonical package when native probes are routed'],
        '[[ "$PRIMARY_PLATFORM" = "$NATIVE_FLOOR_PLATFORM" ]] || exit 1')
    routing = target['Route native evidence by changed files']
    for token in (
        "printf 'run_any_native=true\\n'",
        "any_matched |= matched",
        'output.write(f"run_any_native=',
    ):
        one(routing, token)
    one(routing, '".github/scripts/owned_native_evidence_markers.py"')
    one(routing, '".github/scripts/check-native-probe-evidence.py"')
    local_condition = ("if: ${{ github.event_name == 'pull_request' && inputs.allow_local_primary && "
                       "inputs.primary_artifact_id == '' && steps.route.outputs.run_any_native == 'true' }}")
    for name in ('Setup Java for local primary package', 'Setup Gradle for local primary package',
                 'Build local primary package for native-only docs route', 'Upload local primary SDK package'):
        one(target[name], local_condition)
    for name, (validation_step, probe_name) in DIRECT_VALIDATORS.items():
        job_steps = step_blocks(jobs[name])
        pin_step = job_steps['Resolve and pin native evidence validator']
        for token in (
            'id: probe_validator',
            'WORKFLOW_SHA: ${{ github.workflow_sha }}',
            'contents/.github/scripts/check-native-probe-evidence.py?ref=$WORKFLOW_SHA',
            'cp .github/scripts/check-native-probe-evidence.py "$validator"',
            'sha256sum "$validator"',
        ):
            one(pin_step, token)
        v_step = job_steps[validation_step]
        for token in (
            'VALIDATOR_PATH: ${{ steps.probe_validator.outputs.path }}',
            'VALIDATOR_SHA256: ${{ steps.probe_validator.outputs.sha256 }}',
            '[ "$(sha256sum "$VALIDATOR_PATH" | cut -d \' \' -f1)" = "$VALIDATOR_SHA256" ]',
            f'python3 -I "$VALIDATOR_PATH" --probe {probe_name} --expected-ide-build "$NATIVE_EXPECTED_IDE_BUILD"',
        ):
            one(v_step, token)
    for name in ('derived_renderer', 'no_jcef_native_editing'):
        one(jobs[name], 'platform_version: 2026.3')

    for name, sdk in DIRECT.items():
        steps = step_blocks(jobs[name])

        download = steps['Download exact SDK package']
        verify = steps['Verify exact SDK package and stage native sandbox input']

        one(
            download,
            'artifact-ids: ${{ needs.target.outputs.' + sdk + '_package_id }}'
        )

        one(
            verify,
            CONSUME + ' --source "$SOURCE_SHA" --platform "$PACKAGE_PLATFORM"'
        )

    owned = jobs['owned_file_editor_runtime']
    header = owned.split('\n    steps:\n', 1)
    require(len(header) == 2, 'owned job steps missing')
    reject_error_suppression(header[0])
    steps = step_blocks(owned)

    one(
        steps['Download exact SDK package'],
        'artifact-ids: ${{ needs.target.outputs.primary_package_id }}'
    )

    pin = steps['Resolve and pin owned FileEditor probe inputs']

    for token in (
        'WORKFLOW_SHA: ${{ github.workflow_sha }}',
        'contents/.github/scripts/run-owned-native-file-editor-probe.sh?ref=$WORKFLOW_SHA',
        'cp .github/scripts/run-owned-native-file-editor-probe.sh "$helper"',
        'package_sha256=%s',
        'manifest_sha256=%s',
        'helper_sha256=%s',
        'contents/.github/scripts/owned_native_evidence_markers.py?ref=$WORKFLOW_SHA',
        'cp .github/scripts/owned_native_evidence_markers.py "$marker_validator"',
        '[ -s "$marker_validator" ]',
        'marker_validator_path=%s',
        'marker_validator_sha256=%s',
        'sha256sum "$marker_validator"',
    ):
        one(pin, token)

    modes = (
        (
            'Run runIdeForOwnedNativeFileEditorRuntimeProbe in isolated worktree',
            'jcef',
            'jcef-enabled'
        ),
        (
            'Run runIdeForOwnedNativeFileEditorRuntimeNoJcefProbe in isolated worktree',
            'no_jcef',
            'jcef-plugin-absent'
        ),
    )

    for name, step_id, mode in modes:
        step = steps[name]

        for token in (
            f'\n        id: {step_id}\n',
            'continue-on-error: true',
            'SOURCE_SHA: ${{ needs.target.outputs.source_sha }}',
            'PROBE_RUNNER: ${{ steps.owned_inputs.outputs.helper_path }}',
            'PROBE_RUNNER_SHA256: ${{ steps.owned_inputs.outputs.helper_sha256 }}',
            'PROBE_MARKER_VALIDATOR: ${{ steps.owned_inputs.outputs.marker_validator_path }}',
            'PROBE_MARKER_VALIDATOR_SHA256: ${{ steps.owned_inputs.outputs.marker_validator_sha256 }}',
            '[ "$(sha256sum "$PROBE_MARKER_VALIDATOR" | cut -d \' \' -f1)" = "$PROBE_MARKER_VALIDATOR_SHA256" ]',
            'EXPECTED_PACKAGE_SHA256: ${{ steps.owned_inputs.outputs.package_sha256 }}',
            'EXPECTED_MANIFEST_SHA256: ${{ steps.owned_inputs.outputs.manifest_sha256 }}',
            '[ "$(sha256sum "$PROBE_RUNNER" | cut -d \' \' -f1)" = "$PROBE_RUNNER_SHA256" ]',
            'bash "$PROBE_RUNNER" ' + mode
        ):
            one(step, token)

        one(
            steps[f'Upload owned native FileEditor runtime evidence ({mode})'],
            f'name: owned-native-file-editor-runtime-evidence-{mode}'
        )

    require(
        list(steps).index(modes[1][0]) < list(steps).index(modes[0][0]),
        'no-JCEF mode must precede JCEF mode',
    )
    gate = steps['Require both independent owned FileEditor proofs']
    reject_error_suppression(gate)

    for token in (
        'if: ${{ always() }}',
        'JCEF_OUTCOME: ${{ steps.jcef.outcome }}',
        'NO_JCEF_OUTCOME: ${{ steps.no_jcef.outcome }}',
        GATE,
        'exit 1'
    ):
        one(gate, token)

    require(
        list(steps)[-1] == 'Require both independent owned FileEditor proofs',
        'gate not final'
    )

    for token in (
        'git -C "$GITHUB_WORKSPACE" worktree add --detach "$workspace" "$SOURCE_SHA"',
        'checkout_status=$(git status --porcelain=v1 --untracked-files=all) || fail',
        'git hash-object --no-filters -- gradlew.bat',
        '[[ "$actual_wrapper" = "$expected_wrapper" && -z "$wrapper_summary" ]] || fail',
        'pgrep -u "$runner_uid" -x jetbrainsd',
        '[[ "$pgrep_rc" = 1 ]] || fail',
        '[[ ! -e "$daemon_dir" && ! -L "$daemon_dir" ]] || fail',
        '[[ "$actual_zip" = "$EXPECTED_PACKAGE_SHA256" ]] || fail',
        '[[ "$actual_manifest" = "$EXPECTED_MANIFEST_SHA256" ]] || fail',
        'GITHUB_ENV="$package_env" ' + HELPER_CONSUME + ' \\',
        '--consumer native --source "$SOURCE_SHA" --platform "$NATIVE_FLOOR_PLATFORM"',
        '[[ "$NATIVE_PACKAGE_SHA256" = "$EXPECTED_PACKAGE_SHA256" ]] || fail',
        "if evidence.get('ideBuild') != os.environ['NATIVE_EXPECTED_IDE_BUILD']:",
        'jcef-enabled)',
        'jcef-plugin-absent)',
        'task=runIdeForOwnedNativeFileEditorRuntimeProbe\n',
        'task=runIdeForOwnedNativeFileEditorRuntimeNoJcefProbe\n',
        './gradlew --no-daemon "$task" -PplatformVersion="$NATIVE_FLOOR_PLATFORM" --stacktrace'
    ):
        one(helper, token)

    require(
        helper.index(HELPER_CONSUME) < helper.index('./gradlew --no-daemon'),
        'consume must precede runtime'
    )

    # A manual Build and the standalone manual workflow share this authoritative
    # helper. The source check may reject unsupported targets early, but the
    # unconditionally required current ledger and markers must never be reduced.
    for token in (
        'if [[ "$GITHUB_EVENT_NAME" = workflow_dispatch ]]; then\n  phase=historical-contract',
        'probe_source_path=src/main/kotlin/com/algorist/markflow/editor/native/OwnedNativeFileEditorRuntimeProbe.kt',
        'if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e \'"history-state-reopen"\' "$SOURCE_SHA" -- "$probe_source_path"; then',
        'fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires history-state-reopen evidence; the historical producer is missing that case or could not be inspected"',
        '    \'history-state-reopen\',\n',
        'if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e \'"reference-link-resolution-editor-lifecycle"\' "$SOURCE_SHA" -- "$probe_source_path"; then',
        'fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires reference-link-resolution-editor-lifecycle evidence; the historical producer is missing that case or could not be inspected"',
        "    'reference-link-resolution-editor-lifecycle',\n",
        "references = str(by_id['reference-link-resolution-editor-lifecycle'].get('detail', ''))",
        "reference_tokens = set(references.split())",
        "if not all(marker in reference_tokens for marker in (",
        "'resolvedControls=4', 'literalControls=6', 'literalCodeContexts=true', 'hostReferenceAuthority=true', 'activeReveal=true',",
        "'independentSplit=true', 'editorSchemes=light,dark', 'definitionAddRemove=true', 'undoRedo=true',",
        "'automaticRefresh=true', 'saveReopen=true', 'sourceStable=true',",
        'if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e \'"empty-ragged-table-editor-lifecycle"\' "$SOURCE_SHA" -- "$probe_source_path"; then',
        'fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires empty-ragged-table-editor-lifecycle evidence; the historical producer is missing that case or could not be inspected"',
        "    'empty-ragged-table-editor-lifecycle',\n",
        'if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e \'"literal-code-editor-lifecycle"\' "$SOURCE_SHA" -- "$probe_source_path"; then',
        'fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires literal-code-editor-lifecycle evidence; the historical producer is missing that case or could not be inspected"',
        "    'literal-code-editor-lifecycle',\n",
        'if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e \'"derived-runtime-completion-recovery"\' "$SOURCE_SHA" -- "$probe_source_path"; then',
        'fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires derived-runtime-completion-recovery evidence; the historical producer is missing that case or could not be inspected"',
        "    'derived-runtime-completion-recovery',\n",
        'if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e \'"screen-reader-transition-two-editors"\' "$SOURCE_SHA" -- "$probe_source_path"; then',
        'fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires screen-reader-transition-two-editors evidence; the historical producer is missing that case or could not be inspected"',
        "    'screen-reader-transition-two-editors',\n",
        'if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e \'foldingLeaseSourceSafety=true foldingLeaseBundledControl=true foldingLeasePriorStateRestored=true\' "$SOURCE_SHA" -- "$probe_source_path"; then',
        'fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires owned folding lease source safety evidence; the historical producer is missing that evidence or could not be inspected"',
        'if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e \'foldingLeaseCaretGeometry=true foldingLeaseFormerFoldKeyboardEditUndo=true formerFoldNavigationReflow=true\' "$SOURCE_SHA" -- "$probe_source_path"; then',
        'fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires scoped former-fold navigation, edit and Undo evidence"',
        'if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e \'foldingLeaseConflictDeferred=true foldingLeaseSafeActivityRestored=true foldingLeaseTerminalConflictDisposed=true\' "$SOURCE_SHA" -- "$probe_source_path"; then',
        'fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires conflicting-fold deferred restoration and owner disposal evidence"',
        'if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e \'deferredRichOwnerIsolation=true deferredLiveDetachSafety=true\' "$SOURCE_SHA" -- "$probe_source_path"; then',
        'fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires deferred rich-owner isolation and live-detach evidence"',
        'if ! git -C "$GITHUB_WORKSPACE" grep -Fq -e \'realBackendDecodeHeldBoth=true lateDecodedBothRejected=true lateDecodeOffRich=true\' "$SOURCE_SHA" -- "$probe_source_path"; then',
        'fail "Unsupported manual recovery source $SOURCE_SHA: the current native qualification requires actual held backend artifact evidence"',
        '[[ "${PROBE_MARKER_VALIDATOR_SHA256:?}" =~ ^[0-9a-f]{64}$ ]] || fail',
        '[[ -f "${PROBE_MARKER_VALIDATOR:?}" && ! -L "$PROBE_MARKER_VALIDATOR" ]] || fail',
        '[[ "$(sha256sum "$PROBE_MARKER_VALIDATOR" | cut -d \' \' -f1)" = "$PROBE_MARKER_VALIDATOR_SHA256" ]] || fail',
        '\nset -Eeuo pipefail\n',
        '\npython3 -I "$PROBE_MARKER_VALIDATOR" "$evidence" "$expect_jcef"\n',
        'if set(by_id) != required:',
        'history = str(by_id[\'history-state-reopen\'].get(\'detail\', \'\'))',
        "'platformHistoryXml=true', 'caretSelectionRestored=true', 'persistedScroll=true', 'sourceStable=true',",
        "'outOfRangeCaretSelectionClamped=true', 'outOfRangeScrollClamped=true',",
        "if expect_process_restart:\n    required.add('history-platform-navigation-and-restart-seed')",
    ):
        one(helper, token)
    require(
        helper.index('python3 -I "$PROBE_MARKER_VALIDATOR" "$evidence" "$expect_jcef"') <
        helper.index('print(f"owned FileEditor mode='),
        'marker validator must precede success reporting',
    )
    require(
        helper.index('phase=historical-contract') < helper.index('git -C "$GITHUB_WORKSPACE" worktree add'),
        'unsupported manual recovery must fail before runtime setup',
    )




def validate_restart_seed_observation(helper):
    command = 'python3 - "$evidence" "$NATIVE_FLOOR_PLATFORM" "$task" <<\'PY\'\n'
    diagnostic = helper.split(command, 1)[1].split('\nPY\n', 1)[0]
    with tempfile.TemporaryDirectory() as tmp:
        cwd = Path(tmp)
        root = cwd / 'build/owned-native-file-editor-runtime'
        root.mkdir(parents=True)
        evidence = root / 'evidence-no-jcef.json'
        (root / 'history-restart-expected.json').write_text(
            json.dumps({'pid': 123, 'caret': 100, 'anchor': 104, 'scroll': 200, 'unexpected': 'DO_NOT_LOG'})
        )
        task = 'runIdeForOwnedNativeFileEditorRuntimeNoJcefProbe'
        config = cwd / f'.intellijPlatform/sandbox/MarkFlow/IU-2026.3/config_{task}/workspace'
        config.mkdir(parents=True)
        fixture_xml = """
<project><component name="FileEditorManager"><leaf><file current-in-tab="true">
<entry file="file://$PROJECT_DIR$/markflow-restart-fixture.md">
<provider selected="true" editor-type-id="markflow-owned-native"><state>
<markflow-editor-state version="1" caret-offset="100" selection-start="100" selection-end="104"
vertical-scroll-offset="200" caret-line="55" unexpected="DO_NOT_LOG"/>
</state></provider></entry></file></leaf>
<entry file="file:///different/project/markflow-restart-fixture.md"><provider editor-type-id="markflow-owned-native">
<state><markflow-editor-state caret-offset="99999"/></state></provider></entry>
</component></project>
"""
        xml_path = config / 'test.xml'
        xml_path.write_text(fixture_xml)

        def run():
            return subprocess.run([sys.executable, '-c', diagnostic, str(evidence), '2026.3', task],
                                  cwd=cwd, capture_output=True, text=True, check=True).stdout

        output = run()
        for marker in ("'caret': 100", "'anchor': 104", "'scroll': 200", "'currentInTab': True",
                       "'selectedProvider': True", "'caret-offset': '100'", "'vertical-scroll-offset': '200'"):
            require(marker in output, f'cold-restart seed diagnostic missing {marker}')
        require('owned FileEditor restart seed persisted:' in output,
                'complete valid v1 state must be reported as persisted')
        require('DO_NOT_LOG' not in output and '99999' not in output, 'seed diagnostic included unrelated data')

        start = fixture_xml.index('<markflow-editor-state version=')
        end = fixture_xml.index('/>', start) + 2
        valid_state = fixture_xml[start:end]

        def check_state(state, expected_status):
            xml_path.write_text(fixture_xml[:start] + state + fixture_xml[end:])
            observation = run()
            prefix = 'owned FileEditor restart seed '
            require(f'{prefix}{expected_status}:' in observation, f'seed status must be {expected_status}')
            require((f'{prefix}persisted:' in observation) == (expected_status == 'persisted'),
                    'missing or invalid state was mislabeled persisted')
            require('DO_NOT_LOG' not in observation and '99999' not in observation,
                    'seed invalid-state diagnostic included unrelated data')

        check_state('', 'state-missing')
        check_state(valid_state + valid_state, 'state-invalid')
        for old, replacement in (
            ('version="1"', 'version="2"'),
            ('version="1"', ''),
            ('caret-offset="100"', ''),
            ('caret-offset="100"', 'caret-offset="-1"'),
            ('caret-offset="100"', 'caret-offset="2147483648"'),
            ('caret-offset="100"', 'caret-offset="DO_NOT_LOG"'),
            ('vertical-scroll-offset="200"', 'vertical-scroll-offset="-1"'),
            ('caret-line="55"', 'caret-line="-2"'),
            ('selection-start="100"', 'selection-start="104"'),
            ('selection-start="100"', 'selection-start="105"'),
            ('selection-start="100"', 'selection-start="-1"'),
        ):
            require(old in valid_state, 'seed negative control did not mutate XML')
            check_state(valid_state.replace(old, replacement), 'state-invalid')
        check_state(valid_state.replace('selection-start="100"', 'selection-start="-1"')
                    .replace('selection-end="104"', 'selection-end="-1"')
                    .replace('caret-line="55"', 'caret-line="-1"'), 'persisted')
        xml_path.write_text('<malformed')
        require('restart seed unavailable:' in run(), 'unreadable workspace must be reported as unavailable')
    print('Cold-restart seed observation: exact fixture, field allowlist, missing/invalid/valid coordinate controls PASS')


def validate_restart_evidence(helper):
    # Exercise the actual runner's Python gate, not a duplicate predicate.
    command = 'python3 - "$evidence" "$restart_evidence" <<\'PY\'\n'
    gate = helper.split(command, 1)[1].split('\nPY\n', 1)[0]
    common = {
        'schemaVersion': 1, 'selectedShell': 'MARKFLOW_OWNED_NATIVE_FILE_EDITOR_PRODUCTION',
        'ideBuild': 'IU-263.7307.200', 'expectJcef': False, 'verdict': 'PASS',
    }
    seed = {**common, 'cases': [{
        'id': 'history-platform-navigation-and-restart-seed', 'outcome': 'PASS',
        'detail': 'seedPid=123 platformBackForward=true nearbyCoalesced=true sourceStable=true',
    }]}
    restart = {**common, 'cases': [{
        'id': 'history-process-restart', 'outcome': 'PASS',
        'detail': ('seedPid=123 restoredPid=456 selectedTab=true caretSelectionRestored=true '
                   'persistedScroll=true sourceStable=true'),
    }]}
    with tempfile.TemporaryDirectory() as tmp:
        seed_path, restart_path = Path(tmp) / 'seed.json', Path(tmp) / 'restart.json'

        def check(seed_data, restart_data, *, should_pass=False):
            seed_path.write_text(json.dumps(seed_data))
            restart_path.write_text(json.dumps(restart_data))
            result = subprocess.run([sys.executable, '-c', gate, str(seed_path), str(restart_path)],
                                    capture_output=True, text=True, check=False)
            require((result.returncode == 0) == should_pass, 'cold-restart gate verdict mismatch')
            require('Traceback' not in result.stderr, 'cold-restart gate obscured runtime verdict')
            return result

        check(seed, restart, should_pass=True)
        incomplete = {**common, 'verdict': 'INCOMPLETE', 'cases': [
            {'id': 'history-process-restart', 'outcome': 'FAIL',
             'detail': 'java.lang.IllegalStateException: IDE startup did not restore the selected owned tab, reverse selection, and viewport'},
            {'id': 'probe-internal-failure', 'outcome': 'INCOMPLETE', 'detail': 'history-process-restart failed'},
        ]}
        error = check(seed, incomplete)
        require('case history-process-restart: outcome=FAIL' in error.stdout
                and 'IDE startup did not restore' in error.stdout
                and 'probe-internal-failure' in error.stdout,
                'real two-case failure must retain primary runtime detail')

        for field, value in [('verdict', 'INCOMPLETE'), ('ideBuild', 'IU-263.1'),
                             ('schemaVersion', 2), ('selectedShell', 'wrong'), ('expectJcef', True)]:
            check(seed, {**restart, field: value})
        for field, value in [('id', 'wrong'), ('outcome', 'FAIL')]:
            altered = copy.deepcopy(restart)
            altered['cases'][0][field] = value
            check(seed, altered)
        for old, new in [('restoredPid=456', 'restoredPid=123'), ('seedPid=123', 'seedPid=999'),
                         ('selectedTab=true', 'selectedTab=false'), ('persistedScroll=true', 'persistedScroll=false')]:
            altered = copy.deepcopy(restart)
            altered['cases'][0]['detail'] = altered['cases'][0]['detail'].replace(old, new)
            check(seed, altered)
        check(seed, {**restart, 'cases': []})
        check(seed, {**restart, 'cases': restart['cases'] * 2})
        check({**seed, 'cases': seed['cases'] * 2}, restart)
    print('Cold-restart evidence: strict PASS plus 15 rejecting controls PASS')


def validate_table_evidence():
    # Exercise the exact static function invoked by the separately pinned runtime CLI.
    markers = (
        'tableRows=5', 'tableColumns=3', 'alignment=true', 'explicitEmptyAnchors=true', 'virtualPadding=true', 'overflowIgnored=true',
        'unrelatedMarkdown=true', 'parserReferencePreserved=true', 'activeReveal=true', 'halfOpenEnd=true', 'independentEditors=true',
        'realWideNarrowViewport=true', 'editorSchemes=light,dark', 'gridPaint=true', 'editUndoRedo=true', 'automaticRefresh=true',
        'tableSaveReopen=true', 'tableSourceStable=true',
    )

    def accepts(detail: str) -> bool:
        try:
            validate_marker_case('empty-ragged-table-editor-lifecycle', detail, True)
            return True
        except ValueError:
            return False

    require(accepts(' '.join(markers)), 'complete table proof rejected')
    rejected = 0
    for index, marker in enumerate(markers):
        for bad in (None, 'prefix' + marker, marker + 'suffix'):
            tokens = list(markers)
            if bad is None:
                tokens.pop(index)
            else:
                tokens[index] = bad
            require(not accepts(' '.join(tokens)), f'corrupt table proof accepted: {marker}: {bad}')
            rejected += 1
    print(f'Owned empty/ragged table evidence: strict PASS plus {rejected} rejecting controls PASS')
    return markers


def validate_literal_code_evidence():
    markers = (
        'literalContexts=indent,quote,list,fence,inline', 'ordinaryMixed=true', 'editorSchemes=light,dark',
        'standaloneReveal=true', 'zeroLiteralDerivedRequests=true', 'zeroLiteralImageWork=true',
        'ordinaryMathReferencePreserved=true', 'imageDescriptionLiteral=true', 'outerImageHostPreserved=true',
        'enclosingLinkHostPreserved=true', 'parserDestinationAgreement=true', 'noNavigation=true', 'editUndoRedo=true',
        'saveReopen=true', 'sourceStable=true', 'automaticRefresh=true',
    )

    def accepts(detail: str) -> bool:
        try:
            validate_marker_case('literal-code-editor-lifecycle', detail, False)
            return True
        except ValueError:
            return False

    require(accepts(' '.join(markers)), 'complete literal code proof rejected')
    rejected = 0
    for index, marker in enumerate(markers):
        for bad in (None, 'prefix' + marker, marker + 'suffix'):
            tokens = list(markers)
            if bad is None:
                tokens.pop(index)
            else:
                tokens[index] = bad
            require(not accepts(' '.join(tokens)), f'corrupt literal code proof accepted: {marker}: {bad}')
            rejected += 1
    print(f'Owned literal code evidence: strict PASS plus {rejected} rejecting controls PASS')
    return markers


def validate_derived_completion_evidence():
    common = (
        'mixedFragments=2', 'initialGenerationComplete=true', 'editedGenerationComplete=true',
        'undoGenerationComplete=true', 'derivedAutomaticRefresh=true', 'derivedSourceRestored=true',
        'derivedOwnerDisposed=true',
    )

    def accepts(detail: str, expect_jcef: bool) -> bool:
        try:
            validate_marker_case('derived-runtime-completion-recovery', detail, expect_jcef)
            return True
        except ValueError:
            return False

    rejected = 0
    for expect_jcef, mode, wrong_mode in (
        (True, 'jcefArtifacts=2', 'noJcefSourceFallback=true'),
        (False, 'noJcefSourceFallback=true', 'jcefArtifacts=2'),
    ):
        markers = common + (mode,)
        require(accepts(' '.join(markers), expect_jcef), 'complete mixed renderer proof rejected')
        for index, marker in enumerate(markers):
            for bad in (None, 'prefix' + marker, marker + 'suffix'):
                tokens = list(markers)
                if bad is None:
                    tokens.pop(index)
                else:
                    tokens[index] = bad
                require(not accepts(' '.join(tokens), expect_jcef), f'corrupt mixed renderer proof accepted: {marker}: {bad}')
                rejected += 1
        require(not accepts(' '.join(common + (wrong_mode,)), expect_jcef), 'wrong renderer mode accepted')
        require(not accepts(' '.join(markers + (wrong_mode,)), expect_jcef), 'contradictory renderer modes accepted')
        rejected += 2
    print(f'Owned mixed renderer completion evidence: both modes PASS plus {rejected} rejecting controls PASS')
    return common


def validate_screen_reader_evidence():
    common = (
        'twoOwnedEditors=true', 'sameDocument=true', 'ordinaryHeadingFoldControl=true',
        'idleOnFallback=true', 'idleOffRich=true', 'idleSourceStampCaretStable=true',
        'keyboardSelectionEditUndo=true', 'screenReaderStateRestored=true', 'ownersReleased=true',
        'foldingLeaseSourceSafety=true', 'foldingLeaseBundledControl=true', 'foldingLeasePriorStateRestored=true',
        'foldingLeaseCaretGeometry=true', 'foldingLeaseFormerFoldKeyboardEditUndo=true', 'formerFoldNavigationReflow=true',
        'foldingLeaseConflictDeferred=true', 'foldingLeaseSafeActivityRestored=true', 'foldingLeaseTerminalConflictDisposed=true',
        'deferredRichOwnerIsolation=true', 'deferredLiveDetachSafety=true',
    )
    initial = ('initialFormerFoldSoftWrapComplete=false',)
    initial_true = ('initialFormerFoldSoftWrapComplete=true',)
    jcef = ('pendingOnFallback=true', 'noLateRich=true', 'pendingOffRich=true', 'freshRequests=true',
            'realBackendDecodeHeldBoth=true', 'lateDecodedBothRejected=true', 'lateDecodeOffRich=true')
    absent = ('pendingNotApplicableNoJcef=true',)

    def accepts(tokens, mode):
        try:
            validate_marker_case('screen-reader-transition-two-editors', ' '.join(tokens), mode)
            return True
        except ValueError:
            return False

    rejected = 0
    for mode, required_mode, wrong_mode in ((True, jcef, absent), (False, absent, jcef)):
        markers = common + required_mode
        require(accepts(markers + initial, mode), 'complete scoped screen reader transition rejected')
        require(accepts(markers + initial_true, mode), 'future initial wrap success rejected')
        require(not accepts(markers, mode), 'missing initial observation accepted')
        require(not accepts(markers + initial + initial_true, mode), 'contradictory initial observation accepted')
        require(not accepts(markers + ('initialFormerFoldSoftWrapComplete=unknown',), mode), 'malformed initial observation accepted')
        rejected += 3
        for i, marker in enumerate(markers):
            for bad in (None, 'prefix' + marker, marker + 'suffix', marker.replace('=true', '=false')):
                tokens = list(markers)
                if bad is None:
                    tokens.pop(i)
                else:
                    tokens[i] = bad
                require(not accepts(tuple(tokens) + initial, mode), f'corrupt screen reader marker accepted: {marker}: {bad}')
                rejected += 1
        require(not accepts(common + wrong_mode + initial, mode), 'wrong screen reader mode accepted')
        require(not accepts(markers + wrong_mode + initial, mode), 'contradictory screen reader mode accepted')
        require(not accepts(markers + initial + ('pendingNotApplicableNoJcef=false',), mode),
                'false no-JCEF mode marker accepted alongside otherwise-complete evidence')
        rejected += 3
    print(f'Owned screen reader evidence: both modes PASS plus {rejected} rejecting controls PASS')
    return common + initial, jcef, absent


def validate_marker_report_cli(table, literal, common, screen_reader):
    # The actual pinned runtime entry point must consume a complete report and
    # fail closed as a process. Fixtures use data only, never executable text.
    validator = Path(__file__).resolve().with_name('owned_native_evidence_markers.py')
    rejected = 0
    with tempfile.TemporaryDirectory() as tmp:
        evidence = Path(tmp) / 'evidence.json'

        def run(report, mode: str, *, should_pass: bool) -> subprocess.CompletedProcess[str]:
            evidence.write_text(json.dumps(report), encoding='utf-8')
            result = subprocess.run([sys.executable, '-I', str(validator), str(evidence), mode],
                                    cwd=tmp, capture_output=True, text=True, check=False)
            require((result.returncode == 0) == should_pass, 'owned marker CLI verdict mismatch')
            require('Traceback' not in result.stderr, 'owned marker CLI obscured evidence verdict')
            return result

        for expect_jcef, mode in ((True, 'true'), (False, 'false')):
            report = {
                'expectJcef': expect_jcef, 'verdict': 'INCOMPLETE', 'ideBuild': 'fixture-IDE',
                'cases': [{'id': 'runtime-boundary', 'outcome': 'FAIL', 'detail': 'controlled first-case failure'}],
                'resourceSnapshots': [{'name': 'baseline', 'ownedEditors': 0}],
            }
            result = run(report, mode, should_pass=False)
            require('owned FileEditor raw evidence: verdict=INCOMPLETE mode=' + ('JCEF' if expect_jcef else 'NO_JCEF') +
                    ' ideBuild=fixture-IDE' in result.stdout, 'incomplete marker proof omitted raw ledger')
            require('case runtime-boundary: outcome=FAIL detail=controlled first-case failure' in result.stdout,
                    'incomplete marker proof omitted original case failure')
            require("resource: {'name': 'baseline', 'ownedEditors': 0}" in result.stdout,
                    'incomplete marker proof omitted resource snapshot')
            require('markers PASS' not in result.stdout, 'incomplete marker proof reported success')
            rejected += 1

        for expect_jcef, mode, marker, wrong in (
            (True, 'true', 'jcefArtifacts=2', 'noJcefSourceFallback=true'),
            (False, 'false', 'noJcefSourceFallback=true', 'jcefArtifacts=2'),
        ):
            report = {'expectJcef': expect_jcef, 'cases': [
                {'id': 'empty-ragged-table-editor-lifecycle', 'outcome': 'PASS', 'detail': ' '.join(table)},
                {'id': 'literal-code-editor-lifecycle', 'outcome': 'PASS', 'detail': ' '.join(literal)},
                {'id': 'screen-reader-transition-two-editors', 'outcome': 'PASS',
                 'detail': ' '.join(screen_reader[0] + (screen_reader[1] if expect_jcef else screen_reader[2]))},
                {'id': 'derived-runtime-completion-recovery', 'outcome': 'PASS', 'detail': ' '.join(common + (marker,))},
            ]}
            rows = [{'stage': name, 'reached': True} for name in SCOPED_SCREEN_READER_STAGES]
            next(row for row in rows if row['stage'] == 'lease soft wrap ON scoped caret and source geometry')['detail'] = (
                'initialFormerFoldSoftWrapComplete=false hiddenWrapLines=0')
            rows.append({'stage': IMMEDIATE_WRAP_STAGE, 'reached': False})
            if expect_jcef:
                rows += [{'stage': name, 'reached': True} for name in JCEF_LATE_STAGES]
                by_stage = {row['stage']: row for row in rows}
                before = [{'caret': index, 'staleRejected': 0, 'requests': 2} for index in (1, 2)]
                after = [{'caret': index, 'staleRejected': 1, 'foldingEnabled': False,
                          'sourceStatus': {'textExact': True, 'noCollapsedOffsets': True},
                          'pending': 0, 'decoded': 0, 'derivedFolds': 0, 'derivedInlays': 0} for index in (1, 2)]
                off = [{'caret': index, 'foldingEnabled': True, 'decoded': 2, 'derivedFolds': 2,
                        'derivedInlays': 2, 'requests': 4} for index in (1, 2)]
                by_stage['late decode ON before release']['observations'] = before
                by_stage['actual late decode rejected while ON']['observations'] = after
                by_stage['actual held decode exact rejection acknowledgments']['observations'] = copy.deepcopy(after)
                by_stage['actual held decode exact rejection acknowledgments']['detail'] = (
                    'released=true staleRejected=true, released=true staleRejected=true')
                by_stage['late decode OFF rich']['observations'] = off
            report['screenReaderCheckpoints'] = rows
            validate_report(report, expect_jcef)
            run(report, mode, should_pass=True)
            broken = copy.deepcopy(report)
            screen_case = next(row for row in broken['cases'] if row['id'] == 'screen-reader-transition-two-editors')
            screen_case['detail'] += ' pendingNotApplicableNoJcef=false'
            run(broken, mode, should_pass=False)
            rejected += 1
            # Test actual checkpoint gate rather than only optimistic summary tokens.
            for name in SCOPED_SCREEN_READER_STAGES + (JCEF_LATE_STAGES if expect_jcef else ()):
                for mutation in ('missing', 'duplicate', 'false'):
                    broken = copy.deepcopy(report)
                    checkpoints = broken['screenReaderCheckpoints']
                    witness = next(row for row in checkpoints if row['stage'] == name)
                    if mutation == 'missing':
                        checkpoints.remove(witness)
                    elif mutation == 'duplicate':
                        checkpoints.append(copy.deepcopy(witness))
                    else:
                        witness['reached'] = False
                    run(broken, mode, should_pass=False)
                    rejected += 1
            broken = copy.deepcopy(report)
            next(row for row in broken['screenReaderCheckpoints'] if row['stage'] == IMMEDIATE_WRAP_STAGE)['reached'] = True
            run(broken, mode, should_pass=False)
            rejected += 1
            screen_case = next(row for row in broken['cases'] if row['id'] == 'screen-reader-transition-two-editors')
            screen_case['detail'] = screen_case['detail'].replace('initialFormerFoldSoftWrapComplete=false',
                                                                 'initialFormerFoldSoftWrapComplete=true')
            # Strict observation cannot claim improvement unless its scoped detail agrees.
            run(broken, mode, should_pass=False)
            rejected += 1
            next(row for row in broken['screenReaderCheckpoints'] if row['stage'] ==
                 'lease soft wrap ON scoped caret and source geometry')['detail'] = 'initialFormerFoldSoftWrapComplete=true hiddenWrapLines=16'
            run(broken, mode, should_pass=True)
            if expect_jcef:
                for name, field, value in (
                    ('actual held decode exact rejection acknowledgments', 'detail', 'released=true staleRejected=false, released=true staleRejected=true'),
                    ('actual late decode rejected while ON', 'observations', after[:1]),
                    ('late decode OFF rich', 'observations', [dict(row, requests=2) for row in off]),
                ):
                    broken = copy.deepcopy(report)
                    next(row for row in broken['screenReaderCheckpoints'] if row['stage'] == name)[field] = value
                    run(broken, mode, should_pass=False)
                    rejected += 1
            run(report, 'false' if expect_jcef else 'true', should_pass=False)
            run(report, 'invalid', should_pass=False)
            rejected += 2
            for mutation in ('missing-case', 'duplicate-case', 'non-string-detail', 'failed-case', 'missing-marker', 'opposite-mode'):
                broken = copy.deepcopy(report)
                if mutation == 'missing-case':
                    broken['cases'].pop()
                elif mutation == 'duplicate-case':
                    broken['cases'].append(broken['cases'][-1])
                elif mutation == 'non-string-detail':
                    broken['cases'][-1]['detail'] = ['not an evidence detail string']
                elif mutation == 'failed-case':
                    broken['cases'][-1]['outcome'] = 'FAIL'
                elif mutation == 'missing-marker':
                    broken['cases'][-1]['detail'] = ' '.join(common)
                else:
                    broken['cases'][-1]['detail'] += ' ' + wrong
                result = run(broken, mode, should_pass=False)
                if mutation in ('failed-case', 'missing-marker'):
                    row = broken['cases'][-1]
                    require(f"case {row['id']}: outcome={row['outcome']} detail={row['detail']}" in result.stdout,
                            'rejected marker proof omitted its original case detail')
                    require('markers PASS' not in result.stdout, 'rejected marker proof reported success')
                rejected += 1
        evidence.write_text('{malformed', encoding='utf-8')
        invalid = subprocess.run([sys.executable, '-I', str(validator), str(evidence), 'true'],
                                 cwd=tmp, capture_output=True, text=True, check=False)
        require(invalid.returncode != 0 and 'Traceback' not in invalid.stderr, 'malformed marker JSON must fail closed')
        rejected += 1
        evidence.unlink()
        missing = subprocess.run([sys.executable, '-I', str(validator), str(evidence), 'true'],
                                 cwd=tmp, capture_output=True, text=True, check=False)
        require(missing.returncode != 0 and 'runtime evidence did not produce' in missing.stderr,
                'missing marker evidence must preserve the diagnostic and fail closed')
        rejected += 1
    print(f'Owned pinned marker CLI: both modes PASS plus {rejected} rejecting controls PASS')


def main():
    workflow, helper = (Path(p).read_text() for p in sys.argv[1:])

    validate(workflow, helper)
    validate_restart_seed_observation(helper)
    validate_restart_evidence(helper)
    table = validate_table_evidence()
    literal = validate_literal_code_evidence()
    common = validate_derived_completion_evidence()
    screen_reader = validate_screen_reader_evidence()
    validate_marker_report_cli(table, literal, common, screen_reader)

    mutations = [
        (workflow.replace("  NATIVE_FLOOR_PLATFORM: '2026.3'", "  NATIVE_FLOOR_PLATFORM: '2026.2.3'", 1), helper),
        (workflow.replace("platform_version: 2026.3", "platform_version: 2026.2.3", 1), helper),
        (workflow.replace("artifact-ids: ${{ needs.target.outputs.primary_package_id }}",
                          "artifact-ids: ${{ needs.target.outputs.floor_package_id }}", 1), helper),
        (workflow.replace('--probe derived-renderer --expected-ide-build "$NATIVE_EXPECTED_IDE_BUILD"', '--probe derived-renderer', 1), helper),
        (workflow, helper.replace("if evidence.get('ideBuild') != os.environ['NATIVE_EXPECTED_IDE_BUILD']:", "if False:", 1)),
        (workflow, helper.replace('grep -Fq -e \'"history-state-reopen"\'', 'grep -Fq -e \'"other-case"\'', 1)),
        (workflow, helper.replace('fail "Unsupported manual recovery source $SOURCE_SHA:', ': "Unsupported manual recovery source $SOURCE_SHA:', 1)),
        (workflow, helper.replace("    'history-state-reopen',\n", '', 1)),
        (workflow, helper.replace('grep -Fq -e \'"reference-link-resolution-editor-lifecycle"\'', 'grep -Fq -e \'"other-case"\'', 1)),
        (workflow, helper.replace("    'reference-link-resolution-editor-lifecycle',\n", '', 1)),
        (workflow, helper.replace("'literalControls=6'", "'literalControls=0'", 1)),
        (workflow, helper.replace("reference_tokens = set(references.split())", "reference_tokens = references", 1)),
        (workflow, helper.replace('grep -Fq -e \'"empty-ragged-table-editor-lifecycle"\'', 'grep -Fq -e \'"other-case"\'', 1)),
        (workflow, helper.replace("    'empty-ragged-table-editor-lifecycle',\n", '', 1)),
        (workflow, helper.replace('grep -Fq -e \'"literal-code-editor-lifecycle"\'', 'grep -Fq -e \'"other-case"\'', 1)),
        (workflow, helper.replace("    'literal-code-editor-lifecycle',\n", '', 1)),
        (workflow, helper.replace('grep -Fq -e \'"derived-runtime-completion-recovery"\'', 'grep -Fq -e \'"other-case"\'', 1)),
        (workflow, helper.replace("    'derived-runtime-completion-recovery',\n", '', 1)),
        (workflow, helper.replace('grep -Fq -e \'"screen-reader-transition-two-editors"\'', 'grep -Fq -e \'"other-case"\'', 1)),
        (workflow, helper.replace("    'screen-reader-transition-two-editors',\n", '', 1)),
        (workflow, helper.replace("foldingLeaseSourceSafety=true foldingLeaseBundledControl=true foldingLeasePriorStateRestored=true", "other-marker=true", 1)),
        (workflow, helper.replace("foldingLeaseCaretGeometry=true foldingLeaseFormerFoldKeyboardEditUndo=true formerFoldNavigationReflow=true", "other-marker=true", 1)),
        (workflow, helper.replace("foldingLeaseConflictDeferred=true foldingLeaseSafeActivityRestored=true foldingLeaseTerminalConflictDisposed=true", "other-marker=true", 1)),
        (workflow, helper.replace("deferredRichOwnerIsolation=true deferredLiveDetachSafety=true", "other-marker=true", 1)),
        (workflow, helper.replace("realBackendDecodeHeldBoth=true lateDecodedBothRejected=true lateDecodeOffRich=true", "other-marker=true", 1)),
        (workflow, helper.replace('python3 -I "$PROBE_MARKER_VALIDATOR" "$evidence" "$expect_jcef"', 'true', 1)),
        (workflow, helper.replace('\nset -Eeuo pipefail\n', '\nset -Euo pipefail\n', 1)),
        (workflow, helper.replace('[[ "$(sha256sum "$PROBE_MARKER_VALIDATOR" | cut -d \' \' -f1)" = "$PROBE_MARKER_VALIDATOR_SHA256" ]] || fail', 'true #', 1)),
        (workflow.replace('contents/.github/scripts/owned_native_evidence_markers.py?ref=$WORKFLOW_SHA', 'contents/.github/scripts/owned_native_evidence_markers.py?ref=main', 1), helper),
        (workflow.replace('cp .github/scripts/owned_native_evidence_markers.py "$marker_validator"', 'true', 1), helper),
        (workflow.replace('marker_validator_sha256=%s', 'other_sha256=%s', 1), helper),
        (workflow.replace('marker_validator_path=%s', 'other_path=%s', 1), helper),
        (workflow.replace('[ -s "$marker_validator" ]', 'true', 1), helper),
        (workflow, helper.replace('[[ -f "${PROBE_MARKER_VALIDATOR:?}" && ! -L "$PROBE_MARKER_VALIDATOR" ]] || fail', 'true #', 1)),
        (workflow.replace('PROBE_MARKER_VALIDATOR: ${{ steps.owned_inputs.outputs.marker_validator_path }}', 'PROBE_MARKER_VALIDATOR: missing', 1), helper),
        (workflow.replace('PROBE_MARKER_VALIDATOR_SHA256: ${{ steps.owned_inputs.outputs.marker_validator_sha256 }}', 'PROBE_MARKER_VALIDATOR_SHA256: missing', 1), helper),
        (workflow.replace('[ "$(sha256sum "$PROBE_MARKER_VALIDATOR" | cut -d \' \' -f1)" = "$PROBE_MARKER_VALIDATOR_SHA256" ]', 'true', 1), helper),
        (workflow.replace('".github/scripts/owned_native_evidence_markers.py",', '"other.py",', 1), helper),
        (workflow.replace('".github/scripts/check-native-probe-evidence.py",', '"other.py",', 1), helper),
        (workflow.replace('contents/.github/scripts/check-native-probe-evidence.py?ref=$WORKFLOW_SHA', 'contents/.github/scripts/check-native-probe-evidence.py?ref=main', 1), helper),
        (workflow.replace('--probe native-host-resources --expected-ide-build "$NATIVE_EXPECTED_IDE_BUILD"', '--probe native-host-resources', 1), helper),
        (workflow, helper.replace("'automaticRefresh=true', 'saveReopen=true', 'sourceStable=true',", "'sourceStable=true',", 1)),
        (workflow, helper.replace("'outOfRangeCaretSelectionClamped=true', 'outOfRangeScrollClamped=true',", "'outOfRangeCaretSelectionClamped=true',", 1)),
        (
            workflow.replace(CONSUME, 'true # omitted', 1),
            helper
        ),
        (
            workflow,
            helper.replace(HELPER_CONSUME, 'true # omitted', 1)
        ),
        (
            workflow.replace('bash "$PROBE_RUNNER" jcef-enabled', 'true', 1),
            helper
        ),
        (
            workflow.replace('bash "$PROBE_RUNNER" jcef-plugin-absent', 'true', 1),
            helper
        ),
        (
            workflow.replace(GATE, '[ "$JCEF_OUTCOME" = success ] || {', 1),
            helper
        ),
        (
            workflow.replace(GATE, '[ "$NO_JCEF_OUTCOME" = success ] || {', 1),
            helper
        ),
        (
            workflow,
            helper.replace(
                '[[ "$actual_zip" = "$EXPECTED_PACKAGE_SHA256" ]] || fail',
                'true #',
                1
            )
        ),
        (
            workflow,
            helper.replace(
                '[[ "$actual_manifest" = "$EXPECTED_MANIFEST_SHA256" ]] || fail',
                'true #',
                1
            )
        ),
        (
            workflow.replace(
                '      - name: Require both independent owned FileEditor proofs\n',
                '      - name: Require both independent owned FileEditor proofs\n'
                '        continue-on-error: true\n',
                1,
            ),
            helper,
        ),
        (
            workflow.replace(
                '  owned_file_editor_runtime:\n',
                '  owned_file_editor_runtime:\n    continue-on-error: true\n',
                1,
            ),
            helper,
        ),
        (
            workflow,
            helper.replace('pgrep -u "$runner_uid" -x jetbrainsd', 'false', 1),
        ),
        (
            workflow,
            helper.replace('git hash-object --no-filters -- gradlew.bat', 'git rev-parse HEAD:gradlew.bat', 1),
        ),
    ]

    for i, (w, h) in enumerate(mutations, 1):
        require(
            (w, h) != (workflow, helper),
            f'negative control {i} did not mutate input'
        )

        try:
            validate(w, h)
        except (ValueError, KeyError):
            continue

        raise SystemExit(f'negative control {i} unexpectedly passed')

    print(f'Native package topology and {len(mutations)} negative controls PASS')


if __name__ == '__main__':
    main()
