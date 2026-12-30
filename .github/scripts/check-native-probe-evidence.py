#!/usr/bin/env python3
"""Typed validator for MarkFlow native runtime evidence JSON reports and sandbox logs."""
from __future__ import annotations

import argparse
import json
import re
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any

NON_NEG_INT_RE = re.compile(r"0|[1-9]\d*")
ROTATION_RE = re.compile(r"idea\.log(?:\.([1-9]\d*))?")
LOG_START_RE = re.compile(r"^\d{4}-\d{2}-\d{2}")
PIXEL_RES_RE = re.compile(r"image/png:([1-9]\d*)x([1-9]\d*)")
CLASS_LOAD_FAIL_RE = re.compile(
    r"PluginException.*com\.algorist\.markflow|"
    r"Cannot load.*com\.algorist\.markflow|"
    r"NoClassDefFoundError: com/intellij/ui/jcef"
)
JCEF_SHUTDOWN_MARKER = "AppShutdownProxySelector - network access during/after app shutdown"
OWNED_PROVIDER_FQCN = "com.algorist.markflow.editor.native.MarkFlowOwnedNativeFileEditorProvider"
RESOURCE_MARKERS = {
    "resourceOwners": "0",
    "serverRunning": "false",
    "extractedRoot": "false",
    "tempRoot": "false",
}
PIXEL_MIN = 8380416
PIXEL_MAX = 8388608


class EvidenceError(ValueError):
    """Raised when an evidence report or log violates the typed contract."""


@dataclass(frozen=True)
class ReportSpec:
    rel_path: str
    schema_version: int
    label: str
    required_cases: frozenset[str]
    exact_fields: tuple[tuple[str, Any], ...] = ()
    check_ide_build: bool = True
    counter_pair: tuple[str, str] | None = None
    expected_tokens: dict[str, dict[str, str]] | None = None
    positive_int_tokens: dict[str, tuple[str, ...]] | None = None
    budgets: dict[tuple[str, str], int] | None = None


def _is_strict_int(value: Any) -> bool:
    return type(value) is int


def _read_utf8_regular(path: Path, label: str) -> str:
    if path.is_symlink() or not path.is_file():
        raise EvidenceError(f"{label} missing or not a regular file: {path}")
    try:
        return path.read_text(encoding="utf-8")
    except (OSError, UnicodeError) as exc:
        raise EvidenceError(f"{label} unreadable UTF-8 file: {path}: {exc}") from exc


def _reject_duplicate_json_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    obj: dict[str, Any] = {}
    for key, value in pairs:
        if key in obj:
            raise EvidenceError(f"duplicate JSON object key: {key!r}")
        obj[key] = value
    return obj


def _load_json_object(path: Path, label: str) -> dict[str, Any]:
    raw = _read_utf8_regular(path, label)
    try:
        data = json.loads(raw, object_pairs_hook=_reject_duplicate_json_keys)
    except json.JSONDecodeError as exc:
        raise EvidenceError(f"{label} invalid JSON: {path}: {exc}") from exc
    if not isinstance(data, dict):
        raise EvidenceError(f"{label} root must be a JSON object")
    return data


def _parse_kv_tokens(detail: str, case_id: str) -> dict[str, str]:
    tokens: dict[str, str] = {}
    duplicates: list[str] = []
    for part in detail.split():
        if "=" not in part:
            continue
        key, value = part.split("=", 1)
        if not key:
            raise EvidenceError(f"{case_id} contains malformed token: {part!r}")
        if key in tokens:
            duplicates.append(key)
        tokens[key] = value
    if duplicates:
        raise EvidenceError(f"{case_id} contains duplicate token key(s): {sorted(set(duplicates))}")
    return tokens


def _parse_non_neg_int(value: str, case_id: str, key: str) -> int:
    if NON_NEG_INT_RE.fullmatch(value) is None:
        raise EvidenceError(f"{case_id} token {key}={value!r} is not a non-negative integer")
    return int(value)


def _validate_exact_fields(
    data: dict[str, Any], spec: ReportSpec, expected_ide_build: str | None
) -> None:
    schema = data.get("schemaVersion")
    if not _is_strict_int(schema) or schema != spec.schema_version:
        raise EvidenceError(f"{spec.label} unexpected schemaVersion: {schema!r}")
    verdict = data.get("verdict")
    if type(verdict) is not str or verdict != "PASS":
        raise EvidenceError(f"{spec.label} verdict is not PASS: {verdict!r}")
    if spec.check_ide_build:
        if not expected_ide_build:
            raise EvidenceError(f"{spec.label} requires non-empty expected IDE build")
        ide_build = data.get("ideBuild")
        if type(ide_build) is not str or ide_build != expected_ide_build:
            raise EvidenceError(
                f"{spec.label} unexpected ideBuild: {ide_build!r} (expected {expected_ide_build!r})"
            )
    for key, expected in spec.exact_fields:
        actual = data.get(key)
        if type(actual) is not type(expected) or actual != expected:
            raise EvidenceError(f"{spec.label} unexpected {key}: {actual!r} (expected {expected!r})")
    if spec.counter_pair is not None:
        base_key, final_key = spec.counter_pair
        base_val = data.get(base_key)
        final_val = data.get(final_key)
        if (
            not _is_strict_int(base_val)
            or not _is_strict_int(final_val)
            or base_val < 0
            or final_val < 0
            or base_val != final_val
        ):
            raise EvidenceError(
                f"{spec.label} live counter mismatch: {base_key}={base_val!r}, {final_key}={final_val!r}"
            )


def _validate_cases(data: dict[str, Any], spec: ReportSpec) -> dict[str, dict[str, str]]:
    cases = data.get("cases")
    if not isinstance(cases, list) or not cases:
        raise EvidenceError(f"{spec.label} cases must be a non-empty list")
    by_id: dict[str, dict[str, str]] = {}
    for entry in cases:
        if not isinstance(entry, dict):
            raise EvidenceError(f"{spec.label} case entry must be an object")
        case_id = entry.get("id")
        outcome = entry.get("outcome")
        detail = entry.get("detail")
        if type(case_id) is not str or not case_id.strip():
            raise EvidenceError(f"{spec.label} case id must be a non-empty string")
        if type(outcome) is not str or type(detail) is not str:
            raise EvidenceError(f"{spec.label} case {case_id} outcome/detail must be strings")
        if case_id in by_id:
            raise EvidenceError(f"{spec.label} duplicate case id: {case_id}")
        by_id[case_id] = {"outcome": outcome, "detail": detail}
    actual_ids = set(by_id)
    if actual_ids != spec.required_cases:
        missing = sorted(spec.required_cases - actual_ids)
        unexpected = sorted(actual_ids - spec.required_cases)
        raise EvidenceError(
            f"{spec.label} case contract mismatch: missing={missing}, unexpected={unexpected}"
        )
    failed = sorted(cid for cid in spec.required_cases if by_id[cid]["outcome"] != "PASS")
    if failed:
        raise EvidenceError(f"{spec.label} required cases failed: {failed}")
    return by_id


def _validate_tokens(by_id: dict[str, dict[str, str]], spec: ReportSpec) -> dict[str, dict[str, str]]:
    parsed: dict[str, dict[str, str]] = {}
    needs_tokens = set(spec.expected_tokens or {}) | set(spec.positive_int_tokens or {})
    if spec.budgets:
        needs_tokens |= {cid for cid, _ in spec.budgets}
    for case_id in sorted(needs_tokens):
        parsed[case_id] = _parse_kv_tokens(by_id[case_id]["detail"], case_id)
    for case_id, expected_map in (spec.expected_tokens or {}).items():
        tokens = parsed[case_id]
        for key, expected_val in expected_map.items():
            actual = tokens.get(key)
            if actual != expected_val:
                raise EvidenceError(
                    f"{spec.label} {case_id} expected {key}={expected_val!r}, got {actual!r}"
                )
    for case_id, keys in (spec.positive_int_tokens or {}).items():
        tokens = parsed[case_id]
        for key in keys:
            raw = tokens.get(key)
            if raw is None:
                raise EvidenceError(f"{spec.label} {case_id} missing positive integer token {key}")
            if _parse_non_neg_int(raw, case_id, key) < 1:
                raise EvidenceError(f"{spec.label} {case_id} token {key} must be >= 1, got {raw!r}")
    for (case_id, key), budget in (spec.budgets or {}).items():
        raw = parsed[case_id].get(key)
        if raw is None:
            raise EvidenceError(f"{spec.label} {case_id} missing budget token {key}")
        observed = _parse_non_neg_int(raw, case_id, key)
        if observed > budget:
            raise EvidenceError(
                f"{spec.label} {case_id} {key}={observed} exceeded budget {budget}"
            )
    return parsed


def _validate_report(
    root: Path, spec: ReportSpec, expected_ide_build: str | None
) -> tuple[dict[str, Any], dict[str, dict[str, str]]]:
    data = _load_json_object(root / spec.rel_path, spec.label)
    _validate_exact_fields(data, spec, expected_ide_build)
    by_id = _validate_cases(data, spec)
    _validate_tokens(by_id, spec)
    return data, by_id


def _validate_pixel_budgets(by_id: dict[str, dict[str, str]]) -> None:
    for case_id in ("mermaid-raster-pixel-budget", "katex-raster-pixel-budget"):
        tokens = _parse_kv_tokens(by_id[case_id]["detail"], case_id)
        presentation = tokens.get("presentation")
        match = PIXEL_RES_RE.fullmatch(presentation or "")
        if match is None:
            raise EvidenceError(f"{case_id} invalid PNG presentation token: {presentation!r}")
        width, height = int(match.group(1)), int(match.group(2))
        if not (1 <= width <= 4096 and 1 <= height <= 4096 and PIXEL_MIN <= width * height <= PIXEL_MAX):
            raise EvidenceError(f"{case_id} outside near-cap raster interval: {presentation}")
        if case_id == "mermaid-raster-pixel-budget" and (width, height) != (2896, 2895):
            raise EvidenceError(f"{case_id} did not round 4097x4096 inward to 2896x2895: {presentation}")


def _collect_sandbox_logs(root: Path, *, allow_missing: bool) -> list[Path]:
    sandbox = root / ".intellijPlatform" / "sandbox"
    candidates = sorted(p for p in sandbox.rglob("idea.log*") if p.is_file() or p.is_symlink())
    if not candidates:
        if allow_missing:
            return []
        raise EvidenceError(f"no IDEA sandbox logs found under {sandbox}")
    logs: list[Path] = []
    for path in candidates:
        if path.is_symlink():
            raise EvidenceError(f"symlink sandbox log forbidden: {path}")
        if ROTATION_RE.fullmatch(path.name) is None:
            raise EvidenceError(f"unsupported IDEA log rotation name: {path}")
        logs.append(path)
    if not any(p.name == "idea.log" for p in logs):
        raise EvidenceError(f"primary idea.log missing under {sandbox}")
    return logs


def _validate_lifecycle_counters(data: dict[str, Any], by_id: dict[str, dict[str, str]]) -> None:
    case_id = "repeated-create-dispose"
    tokens = _parse_kv_tokens(by_id[case_id]["detail"], case_id)
    for key in ("cycles", "baseline", "final"):
        if key not in tokens:
            raise EvidenceError(f"derived renderer {case_id} missing token {key}")
    cycles = _parse_non_neg_int(tokens["cycles"], case_id, "cycles")
    baseline = _parse_non_neg_int(tokens["baseline"], case_id, "baseline")
    final = _parse_non_neg_int(tokens["final"], case_id, "final")
    if cycles < 1:
        raise EvidenceError(f"derived renderer {case_id} cycles must be >= 1, got {cycles}")
    if baseline != data["baselineLiveInstances"] or final != data["finalLiveInstances"]:
        raise EvidenceError(
            f"derived renderer {case_id} counters ({baseline}/{final}) contradict report "
            f"({data['baselineLiveInstances']}/{data['finalLiveInstances']})"
        )


def _require_log_records(lines: list[str], log: Path, *, allow_empty: bool) -> None:
    if allow_empty:
        return
    if not any(LOG_START_RE.match(line) for line in lines):
        raise EvidenceError(f"sandbox idea.log contains no timestamped records: {log}")


def validate_derived_renderer_logs(root: Path, *, allow_missing: bool = False) -> str:
    logs = _collect_sandbox_logs(root, allow_missing=allow_missing)
    warnings = 0
    for log in logs:
        lines = _read_utf8_regular(log, "sandbox idea.log").splitlines()
        _require_log_records(lines, log, allow_empty=allow_missing)
        for index, line in enumerate(lines):
            if JCEF_SHUTDOWN_MARKER not in line:
                continue
            warnings += 1
            block = [line]
            for following in lines[index + 1:]:
                if LOG_START_RE.match(following):
                    break
                block.append(following)
            joined = "\n".join(block)
            if "com.algorist.markflow" in joined:
                raise EvidenceError(f"MarkFlow-owned stack in JCEF shutdown warning ({log})")
    return f"JCEF shutdown warnings classified: logs={len(logs)}, count={warnings}, markflowOwned=0"


def validate_no_jcef_logs(root: Path, *, allow_missing: bool = False) -> str:
    logs = _collect_sandbox_logs(root, allow_missing=allow_missing)
    for log in logs:
        content = _read_utf8_regular(log, "sandbox idea.log")
        _require_log_records(content.splitlines(), log, allow_empty=allow_missing)
        if CLASS_LOAD_FAIL_RE.search(content):
            raise EvidenceError(f"Hidden MarkFlow/JCEF class-loading failure detected in {log}")
    return f"No-JCEF class-loading log check PASS: logs={len(logs)}"


DERIVED_RENDERER_SPEC = ReportSpec(
    rel_path="build/derived-renderer-probe/evidence.json",
    schema_version=1,
    label="derived renderer",
    required_cases=frozenset({
        "runtime-factory-registered",
        "resource-start-failure-rollback",
        "runtime-create-failure-rollback",
        "temp-root-cleanup-retry",
        "terminal-startup-retirement-replacement",
        "runtime-create-latency",
        "mermaid-success",
        "mermaid-raster-pixel-budget",
        "mermaid-math-literal-fallback",
        "mermaid-syntax-failure",
        "katex-inline-success",
        "katex-display-success",
        "katex-raster-pixel-budget",
        "katex-malformed-degradation",
        "cross-origin-navigation-blocked",
        "repeated-create-dispose",
    }),
    exact_fields=(("selectedRuntime", "ISOLATED_JCEF"),),
    counter_pair=("baselineLiveInstances", "finalLiveInstances"),
    expected_tokens={
        "resource-start-failure-rollback": RESOURCE_MARKERS,
        "runtime-create-failure-rollback": RESOURCE_MARKERS,
        "temp-root-cleanup-retry": {
            "retainedAfterFailure": "true",
            "rootChanged": "true",
            **RESOURCE_MARKERS,
        },
        "terminal-startup-retirement-replacement": {
            "callbacks": "2",
            "typedStartupFailure": "true",
            "retryable": "false",
            "reentryBlocked": "true",
            "oldAccepts": "false",
            "cleanupComplete": "true",
            "replacementCalls": "1",
            "newOwner": "true",
            **RESOURCE_MARKERS,
        },
        "repeated-create-dispose": RESOURCE_MARKERS,
    },
    budgets={
        ("runtime-create-latency", "elapsedMs"): 15000,
        ("mermaid-success", "elapsedMs"): 15000,
        ("mermaid-raster-pixel-budget", "elapsedMs"): 15000,
        ("mermaid-math-literal-fallback", "elapsedMs"): 15000,
        ("katex-inline-success", "elapsedMs"): 15000,
        ("katex-display-success", "elapsedMs"): 15000,
        ("katex-raster-pixel-budget", "elapsedMs"): 15000,
        ("repeated-create-dispose", "elapsedMs"): 10000,
    },
)

NATIVE_DERIVED_PRESENTATION_SPEC = ReportSpec(
    rel_path="build/native-derived-presentation-probe/evidence.json",
    schema_version=1,
    label="native derived presentation",
    required_cases=frozenset({
        "jcef-runtime-available",
        "authoritative-document-fixture",
        "platform-text-editor-selected",
        "derived-projection-contract",
        "real-mermaid-katex-inert-inlays",
        "caret-selection-exact-source-reveal",
        "split-editor-presentation-isolation",
        "renderer-unavailable-source-fallback",
        "renderer-failure-source-fallback",
        "missing-artifact-source-fallback",
        "stale-renderer-identity-rejected",
        "final-source-and-lifecycle-stability",
    }),
    exact_fields=(
        ("selectedSurface", "PLATFORM_TEXT_EDITOR_DERIVED_INLAYS"),
        ("jcefSupported", True),
    ),
    counter_pair=("baselineLiveRuntimes", "finalLiveRuntimes"),
    expected_tokens={
        "authoritative-document-fixture": {"projectDefault": "false", "insideProject": "true"},
        "real-mermaid-katex-inert-inlays": {
            "decodedPng": "6", "inlays": "6", "sourceStable": "true"
        },
        "caret-selection-exact-source-reveal": {
            "inlineCaretReveal": "true", "displaySelectionReveal": "true", "restored": "true"
        },
        "split-editor-presentation-isolation": {
            "sharedDocument": "true", "independentInlays": "true", "independentReveal": "true"
        },
        "renderer-unavailable-source-fallback": {"exactSourceFallback": "true"},
        "renderer-failure-source-fallback": {"exactSourceFallback": "true"},
        "missing-artifact-source-fallback": {"exactSourceFallback": "true"},
        "stale-renderer-identity-rejected": {
            "staleResultsRejected": "3", "staleOverwrite": "false"
        },
        "final-source-and-lifecycle-stability": {
            "controllers": "0", "editors": "0",
            "runtimeBaselineRestored": "true", "sourceStable": "true",
        },
    },
)

NATIVE_EDITING_SPEC = ReportSpec(
    rel_path="build/native-editing-probe/evidence.json",
    schema_version=1,
    label="native editing",
    required_cases=frozenset({
        "jcef-disabled-native-editing",
        "authoritative-editing-fixture",
        "owned-file-editor-provider-boundary",
        "native-paste-preprocessor-registered",
        "markdown-mime-preferred-payload-only",
        "ordinary-sibling-paste-delegates-to-platform",
        "markdown-like-plain-payload-only",
        "code-block-paste-delegates-literal",
        "multicaret-paste-delegates-platform",
        "ordinary-plain-paste-delegates-unchanged",
        "rich-edit-locality-undo-redo",
        "multicaret-rich-edit-is-local-and-isolated",
        "unsafe-rich-edit-fails-without-source-change",
        "owned-file-editor-state-roundtrip-source-stable",
        "final-native-editing-lifecycle",
    }),
    exact_fields=(
        ("selectedShell", "MARKFLOW_OWNED_NATIVE_FILE_EDITOR_PRODUCTION"),
        ("jcefSupported", False),
    ),
    expected_tokens={
        "authoritative-editing-fixture": {"projectDefault": "false", "insideProject": "true"},
        "markdown-mime-preferred-payload-only": {
            "markdownMimePreferred": "true", "surroundingSourceStable": "true", "undoRedo": "true"
        },
        "ordinary-sibling-paste-delegates-to-platform": {
            "sharedDocument": "true", "ordinarySingleLiteral": "true",
            "ordinaryMulticaretLiteral": "true", "sourceCarets": "1",
            "editorPasteAction": "true", "undoRedo": "true", "sourceStable": "true",
        },
        "code-block-paste-delegates-literal": {
            "codeBlockDelegated": "true", "markdownMimeSuppressed": "true"
        },
        "multicaret-paste-delegates-platform": {
            "multicaretPasteDelegated": "true", "markdownMimeSuppressed": "true",
            "platformCarets": "2", "undoRedo": "true",
        },
        "rich-edit-locality-undo-redo": {
            "sourceLocal": "true", "undo": "true", "redo": "true"
        },
        "multicaret-rich-edit-is-local-and-isolated": {
            "multicaret": "2", "secondEditorStateIsolated": "true", "trackedSourceDelta": "true"
        },
        "owned-file-editor-state-roundtrip-source-stable": {
            "legacyStateAuthority": "false", "splitIsolation": "true", "sourceStable": "true"
        },
        "owned-file-editor-provider-boundary": {
            "ownedProvider": OWNED_PROVIDER_FQCN,
            "policy": "PLACE_BEFORE_DEFAULT_EDITOR",
            "legacyBrowserProvider": "false",
        },
        "final-native-editing-lifecycle": {
            "editors": "0", "ownedControllers": "0", "ownedFileEditors": "0"
        },
    },
)

NATIVE_EDITING_PARITY_SPEC = ReportSpec(
    rel_path="build/native-editing-probe/parity.json",
    schema_version=1,
    label="native editing parity",
    required_cases=frozenset({
        "multicaret-single-source-markdown-platform-semantics",
        "multicaret-ambiguous-source-delegates-platform",
        "column-mode-markdown-platform-semantics",
        "bundled-markdown-actions-source-local",
    }),
    expected_tokens={
        "multicaret-single-source-markdown-platform-semantics": {
            "markdownPreferred": "true", "sourceCarets": "1", "destinationCarets": "2",
            "platformDuplication": "true", "undoRedo": "true",
        },
        "multicaret-ambiguous-source-delegates-platform": {
            "nullMetadataDelegated": "true", "newlineSegmentationStable": "true",
            "multiSourceOffsetsDelegated": "true",
        },
        "column-mode-markdown-platform-semantics": {
            "columnMode": "true", "platformClones": "2", "perLineDistribution": "true",
            "prospectiveCodeDestinationDelegated": "true",
        },
        "bundled-markdown-actions-source-local": {
            "actionsRegistered": "3", "boldLocal": "true", "italicLocal": "true",
            "codeLocal": "true", "boldUndoRedo": "true", "unrelatedSourceStable": "true",
        },
    },
)

NATIVE_HOST_RESOURCES_SPEC = ReportSpec(
    rel_path="build/native-host-resources-probe/evidence.json",
    schema_version=1,
    label="native host resources",
    required_cases=frozenset({
        "jcef-plugin-absent-host-resource-path",
        "authoritative-document-fixture",
        "platform-text-editor-selected",
        "host-resource-projection-contract",
        "valid-and-failed-local-image-runtime",
        "caret-selection-exact-source-reveal",
        "explicit-host-navigation-allow-deny",
        "split-editor-presentation-isolation",
        "hostile-local-path-and-media-policy",
        "document-move-and-reopen-context",
        "stale-image-result-rejected",
        "repeated-create-dispose-ownership",
        "final-source-and-lifecycle-stability",
    }),
    exact_fields=(("selectedSurface", "PLATFORM_TEXT_EDITOR_HOST_RESOURCES"),),
    expected_tokens={
        "jcef-plugin-absent-host-resource-path": {
            "jcefClassPresent": "false", "jcefSupported": "false"
        },
        "valid-and-failed-local-image-runtime": {
            "pngJpegDecoded": "4", "sourceFallback": "true"
        },
        "hostile-local-path-and-media-policy": {
            "symlinkEscapeRejected": "true", "mediaMismatchRejected": "true",
            "oversizeRejected": "true",
        },
        "explicit-host-navigation-allow-deny": {
            "httpAccepted": "2", "implicitGestureRejected": "true",
            "javascriptRejected": "true", "relativeRejected": "true",
            "bareGfmRejected": "true", "footnoteRejected": "true",
            "referenceNavigationAccepted": "1", "referenceNavigationRejected": "3",
            "exactParserTarget": "true", "imageReferenceAuthority": "true",
            "imageReferenceTargets": "3", "unresolvedImageTargets": "0",
            "containerReferenceParserAuthority": "true",
            "containerReferenceNavigationAccepted": "2",
            "containerReferenceNavigationRejected": "3",
            "containerReferenceImageTargets": "1",
            "containerReferenceSourceStable": "true",
        },
        "document-move-and-reopen-context": {
            "oldContextRevoked": "true", "movedContextResolved": "true",
            "reopenedNativeOwner": "true",
        },
        "stale-image-result-rejected": {"staleOverwrite": "false"},
        "final-source-and-lifecycle-stability": {
            "controllers": "0", "editors": "0", "sourceStable": "true"
        },
    },
)

NATIVE_IMAGE_IMPORT_SPEC = ReportSpec(
    rel_path="build/native-image-import-probe/evidence.json",
    schema_version=1,
    label="native image import",
    required_cases=frozenset({
        "jcef-plugin-absent-import-path",
        "authoritative-saved-local-document",
        "chooser-single-multi-raster-matrix-and-order",
        "contained-link-and-unrepresentable-copy",
        "collision-no-overwrite",
        "clipboard-file-and-image-transferables",
        "file-drop-platform-caret-position",
        "validation-failures-source-stable",
        "context-rejections-and-multicaret",
        "hostile-authority-and-symlink-rejections",
        "vfs-and-source-failure-rollback",
        "rollback-failure-orphan-diagnostic",
        "undo-redo-assets-persist",
        "reopen-rename-and-host-presentation-feed",
        "final-lifecycle-stability",
    }),
    exact_fields=(("selectedSurface", "PLATFORM_TEXT_EDITOR_NATIVE_IMAGE_IMPORT"),),
    expected_tokens={
        "jcef-plugin-absent-import-path": {
            "jcefClassPresent": "false", "jcefSupported": "false"
        },
        "chooser-single-multi-raster-matrix-and-order": {
            "chooserSingle": "true", "chooserMulti": "4",
            "formats": "PNG,JPEG,GIF,BMP", "lexicalOutsideRegion": "true",
        },
        "contained-link-and-unrepresentable-copy": {
            "containedLinked": "true", "copiedWhenDecoderRejects": "true",
            "finalTargetRoundTrip": "true",
        },
        "collision-no-overwrite": {
            "overwrite": "false", "preexistingBytesStable": "true"
        },
        "clipboard-file-and-image-transferables": {
            "activeFileTransferable": "true", "activeImageTransferable": "true",
            "plainTextAuthority": "false", "sameDocumentOtherEditorDelegates": "true",
            "editorPasteAction": "true", "multicaretCreatesNothing": "true",
            "selectionReplaced": "true", "collisionNoOverwrite": "true",
            "rasterEofPaste": "true", "clipboardUndoRedoPreservesAsset": "true",
            "savedSourceAndPngPixelsVerified": "true", "plainEditorReopenedExact": "true",
            "commandBoundaryDeferred": "true", "clipboardSnapshotPreserved": "true",
            "staleCaretRejected": "true", "staleSourceRejected": "true",
            "staleOwnerRejected": "true", "staleClipboardFileRejected": "true",
            "queuedStalePasteRejected": "true", "priorUndoPreserved": "true",
            "editUndoRejected": "true", "guardedSelectionRejected": "true",
            "guardedInsertionRejected": "true", "guardAddedBeforeCommitRejected": "true",
            "guardedBoundaryPreserved": "true", "queuedReadOnlyRejected": "true",
        },
        "file-drop-platform-caret-position": {
            "insertedAtResolvedCaret": "true", "sameDocumentOtherEditorDelegates": "true",
            "staleDropRejected": "true", "staleCaretDropRejected": "true",
            "editUndoDropRejected": "true", "ownedDropUndo": "true",
        },
        "validation-failures-source-stable": {
            "unsupported": "true", "mismatch": "true", "oversize": "true",
            "dimensionBomb": "true", "pixelBomb": "true", "filesCreated": "0",
        },
        "context-rejections-and-multicaret": {
            "readOnlyRejected": "true", "unsavedRejected": "true",
            "nonLocalRejected": "true", "multicaretRejected": "true",
        },
        "vfs-and-source-failure-rollback": {
            "vfsWriteFailureRolledBack": "true", "sourceCommandFailureRolledBack": "true",
            "partialAssets": "false", "guardedSourceRollback": "true",
        },
        "rollback-failure-orphan-diagnostic": {
            "safeOrphan": "assets/orphan.png", "inconsistencySilent": "false"
        },
        "undo-redo-assets-persist": {
            "undoMarkdownOnly": "true", "assetPersists": "true", "recopy": "false"
        },
        "reopen-rename-and-host-presentation-feed": {
            "reopenSourceExact": "true", "hostProjectionTarget": "true", "resolverSuccess": "true"
        },
        "final-lifecycle-stability": {"leak": "false"},
    },
)

IMAGE_GESTURE_SPEC = ReportSpec(
    rel_path="build/native-image-import-probe/gesture-hardening.json",
    schema_version=1,
    label="gesture hardening",
    check_ide_build=False,
    required_cases=frozenset({
        "file-drop-single-multi-stable-order",
        "mixed-file-list-delegation",
        "case-insensitive-multi-collision-reservation",
    }),
    expected_tokens={
        "file-drop-single-multi-stable-order": {
            "dropSingle": "true", "dropMulti": "2",
            "stableOrder": "true", "insertedAtResolvedCaret": "true",
        },
        "mixed-file-list-delegation": {
            "mixedFileListClaimed": "false", "delegated": "true",
            "sourceStable": "true", "filesCreated": "0",
        },
        "case-insensitive-multi-collision-reservation": {
            "caseInsensitiveReservation": "true", "sameBasenameMulti": "true",
            "suffixes": "-2,-3", "overwrite": "false", "preexistingBytesStable": "true",
        },
    },
)

IMAGE_RACE_SPEC = ReportSpec(
    rel_path="build/native-image-import-probe/destination-race.json",
    schema_version=1,
    label="destination race",
    check_ide_build=False,
    required_cases=frozenset({"case-insensitive-post-preflight-collision"}),
    expected_tokens={
        "case-insensitive-post-preflight-collision": {
            "raceInjected": "true", "caseInsensitiveRecheck": "true",
            "copyRejected": "true", "sourceStable": "true",
            "competingFilePreserved": "true", "operationFileCreated": "false",
        },
    },
)

IMAGE_TX_SPEC = ReportSpec(
    rel_path="build/native-image-import-probe/transaction-hardening.json",
    schema_version=1,
    label="transaction hardening",
    check_ide_build=False,
    required_cases=frozenset({
        "vfs-visible-collision-reservation",
        "post-commit-ui-failure-does-not-rollback",
        "post-commit-pce-preserves-transaction",
        "precommit-pce-propagates-after-cleanup",
        "preexisting-assets-directory-preserved-on-rollback",
        "document-path-change-boundary",
    }),
    expected_tokens={
        "vfs-visible-collision-reservation": {
            "vfsVisibleCollision": "true", "suffix": "-2",
            "overwrite": "false", "preexistingBytesStable": "true",
        },
        "post-commit-ui-failure-does-not-rollback": {
            "postCommitFailureResultSuccess": "true", "sourceReferencePresent": "true",
            "assetPersists": "true", "rollbackAfterCommit": "false",
        },
        "post-commit-pce-preserves-transaction": {
            "pcePropagated": "true", "sourceCommitted": "true",
            "assetPersists": "true", "rollbackAfterObservedCommit": "false",
        },
        "precommit-pce-propagates-after-cleanup": {
            "copyPcePropagated": "true", "copyRollbackComplete": "true",
            "sourcePcePropagated": "true", "sourceRollbackComplete": "true",
            "sourceStable": "true",
        },
        "preexisting-assets-directory-preserved-on-rollback": {
            "preexistingDirectoryPreserved": "true", "operationAssetRemoved": "true",
            "sourceStable": "true",
        },
        "document-path-change-boundary": {
            "sameParentRenameAllowed": "true", "crossParentMoveRejected": "true",
            "rollbackOnMove": "true", "sourceStableOnMove": "true",
        },
    },
)

NATIVE_PROJECTION_SPEC = ReportSpec(
    rel_path="build/native-projection-probe/evidence.json",
    schema_version=2,
    label="native projection",
    required_cases=frozenset({
        "jcef-disabled-projection-path",
        "authoritative-document-fixture",
        "owned-file-editor-and-markdown-coexistence",
        "attach-no-edit-source-stability",
        "parser-proven-projection-plan",
        "inline-and-block-native-presentation",
        "caret-and-selection-exact-source-reveal",
        "stale-plan-rejected-before-apply",
        "document-change-refresh",
        "config-stale-plan-rejected-before-apply",
        "typed-degradation-falls-back-to-source",
        "split-editor-presentation-isolation",
        "malformed-unsupported-source-degrades-safely",
        "refresh-recreate-dispose-source-stability",
        "final-lifecycle-ownership",
    }),
    exact_fields=(
        ("selectedShell", "MARKFLOW_OWNED_NATIVE_FILE_EDITOR_PRODUCTION"),
        ("parserStrategy", "JETBRAINS_BUNDLED_MARKDOWN"),
        ("jcefSupported", False),
    ),
    expected_tokens={
        "authoritative-document-fixture": {"projectDefault": "false", "insideProject": "true"},
        "owned-file-editor-and-markdown-coexistence": {
            "ownedProvider": "true", "policy": "PLACE_BEFORE_DEFAULT_EDITOR",
            "bundledMarkdown": "true", "legacyBrowserProvider": "false",
        },
        "stale-plan-rejected-before-apply": {"staleRejected": "true"},
        "config-stale-plan-rejected-before-apply": {
            "configStaleRejected": "true", "recoveredGeneration": "2"
        },
        "typed-degradation-falls-back-to-source": {
            "exactSourceFallback": "true", "recovered": "true"
        },
        "inline-and-block-native-presentation": {
            "taskRows": "2", "checkedTasks": "1",
            "headingInlays": "0", "headingSourceLineReplacement": "true",
        },
        "caret-and-selection-exact-source-reveal": {"multicaretSelectionReveal": "true"},
        "final-lifecycle-ownership": {
            "controllers": "0", "editors": "0", "ownedControllers": "0",
            "ownedFileEditors": "0", "isolatedControllers": "0", "isolatedEditors": "0",
        },
    },
)

NATIVE_PROJECTION_PARITY_SPEC = ReportSpec(
    rel_path="build/native-projection-probe/parity.json",
    schema_version=1,
    label="native Markdown parity",
    required_cases=frozenset({
        "fidelity-corpus-runtime-mapping",
        "raw-html-safe-runtime",
        "raw-html-hostile-degraded-runtime",
        "ordinary-parser-table-boundary",
        "ordinary-native-presentation-source-neutral",
        "ordinary-accessibility-source-fallback",
        "footnote-native-presentation-source-neutral",
        "table-native-presentation-source-neutral",
        "table-caret-selection-and-end-boundary-reveal",
        "table-mouse-inlay-reveal",
        "table-accessibility-source-fallback",
        "rapid-edit-caret-regeneration",
        "large-representative-document-baseline",
    }),
    expected_tokens={
        "fidelity-corpus-runtime-mapping": {
            "fixtures": "13", "exactIdentity": "true",
            "rangesInBounds": "true", "imageBoundary": "true",
        },
        "raw-html-safe-runtime": {
            "fragments": "2", "safe": "2", "rasterized": "2", "sourceStable": "true"
        },
        "raw-html-hostile-degraded-runtime": {
            "exactSourceFallback": "true", "sourceStable": "true"
        },
        "ordinary-parser-table-boundary": {
            "allKinds": "true", "linkSyntax": "true", "halfOpenBoundary": "true"
        },
        "ordinary-native-presentation-source-neutral": {
            "listBlocks": "true", "quoteBlock": "true", "emphasisItalic": "true",
            "strongBold": "true", "strikethroughEffect": "true",
            "inlineCodeSemantic": "true", "inlineCodeReveal": "true",
            "indentedCodeBlock": "true", "linkHyperlink": "true",
            "linkConceal": "true", "boundaryReveal": "true", "sourceStable": "true",
        },
        "ordinary-accessibility-source-fallback": {
            "sourceFallback": "true", "folds": "0", "highlighters": "0",
            "sourceStable": "true", "stampStable": "true",
        },
        "footnote-native-presentation-source-neutral": {
            "models": "2", "references": "1", "definitions": "1",
            "inlays": "2", "folds": "2", "highlighters": "1",
            "caretReveal": "true", "mouseReveal": "true", "eventConsumed": "true",
            "navigation": "false", "saveReopen": "true", "savedBytes": "true",
            "sourceStable": "true", "stampStable": "true",
        },
        "table-native-presentation-source-neutral": {
            "inlays": "1", "folds": "2", "sourceStable": "true"
        },
        "table-caret-selection-and-end-boundary-reveal": {
            "caretReveal": "true", "selectionReveal": "true", "endBoundaryInactive": "true"
        },
        "table-mouse-inlay-reveal": {
            "mouseEvent": "true", "mouseReveal": "true", "sourceStable": "true"
        },
        "table-accessibility-source-fallback": {
            "sourceVisible": "true", "accessibilityFallback": "1"
        },
        "rapid-edit-caret-regeneration": {
            "iterations": "20", "exactIdentity": "true", "caretMovement": "true"
        },
        "large-representative-document-baseline": {
            "rangesInBounds": "true", "table": "1"
        },
    },
    positive_int_tokens={"raw-html-hostile-degraded-runtime": ("blocked",)},
    budgets={
        ("rapid-edit-caret-regeneration", "elapsedMs"): 5000,
        ("large-representative-document-baseline", "planElapsedMs"): 3000,
    },
)

NO_JCEF_NATIVE_EDITING_SPEC = ReportSpec(
    rel_path="build/no-jcef-native-editing-probe/evidence.json",
    schema_version=1,
    label="no-JCEF native editing",
    required_cases=frozenset({
        "jcef-plugin-class-absent",
        "real-project-authoritative-document",
        "owned-file-editor-provider-owns-source",
        "optional-jcef-renderer-registrations-absent",
        "base-native-paste-extension-present",
        "settings-degrade-without-renderer",
        "authoritative-native-edit-undo-redo-save",
        "final-native-lifecycle",
    }),
    exact_fields=(("selectedShell", "MARKFLOW_OWNED_NATIVE_FILE_EDITOR_PRODUCTION"),),
    expected_tokens={
        "jcef-plugin-class-absent": {"classPresent": "false", "supported": "false"},
        "optional-jcef-renderer-registrations-absent": {
            "legacyBrowserProvider": "false",
            "nativePresentationSettingsSinks": "1",
            "rendererRuntimeFactories": "0",
        },
        "settings-degrade-without-renderer": {
            "settingsAvailable": "true", "themeAvailable": "true",
            "nativePresentationSinkCount": "1", "rendererRuntimeFactoryCount": "0",
        },
        "authoritative-native-edit-undo-redo-save": {
            "sameDocument": "true", "ownedController": "true",
            "dirty": "true", "undo": "true", "redo": "true", "save": "true",
        },
        "final-native-lifecycle": {
            "editors": "0", "ownedControllers": "0", "ownedFileEditors": "0"
        },
    },
)


def validate_probe(
    probe: str, root: Path, expected_ide_build: str | None, *, allow_missing_logs: bool = False
) -> list[str]:
    lines: list[str] = []
    if probe == "derived-renderer":
        data, by_id = _validate_report(root, DERIVED_RENDERER_SPEC, expected_ide_build)
        _validate_pixel_budgets(by_id)
        _validate_lifecycle_counters(data, by_id)
        lines.append(f"Derived renderer evidence PASS on IDE {data.get('ideBuild')}")
        lines.append(validate_derived_renderer_logs(root, allow_missing=False))
    elif probe == "derived-renderer-logs":
        lines.append(validate_derived_renderer_logs(root, allow_missing=allow_missing_logs))
    elif probe == "native-derived-presentation":
        data, _ = _validate_report(root, NATIVE_DERIVED_PRESENTATION_SPEC, expected_ide_build)
        lines.append(f"Native derived presentation PASS on IDE {data.get('ideBuild')}")
    elif probe == "native-editing":
        data, _ = _validate_report(root, NATIVE_EDITING_SPEC, expected_ide_build)
        parity, _ = _validate_report(root, NATIVE_EDITING_PARITY_SPEC, expected_ide_build)
        lines.append(f"Native editing verdict: {data['verdict']} ({data.get('ideBuild')})")
        lines.append(f"Native Markdown editing parity verdict: {parity['verdict']}")
    elif probe == "native-host-resources":
        data, _ = _validate_report(root, NATIVE_HOST_RESOURCES_SPEC, expected_ide_build)
        lines.append(f"Native host resources verdict: {data['verdict']} ({data.get('ideBuild')})")
    elif probe == "native-image-import":
        data, _ = _validate_report(root, NATIVE_IMAGE_IMPORT_SPEC, expected_ide_build)
        gesture, _ = _validate_report(root, IMAGE_GESTURE_SPEC, expected_ide_build)
        race, _ = _validate_report(root, IMAGE_RACE_SPEC, expected_ide_build)
        tx, _ = _validate_report(root, IMAGE_TX_SPEC, expected_ide_build)
        lines.append(
            f"Native image import verdict: {data['verdict']} ({data.get('ideBuild')}), "
            f"gesture={gesture['verdict']}, race={race['verdict']}, tx={tx['verdict']}"
        )
    elif probe == "native-projection":
        data, _ = _validate_report(root, NATIVE_PROJECTION_SPEC, expected_ide_build)
        parity, _ = _validate_report(root, NATIVE_PROJECTION_PARITY_SPEC, expected_ide_build)
        lines.append(f"Native projection verdict: {data['verdict']} ({data.get('ideBuild')})")
        lines.append(f"Native Markdown parity verdict: {parity['verdict']}")
    elif probe == "no-jcef-native-editing":
        data, _ = _validate_report(root, NO_JCEF_NATIVE_EDITING_SPEC, expected_ide_build)
        lines.append(f"No-JCEF native editing verdict: {data['verdict']} ({data.get('ideBuild')})")
        lines.append(validate_no_jcef_logs(root, allow_missing=False))
    elif probe == "no-jcef-logs":
        lines.append(validate_no_jcef_logs(root, allow_missing=allow_missing_logs))
    else:
        raise EvidenceError(f"unknown probe: {probe}")
    return lines


def _write_json(root: Path, rel_path: str, payload: dict[str, Any]) -> Path:
    path = root / rel_path
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload), encoding="utf-8")
    return path


def _write_log(root: Path, name: str = "idea.log", text: str = "2026-01-01 INFO ok\n") -> Path:
    log = root / ".intellijPlatform" / "sandbox" / "MarkFlow" / "IU-2026.3" / "log" / name
    log.parent.mkdir(parents=True, exist_ok=True)
    log.write_text(text, encoding="utf-8")
    return log


def _synthetic_report(spec: ReportSpec, ide_build: str = "IU-263.7307.200") -> dict[str, Any]:
    cases = []
    for cid in sorted(spec.required_cases):
        parts: list[str] = []
        for k, v in (spec.expected_tokens or {}).get(cid, {}).items():
            parts.append(f"{k}={v}")
        for k in (spec.positive_int_tokens or {}).get(cid, ()):
            parts.append(f"{k}=2")
        for (bcid, bk), budget in (spec.budgets or {}).items():
            if bcid == cid:
                parts.append(f"{bk}={min(100, budget)}")
        if cid == "mermaid-raster-pixel-budget":
            parts.append("presentation=image/png:2896x2895")
        elif cid == "katex-raster-pixel-budget":
            parts.append("presentation=image/png:2894x2898")
        elif cid == "repeated-create-dispose":
            parts.append("cycles=3 baseline=0 final=0")
        cases.append({"id": cid, "outcome": "PASS", "detail": " ".join(parts) or "ok=true"})
    payload: dict[str, Any] = {"schemaVersion": spec.schema_version, "verdict": "PASS", "cases": cases}
    if spec.check_ide_build:
        payload["ideBuild"] = ide_build
    for k, v in spec.exact_fields:
        payload[k] = v
    if spec.counter_pair is not None:
        payload[spec.counter_pair[0]] = 0
        payload[spec.counter_pair[1]] = 0
    return payload


def _assert_rejected(probe: str, root: Path, label: str, *, build: str = "IU-263.7307.200") -> None:
    try:
        validate_probe(probe, root, build)
    except EvidenceError:
        return
    raise AssertionError(f"negative control unexpectedly passed: {label}")


def _write_all_positive(root: Path) -> None:
    for spec in (
        DERIVED_RENDERER_SPEC, NATIVE_DERIVED_PRESENTATION_SPEC, NATIVE_EDITING_SPEC,
        NATIVE_EDITING_PARITY_SPEC, NATIVE_HOST_RESOURCES_SPEC, NATIVE_IMAGE_IMPORT_SPEC,
        IMAGE_GESTURE_SPEC, IMAGE_RACE_SPEC, IMAGE_TX_SPEC, NATIVE_PROJECTION_SPEC,
        NATIVE_PROJECTION_PARITY_SPEC, NO_JCEF_NATIVE_EDITING_SPEC,
    ):
        _write_json(root, spec.rel_path, _synthetic_report(spec))
    _write_log(root)


def _case_by_id(data: dict[str, Any], case_id: str) -> dict[str, Any]:
    for entry in data["cases"]:
        if entry["id"] == case_id:
            return entry
    raise AssertionError(f"case missing in synthetic report: {case_id}")


def self_test() -> None:
    build = "IU-263.7307.200"
    probes = (
        "derived-renderer", "derived-renderer-logs", "native-derived-presentation",
        "native-editing", "native-host-resources", "native-image-import",
        "native-projection", "no-jcef-native-editing", "no-jcef-logs",
    )
    with tempfile.TemporaryDirectory(prefix="markflow-native-evidence-pos-") as tmp:
        root = Path(tmp)
        _write_all_positive(root)
        for probe in probes:
            validate_probe(probe, root, build)

    negatives: list[tuple[str, str, Any]] = [
        ("bool-schema", "derived-renderer", lambda d: d.update({"schemaVersion": True})),
        ("wrong-build", "derived-renderer", lambda d: d.update({"ideBuild": "IU-262.1.1"})),
        ("counter-mismatch", "derived-renderer", lambda d: d.update({"finalLiveInstances": 1})),
        ("negative-counter", "derived-renderer", lambda d: d.update({"baselineLiveInstances": -1, "finalLiveInstances": -1})),
        ("missing-case", "derived-renderer", lambda d: d["cases"].pop()),
        ("dup-case", "derived-renderer", lambda d: d["cases"].append(dict(d["cases"][0]))),
        ("failed-case", "derived-renderer", lambda d: d["cases"][0].update({"outcome": "FAIL"})),
        ("over-budget", "derived-renderer", lambda d: _case_by_id(d, "runtime-create-latency").update({"detail": "elapsedMs=15001"})),
        ("neg-elapsed", "derived-renderer", lambda d: _case_by_id(d, "runtime-create-latency").update({"detail": "elapsedMs=-1"})),
        ("dup-elapsed", "derived-renderer", lambda d: _case_by_id(d, "runtime-create-latency").update({"detail": "elapsedMs=10 elapsedMs=99999"})),
        ("bad-pixel-mermaid", "derived-renderer", lambda d: _case_by_id(d, "mermaid-raster-pixel-budget").update({"detail": "presentation=image/png:2896x2896 elapsedMs=10"})),
        ("lifecycle-contradicts-counter", "derived-renderer", lambda d: _case_by_id(d, "repeated-create-dispose").update({"detail": "cycles=3 baseline=0 final=2 elapsedMs=10 resourceOwners=0 serverRunning=false extractedRoot=false tempRoot=false"})),
    ]
    for label, probe, mutate in negatives:
        with tempfile.TemporaryDirectory(prefix=f"markflow-neg-{label}-") as tmp:
            root = Path(tmp)
            _write_all_positive(root)
            spec = DERIVED_RENDERER_SPEC
            data = _synthetic_report(spec)
            mutate(data)
            _write_json(root, spec.rel_path, data)
            _assert_rejected(probe, root, label)

    # Token spoofing, duplicate keys/members, missing build pin, and duplicate hardening IDs.
    with tempfile.TemporaryDirectory(prefix="markflow-neg-tokens-") as tmp:
        root = Path(tmp)
        _write_all_positive(root)
        # Missing expected_ide_build on report probe must fail closed.
        _assert_rejected("native-editing", root, "missing-expected-ide-build", build="")
        # Duplicate JSON members (top-level and nested case object).
        dup_top = root / NO_JCEF_NATIVE_EDITING_SPEC.rel_path
        valid_no_jcef = json.dumps(_synthetic_report(NO_JCEF_NATIVE_EDITING_SPEC))
        dup_top.write_text(valid_no_jcef.replace('"verdict": "PASS"', '"verdict": "FAIL", "verdict": "PASS"', 1), encoding="utf-8")
        _assert_rejected("no-jcef-native-editing", root, "duplicate-json-verdict")
        dup_top.write_text(valid_no_jcef.replace('"outcome": "PASS"', '"outcome": "FAIL", "outcome": "PASS"', 1), encoding="utf-8")
        _assert_rejected("no-jcef-native-editing", root, "duplicate-json-case-outcome")
        dup_top.write_text(valid_no_jcef, encoding="utf-8")
        # Substring spoof: editors=01 instead of editors=0
        data = _synthetic_report(NO_JCEF_NATIVE_EDITING_SPEC)
        _case_by_id(data, "final-native-lifecycle")["detail"] = "editors=01 ownedControllers=0 ownedFileEditors=0"
        _write_json(root, NO_JCEF_NATIVE_EDITING_SPEC.rel_path, data)
        _assert_rejected("no-jcef-native-editing", root, "prefix-spoof-editors-01")
        # Duplicate contradictory token: editors=0 editors=2
        _case_by_id(data, "final-native-lifecycle")["detail"] = "editors=0 editors=2 ownedControllers=0 ownedFileEditors=0"
        _write_json(root, NO_JCEF_NATIVE_EDITING_SPEC.rel_path, data)
        _assert_rejected("no-jcef-native-editing", root, "contradictory-editors")
        # ownedProvider empty/false
        edit = _synthetic_report(NATIVE_EDITING_SPEC)
        _case_by_id(edit, "owned-file-editor-provider-boundary")["detail"] = "ownedProvider= policy=PLACE_BEFORE_DEFAULT_EDITOR legacyBrowserProvider=false"
        _write_json(root, NATIVE_EDITING_SPEC.rel_path, edit)
        _assert_rejected("native-editing", root, "empty-owned-provider")
        # blocked=0 in native-projection parity
        proj_p = _synthetic_report(NATIVE_PROJECTION_PARITY_SPEC)
        _case_by_id(proj_p, "raw-html-hostile-degraded-runtime")["detail"] = "blocked=0 exactSourceFallback=true sourceStable=true"
        _write_json(root, NATIVE_PROJECTION_PARITY_SPEC.rel_path, proj_p)
        _assert_rejected("native-projection", root, "blocked-zero")
        # Duplicate case ID in gesture-hardening.json
        gest = _synthetic_report(IMAGE_GESTURE_SPEC)
        gest["cases"].append(dict(gest["cases"][0]))
        _write_json(root, IMAGE_GESTURE_SPEC.rel_path, gest)
        _assert_rejected("native-image-import", root, "gesture-dup-id")
        # Restore valid gesture fixture before isolating the leak-marker negative control.
        _write_json(root, IMAGE_GESTURE_SPEC.rel_path, _synthetic_report(IMAGE_GESTURE_SPEC))
        # Substring leak=false inside not_leak=false
        img = _synthetic_report(NATIVE_IMAGE_IMPORT_SPEC)
        _case_by_id(img, "final-lifecycle-stability")["detail"] = "editors=2 not_leak=false"
        _write_json(root, NATIVE_IMAGE_IMPORT_SPEC.rel_path, img)
        _assert_rejected("native-image-import", root, "substring-leak-false")
        # Reset image report, check wrong jcefSupported
        _write_json(root, NATIVE_IMAGE_IMPORT_SPEC.rel_path, _synthetic_report(NATIVE_IMAGE_IMPORT_SPEC))
        ndp = _synthetic_report(NATIVE_DERIVED_PRESENTATION_SPEC)
        ndp["jcefSupported"] = False
        _write_json(root, NATIVE_DERIVED_PRESENTATION_SPEC.rel_path, ndp)
        _assert_rejected("native-derived-presentation", root, "wrong-jcef-supported")
        # Malformed JSON & non-dict JSON & symlink
        bad_path = root / NO_JCEF_NATIVE_EDITING_SPEC.rel_path
        bad_path.write_text("[]", encoding="utf-8")
        _assert_rejected("no-jcef-native-editing", root, "non-dict-json")
        bad_path.write_text("{broken", encoding="utf-8")
        _assert_rejected("no-jcef-native-editing", root, "broken-json")
        target = root / "real.json"
        target.write_text(valid_no_jcef, encoding="utf-8")
        bad_path.unlink()
        bad_path.symlink_to(target)
        _assert_rejected("no-jcef-native-editing", root, "symlink-json")

    # Log negative controls: missing, empty, unreadable UTF-8, unsupported rotation, MarkFlow stack (>30 lines) & load fail.
    with tempfile.TemporaryDirectory(prefix="markflow-neg-logs-") as tmp:
        root = Path(tmp)
        _write_all_positive(root)
        log = next((root / ".intellijPlatform").rglob("idea.log"))
        log.unlink()
        _assert_rejected("derived-renderer-logs", root, "missing-log-strict")
        _assert_rejected("no-jcef-logs", root, "missing-no-jcef-log-strict")
        if not validate_probe("no-jcef-logs", root, build, allow_missing_logs=True):
            raise AssertionError("allow_missing_logs=True should accept absent logs")
        log.write_text("", encoding="utf-8")
        _assert_rejected("derived-renderer-logs", root, "empty-derived-log-strict")
        _assert_rejected("no-jcef-logs", root, "empty-no-jcef-log-strict")
        log.write_bytes(b"\xff\xfeinvalid")
        _assert_rejected("derived-renderer-logs", root, "non-utf8-log")
        _assert_rejected("no-jcef-logs", root, "non-utf8-no-jcef-log")
        log.write_text("2026-01-01 INFO ok\n", encoding="utf-8")
        rotated = log.with_name("idea.log.1")
        padding = "".join(f"  at com.intellij.Framework.step{i}(Framework.java:{i})\n" for i in range(35))
        rotated.write_text(
            f"2026-01-01 WARN - {JCEF_SHUTDOWN_MARKER}\n"
            + padding
            + "  at com.algorist.markflow.Foo.bar(Foo.kt:1)\n",
            encoding="utf-8",
        )
        _assert_rejected("derived-renderer-logs", root, "rotated-markflow-shutdown-warning-past-line-30")
        rotated.write_text("2026-01-01 ERROR PluginException in com.algorist.markflow\n", encoding="utf-8")
        _assert_rejected("no-jcef-logs", root, "rotated-no-jcef-class-load-fail")
        rotated.unlink()
        bad_rot = log.with_name("idea.log.bak")
        bad_rot.write_text("junk", encoding="utf-8")
        _assert_rejected("no-jcef-logs", root, "unsupported-rotation")

    print("check-native-probe-evidence self-test passed")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--probe", choices=(
        "derived-renderer", "derived-renderer-logs", "native-derived-presentation",
        "native-editing", "native-host-resources", "native-image-import",
        "native-projection", "no-jcef-native-editing", "no-jcef-logs",
    ))
    parser.add_argument("--root", default=".")
    parser.add_argument("--expected-ide-build")
    parser.add_argument("--allow-missing-logs", action="store_true")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()

    if args.self_test:
        self_test()
        return 0
    if not args.probe:
        parser.error("--probe is required unless --self-test is given")
    if args.probe not in ("derived-renderer-logs", "no-jcef-logs") and not args.expected_ide_build:
        parser.error("--expected-ide-build is required for report probes")

    try:
        output = validate_probe(
            args.probe,
            Path(args.root).resolve(),
            args.expected_ide_build,
            allow_missing_logs=args.allow_missing_logs,
        )
    except EvidenceError as exc:
        print(f"Native evidence validation failed: {exc}", file=sys.stderr)
        return 1
    for line in output:
        print(line)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
