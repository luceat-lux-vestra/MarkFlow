#!/usr/bin/env python3
"""Exact marker checks shared by the real owned-editor gate and its fixtures."""

import json
import sys
from pathlib import Path

TABLE = 'empty-ragged-table-editor-lifecycle'
LITERAL = 'literal-code-editor-lifecycle'
COMPLETION = 'derived-runtime-completion-recovery'
SCREEN_READER = 'screen-reader-transition-two-editors'

MARKERS = {
    TABLE: (
        'tableRows=5', 'tableColumns=3', 'alignment=true', 'explicitEmptyAnchors=true', 'virtualPadding=true', 'overflowIgnored=true',
        'unrelatedMarkdown=true', 'parserReferencePreserved=true', 'activeReveal=true', 'halfOpenEnd=true', 'independentEditors=true',
        'realWideNarrowViewport=true', 'editorSchemes=light,dark', 'gridPaint=true', 'editUndoRedo=true', 'automaticRefresh=true',
        'tableSaveReopen=true', 'tableSourceStable=true',
    ),
    LITERAL: (
        'literalContexts=indent,quote,list,fence,inline', 'ordinaryMixed=true', 'editorSchemes=light,dark',
        'standaloneReveal=true', 'zeroLiteralDerivedRequests=true', 'zeroLiteralImageWork=true',
        'ordinaryMathReferencePreserved=true', 'imageDescriptionLiteral=true', 'outerImageHostPreserved=true',
        'enclosingLinkHostPreserved=true', 'parserDestinationAgreement=true', 'noNavigation=true', 'editUndoRedo=true',
        'saveReopen=true', 'sourceStable=true', 'automaticRefresh=true',
    ),
    COMPLETION: (
        'mixedFragments=2', 'initialGenerationComplete=true', 'editedGenerationComplete=true',
        'undoGenerationComplete=true', 'derivedAutomaticRefresh=true', 'derivedSourceRestored=true',
        'derivedOwnerDisposed=true',
    ),
    SCREEN_READER: (
        'twoOwnedEditors=true', 'sameDocument=true', 'ordinaryHeadingFoldControl=true',
        'idleOnFallback=true', 'idleOffRich=true', 'idleSourceStampCaretStable=true',
        'keyboardSelectionEditUndo=true', 'screenReaderStateRestored=true', 'ownersReleased=true',
        'foldingLeaseSourceSafety=true', 'foldingLeaseBundledControl=true', 'foldingLeasePriorStateRestored=true',
        'foldingLeaseCaretGeometry=true', 'foldingLeaseFormerFoldKeyboardEditUndo=true', 'formerFoldNavigationReflow=true',
        'foldingLeaseConflictDeferred=true', 'foldingLeaseSafeActivityRestored=true', 'foldingLeaseTerminalConflictDisposed=true',
        'deferredRichOwnerIsolation=true', 'deferredLiveDetachSafety=true',
    ),
}

SCOPED_SCREEN_READER_STAGES = (
    'lease cached caret geometry preflight', 'lease cached caret visual geometry',
    'lease soft wrap preflight', 'lease actual editor focus preflight',
    'lease soft wrap ON scoped caret and source geometry', 'lease soft wrap OFF actual geometry',
    'lease soft wrap multicaret ON', 'lease soft wrap multicaret OFF',
    'former fold usability preflight', 'former fold horizontal caret navigation',
    'former fold keyboard selection', 'former fold keyboard edit', 'former fold project undo',
    'former fold OFF conflicting caret deferred', 'former fold keyboard safe exit restored',
    'former fold OFF multicaret selection deferred', 'former fold OFF overlapping selection alone deferred',
    'former fold OFF deferred edit shifted foreign', 'former fold selection safe exit restored',
    'former fold conflicting terminal owner disposed', 'deferred rich owner positive controls',
    'deferred rich owners ON source', 'deferred conflicting owner raw sibling rich',
    'deferred rich ordinary user exit restored', 'deferred live owner release after safe exit',
)
IMMEDIATE_WRAP_STAGE = 'lease soft wrap ON actual geometry'
JCEF_LATE_STAGES = (
    'dispatched actual backend artifact held', 'actual renderer artifacts captured',
    'late decode ON before release', 'actual late decode rejected while ON',
    'actual held decode exact rejection acknowledgments', 'late decode OFF rich',
)
INITIAL_WRAP_MARKERS = {'initialFormerFoldSoftWrapComplete=true', 'initialFormerFoldSoftWrapComplete=false'}


def validate_marker_case(case_id: str, detail: str, expect_jcef: bool) -> None:
    if not isinstance(detail, str) or type(expect_jcef) is not bool:
        raise ValueError(f'owned FileEditor invalid marker detail or mode: {case_id}')
    required = set(MARKERS[case_id])
    tokens = set(detail.split())
    if not required <= tokens:
        raise ValueError(f'owned FileEditor required markers missing: {case_id}: {sorted(required - tokens)}')
    if case_id == COMPLETION:
        expected_mode = 'jcefArtifacts=2' if expect_jcef else 'noJcefSourceFallback=true'
        unexpected_mode = 'noJcefSourceFallback=true' if expect_jcef else 'jcefArtifacts=2'
        if expected_mode not in tokens or unexpected_mode in tokens:
            raise ValueError(f'owned FileEditor mixed renderer completion mode mismatch: {case_id}')
    if case_id == SCREEN_READER:
        jcef = {'pendingOnFallback=true', 'noLateRich=true', 'pendingOffRich=true', 'freshRequests=true',
                'realBackendDecodeHeldBoth=true', 'lateDecodedBothRejected=true', 'lateDecodeOffRich=true'}
        initial = tokens & INITIAL_WRAP_MARKERS
        if len(initial) != 1 or any(token.startswith('initialFormerFoldSoftWrapComplete=') and
                                    token not in INITIAL_WRAP_MARKERS for token in tokens):
            raise ValueError('owned FileEditor immediate soft-wrap observation is missing/contradictory')
        absent = {'pendingNotApplicableNoJcef=true'}
        if any(token.replace('=true', '=false') in tokens for token in required | jcef | absent
               if token.endswith('=true')):
            raise ValueError('owned FileEditor contradictory screen reader marker')
        expected, unexpected = (jcef, absent) if expect_jcef else (absent, jcef)
        if not expected <= tokens or unexpected & tokens:
            raise ValueError(f'owned FileEditor screen reader pending observation mode mismatch: {case_id}')


def validate_report(report: dict, expect_jcef: bool) -> None:
    if not isinstance(report, dict) or type(expect_jcef) is not bool or report.get('expectJcef') is not expect_jcef:
        raise ValueError('owned FileEditor marker report mode mismatch')
    cases = report.get('cases')
    if not isinstance(cases, list) or not all(isinstance(case, dict) for case in cases):
        raise ValueError('owned FileEditor invalid marker report case list')
    for case_id in MARKERS:
        rows = [case for case in cases if case.get('id') == case_id]
        if len(rows) != 1 or rows[0].get('outcome') != 'PASS':
            raise ValueError(f'owned FileEditor needs exactly one passing marker case: {case_id}')
        validate_marker_case(case_id, rows[0].get('detail'), expect_jcef)
        if case_id == SCREEN_READER:
            validate_scoped_screen_reader_checkpoints(report, rows[0]['detail'], expect_jcef)


def _checkpoint_by_stage(checkpoints: list[dict], name: str) -> dict:
    rows = [row for row in checkpoints if row.get('stage') == name]
    if len(rows) != 1 or type(rows[0].get('reached')) is not bool:
        raise ValueError(f'owned FileEditor missing/duplicate/malformed screen reader checkpoint: {name}')
    return rows[0]


def _validate_immediate_wrap_checkpoint(checkpoints: list[dict], detail: str) -> None:
    initial = 'initialFormerFoldSoftWrapComplete=true' in detail.split()
    scoped = _checkpoint_by_stage(checkpoints, 'lease soft wrap ON scoped caret and source geometry')
    scoped_detail = scoped.get('detail')
    initial_marker = f'initialFormerFoldSoftWrapComplete={str(initial).lower()}'
    immediate = _checkpoint_by_stage(checkpoints, IMMEDIATE_WRAP_STAGE)['reached']
    if (immediate is not initial or
            not isinstance(scoped_detail, str) or
            set(scoped_detail.split()) & INITIAL_WRAP_MARKERS != {initial_marker}):
        raise ValueError('owned FileEditor immediate soft-wrap observation disagrees with actual checkpoint')


def _is_valid_observation_list(rows: object) -> bool:
    return isinstance(rows, list) and len(rows) == 2 and all(isinstance(row, dict) for row in rows)


def _is_valid_late_decode_observation(before: dict, after: dict, off: dict) -> bool:
    source_status = after.get('sourceStatus')
    if (type(before.get('staleRejected')) is not int or type(after.get('staleRejected')) is not int or
            after['staleRejected'] <= before['staleRejected']):
        return False
    caret = before.get('caret')
    if caret is None or after.get('caret') != caret or off.get('caret') != caret:
        return False
    if (not isinstance(source_status, dict) or source_status.get('textExact') is not True or
            source_status.get('noCollapsedOffsets') is not True):
        return False
    if after.get('foldingEnabled') is not False or off.get('foldingEnabled') is not True:
        return False
    if any(type(after.get(key)) is not int or after[key] != 0
           for key in ('pending', 'decoded', 'derivedFolds', 'derivedInlays')):
        return False
    if any(type(off.get(key)) is not int or off[key] != 2
           for key in ('decoded', 'derivedFolds', 'derivedInlays')):
        return False
    return (type(before.get('requests')) is int and type(off.get('requests')) is int and
            off['requests'] > before['requests'])


def _validate_jcef_late_decode_checkpoints(checkpoints: list[dict]) -> None:
    for name in JCEF_LATE_STAGES:
        if _checkpoint_by_stage(checkpoints, name)['reached'] is not True:
            raise ValueError(f'owned FileEditor actual late renderer checkpoint failed: {name}')
    if any(row.get('stage') == 'late decode source violation' for row in checkpoints):
        raise ValueError('owned FileEditor actual late renderer source fallback violation')
    ack = _checkpoint_by_stage(checkpoints, 'actual held decode exact rejection acknowledgments')
    before = _checkpoint_by_stage(checkpoints, 'late decode ON before release').get('observations')
    after = _checkpoint_by_stage(checkpoints, 'actual late decode rejected while ON').get('observations')
    off = _checkpoint_by_stage(checkpoints, 'late decode OFF rich').get('observations')
    if (ack.get('detail') != 'released=true staleRejected=true, released=true staleRejected=true' or
            ack.get('observations') != after or
            not _is_valid_observation_list(before) or
            not _is_valid_observation_list(after) or
            not _is_valid_observation_list(off)):
        raise ValueError('owned FileEditor actual held-artifact rejection acknowledgment mismatch')
    for a, b, c in zip(before, after, off):
        if not _is_valid_late_decode_observation(a, b, c):
            raise ValueError('owned FileEditor actual late artifact did not reject while ON and restore fresh rich output')


def validate_scoped_screen_reader_checkpoints(report: dict, detail: str, expect_jcef: bool) -> None:
    checkpoints = report.get('screenReaderCheckpoints')
    if not isinstance(checkpoints, list) or not all(isinstance(row, dict) for row in checkpoints):
        raise ValueError('owned FileEditor missing actual screen reader checkpoints')
    for name in SCOPED_SCREEN_READER_STAGES:
        if _checkpoint_by_stage(checkpoints, name)['reached'] is not True:
            raise ValueError(f'owned FileEditor scoped screen reader checkpoint did not pass: {name}')
    _validate_immediate_wrap_checkpoint(checkpoints, detail)
    if not expect_jcef:
        if any(row.get('stage') in JCEF_LATE_STAGES for row in checkpoints):
            raise ValueError('owned FileEditor unexpected JCEF late decode evidence in plugin-absent mode')
        return
    _validate_jcef_late_decode_checkpoints(checkpoints)


def print_raw_ledger(report: dict, expect_jcef: bool) -> None:
    # Emit the actual report before any marker or full ledger rejection. In an
    # incomplete run the earlier non-marker case can be the root cause.
    if not isinstance(report, dict):
        raise ValueError('owned FileEditor invalid runtime evidence object')
    print(
        f"owned FileEditor raw evidence: verdict={report.get('verdict')} "
        f"mode={'JCEF' if expect_jcef else 'NO_JCEF'} "
        f"ideBuild={report.get('ideBuild')}"
    )
    cases = report.get('cases')
    if isinstance(cases, list):
        for case in cases:
            if isinstance(case, dict):
                print(f"case {case.get('id')}: outcome={case.get('outcome')} detail={case.get('detail')}")
            else:
                print('case: invalid evidence row')
    snapshots = report.get('resourceSnapshots')
    if isinstance(snapshots, list):
        for snapshot in snapshots:
            print(f"resource: {snapshot}")
    sys.stdout.flush()


def main() -> None:
    if len(sys.argv) != 3 or sys.argv[2] not in ('true', 'false'):
        raise SystemExit('usage: owned_native_evidence_markers.py <evidence.json> <true|false>')
    try:
        path = Path(sys.argv[1])
        if not path.is_file():
            raise ValueError(f'owned FileEditor runtime evidence did not produce {path}')
        report = json.loads(path.read_text(encoding='utf-8'))
        expect_jcef = sys.argv[2] == 'true'
        print_raw_ledger(report, expect_jcef)
        validate_report(report, expect_jcef)
    except (OSError, ValueError) as error:
        raise SystemExit(str(error)) from None
    print('Owned FileEditor exact table, literal, mixed renderer and screen reader markers PASS')


if __name__ == '__main__':
    main()
