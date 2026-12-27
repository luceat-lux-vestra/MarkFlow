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
    ),
}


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
        jcef = {'pendingOnFallback=true', 'noLateRich=true', 'pendingOffRich=true', 'freshRequests=true'}
        absent = {'pendingNotApplicableNoJcef=true'}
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
