#!/usr/bin/env python3
"""Negative and positive controls for shared canonical package validation."""
import os
from pathlib import Path
import subprocess
import tempfile
from zipfile import ZipFile

SCRIPT = Path(__file__).resolve().with_name("validate-ci-package.sh")


def check_case(case, expected):
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        assets = root / "build/webview/derived-renderer-assets"
        assets.mkdir(parents=True)
        (assets / "core.js").write_bytes(b"x" * (700 * 1024 + 1 if case == "budget" else 10))
        (assets / "elk-test.js").write_bytes(b"x")
        dist = root / "build/distributions"
        dist.mkdir(parents=True)
        jar = root / "plugin.jar"
        with ZipFile(jar, "w") as archive:
            archive.writestr("META-INF/plugin.xml", "<idea-plugin><id>com.algorist.markflow</id></idea-plugin>")
            archive.writestr("webview/derived-renderer.html", "")
            archive.writestr("webview/derived-renderer-assets/core.js", "x")
            if case == "obsolete":
                archive.writestr("webview/obsolete.html", "x")
        if case != "missing":
            with ZipFile(dist / "MarkFlow.zip", "w") as archive:
                archive.write(jar, "MarkFlow/lib/MarkFlow.jar")
        result = subprocess.run(["bash", str(SCRIPT)], cwd=root,
                                env={**os.environ, "GITHUB_OUTPUT": str(root / "output")},
                                capture_output=True, text=True, check=False)
        if (result.returncode == 0) != expected:
            raise SystemExit(f"{case}: unexpected validation result {result.returncode}\n{result.stdout}\n{result.stderr}")
        if expected and (root / "output").read_text() != "filename=MarkFlow\n":
            raise SystemExit("positive control: incorrect artifact output")


for case, expected in (("valid", True), ("budget", False), ("obsolete", False), ("missing", False)):
    check_case(case, expected)
print("canonical package validation: four controls passed")

# Execute the real Build proof step (not a duplicated predicate).
workflow = SCRIPT.parent.parent / "workflows/build.yml"
source = workflow.read_text()
step = source.split("      - name: Require shared canonical package proof\n", 1)[1]
body = step.split("        run: |\n", 1)[1].split("\n\n", 1)[0]
command = "\n".join(line.removeprefix("          ") for line in body.splitlines())
sha = "a" * 40
for status, actual, expected_sha, accepted in (
    ("success", sha, sha, True),
    ("failure", sha, sha, False),
    ("skipped", sha, sha, False),
    ("success", "", sha, False),
    ("success", "b" * 40, sha, False),
    ("success", "", "", False),
):
    result = subprocess.run(["bash", "-c", command], env={
        **os.environ, "STARTER_RESULT": status, "PACKAGE_SHA": actual,
        "EXPECTED_SHA": expected_sha,
    }, capture_output=True, text=True, check=False)
    if (result.returncode == 0) != accepted:
        raise SystemExit(f"shared proof control failed: {status}/{actual}/{expected_sha}")
print("shared package identity: six controls passed")

# Exercise actual workflow platform and dispatch guard bodies.
def workflow_step(path, name):
    source = path.read_text()
    step = source.split(f"      - name: {name}\n", 1)[1]
    body = step.split("        run: |\n", 1)[1].split("\n\n", 1)[0]
    return "\n".join(line.removeprefix("          ") for line in body.splitlines())


# Execute the real producer prefix using a recording Gradle executable.
# This proves routing/arguments, not Gradle's runtime property resolution.
producer = workflow_step(workflow.with_name("starter-driver-e2e.yml"), "Build exact plugin artifact once")
producer_prefix = producer.split("\n\n", 1)[0]
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    gradlew = root / "gradlew"
    gradlew.write_text('#!/bin/bash\nprintf "%s\\n" "${MARKFLOW_EXPECTED_CANONICAL_PLATFORM-unset}" "$@"\n')
    gradlew.chmod(0o755)
    for event, expected in (
        ("pull_request", ["2026.3", "buildPlugin", "--stacktrace"]),
        ("workflow_dispatch", ["unset", "buildPlugin", "-PplatformVersion=2026.3", "--stacktrace"]),
    ):
        env = {**os.environ, "GITHUB_EVENT_NAME": event, "STARTER_PLATFORM_VERSION": "2026.3"}
        env.pop("MARKFLOW_EXPECTED_CANONICAL_PLATFORM", None)
        result = subprocess.run(["bash", "-c", producer_prefix], cwd=root, env=env,
                                capture_output=True, text=True, check=False)
        if result.returncode or result.stdout.splitlines() != expected:
            raise SystemExit(f"package platform routing control failed: {event}: {result.stdout} {result.stderr}")
print("canonical platform routing: two controls passed")

dispatch_command = workflow_step(workflow, "Validate canonical package")
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    validator = root / "workflow-validator.sh"
    validator.write_text("echo workflow-validator\n")
    local = root / ".github/scripts/validate-ci-package.sh"
    for event, path, present, accepted, witness in (
        ("workflow_dispatch", str(validator), True, True, "workflow-validator"),
        ("workflow_dispatch", "", True, False, ""),
        ("workflow_dispatch", str(root / "missing.sh"), True, False, ""),
        ("pull_request", str(validator), True, True, "target-validator"),
        ("workflow_dispatch", str(validator), False, True, "workflow-validator"),
    ):
        if present:
            local.parent.mkdir(parents=True, exist_ok=True)
            local.write_text("echo target-validator\n")
        else:
            local.unlink(missing_ok=True)
        result = subprocess.run(["bash", "-c", dispatch_command], cwd=root,
                                env={**os.environ, "GITHUB_EVENT_NAME": event,
                                     "DISPATCH_VALIDATOR": path},
                                capture_output=True, text=True, check=False)
        if (result.returncode == 0) != accepted or result.stdout.strip() != witness:
            raise SystemExit(f"dispatch validator control failed: {event}/{path}/{present}")
print("dispatch validator selection: five controls passed")
