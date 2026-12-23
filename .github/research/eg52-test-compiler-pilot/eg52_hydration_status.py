#!/usr/bin/env python3
"""Research hydration failure receipt: fixed categories and bounded local reads.

Never prints a log line, exception string, path, environment value, or test name.
Markers are observations in bounded log segments, not attributed root causes.
"""
import json
import os
from pathlib import Path
import re
import stat
import sys
import tempfile

MAX_LOG_BYTES = 512 * 1024
OUTER = ("hydrate-public.log",)
GRADLE = ("hydrate-runtime", "markflow-test-hang", "check.log")
# Safe static vocabulary. Neither matched text nor any regex groups are emitted.
STAGE = {
    "renderer_lts_marker": rb"(?m)^Renderer Node resolved: [0-9]+\.[0-9]+\.[0-9]+ \(lts/\*\)\r?$",
    "root_test_progress_marker": rb"(?m)^MARKFLOW_TEST_(?:START|END) ",
    "gradle_success_marker": rb"(?m)^BUILD SUCCESSFUL in [^\r\n]{1,80}\r?$",
}
FAILURE = {
    "xvfb_error_marker": rb"(?m)^xvfb-run: error:",
    "test_watchdog_marker": rb"(?m)^::error::Gradle :test still active after 8 minutes; fail closed with JVM/process evidence\.\r?$",
    "gradle_failure_summary_marker": rb"(?m)^FAILURE: Build failed with an exception\.\r?$",
    "gradle_failed_terminal_marker": rb"(?m)^BUILD FAILED(?: in [^\r\n]{1,80})?\r?$",
    "java_toolchain_marker": rb"(?im)^[ \t>]*(?:Gradle JVM [^\r\n]{0,120} does not satisfy selected build JDK|Cannot find a Java installation|No matching toolchains found)",
    "dependency_resolution_marker": rb"(?im)^[ \t>]*Could not resolve all (?:files|dependencies|artifacts) for configuration\b",
    "plugin_resolution_marker": rb"(?im)^[ \t>]*Plugin \[[^\r\n]{1,400}\] was not found",
    "network_tls_marker": rb"(?im)^[ \t>]*(?:Caused by: )?(?:java\.net\.(?:UnknownHostException|SocketTimeoutException|ConnectException)|javax\.net\.ssl\.SSLHandshakeException|PKIX path building failed|Connection timed out)",
    "node_lts_index_marker": rb"(?m)^[ \t>]*Official Node release index contains no LTS release\r?$",
    "renderer_provision_task_failed": rb"(?m)^> Task :(?:provisionRendererNode|verifyRendererNode) FAILED[ \t]*\r?$",
    "npm_install_task_failed": rb"(?m)^> Task :npmInstallWebview FAILED[ \t]*\r?$",
    "npm_error_marker": rb"(?im)^npm (?:error|ERR!) (?:code|network|errno)\b",
    "webview_task_failed": rb"(?m)^> Task :(?:buildWebview|testWebviewSource|testWebviewDependencyContract) FAILED[ \t]*\r?$",
    "compiler_task_failed": rb"(?m)^> Task :(?:compileKotlin|compileTestKotlin|compileJava|compileTestJava|compileIntegrationTestKotlin|compileIntegrationTestJava) FAILED[ \t]*\r?$",
    "test_task_failed": rb"(?m)^> Task :(?:test|integrationTest) FAILED[ \t]*\r?$",
}


def bounded_log(root, parts):
    """Return status and at most 512 KiB of whole-line observed log segments."""
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC
    fd = None
    try:
        fd = os.open(root, flags | os.O_DIRECTORY)
        for name in parts[:-1]:
            child = os.open(name, flags | os.O_DIRECTORY, dir_fd=fd)
            os.close(fd)
            fd = child
        log = os.open(parts[-1], flags | os.O_NONBLOCK, dir_fd=fd)
        try:
            info = os.fstat(log)
            if not stat.S_ISREG(info.st_mode):
                return "unsafe_or_nonregular", ()
            if info.st_size <= MAX_LOG_BYTES:
                data = os.pread(log, MAX_LOG_BYTES, 0)
                after = os.fstat(log)
                if len(data) != info.st_size or (after.st_size, after.st_mtime_ns, after.st_ctime_ns) != (info.st_size, info.st_mtime_ns, info.st_ctime_ns):
                    return "changed_during_read", ()
                return "complete", (data,)
            half = MAX_LOG_BYTES // 2
            head = os.pread(log, half, 0)
            tail = os.pread(log, half, info.st_size - half)
            after = os.fstat(log)
            if len(head) != half or len(tail) != half or (after.st_size, after.st_mtime_ns, after.st_ctime_ns) != (info.st_size, info.st_mtime_ns, info.st_ctime_ns):
                return "changed_during_read", ()
            # Drop clipped boundary lines so fragments cannot create false markers.
            head = head.rsplit(b"\n", 1)[0] if b"\n" in head else b""
            tail = tail.split(b"\n", 1)[1] if b"\n" in tail else b""
            return "truncated", (head, tail)
        finally:
            os.close(log)
    except FileNotFoundError:
        return "missing", ()
    except (OSError, ValueError):
        return "unreadable_or_unsafe", ()
    finally:
        if fd is not None:
            os.close(fd)


def collect(root, exit_code, elapsed_seconds):
    if type(exit_code) is not int or not 1 <= exit_code <= 255:
        raise ValueError("invalid status")
    if type(elapsed_seconds) is not int or not 0 <= elapsed_seconds <= 1230:
        raise ValueError("invalid elapsed")
    outer_status, outer = bounded_log(root, OUTER)
    gradle_status, gradle = bounded_log(root, GRADLE)
    segments = outer + gradle
    def observed(patterns):
        return [name for name, pattern in patterns.items()
                if any(re.search(pattern, data) for data in segments)]
    failure = observed(FAILURE)
    exit_class = (
        "timeout_or_signal_status_not_attributed" if exit_code in (124, 137, 143)
        else "command_execution_status_not_attributed" if exit_code in (126, 127)
        else "other_nonzero_status"
    )
    return {
        "receipt": "eg52_hydration_failure_v1",
        "exit_code": exit_code,
        "elapsed_seconds": elapsed_seconds,
        "exit_class": exit_class,
        "outer_log_status": outer_status,
        "gradle_log_status": gradle_status,
        "log_evidence_complete": outer_status == gradle_status == "complete",
        "observed_stage_markers": observed(STAGE),
        "observed_failure_markers": failure,
        "unclassified_failure": not failure,
        "multiple_failure_markers": len(failure) > 1,
        "root_cause": "unverified",
        "verdict": "HOLD",
    }


def selftest():
    with tempfile.TemporaryDirectory(prefix="eg52-hydration-status-test.") as tmp:
        root = Path(tmp)
        outer = root.joinpath(*OUTER)
        inner = root.joinpath(*GRADLE)
        checks = 0
        def check(value, label):
            nonlocal checks
            if not value:
                raise AssertionError(label)
            checks += 1
        result = collect(root, 1, 10)
        check(result["outer_log_status"] == result["gradle_log_status"] == "missing", "missing")
        check(result["unclassified_failure"] and result["verdict"] == "HOLD" and not result["log_evidence_complete"], "unknown remains HOLD")
        inner.parent.mkdir(parents=True)
        outer.write_bytes(b"xvfb-run: error: Xvfb failed to start\n::error::untrusted-private-message\n")
        inner.write_bytes(b"Renderer Node resolved: 26.15.1 (lts/*)\n> Task :npmInstallWebview FAILED\n"
                          b"Could not resolve all files for configuration ':hidden'.\n"
                          b"Caused by: java.net.UnknownHostException: private.example/path\n"
                          b"FAILURE: Build failed with an exception.\nBUILD FAILED in 7s\n"
                          b"MARKFLOW_TEST_START com.example.Secret#private-test-name\n")
        r = collect(root, 1, 10)
        check(set(r["observed_failure_markers"]) == {
            "xvfb_error_marker", "npm_install_task_failed", "dependency_resolution_marker",
            "network_tls_marker", "gradle_failure_summary_marker", "gradle_failed_terminal_marker"}, "multiple")
        check(r["observed_stage_markers"] == ["renderer_lts_marker", "root_test_progress_marker"], "stages")
        check(r["multiple_failure_markers"] and r["log_evidence_complete"], "multiple and complete")
        serialized = json.dumps(r)
        check(not any(s in serialized for s in ("private-message", "private.example", "private-test-name", "hidden", "26.15.1")), "no dynamic text")
        outer.write_bytes(b"> Task :npmInstallWebview FAILED\n> Task :npmInstallWebview FAILED\n")
        inner.write_bytes(b"> Task :npmInstallWebview FAILED\n")
        check(collect(root, 1, 10)["observed_failure_markers"] == ["npm_install_task_failed"], "duplicate dedup")
        outer.write_bytes(b"quoted > Task :test FAILED\nprefix xvfb-run: error: nope\n")
        inner.write_bytes(b"\xffunknown without exact markers\n")
        r = collect(root, 124, 15)
        check(r["unclassified_failure"] and r["exit_class"] == "timeout_or_signal_status_not_attributed", "timeout ambiguous")
        outer.write_bytes(b"::error::Gradle :test still active after 8 minutes; fail closed with JVM/process evidence.\n")
        r = collect(root, 124, 481)
        check(r["observed_failure_markers"] == ["test_watchdog_marker"] and r["root_cause"] == "unverified", "watchdog marker")
        outer.unlink()
        outer.symlink_to(inner)
        check(collect(root, 1, 10)["outer_log_status"] == "unreadable_or_unsafe", "symlink final")
        outer.unlink()
        outer.mkdir()
        check(collect(root, 1, 10)["outer_log_status"] == "unsafe_or_nonregular", "directory")
        outer.rmdir()
        os.mkfifo(outer)
        check(collect(root, 1, 10)["outer_log_status"] == "unsafe_or_nonregular", "fifo no blocking")
        outer.unlink()
        # No synthetic marker may be manufactured at clipped segment boundaries.
        outer.write_bytes(b"> Task :compileKotlin FAILED\n" + b"x" * (MAX_LOG_BYTES + 1024)
                          + b"\n> Task :test FAILED\n")
        r = collect(root, 1, 10)
        check(r["outer_log_status"] == "truncated" and not r["log_evidence_complete"], "bounded")
        check(r["observed_failure_markers"] == ["compiler_task_failed", "test_task_failed"], "bounded head and tail")
        outer.write_bytes(b"x" * (MAX_LOG_BYTES + 20) + b"> Task :test FAILED")
        check(collect(root, 1, 10)["unclassified_failure"], "clipped partial line cannot form marker")
        inner.unlink()
        inner.parent.rmdir()
        inner.parent.symlink_to(root)
        check(collect(root, 1, 10)["gradle_log_status"] == "unreadable_or_unsafe", "symlink ancestor")
        alias = root / "alias"
        alias.symlink_to(root)
        check(collect(alias, 1, 10)["outer_log_status"] == "unreadable_or_unsafe", "symlink root")
        for code, seconds in ((0, 1), (256, 1), (1, -1), (1, 1231)):
            try:
                collect(root, code, seconds)
            except ValueError:
                checks += 1
            else:
                raise AssertionError("invalid numeric input accepted")
        check(collect(root, 127, 0)["exit_class"] == "command_execution_status_not_attributed", "shell status ambiguous")
    print(f"HYDRATION_DIAGNOSTIC_SELFTEST_PASS={checks}")


def main():
    try:
        if sys.argv[1:] == ["--self-test"]:
            selftest()
            return 0
        if len(sys.argv) != 4:
            raise ValueError("invalid arguments")
        print(json.dumps(collect(sys.argv[1], int(sys.argv[2]), int(sys.argv[3])), sort_keys=True))
        return 0
    except Exception:
        # Failure is generic by design, without exception text or traceback.
        print('{"receipt":"eg52_hydration_failure_v1","diagnostic":"unavailable","verdict":"HOLD"}')
        return 2


if __name__ == "__main__":
    sys.exit(main())
