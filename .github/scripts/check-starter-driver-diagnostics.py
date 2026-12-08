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
REQUIRED_SUITES = {
    SHARED_ORDINARY_SUITE,
    "com.algorist.markflow.e2e.MarkFlowStarterDegradedPathTest",
    "com.algorist.markflow.e2e.MarkFlowStarterSplitEditorTest",
    "com.algorist.markflow.e2e.MarkFlowStarterSmokeTest",
    "com.algorist.markflow.e2e.MarkFlowStarterSharedJcefDerivedContentTest",
    "com.algorist.markflow.e2e.MarkFlowStarterDifferentialManifestTest",
    "com.algorist.markflow.e2e.MarkFlowStarterHeadingRobotTest",
    "com.algorist.markflow.e2e.MarkFlowStarterFullProductJourneyTest",
}
MARKFLOW_MARKER = "com.algorist.markflow."
MARKFLOW_FRAME = re.compile(r"(?m)^\s*at\s+com\.algorist\.markflow\.")
LOG_RECORD_START = re.compile(r"^\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2},\d{3}\s+\[")
LIFECYCLE_TOKENS = ("AlreadyDisposedException", "ConcurrentModificationException")


def _read(path: Path) -> str:
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return ""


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


def ordinary_result(root: Path, source_head: str | None, plugin_sha: str | None) -> list[str]:
    lines = _read(root / "shared-result.txt").splitlines()
    if len(lines) != 6 + len(ORDINARY_CLAIMS):
        return ["shared ordinary Markdown result missing or incomplete"]
    expected = (
        r"schema=markflow-starter-shared-ordinary/v1",
        r"source_head=[0-9a-f]{40}",
        r"plugin_sha256=[0-9a-f]{64}",
        r"ide_launch_requests=1",
        r"project_switches=3",
        r"session_returned=true",
    )
    if any(re.fullmatch(pattern, line) is None for pattern, line in zip(expected, lines[:6])):
        return ["shared ordinary Markdown identity or lifecycle mismatch"]
    if source_head is not None and lines[1] != "source_head=" + source_head:
        return ["shared ordinary Markdown source HEAD mismatch"]
    if plugin_sha is not None and lines[2] != "plugin_sha256=" + plugin_sha:
        return ["shared ordinary Markdown plugin digest mismatch"]
    if any(re.fullmatch(r"claim=" + re.escape(claim) + r" elapsed_ms=[0-9]+", line) is None
           for claim, line in zip(ORDINARY_CLAIMS, lines[6:])):
        return ["shared ordinary Markdown claim inventory mismatch"]
    return []


def ordinary_process_evidence(root: Path, *, only_shared: bool) -> tuple[dict, list[str]]:
    """Cross-check the actual Starter launcher and native IDEA lifecycle, not requests."""
    evidence: dict = {
        "starterLaunches": [], "starterExits": [], "ideaEvents": [], "ideaLogs": [],
    }
    reasons: list[str] = []
    try:
        suite = ET.parse(root / "test-results" / f"TEST-{SHARED_ORDINARY_SUITE}.xml").getroot()
        cases = suite.findall("testcase")
        if (suite.get("name") != SHARED_ORDINARY_SUITE or suite.get("tests") != "1"
                or len(cases) != 1 or cases[0].get("name") != ORDINARY_TEST
                or cases[0].get("classname") != SHARED_ORDINARY_SUITE):
            reasons.append("shared ordinary Markdown JUnit test identity mismatch")
        output = suite.findtext("system-out") or ""
    except (ET.ParseError, OSError):
        output = ""
        reasons.append("shared ordinary Markdown process stdout missing")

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
    launcher = "run-ide-" + ORDINARY_CONTEXT
    pid = None
    if len(launches) == len(exits) == 1:
        start_index, start_name, start_pid = launches[0]
        exit_index, exit_name, exit_pid, code = exits[0]
        if (start_name == exit_name == launcher and start_pid == exit_pid
                and code == "0" and start_index < exit_index):
            pid = start_pid
    if pid is None:
        reasons.append("shared ordinary Markdown requires one actual Starter launch and matching normal exit")

    # The workflow starts with a fresh evidence directory, then copies fresh log
    # directories after the run. Count every IDEA log in the dedicated shard;
    # for aggregate diagnostics select only the named cohort's directory.
    logs = [
        path for path in (root / "logs").rglob("idea.log*")
        if path.is_file() and (only_shared or ORDINARY_CONTEXT in path.parts)
    ]
    evidence["ideaLogs"] = sorted(str(path.relative_to(root)) for path in logs)
    directories = {path.parent for path in logs}
    if (len(directories) != 1 or not logs
            or any(ORDINARY_CONTEXT not in path.parts for path in logs)
            or not any(path.name == "idea.log" for path in logs)):
        reasons.append("shared ordinary Markdown requires one fresh cohort IDEA log directory")
    # IDEA rotates idea.log to idea.log.N. Read oldest to newest so a
    # rollover cannot conceal a second launch or satisfy shutdown before start.
    rotations = []
    for path in logs:
        match = re.fullmatch(r"idea\.log(?:\.([1-9]\d*))?", path.name)
        if match is None:
            reasons.append("shared ordinary Markdown unsupported IDEA log rotation")
        else:
            rotations.append((int(match.group(1) or 0), path))
    events = []
    for _, path in sorted(rotations, reverse=True):
        try:
            lines = path.read_text(encoding="utf-8").splitlines()
        except (OSError, UnicodeError):
            reasons.append("shared ordinary Markdown unreadable IDEA log")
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
        reasons.append("shared ordinary Markdown IDEA startup/PID/shutdown does not match the actual Starter process")
    evidence["verified"] = not reasons
    return evidence, reasons


def analyze(root: Path, required_suites: set[str] | None = None, *,
            source_head: str | None = None, plugin_sha: str | None = None) -> dict:
    required_suites = set(REQUIRED_SUITES if required_suites is None else required_suites)
    junit_files = sorted((root / "test-results").glob("TEST-*.xml"))
    discovered = set()
    tests = failures = errors = skipped = 0
    parse_errors: list[str] = []

    for path in junit_files:
        try:
            suite = ET.parse(path).getroot()
        except (ET.ParseError, OSError) as failure:
            parse_errors.append(f"{path}: {failure}")
            continue
        discovered.add(_suite_name(path))
        tests += int(suite.attrib.get("tests", "0"))
        failures += int(suite.attrib.get("failures", "0"))
        errors += int(suite.attrib.get("errors", "0"))
        skipped += int(suite.attrib.get("skipped", "0"))

    missing_suites = sorted(required_suites - discovered)

    error_dirs = sorted(root.glob("logs/**/errors/error-*"))
    captures = []
    markflow_captures = []
    for directory in error_dirs:
        message = _read(directory / "message.txt").strip()
        stacktrace = _read(directory / "stacktrace.txt")
        active_test = _read(directory / "activeTestName.txt").strip()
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

    idea_logs = sorted(root.glob("logs/**/idea.log"))
    correlated = []
    platform_only_lifecycle = []
    markflow_error_windows = []
    markflow_load_failures = []

    for path in idea_logs:
        lines = _read(path).splitlines()
        for record_start, record_lines in _log_records(lines):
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
            "sharedOrdinaryProcess": ordinary_process,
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
    unknown = sorted(requested - (REQUIRED_SUITES | ORDINARY_DIAGNOSTIC_SUITES))
    if unknown:
        parser.error("unknown required suite(s): " + ", ".join(unknown))
    required_suites = requested or set(REQUIRED_SUITES)

    root = Path(args.root).resolve()
    if SHARED_ORDINARY_SUITE in required_suites and not all(
        os.environ.get(name) for name in ("STARTER_SOURCE_SHA", "E2E_PLUGIN_SHA256")
    ):
        parser.error("shared ordinary Markdown gate requires exact source and plugin identity")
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
