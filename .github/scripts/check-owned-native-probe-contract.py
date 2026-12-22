#!/usr/bin/env python3
"""Check the direct and delegated native package verification topology."""

import re
import sys
from pathlib import Path

DIRECT = {
    "derived_renderer": "floor",
    "native_derived_presentation": "primary",
    "native_editing": "primary",
    "native_host_resources": "primary",
    "native_image_import": "primary",
    "native_projection": "primary",
    "no_jcef_native_editing": "floor",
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
        'artifact-ids: ${{ needs.target.outputs.floor_package_id }}'
    )

    pin = steps['Resolve and pin owned FileEditor probe inputs']

    for token in (
        'WORKFLOW_SHA: ${{ github.workflow_sha }}',
        'contents/.github/scripts/run-owned-native-file-editor-probe.sh?ref=$WORKFLOW_SHA',
        'cp .github/scripts/run-owned-native-file-editor-probe.sh "$helper"',
        'package_sha256=%s',
        'manifest_sha256=%s',
        'helper_sha256=%s'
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
        'if set(by_id) != required:',
        'history = str(by_id[\'history-state-reopen\'].get(\'detail\', \'\'))',
        "'platformHistoryXml=true', 'caretSelectionRestored=true', 'persistedScroll=true', 'sourceStable=true',",
        "'outOfRangeCaretSelectionClamped=true', 'outOfRangeScrollClamped=true',",
        "if expect_process_restart:\n    required.add('history-platform-navigation-and-restart-seed')",
    ):
        one(helper, token)
    require(
        helper.index('phase=historical-contract') < helper.index('git -C "$GITHUB_WORKSPACE" worktree add'),
        'unsupported manual recovery must fail before runtime setup',
    )


def main():
    workflow, helper = (Path(p).read_text() for p in sys.argv[1:])

    validate(workflow, helper)

    mutations = [
        (workflow, helper.replace('grep -Fq -e \'"history-state-reopen"\'', 'grep -Fq -e \'"other-case"\'', 1)),
        (workflow, helper.replace('fail "Unsupported manual recovery source $SOURCE_SHA:', ': "Unsupported manual recovery source $SOURCE_SHA:', 1)),
        (workflow, helper.replace("    'history-state-reopen',\n", '', 1)),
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
