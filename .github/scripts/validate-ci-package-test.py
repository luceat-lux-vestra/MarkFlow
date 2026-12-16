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

# Exercise real workflow bodies, not copied predicates.
workflow = SCRIPT.parent.parent / "workflows/build.yml"
native_workflow = workflow.with_name("native-runtime-evidence.yml")
starter_workflow = workflow.with_name("starter-driver-e2e.yml")


def workflow_step(path, name):
    source = path.read_text()
    step = source.split(f"      - name: {name}\n", 1)[1]
    body = step.split("        run: |\n", 1)[1]
    lines = []
    for line in body.splitlines():
        if line and not line.startswith("          "):
            break
        lines.append(line.removeprefix("          "))
    return "\n".join(lines).rstrip()


# Exercise actual producer shell and SDK resolution helper. This is not a
# substitute for the real Gradle provider check.
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    helper = root / ".github/scripts/runtime-package.py"
    helper.parent.mkdir(parents=True)
    helper.write_bytes(SCRIPT.with_name("runtime-package.py").read_bytes())
    (root / "gradle.properties").write_text("platformVersion=2099.1\n")
    env = {**os.environ, "GITHUB_OUTPUT": str(root / "output"), "GITHUB_ENV": str(root / "env")}
    producer = workflow_step(workflow, "Resolve primary runtime package SDK")
    result = subprocess.run(["bash", "-c", producer], cwd=root, env=env,
                            capture_output=True, text=True, check=False)
    if (result.returncode or (root / "output").read_text() != "platform=2099.1\n"
            or (root / "env").read_text() != "MARKFLOW_EXPECTED_CANONICAL_PLATFORM=2099.1\n"):
        raise SystemExit(f"canonical producer platform resolution failed: {result.stdout} {result.stderr}")
    (root / "gradle.properties").write_text("otherProperty=2099.1\n")
    result = subprocess.run(["bash", "-c", producer], cwd=root, env=env,
                            capture_output=True, text=True, check=False)
    if result.returncode == 0:
        raise SystemExit("canonical producer accepted missing SDK property")
print("canonical producer platform resolution: two controls passed")

native_guard = workflow_step(native_workflow, "Require canonical package when primary probes are routed")
for package_id, platform, accepted in (
    ("123", "2026.3", True),
    ("", "2026.3", False),
    ("abc", "2026.3", False),
    ("0", "2026.3", False),
    ("123", "", False),
    ("123", "invalid", False),
):
    result = subprocess.run(["bash", "-c", native_guard], env={
        **os.environ, "PRIMARY_ID": package_id, "PRIMARY_PLATFORM": platform,
    }, capture_output=True, text=True, check=False)
    if (result.returncode == 0) != accepted:
        raise SystemExit(f"Native shared package identity guard failed: {package_id}/{platform}")
print("Native shared package identity: six controls passed")

# The manual-only Starter fallback retains its explicit SDK build.
producer = workflow_step(starter_workflow, "Build exact plugin artifact once")
producer_prefix = producer.split("\n\n", 1)[0]
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    gradlew = root / "gradlew"
    gradlew.write_text('#!/bin/bash\nif [ -v MARKFLOW_EXPECTED_CANONICAL_PLATFORM ]; then echo "$MARKFLOW_EXPECTED_CANONICAL_PLATFORM"; else echo unset; fi\nprintf "%s\\n" "$@"\n')
    gradlew.chmod(0o755)
    env = {**os.environ, "GITHUB_EVENT_NAME": "workflow_dispatch", "STARTER_PLATFORM_VERSION": "2026.3"}
    env.pop("MARKFLOW_EXPECTED_CANONICAL_PLATFORM", None)
    result = subprocess.run(["bash", "-c", producer_prefix], cwd=root, env=env,
                            capture_output=True, text=True, check=False)
    if result.returncode or result.stdout.splitlines() != ["unset", "buildPlugin", "-PplatformVersion=2026.3", "--stacktrace"]:
        raise SystemExit(f"manual Starter platform routing failed: {result.stdout} {result.stderr}")
print("manual Starter platform routing: one control passed")

# Actual Git checkout and independent staged package bytes.
import hashlib
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    subprocess.run(["git", "init", "-q"], cwd=root, check=True)
    subprocess.run(["git", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                    "commit", "--allow-empty", "-qm", "fixture"], cwd=root, check=True)
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
    staged = root / "build/e2e-package"
    distributions = root / "build/distributions"
    staged.mkdir(parents=True)
    distributions.mkdir(parents=True)
    (distributions / "MarkFlow.zip").write_bytes(b"fixture")
    digest = hashlib.sha256(b"fixture").hexdigest()
    proof = workflow_step(starter_workflow, "Record canonical package validation proof")
    for expected_sha, name, payload, expected_digest, accepted in (
        (sha, "MarkFlow.zip", b"fixture", digest, True),
        ("b" * 40, "MarkFlow.zip", b"fixture", digest, False),
        (sha, "../MarkFlow.zip", b"fixture", digest, False),
        (sha, "missing.zip", b"fixture", digest, False),
        (sha, "MarkFlow.zip", b"tampered", digest, False),
        (sha, "MarkFlow.zip", b"fixture", "0" * 64, False),
    ):
        (staged / "plugin.zip").write_bytes(payload)
        (staged / "manifest.txt").write_text(f"plugin_archive={name}\nplugin_sha256={expected_digest}\n")
        output = root / "output"
        output.unlink(missing_ok=True)
        result = subprocess.run(["bash", "-c", proof], cwd=root, env={
            **os.environ, "STARTER_SOURCE_SHA": expected_sha, "GITHUB_OUTPUT": str(output),
        }, capture_output=True, text=True, check=False)
        if (result.returncode == 0) != accepted or (accepted and output.read_text() != f"source_sha={sha}\n"):
            raise SystemExit(f"Starter package proof control failed: {name}/{expected_sha}")
    print("Starter staged package proof: six controls passed")
    proof = workflow_step(native_workflow, "Verify resolved exact source checkout")
    for expected, accepted in ((sha, True), ("b" * 40, False), ("", False)):
        result = subprocess.run(["bash", "-c", proof], cwd=root,
                                env={**os.environ, "SOURCE_SHA": expected},
                                capture_output=True, text=True, check=False)
        if (result.returncode == 0) != accepted:
            raise SystemExit(f"Native checkout identity control failed: {expected}")
print("Native checkout identity: three controls passed")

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

# Run the actual final verdict. A missing route or skipped full suite must
# never qualify the requested revision.
gate = workflow_step(workflow, "Require every authoritative component")
for event, full, required, starter, allowed in (
    ("pull_request", "false", "false", "skipped", True),
    ("pull_request", "false", "true", "skipped", False),
    ("pull_request", "true", "true", "success", True),
    ("pull_request", "true", "true", "failure", False),
    ("pull_request", "true", "false", "skipped", False),
    ("pull_request", "", "false", "skipped", False),
    ("push", "true", "true", "success", True),
    ("push", "true", "true", "skipped", False),
    ("workflow_dispatch", "true", "true", "skipped", True),
):
    active = event == "pull_request"
    env = dict(os.environ, GITHUB_EVENT_NAME=event, FULL=full, REQUIRED_FULL=required,
               ACTIVE_PR=str(active).lower(), NATIVE_ROUTE="true", STARTER_ROUTE=full,
               NATIVE_RESULT="success" if active else "skipped", STARTER_RESULT=starter,
               BUILD_RESULT="success", TEST_RESULT="success", HEAD_RESULT="success",
               DEPENDENCY_SUBMISSION_VALIDATION_RESULT="success", VERIFY_PLUGIN_RESULT="success",
               DEPENDENCY_REVIEW_RESULT="success")
    r = subprocess.run(["bash", "-c", gate], env=env, capture_output=True, text=True)
    if (r.returncode == 0) != allowed:
        raise SystemExit(f"Tier verdict mismatch {event}/{full}/{required}/{starter}: {r.stdout}{r.stderr}")
print("Tier verdicts: nine controls passed")
