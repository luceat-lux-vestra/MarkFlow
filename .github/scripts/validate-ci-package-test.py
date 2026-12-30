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
        (assets / "adapter-test.js").write_bytes(b"x")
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

native_guard = workflow_step(native_workflow, "Require canonical package when native probes are routed")
for event, allow_local, package_id, platform, accepted in (
    ("pull_request", "false", "123", "2026.3", True),
    ("pull_request", "false", "", "2026.3", False),
    ("pull_request", "false", "abc", "2026.3", False),
    ("pull_request", "false", "0", "2026.3", False),
    ("pull_request", "false", "123", "", False),
    ("pull_request", "false", "123", "invalid", False),
    ("pull_request", "false", "123", "2026.2.3", False),
    ("pull_request", "true", "", "", True),
    ("pull_request", "true", "", "2026.3", False),
    ("pull_request", "true", "123", "2026.2.3", False),
    ("push", "false", "", "", False),
    ("push", "false", "123", "2026.3", True),
    ("workflow_dispatch", "false", "", "", True),
    ("workflow_dispatch", "false", "123", "2026.3", True),
    ("workflow_dispatch", "false", "", "2026.3", False),
):
    result = subprocess.run(["bash", "-c", native_guard], env={
        **os.environ, "GITHUB_EVENT_NAME": event, "ALLOW_LOCAL_PRIMARY": allow_local,
        "PRIMARY_ID": package_id, "PRIMARY_PLATFORM": platform, "NATIVE_FLOOR_PLATFORM": "2026.3",
    }, capture_output=True, text=True, check=False)
    if (result.returncode == 0) != accepted:
        raise SystemExit(f"Native shared package guard failed: {event}/{allow_local}/{package_id}/{platform}")
print("Native shared package identity: fifteen controls passed")

route = workflow_step(native_workflow, "Route native evidence by changed files")
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    for event, force, path, expected_count in (
        ("pull_request", "false", "README.md", 0),
        ("pull_request", "false", "gradle.properties", 8),
        ("pull_request", "false", "src/main/kotlin/com/algorist/markflow/renderer/Example.kt", 2),
        ("pull_request", "true", "README.md", 8),
        ("push", "false", "README.md", 8),
    ):
        output = root / "output"
        output.unlink(missing_ok=True)
        result = subprocess.run(["bash", "-c", 'gh() { printf "%s\\n" "$CHANGED_PATH"; }\n' + route],
                                cwd=root, env={**os.environ, "EVENT_NAME": event,
                                    "FORCE_ALL_PROBES": force, "CHANGED_PATH": path,
                                    "GITHUB_REPOSITORY": "fixture/fixture", "PR_NUMBER": "123",
                                    "GITHUB_OUTPUT": str(output), "RUNNER_TEMP": str(root)},
                                capture_output=True, text=True, check=False)
        if result.returncode:
            raise SystemExit(f"Native route fixture failed: {result.stdout} {result.stderr}")
        flags = dict(line.split("=", 1) for line in output.read_text().splitlines())
        aggregate = flags.pop("run_any_native", None)
        if (len(flags) != 8 or sum(value == "true" for value in flags.values()) != expected_count
                or aggregate != ("true" if expected_count else "false")):
            raise SystemExit(f"Native route aggregate mismatch: {event}/{force}/{path}: {flags}/{aggregate}")
print("Native route aggregation: five controls passed")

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
    runtime = workflow_step(native_workflow, "Require the maintained IDE runtime at the exact source")
    for expected, props, accepted in (
        (sha, "platformVersion = 2026.3\n", True),
        (sha, "platformVersion = 2026.2.3\n", False),
        (sha, "platformVersion = 2026.3\nplatformVersion = 2026.3\n", False),
        (sha, "otherProperty = 2026.3\n", False),
        ("b" * 40, "platformVersion = 2026.3\n", False),
    ):
        (root / "gradle.properties").write_text(props)
        result = subprocess.run(["bash", "-c", runtime], cwd=root,
                                env={**os.environ, "SOURCE_SHA": expected, "NATIVE_FLOOR_PLATFORM": "2026.3"},
                                capture_output=True, text=True, check=False)
        if (result.returncode == 0) != accepted:
            raise SystemExit(f"Native current SDK/checkout guard failed: {expected}/{props}")
print("Native checkout identity: three controls passed")
print("Native maintained runtime: five controls passed")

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
