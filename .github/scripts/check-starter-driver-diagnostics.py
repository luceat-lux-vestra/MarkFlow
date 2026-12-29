#!/usr/bin/env python3
from __future__ import annotations

import argparse
import json
import os
import re
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

SHARED_ORDINARY_SUITE = "com.algorist.markflow.e2e.MarkFlowStarterSharedOrdinaryMarkdownTest"
ORDINARY_DIAGNOSTIC_SUITES = {
    "com.algorist.markflow.e2e.MarkFlowStarterHardLineBreakTest",
    "com.algorist.markflow.e2e.MarkFlowStarterListIndentTest",
    "com.algorist.markflow.e2e.MarkFlowStarterTableTest",
    "com.algorist.markflow.e2e.MarkFlowStarterTaskListTest",
}
ORDINARY_CLAIMS = ("hard-line-break", "list-indent", "table", "task-list")
ORDINARY_CONTEXT = "markflow-shared-ordinary-markdown"
ORDINARY_TEST = "fourOrdinaryMarkdownProofsShareOneIdeAcrossDistinctProjects()"
# Pinned Starter external-process log and IDEA AppStarter records, observed in
# the real #676 JUnit XML/idea.log. Match the launcher rather than installer,
# git or Java version-check subprocesses. No test-owned launch counter here.
STARTER_PROCESS_START = re.compile(
    r"^\[\d{2}:\d{2}:\d{2}\]:\s+\.\.\. started external process "
    r"`(run-ide-[^`]+)` with process ID = ([1-9]\d*)\s*$"
)
STARTER_PROCESS_EXIT = re.compile(
    r"^\[\d{2}:\d{2}:\d{2}\]:\s+\.\.\. process "
    r"`(run-ide-[^`]+)` \(pid=([1-9]\d*)\) exited on its own with code "
    r"(-?\d+) before the \d+s timeout\.\s*$"
)
APP_STARTER_RECORD = re.compile(
    r"^\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2},\d{3}\s+"
    r"\[\s*\d+\]\s+INFO - #c\.i\.p\.i\.b\.AppStarter - (.*)$"
)
SHARED_CORE_SUITE = "com.algorist.markflow.e2e.MarkFlowStarterSharedCoreSmokeTest"
CORE_DIAGNOSTIC_SUITE = "com.algorist.markflow.e2e.MarkFlowStarterSmokeTest"
CORE_CLAIMS = ("thematic-break", "production-persistence", "reference-definition")
CORE_CONTEXT = "markflow-shared-core-smoke"
CORE_TEST = "threeCoreSmokeProofsShareOneIdeAcrossDistinctProjects()"
HEADING_SUITE = "com.algorist.markflow.e2e.MarkFlowStarterHeadingRobotTest"
HEADING_CONTEXT = "markflow-350-real-os-heading-fold-click"
HEADING_TEST = "realRobotClickRevealsSourceReplacingHeadingAndPreservesAuthoritativeDocument()"
REQUIRED_SUITES = {
    SHARED_ORDINARY_SUITE,
    "com.algorist.markflow.e2e.MarkFlowStarterDegradedPathTest",
    "com.algorist.markflow.e2e.MarkFlowStarterSplitEditorTest",
    SHARED_CORE_SUITE,
    "com.algorist.markflow.e2e.MarkFlowStarterSharedJcefDerivedContentTest",
    "com.algorist.markflow.e2e.MarkFlowStarterDifferentialManifestTest",
    "com.algorist.markflow.e2e.MarkFlowStarterHeadingRobotTest",
    "com.algorist.markflow.e2e.MarkFlowStarterFullProductJourneyTest",
}
MARKFLOW_MARKER = "com.algorist.markflow."
MARKFLOW_FRAME = re.compile(r"(?m)^\s*at\s+com\.algorist\.markflow\.")
LOG_RECORD_START = re.compile(r"^\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2},\d{3}\s+\[")
LIFECYCLE_TOKENS = ("AlreadyDisposedException", "ConcurrentModificationException")
NON_NEG_INT_RE = re.compile(r"0|[1-9]\d*")
ROTATION_NAME_RE = re.compile(r"idea\.log(?:\.([1-9]\d*))?")
HEX40_RE = re.compile(r"[0-9a-f]{40}")
HEX64_RE = re.compile(r"[0-9a-f]{64}")
MAX_ELAPSED_MS = 3_600_000


def _read_strict(path: Path) -> tuple[str | None, str | None]:
    if path.is_symlink() or not path.is_file():
        return None, "missing or not a regular file"
    try:
        return path.read_text(encoding="utf-8"), None
    except (OSError, UnicodeError) as exc:
        return None, str(exc)


def _parse_count(raw: str | None) -> int | None:
    if raw is None or NON_NEG_INT_RE.fullmatch(raw) is None:
        return None
    return int(raw)


def _parse_bounded_elapsed_ms(raw: str) -> bool:
    parsed = _parse_count(raw)
    return parsed is not None and parsed <= MAX_ELAPSED_MS


def _suite_name(path: Path) -> str:
    name = path.name
    if name.startswith("TEST-") and name.endswith(".xml"):
        return name[5:-4]
    return name


def _has_markflow_frame(text: str) -> bool:
    return MARKFLOW_FRAME.search(text) is not None


def _log_records(lines: list[str]) -> list[tuple[int, list[str]]]:
    records: list[tuple[int, list[str]]] = []
    start: int | None = None
    current: list[str] = []

    for index, line in enumerate(lines):
        if LOG_RECORD_START.match(line):
            if current and start is not None:
                records.append((start, current))
            start = index
            current = [line]
        elif current:
            current.append(line)

    if current and start is not None:
        records.append((start, current))
    return records


def ordinary_result(root: Path, source_head: str | None, plugin_sha: str | None, *,
                    result_file: str = "shared-result.txt",
                    claims: tuple[str, ...] = ORDINARY_CLAIMS,
                    schema: str = "markflow-starter-shared-ordinary/v1",
                    label: str = "shared ordinary Markdown") -> list[str]:
    if source_head is not None and HEX40_RE.fullmatch(source_head) is None:
        return [f"{label} invalid source HEAD format"]
    if plugin_sha is not None and HEX64_RE.fullmatch(plugin_sha) is None:
        return [f"{label} invalid plugin digest format"]
    content, err = _read_strict(root / result_file)
    if err is not None or content is None:
        return [f"{label} result missing or unreadable"]
    lines = content.splitlines()
    if len(lines) != 6 + len(claims):
        return [f"{label} result missing or incomplete"]
    expected = (
        r"schema=" + re.escape(schema),
        r"source_head=[0-9a-f]{40}",
        r"plugin_sha256=[0-9a-f]{64}",
        r"ide_launch_requests=1",
        r"project_switches=" + str(len(claims) - 1),
        r"session_returned=true",
    )
    if any(re.fullmatch(pattern, line) is None for pattern, line in zip(expected, lines[:6])):
        return [f"{label} identity or lifecycle mismatch"]
    if source_head is not None and lines[1] != "source_head=" + source_head:
        return [f"{label} source HEAD mismatch"]
    if plugin_sha is not None and lines[2] != "plugin_sha256=" + plugin_sha:
        return [f"{label} plugin digest mismatch"]
    for claim, line in zip(claims, lines[6:]):
        match = re.fullmatch(r"claim=" + re.escape(claim) + r" elapsed_ms=([0-9]+)", line)
        if match is None or not _parse_bounded_elapsed_ms(match.group(1)):
            return [f"{label} claim inventory mismatch"]
    return []


def ordinary_process_evidence(root: Path, *, only_shared: bool,
                              suite_name: str = SHARED_ORDINARY_SUITE,
                              test_name: str = ORDINARY_TEST,
                              context: str = ORDINARY_CONTEXT,
                              label: str = "shared ordinary Markdown") -> tuple[dict, list[str]]:
    """Cross-check the actual Starter launcher and native IDEA lifecycle, not requests."""
    evidence: dict = {
        "starterLaunches": [], "starterExits": [], "ideaEvents": [], "ideaLogs": [],
    }
    reasons: list[str] = []
    try:
        suite = ET.parse(root / "test-results" / f"TEST-{suite_name}.xml").getroot()
        cases = suite.findall("testcase")
        if (suite.get("name") != suite_name or suite.get("tests") != "1"
                or len(cases) != 1 or cases[0].get("name") != test_name
                or cases[0].get("classname") != suite_name):
            reasons.append(f"{label} JUnit test identity mismatch")
        output = suite.findtext("system-out") or ""
    except (ET.ParseError, OSError):
        output = ""
        reasons.append(f"{label} process stdout missing")

    launches = []
    exits = []
    for index, line in enumerate(output.splitlines()):
        if match := STARTER_PROCESS_START.fullmatch(line):
            launches.append((index, *match.groups()))
        if match := STARTER_PROCESS_EXIT.fullmatch(line):
            exits.append((index, *match.groups()))
    evidence["starterLaunches"] = [{"name": name, "pid": pid} for _, name, pid in launches]
    evidence["starterExits"] = [
        {"name": name, "pid": pid, "code": int(code)} for _, name, pid, code in exits
    ]
    launcher = "run-ide-" + context
    pid = None
    if len(launches) == len(exits) == 1:
        start_index, start_name, start_pid = launches[0]
        exit_index, exit_name, exit_pid, code = exits[0]
        if (start_name == exit_name == launcher and start_pid == exit_pid
                and code == "0" and start_index < exit_index):
            pid = start_pid
    if pid is None:
        reasons.append(f"{label} requires one actual Starter launch and matching normal exit")

    # The workflow starts with a fresh evidence directory, then copies fresh log
    # directories after the run. Count every IDEA log in the dedicated shard;
    # for aggregate diagnostics select only the named cohort's directory.
    logs = [
        path for path in (root / "logs").rglob("idea.log*")
        if path.is_file() and (only_shared or context in path.parts)
    ]
    evidence["ideaLogs"] = sorted(str(path.relative_to(root)) for path in logs)
    directories = {path.parent for path in logs}
    if (len(directories) != 1 or not logs
            or any(context not in path.parts for path in logs)
            or not any(path.name == "idea.log" for path in logs)):
        reasons.append(f"{label} requires one fresh cohort IDEA log directory")
    # IDEA rotates idea.log to idea.log.N. Read oldest to newest so a
    # rollover cannot conceal a second launch or satisfy shutdown before start.
    rotations = []
    for path in logs:
        match = re.fullmatch(r"idea\.log(?:\.([1-9]\d*))?", path.name)
        if match is None:
            reasons.append(f"{label} unsupported IDEA log rotation")
        else:
            rotations.append((int(match.group(1) or 0), path))
    events = []
    for _, path in sorted(rotations, reverse=True):
        try:
            lines = path.read_text(encoding="utf-8").splitlines()
        except (OSError, UnicodeError):
            reasons.append(f"{label} unreadable IDEA log")
            continue
        for line in lines:
            match = APP_STARTER_RECORD.fullmatch(line)
            if match is None:
                continue
            message = match.group(1)
            if re.fullmatch(r"-+ IDE STARTED -+", message):
                events.append(("started", None))
            elif match := re.fullmatch(r"PID: ([1-9]\d*)", message):
                events.append(("pid", match.group(1)))
            elif re.fullmatch(r"-+ IDE SHUTDOWN -+", message):
                events.append(("shutdown", None))
    evidence["ideaEvents"] = [{"event": event, "pid": value} for event, value in events]
    if pid is None or events != [("started", None), ("pid", pid), ("shutdown", None)]:
        reasons.append(f"{label} IDEA startup/PID/shutdown does not match the actual Starter process")
    evidence["verified"] = not reasons
    return evidence, reasons


def core_claim_evidence(root: Path) -> list[str]:
    """Cross-check ordered actual claim/switch markers against the result ledger."""
    try:
        suite = ET.parse(root / "test-results" / f"TEST-{SHARED_CORE_SUITE}.xml").getroot()
        output = suite.findtext("system-out") or ""
    except (ET.ParseError, OSError):
        return ["shared Core Smoke claim stdout missing"]
    ledger_content, ledger_err = _read_strict(root / "shared-core-result.txt")
    if ledger_err is not None or ledger_content is None:
        return ["shared Core Smoke claim ledger unreadable"]
    ledger = ledger_content.splitlines()[6:]
    expected = []
    for index, (claim, line) in enumerate(zip(CORE_CLAIMS, ledger)):
        if index:
            expected.append(r"MARKFLOW_CORE_SWITCH claim=" + re.escape(claim) + r" elapsed_ms=([0-9]+)")
        expected.append(r"MARKFLOW_CORE_CLAIM claim=" + re.escape(claim) + r" phase=begin")
        elapsed = re.fullmatch(r"claim=" + re.escape(claim) + r" elapsed_ms=([0-9]+)", line)
        if elapsed is None or not _parse_bounded_elapsed_ms(elapsed.group(1)):
            return ["shared Core Smoke claim ledger invalid"]
        expected.append(r"MARKFLOW_CORE_CLAIM claim=" + re.escape(claim) +
                        r" phase=body-complete elapsed_ms=" + elapsed.group(1))
    lines = output.splitlines()
    launches = [index for index, line in enumerate(lines) if STARTER_PROCESS_START.fullmatch(line)]
    exits = [index for index, line in enumerate(lines) if STARTER_PROCESS_EXIT.fullmatch(line)]
    markers = [(index, line) for index, line in enumerate(lines)
               if line.startswith(("MARKFLOW_CORE_CLAIM", "MARKFLOW_CORE_SWITCH"))]
    if (len(launches) != 1 or len(exits) != 1 or
            any(not launches[0] < index < exits[0] for index, _ in markers)):
        return ["shared Core Smoke markers outside the actual IDE lifecycle"]
    actual = [line for _, line in markers]
    if len(ledger) != len(CORE_CLAIMS) or len(actual) != len(expected):
        return ["shared Core Smoke actual claim/switch markers mismatch"]
    for pattern, line in zip(expected, actual):
        match = re.fullmatch(pattern, line)
        if match is None:
            return ["shared Core Smoke actual claim/switch markers mismatch"]
        if match.groups() and not _parse_bounded_elapsed_ms(match.group(1)):
            return ["shared Core Smoke switch elapsed_ms out of bounds"]
    return []


def core_process_gate(root: Path, required_suites: set[str], discovered: set[str],
                      source_head: str | None, plugin_sha: str | None) -> tuple[dict, list[str]]:
    reasons = ordinary_result(
        root, source_head, plugin_sha, result_file="shared-core-result.txt",
        claims=CORE_CLAIMS, schema="markflow-starter-shared-core/v1", label="shared Core Smoke",
    )
    reasons.extend(core_claim_evidence(root))
    shared, errors = ordinary_process_evidence(
        root, only_shared=False, suite_name=SHARED_CORE_SUITE, test_name=CORE_TEST,
        context=CORE_CONTEXT, label="shared Core Smoke",
    )
    reasons.extend(errors)
    heading = None
    if HEADING_SUITE in required_suites:
        heading, errors = ordinary_process_evidence(
            root, only_shared=False, suite_name=HEADING_SUITE, test_name=HEADING_TEST,
            context=HEADING_CONTEXT, label="independent Heading Robot",
        )
        reasons.extend(errors)
        if (shared["starterLaunches"] and heading["starterLaunches"] and
                shared["starterLaunches"][0]["pid"] == heading["starterLaunches"][0]["pid"]):
            reasons.append("Core Smoke and Heading Robot must use distinct processes")
    if required_suites <= {SHARED_CORE_SUITE, HEADING_SUITE}:
        allowed_logs = set(shared["ideaLogs"]) | (set(heading["ideaLogs"]) if heading else set())
        actual_logs = {str(path.relative_to(root)) for path in (root / "logs").rglob("idea.log*") if path.is_file()}
        if actual_logs != allowed_logs or discovered != required_suites:
            reasons.append("unexpected Core shard IDE log or suite")
    if CORE_DIAGNOSTIC_SUITE in discovered:
        reasons.append("canonical Core Smoke duplicated by isolated diagnostic suite")
    return {"verified": not reasons, "shared": shared, "heading": heading}, reasons


def analyze(root: Path, required_suites: set[str] | None = None, *,
            source_head: str | None = None, plugin_sha: str | None = None) -> dict:
    required_suites = set(REQUIRED_SUITES if required_suites is None else required_suites)
    junit_files = sorted((root / "test-results").glob("TEST-*.xml"))
    discovered = set()
    tests = failures = errors = skipped = 0
    parse_errors: list[str] = []

    for path in junit_files:
        if path.is_symlink() or not path.is_file():
            parse_errors.append(f"{path}: not a regular file")
            continue
        try:
            suite = ET.parse(path).getroot()
        except (ET.ParseError, OSError) as failure:
            parse_errors.append(f"{path}: {failure}")
            continue
        if suite.tag != "testsuite":
            parse_errors.append(f"{path}: unexpected root tag {suite.tag!r}")
            continue
        expected_suite = _suite_name(path)
        actual_suite = suite.attrib.get("name")
        if actual_suite != expected_suite:
            parse_errors.append(f"{path}: suite name mismatch ({actual_suite!r} != {expected_suite!r})")
            continue
        if expected_suite in discovered:
            parse_errors.append(f"{path}: duplicate suite {expected_suite}")
            continue
        suite_tests = _parse_count(suite.attrib.get("tests"))
        suite_failures = _parse_count(suite.attrib.get("failures"))
        suite_errors = _parse_count(suite.attrib.get("errors"))
        suite_skipped = _parse_count(suite.attrib.get("skipped"))
        if suite_tests is None or suite_failures is None or suite_errors is None or suite_skipped is None:
            parse_errors.append(f"{path}: invalid JUnit integer counts")
            continue
        if suite_tests < 1:
            parse_errors.append(f"{path}: suite executed zero tests")
            continue
        cases = suite.findall("testcase")
        if len(cases) != suite_tests:
            parse_errors.append(f"{path}: testcase count mismatch ({len(cases)} != {suite_tests})")
            continue
        if any(
            case.attrib.get("classname") != expected_suite or not (case.attrib.get("name") or "").strip()
            for case in cases
        ):
            parse_errors.append(f"{path}: testcase identity mismatch for suite {expected_suite}")
            continue
        hidden_bad = sum(
            1 for case in cases
            if any(case.find(tag) is not None for tag in ("failure", "error", "skipped"))
        )
        if hidden_bad and (suite_failures + suite_errors + suite_skipped) == 0:
            parse_errors.append(f"{path}: testcase contains failure/error/skipped element with zero header count")
            continue
        discovered.add(expected_suite)
        tests += suite_tests
        failures += suite_failures
        errors += suite_errors
        skipped += suite_skipped

    missing_suites = sorted(required_suites - discovered)

    error_dirs = sorted(root.glob("logs/**/errors/error-*"))
    captures = []
    markflow_captures = []
    unreadable_error_captures: list[str] = []
    for directory in error_dirs:
        msg_raw, msg_err = _read_strict(directory / "message.txt")
        stk_raw, stk_err = _read_strict(directory / "stacktrace.txt")
        act_raw, act_err = _read_strict(directory / "activeTestName.txt")
        if any(err is not None for err in (msg_err, stk_err, act_err)):
            # Only flag unreadable when the file exists or is a symlink; optional capture fields may be absent.
            for fname, ferr in (("message.txt", msg_err), ("stacktrace.txt", stk_err), ("activeTestName.txt", act_err)):
                candidate = directory / fname
                if ferr is not None and (candidate.exists() or candidate.is_symlink()):
                    unreadable_error_captures.append(f"{candidate.relative_to(root)}: {ferr}")
        message = (msg_raw or "").strip()
        stacktrace = stk_raw or ""
        active_test = (act_raw or "").strip()
        combined = f"{message}\n{stacktrace}"
        classification = "markflow" if _has_markflow_frame(combined) else "platform-only"
        entry = {
            "path": str(directory.relative_to(root)),
            "classification": classification,
            "activeTest": active_test,
            "message": message[:500],
        }
        captures.append(entry)
        if classification == "markflow":
            markflow_captures.append(entry)

    all_log_candidates = sorted(
        p for p in root.glob("logs/**/idea.log*") if p.is_file() or p.is_symlink()
    )
    unreadable_logs: list[str] = []
    unsupported_rotations: list[str] = []
    empty_logs: list[str] = []
    logs_by_dir: dict[Path, list[tuple[int, Path]]] = {}
    for candidate in all_log_candidates:
        if candidate.is_symlink():
            unreadable_logs.append(f"{candidate.relative_to(root)}: symlink forbidden")
            continue
        rot_match = ROTATION_NAME_RE.fullmatch(candidate.name)
        if rot_match is None:
            unsupported_rotations.append(str(candidate.relative_to(root)))
            continue
        logs_by_dir.setdefault(candidate.parent, []).append((int(rot_match.group(1) or 0), candidate))

    missing_primary_logs = [
        str(directory.relative_to(root))
        for directory, entries in sorted(logs_by_dir.items())
        if not any(index == 0 for index, _ in entries)
    ]
    idea_logs: list[Path] = []
    for directory in sorted(logs_by_dir):
        for _, path in sorted(logs_by_dir[directory], reverse=True):
            idea_logs.append(path)

    correlated = []
    platform_only_lifecycle = []
    markflow_error_windows = []
    markflow_load_failures = []

    for path in idea_logs:
        raw, err = _read_strict(path)
        if err is not None or raw is None:
            unreadable_logs.append(f"{path.relative_to(root)}: {err}")
            continue
        lines = raw.splitlines()
        records = _log_records(lines)
        if not records:
            empty_logs.append(str(path.relative_to(root)))
            continue
        for record_start, record_lines in records:
            headline = record_lines[0]
            record = "\n".join(record_lines)

            for token in LIFECYCLE_TOKENS:
                for offset, line in enumerate(record_lines):
                    if token not in line:
                        continue
                    item = {
                        "path": str(path.relative_to(root)),
                        "line": record_start + offset + 1,
                        "token": token,
                    }
                    if _has_markflow_frame(record):
                        correlated.append(item)
                    else:
                        platform_only_lifecycle.append(item)

            load_line = next(
                (
                    (offset, line)
                    for offset, line in enumerate(record_lines)
                    if "PluginException" in line or "Cannot load" in line or "NoClassDefFoundError" in line
                ),
                None,
            )
            if load_line is not None and (_has_markflow_frame(record) or MARKFLOW_MARKER in record):
                offset, line = load_line
                markflow_load_failures.append(
                    {
                        "path": str(path.relative_to(root)),
                        "line": record_start + offset + 1,
                        "headline": line[:500],
                    }
                )

            if (" ERROR " in headline or " SEVERE " in headline) and _has_markflow_frame(record):
                markflow_error_windows.append(
                    {
                        "path": str(path.relative_to(root)),
                        "line": record_start + 1,
                        "headline": headline[:500],
                    }
                )

    reasons = []
    ordinary_process = None
    if SHARED_ORDINARY_SUITE in required_suites:
        reasons.extend(ordinary_result(root, source_head, plugin_sha))
        ordinary_process, process_reasons = ordinary_process_evidence(
            root, only_shared=required_suites == {SHARED_ORDINARY_SUITE},
        )
        reasons.extend(process_reasons)
        if discovered & ORDINARY_DIAGNOSTIC_SUITES:
            reasons.append("canonical ordinary proof duplicated by isolated diagnostic suite")
    if {SHARED_CORE_SUITE, CORE_DIAGNOSTIC_SUITE} <= discovered:
        reasons.append("mixed canonical and isolated Core Smoke suite evidence")
    core_process = None
    if SHARED_CORE_SUITE in required_suites:
        core_process, core_reasons = core_process_gate(root, required_suites, discovered, source_head, plugin_sha)
        reasons.extend(core_reasons)
    if parse_errors:
        reasons.append("JUnit XML parse failure")
    if not junit_files:
        reasons.append("Starter/Driver JUnit evidence missing")
    if missing_suites:
        reasons.append("required Starter/Driver suite missing")
    if failures or errors or skipped:
        reasons.append("Starter/Driver suite not fully passing")
    if not idea_logs:
        reasons.append("IDE logs missing")
    if missing_primary_logs:
        reasons.append("primary idea.log missing")
    if unsupported_rotations:
        reasons.append("unsupported IDE log rotation")
    if unreadable_logs:
        reasons.append("unreadable IDE log")
    if empty_logs:
        reasons.append("IDE log contains no parsed records")
    if unreadable_error_captures:
        reasons.append("unreadable IDE error capture")
    if markflow_captures:
        reasons.append("IDE error capture contains MarkFlow frame")
    if correlated:
        reasons.append("lifecycle exception correlates with MarkFlow frame")
    if markflow_load_failures:
        reasons.append("plugin/class loading failure correlates with MarkFlow frame")
    if markflow_error_windows:
        reasons.append("IDE ERROR/SEVERE window correlates with MarkFlow frame")

    return {
        "schemaVersion": 1,
        "verdict": "PASS" if not reasons else "FAIL",
        "reasons": reasons,
        "junit": {
            "files": len(junit_files),
            "requiredSuites": sorted(required_suites),
            "discoveredSuites": sorted(discovered),
            "missingSuites": missing_suites,
            "tests": tests,
            "failures": failures,
            "errors": errors,
            "skipped": skipped,
            "parseErrors": parse_errors,
        },
        "ide": {
            "ideaLogs": len(idea_logs),
            "unreadableLogs": unreadable_logs,
            "unsupportedRotations": unsupported_rotations,
            "emptyLogs": empty_logs,
            "unreadableErrorCaptures": unreadable_error_captures,
            "sharedOrdinaryProcess": ordinary_process,
            "sharedCoreProcess": core_process,
            "errorCaptures": len(captures),
            "markflowErrorCaptures": len(markflow_captures),
            "platformOnlyErrorCaptures": len(captures) - len(markflow_captures),
            "markflowLifecycleExceptions": correlated,
            "platformOnlyLifecycleExceptions": platform_only_lifecycle,
            "markflowLoadFailures": markflow_load_failures,
            "markflowErrorWindows": markflow_error_windows,
            "captures": captures,
        },
    }


def _write_required_suites(
    root: Path,
    *,
    required_suites: set[str] | None = None,
    skipped_suite: str | None = None,
) -> None:
    required_suites = set(REQUIRED_SUITES if required_suites is None else required_suites)
    if SHARED_ORDINARY_SUITE in required_suites:
        # Self-test fixture only: production evidence is written by the actual IDE test.
        (root / "shared-result.txt").write_text("\n".join([
            "schema=markflow-starter-shared-ordinary/v1",
            "source_head=" + "a" * 40,
            "plugin_sha256=" + "b" * 64,
            "ide_launch_requests=1",
            "project_switches=3",
            "session_returned=true",
            *(f"claim={claim} elapsed_ms=1" for claim in ORDINARY_CLAIMS),
        ]) + "\n", encoding="utf-8")
    if SHARED_CORE_SUITE in required_suites:
        (root / "shared-core-result.txt").write_text("\n".join([
            "schema=markflow-starter-shared-core/v1",
            "source_head=" + "a" * 40, "plugin_sha256=" + "b" * 64,
            "ide_launch_requests=1", "project_switches=2", "session_returned=true",
            *(f"claim={claim} elapsed_ms=1" for claim in CORE_CLAIMS),
        ]) + "\n", encoding="utf-8")
    result_dir = root / "test-results"
    result_dir.mkdir(parents=True, exist_ok=True)
    for suite in required_suites:
        skipped = "1" if suite == skipped_suite else "0"
        xml = ET.Element("testsuite", name=suite, tests="1", failures="0", errors="0", skipped=skipped)
        if suite == SHARED_ORDINARY_SUITE:
            ET.SubElement(xml, "testcase", name=ORDINARY_TEST, classname=suite)
            ET.SubElement(xml, "system-out").text = (
                "[06:00:00]:   ... started external process `run-ide-" + ORDINARY_CONTEXT +
                "` with process ID = 1234\n"
                "[06:00:01]:    ... process `run-ide-" + ORDINARY_CONTEXT +
                "` (pid=1234) exited on its own with code 0 before the 720s timeout.\n"
            )
            log_dir = root / "logs/out/ide-tests" / ORDINARY_CONTEXT / "log"
            log_dir.mkdir(parents=True, exist_ok=True)
            (log_dir / "idea.log").write_text(
                "2026-01-01 06:00:00,000 [      1] INFO - #c.i.p.i.b.AppStarter - --- IDE STARTED ---\n"
                "2026-01-01 06:00:00,001 [      2] INFO - #c.i.p.i.b.AppStarter - PID: 1234\n"
                "2026-01-01 06:00:01,000 [   1001] INFO - #c.i.p.i.b.AppStarter - --- IDE SHUTDOWN ---\n",
                encoding="utf-8",
            )
        elif suite in {SHARED_CORE_SUITE, HEADING_SUITE}:
            context, test_name, pid = (
                (CORE_CONTEXT, CORE_TEST, "2345") if suite == SHARED_CORE_SUITE else
                (HEADING_CONTEXT, HEADING_TEST, "3456")
            )
            ET.SubElement(xml, "testcase", name=test_name, classname=suite)
            markers = []
            if suite == SHARED_CORE_SUITE:
                for index, claim in enumerate(CORE_CLAIMS):
                    if index:
                        markers.append(f"MARKFLOW_CORE_SWITCH claim={claim} elapsed_ms=1\n")
                    markers.extend([f"MARKFLOW_CORE_CLAIM claim={claim} phase=begin\n",
                                    f"MARKFLOW_CORE_CLAIM claim={claim} phase=body-complete elapsed_ms=1\n"])
            ET.SubElement(xml, "system-out").text = (
                f"[06:00:00]:   ... started external process `run-ide-{context}` with process ID = {pid}\n"
                + "".join(markers) +
                f"[06:00:01]:    ... process `run-ide-{context}` (pid={pid}) exited on its own with code 0 before the 720s timeout.\n"
            )
            log_dir = root / "logs/out/ide-tests" / context / "log"
            log_dir.mkdir(parents=True, exist_ok=True)
            (log_dir / "idea.log").write_text(
                "2026-01-01 06:00:00,000 [      1] INFO - #c.i.p.i.b.AppStarter - --- IDE STARTED ---\n"
                f"2026-01-01 06:00:00,001 [      2] INFO - #c.i.p.i.b.AppStarter - PID: {pid}\n"
                "2026-01-01 06:00:01,000 [   1001] INFO - #c.i.p.i.b.AppStarter - --- IDE SHUTDOWN ---\n",
                encoding="utf-8",
            )
        else:
            ET.SubElement(xml, "testcase", name="syntheticCase()", classname=suite)
        ET.ElementTree(xml).write(result_dir / f"TEST-{suite}.xml", encoding="utf-8")


def _write_platform_log(root: Path) -> Path:
    log_dir = root / "logs/out/ide-tests/IU-fixture/log"
    log_dir.mkdir(parents=True, exist_ok=True)
    log = log_dir / "idea.log"
    log.write_text(
        "2026-01-01 00:00:00,000 [      1] ERROR - #platform - platform failure\n"
        "java.util.ConcurrentModificationException\n"
        "at com.intellij.ui.tree.StructureTreeModel.invalidate(StructureTreeModel.java:1)\n",
        encoding="utf-8",
    )
    return log


def self_test() -> None:
    with tempfile.TemporaryDirectory(prefix="markflow-starter-diagnostics-") as temp:
        root = Path(temp)
        _write_required_suites(root)
        log = _write_platform_log(root)

        baseline = analyze(root)
        assert baseline["verdict"] == "PASS", baseline
        assert len(baseline["ide"]["platformOnlyLifecycleExceptions"]) == 1, baseline

        log.write_text(
            "2026-01-01 00:00:00,000 [      1] ERROR - #platform - platform failure\n"
            "java.util.ConcurrentModificationException\n"
            "at com.intellij.ui.tree.StructureTreeModel.invalidate(StructureTreeModel.java:1)\n"
            "2026-01-01 00:00:00,001 [      2] WARN - #com.algorist.markflow.lifecycle - optional renderer unavailable\n"
            "java.lang.IllegalStateException\n"
            "at com.algorist.markflow.editor.native.NativePresentationController.refresh(NativePresentationController.kt:1)\n",
            encoding="utf-8",
        )
        adjacent_markflow_log = analyze(root)
        assert adjacent_markflow_log["verdict"] == "PASS", adjacent_markflow_log

        log.write_text(
            "2026-01-01 00:00:00,000 [      1] ERROR - #MarkFlow - MarkFlow failure\n"
            "java.lang.IllegalStateException\n"
            "at com.algorist.markflow.editor.native.NativePresentationController.refresh(NativePresentationController.kt:1)\n",
            encoding="utf-8",
        )
        markflow_failure = analyze(root)
        assert markflow_failure["verdict"] == "FAIL", markflow_failure
        assert markflow_failure["ide"]["markflowErrorWindows"], markflow_failure

    with tempfile.TemporaryDirectory(prefix="markflow-starter-diagnostics-shard-") as temp:
        root = Path(temp)
        shard = {"com.algorist.markflow.e2e.MarkFlowStarterFullProductJourneyTest"}
        _write_required_suites(root, required_suites=shard)
        _write_platform_log(root)
        shard_result = analyze(root, required_suites=shard)
        assert shard_result["verdict"] == "PASS", shard_result
        full_result = analyze(root)
        assert full_result["verdict"] == "FAIL", full_result
        assert full_result["junit"]["missingSuites"], full_result

    with tempfile.TemporaryDirectory(prefix="markflow-starter-diagnostics-missing-") as temp:
        root = Path(temp)
        _write_required_suites(root)
        _write_platform_log(root)
        missing = root / "test-results" / f"TEST-{sorted(REQUIRED_SUITES)[0]}.xml"
        missing.unlink()
        result = analyze(root)
        assert result["verdict"] == "FAIL", result
        assert result["junit"]["missingSuites"], result

    # The exact OS Robot heading proof must be non-optional; a missing test XML
    # must never be interpreted as a passing derived-content Starter shard.
    with tempfile.TemporaryDirectory(prefix="markflow-starter-diagnostics-heading-robot-") as temp:
        root = Path(temp)
        _write_required_suites(root)
        _write_platform_log(root)
        robot_suite = "com.algorist.markflow.e2e.MarkFlowStarterHeadingRobotTest"
        (root / "test-results" / f"TEST-{robot_suite}.xml").unlink()
        result = analyze(root)
        assert result["verdict"] == "FAIL", result
        assert robot_suite in result["junit"]["missingSuites"], result

    with tempfile.TemporaryDirectory(prefix="markflow-starter-diagnostics-skip-") as temp:
        root = Path(temp)
        skipped_suite = sorted(REQUIRED_SUITES)[0]
        _write_required_suites(root, skipped_suite=skipped_suite)
        _write_platform_log(root)
        result = analyze(root)
        assert result["verdict"] == "FAIL", result
        assert result["junit"]["skipped"] == 1, result

    with tempfile.TemporaryDirectory(prefix="markflow-ordinary-claims-") as temp:
        root = Path(temp)
        required = {SHARED_ORDINARY_SUITE}
        _write_required_suites(root, required_suites=required)
        result = root / "shared-result.txt"
        correct = result.read_text(encoding="utf-8")
        assert analyze(root, required, source_head="a" * 40, plugin_sha="b" * 64)["verdict"] == "PASS"
        assert analyze(root, required, source_head="c" * 40)["verdict"] == "FAIL"
        assert analyze(root, required, plugin_sha="c" * 64)["verdict"] == "FAIL"
        for altered in (correct.replace("project_switches=3", "project_switches=2"),
                        correct.replace("ide_launch_requests=1", "ide_launch_requests=2"),
                        correct.replace("session_returned=true", "session_returned=false"),
                        correct.replace("claim=task-list", "claim=table"),
                        correct.rsplit("claim=task-list", 1)[0]):
            result.write_text(altered, encoding="utf-8")
            assert analyze(root, required)["verdict"] == "FAIL"
        result.unlink()
        assert analyze(root, required)["verdict"] == "FAIL"
        result.write_text(correct, encoding="utf-8")
        xml = root / "test-results" / f"TEST-{SHARED_ORDINARY_SUITE}.xml"
        xml_correct = xml.read_text(encoding="utf-8")
        log = next((root / "logs").rglob("idea.log"))
        log_correct = log.read_text(encoding="utf-8")
        for altered_xml in (
            xml_correct.replace("with process ID = 1234", "with process ID = 9876"),
            xml_correct.replace("exited on its own with code 0", "exited on its own with code 1"),
            xml_correct.replace("exited on its own", "was killed"),
            xml_correct.replace("started external process", "requested external process"),
            xml_correct.replace(ORDINARY_TEST, "wrongTest()"),
            xml_correct.replace("run-ide-" + ORDINARY_CONTEXT, "run-ide-unexpected"),
            xml_correct.replace("</system-out>", xml_correct.split("<system-out>", 1)[1].split("</system-out>", 1)[0] + "</system-out>"),
        ):
            xml.write_text(altered_xml, encoding="utf-8")
            rejected = analyze(root, required)
            assert rejected["verdict"] == "FAIL" and not rejected["ide"]["sharedOrdinaryProcess"]["verified"], rejected
        xml.write_text(xml_correct, encoding="utf-8")
        for altered_log in (
            log_correct.replace("IDE STARTED", "IDE REQUESTED"),
            log_correct.replace("PID: 1234", "PID: 9876"),
            log_correct.replace("IDE SHUTDOWN", "IDE STILL RUNNING"),
            log_correct + log_correct,
        ):
            log.write_text(altered_log, encoding="utf-8")
            rejected = analyze(root, required)
            assert rejected["verdict"] == "FAIL" and not rejected["ide"]["sharedOrdinaryProcess"]["verified"], rejected
        # A normal rotation passes; a hidden duplicate launch in rotation does not.
        rotated = log.with_name("idea.log.1")
        first, *rest = log_correct.splitlines(keepends=True)
        rotated.write_text(first, encoding="utf-8")
        log.write_text("".join(rest), encoding="utf-8")
        assert analyze(root, required)["verdict"] == "PASS"
        rotated.write_text(log_correct + first, encoding="utf-8")
        assert analyze(root, required)["verdict"] == "FAIL"
        rotated.unlink()
        log.write_text(log_correct, encoding="utf-8")
        invalid_rotation = log.with_name("idea.log.1.gz")
        invalid_rotation.write_bytes(b"unreadable rotation")
        assert analyze(root, required)["verdict"] == "FAIL"
        invalid_rotation.unlink()
        extra = _write_platform_log(root)
        assert analyze(root, required)["verdict"] == "FAIL"
        extra.unlink()
        assert analyze(root, required)["verdict"] == "PASS"
        isolated = {next(iter(ORDINARY_DIAGNOSTIC_SUITES))}
        _write_required_suites(root, required_suites=isolated)
        assert analyze(root, isolated)["verdict"] == "PASS"
        result.write_text(correct, encoding="utf-8")
        assert analyze(root, required)["verdict"] == "FAIL"

    with tempfile.TemporaryDirectory(prefix="markflow-core-claims-") as temp:
        root = Path(temp)
        required = {SHARED_CORE_SUITE, HEADING_SUITE}
        _write_required_suites(root, required_suites=required)
        result = root / "shared-core-result.txt"
        original = result.read_text(encoding="utf-8")
        assert analyze(root, required, source_head="a"*40, plugin_sha="b"*64)["verdict"] == "PASS"
        assert analyze(root, required, source_head="c"*40)["verdict"] == "FAIL"
        assert analyze(root, required, plugin_sha="c"*64)["verdict"] == "FAIL"
        for altered in (original.replace("project_switches=2", "project_switches=1"),
                        original.replace("session_returned=true", "session_returned=false"),
                        original.replace("claim=reference-definition", "claim=thematic-break"),
                        original.replace("claim=production-persistence", "claim=reference-definition", 1),
                        original.rsplit("claim=reference-definition", 1)[0]):
            result.write_text(altered, encoding="utf-8")
            assert analyze(root, required)["verdict"] == "FAIL"
        result.unlink()
        assert analyze(root, required)["verdict"] == "FAIL"
        result.write_text(original, encoding="utf-8")
        xml = root / "test-results" / f"TEST-{SHARED_CORE_SUITE}.xml"
        original_xml = xml.read_text(encoding="utf-8")
        for altered in (original_xml.replace("with process ID = 2345", "with process ID = 9876"),
                        original_xml.replace("code 0 before", "code 1 before"),
                        original_xml.replace("exited on its own", "was killed"),
                        original_xml.replace(CORE_TEST, "wrongTest()"),
                        original_xml.replace("MARKFLOW_CORE_SWITCH claim=production-persistence", "MARKFLOW_CORE_SWITCH claim=reference-definition"),
                        original_xml.replace("MARKFLOW_CORE_SWITCH claim=production-persistence elapsed_ms=1", "MARKFLOW_CORE_SWITCH claim=production-persistence elapsed_ms=99999999"),
                        original_xml.replace("phase=body-complete elapsed_ms=1", "phase=body-complete elapsed_ms=2", 1),
                        original_xml.replace("</system-out>", original_xml.split("<system-out>", 1)[1].split("</system-out>", 1)[0] + "</system-out>")):
            xml.write_text(altered, encoding="utf-8")
            assert analyze(root, required)["verdict"] == "FAIL"
        xml.write_text(original_xml, encoding="utf-8")
        for context, pid in ((CORE_CONTEXT, "2345"), (HEADING_CONTEXT, "3456")):
            log = next(path for path in (root / "logs").rglob("idea.log") if context in path.parts)
            original_log = log.read_text(encoding="utf-8")
            for altered in (original_log.replace("PID: " + pid, "PID: 9876"),
                            original_log.replace("IDE SHUTDOWN", "IDE STILL RUNNING"),
                            original_log + original_log):
                log.write_text(altered, encoding="utf-8")
                assert analyze(root, required)["verdict"] == "FAIL"
            log.write_text(original_log, encoding="utf-8")
        extra = _write_platform_log(root)
        assert analyze(root, required)["verdict"] == "FAIL"
        extra.unlink()
        assert analyze(root, required)["verdict"] == "PASS"
        _write_required_suites(root, required_suites={CORE_DIAGNOSTIC_SUITE})
        assert analyze(root, required)["verdict"] == "FAIL"
        isolated_request = analyze(root, {CORE_DIAGNOSTIC_SUITE})
        assert isolated_request["verdict"] == "FAIL", isolated_request
        assert "mixed canonical and isolated Core Smoke suite evidence" in isolated_request["reasons"]

    with tempfile.TemporaryDirectory(prefix="markflow-core-targeted-") as temp:
        root = Path(temp)
        required = {SHARED_CORE_SUITE}
        _write_required_suites(root, required_suites=required)
        assert analyze(root, required)["verdict"] == "PASS"
        assert analyze(root, {SHARED_CORE_SUITE, HEADING_SUITE})["verdict"] == "FAIL"
    with tempfile.TemporaryDirectory(prefix="markflow-core-isolated-") as temp:
        root = Path(temp)
        required = {CORE_DIAGNOSTIC_SUITE}
        _write_required_suites(root, required_suites=required)
        _write_platform_log(root)
        assert analyze(root, required)["verdict"] == "PASS"

    # #738 typed JUnit XML, empty/unreadable/rotated logs, and error capture negative controls.
    with tempfile.TemporaryDirectory(prefix="markflow-starter-typed-negatives-") as temp:
        root = Path(temp)
        shard = {"com.algorist.markflow.e2e.MarkFlowStarterFullProductJourneyTest"}
        _write_required_suites(root, required_suites=shard)
        log = _write_platform_log(root)
        xml_path = root / "test-results" / f"TEST-{next(iter(shard))}.xml"
        valid_xml = xml_path.read_text(encoding="utf-8")
        valid_log = log.read_text(encoding="utf-8")

        for label, bad_xml in (
            ("wrong-root", "<testsuites name='x'/>"),
            ("suite-name-mismatch", valid_xml.replace(f'name="{next(iter(shard))}"', 'name="wrong.Suite"', 1)),
            ("zero-tests", valid_xml.replace('tests="1"', 'tests="0"')),
            ("negative-tests", valid_xml.replace('tests="1"', 'tests="-1"')),
            ("negative-failures", valid_xml.replace('failures="0"', 'failures="-1"')),
            ("alpha-tests", valid_xml.replace('tests="1"', 'tests="abc"')),
            ("testcase-count-mismatch", valid_xml.replace('tests="1"', 'tests="2"')),
            ("testcase-classname-mismatch", valid_xml.replace(f'classname="{next(iter(shard))}"', 'classname="other.Suite"', 1)),
            ("testcase-empty-name", valid_xml.replace('name="syntheticCase()"', 'name=""', 1)),
        ):
            xml_path.write_text(bad_xml, encoding="utf-8")
            bad = analyze(root, required_suites=shard)
            assert bad["verdict"] == "FAIL", f"{label} unexpectedly passed: {bad}"
        # Explicit hidden <error> and <skipped> testcase child checks.
        for child_tag in ("failure", "error", "skipped"):
            hidden = f'<testsuite name="{next(iter(shard))}" tests="1" failures="0" errors="0" skipped="0"><testcase name="t()" classname="{next(iter(shard))}"><{child_tag}/></testcase></testsuite>'
            xml_path.write_text(hidden, encoding="utf-8")
            assert analyze(root, required_suites=shard)["verdict"] == "FAIL", f"hidden {child_tag} passed"
        xml_path.write_text(valid_xml, encoding="utf-8")
        assert analyze(root, required_suites=shard)["verdict"] == "PASS"

        # Empty 0-byte idea.log must fail closed.
        log.write_text("", encoding="utf-8")
        assert analyze(root, required_suites=shard)["verdict"] == "FAIL"
        # Non-UTF-8 idea.log must fail closed.
        log.write_bytes(b"\xff\xfeinvalid")
        assert analyze(root, required_suites=shard)["verdict"] == "FAIL"
        log.write_text(valid_log, encoding="utf-8")

        # Rotated idea.log.1 containing MarkFlow ERROR / PluginException must fail closed.
        rotated = log.with_name("idea.log.1")
        rotated.write_text(
            "2026-01-01 00:00:00,000 [      1] ERROR - #MarkFlow - MarkFlow rotated failure\n"
            "java.lang.IllegalStateException\n"
            "at com.algorist.markflow.editor.native.NativePresentationController.refresh(NativePresentationController.kt:1)\n",
            encoding="utf-8",
        )
        assert analyze(root, required_suites=shard)["verdict"] == "FAIL"
        rotated.unlink()

        # Unsupported rotation filename must fail closed.
        unsupported = log.with_name("idea.log.bak")
        unsupported.write_text(valid_log, encoding="utf-8")
        assert analyze(root, required_suites=shard)["verdict"] == "FAIL"
        unsupported.unlink()

        # Unreadable error capture file must fail closed.
        err_dir = log.parent / "errors" / "error-1"
        err_dir.mkdir(parents=True, exist_ok=True)
        (err_dir / "stacktrace.txt").write_bytes(b"\xff\xfeinvalid")
        assert analyze(root, required_suites=shard)["verdict"] == "FAIL"

    print("starter-driver diagnostics self-test passed")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--output")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument(
        "--required-suite",
        action="append",
        default=[],
        help="Require only this fully-qualified JUnit suite; repeat for a shard. Defaults to the full maintained set.",
    )
    args = parser.parse_args()

    if args.self_test:
        self_test()
        return 0

    requested = set(args.required_suite)
    unknown = sorted(requested - (REQUIRED_SUITES | ORDINARY_DIAGNOSTIC_SUITES | {CORE_DIAGNOSTIC_SUITE}))
    if unknown:
        parser.error("unknown required suite(s): " + ", ".join(unknown))
    required_suites = requested or set(REQUIRED_SUITES)

    root = Path(args.root).resolve()
    if required_suites & {SHARED_ORDINARY_SUITE, SHARED_CORE_SUITE} and not all(
        os.environ.get(name) for name in ("STARTER_SOURCE_SHA", "E2E_PLUGIN_SHA256")
    ):
        parser.error("shared Starter cohort gate requires exact source and plugin identity")
    result = analyze(root, required_suites=required_suites,
                     source_head=os.environ.get("STARTER_SOURCE_SHA"),
                     plugin_sha=os.environ.get("E2E_PLUGIN_SHA256"))
    payload = json.dumps(result, indent=2, sort_keys=True)
    if args.output:
        output = Path(args.output)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(payload + "\n", encoding="utf-8")
    print(payload)

    if result["verdict"] != "PASS":
        print("Starter/Driver diagnostics gate failed: " + "; ".join(result["reasons"]), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
