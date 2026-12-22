#!/usr/bin/env python3
"""Research only: exact current-attempt artifact rendezvous for two Starter arms."""
import argparse
import hashlib
import importlib.util
import io
import json
import os
import re
import stat
import subprocess
from pathlib import Path
import tempfile
import time
import zipfile

SCHEMA = "markflow-starter-overlap/v1"
ARTIFACT_LIMIT = 64 * 1024 * 1024
PRODUCER = "Research exact candidate Build"
HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("runtime_package", HERE.parent.parent / "scripts/runtime-package.py")
package = importlib.util.module_from_spec(spec)
spec.loader.exec_module(package)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def identity(env):
    source = env["GITHUB_SHA"]
    run = env["GITHUB_RUN_ID"]
    attempt = env["GITHUB_RUN_ATTEMPT"]
    repository = env["GITHUB_REPOSITORY"]
    platform = env["STARTER_PLATFORM_VERSION"]
    require(re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository), "invalid repository")
    package.check_context(source, platform, run, attempt)
    return {
        "source": source, "run": run, "attempt": attempt, "repo": repository,
        "platform": platform, "name": f"runtime-primary-{run}-{attempt}",
    }


def discover(jobs_doc, artifacts_doc, ctx):
    jobs = jobs_doc["jobs"]
    artifacts = artifacts_doc["artifacts"]
    require(jobs_doc["total_count"] == len(jobs), "incomplete research job list")
    require(artifacts_doc["total_count"] == len(artifacts), "incomplete research artifact list")
    producer = [job for job in jobs if job["name"] == PRODUCER]
    require(len(producer) <= 1, "ambiguous candidate producer")
    matching = [entry for entry in artifacts if entry["name"] == ctx["name"]]
    require(len(matching) <= 1, "ambiguous candidate artifact")
    if not producer:
        return None
    job = producer[0]
    require(job["head_sha"] == ctx["source"] and str(job["run_id"]) == ctx["run"]
            and str(job["run_attempt"]) == ctx["attempt"], "candidate producer identity mismatch")
    require(isinstance(job["id"], int) and job["id"] > 0, "invalid job id")
    if job["status"] != "completed":
        return None
    require(job["conclusion"] == "success", "candidate producer failed")
    if not matching:
        return None  # artifact-list visibility can lag job completion
    artifact = matching[0]
    require(artifact["expired"] is False and isinstance(artifact["id"], int)
            and artifact["id"] > 0, "invalid or expired candidate artifact")
    require(0 < artifact["size_in_bytes"] <= ARTIFACT_LIMIT, "invalid candidate artifact size")
    return job["id"], artifact["id"]


def extract_exact(raw, dest, ctx):
    require(len(raw) <= ARTIFACT_LIMIT, "artifact download exceeds research bound")
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        entries = archive.infolist()
        require(len(entries) == 2 and set(entry.filename for entry in entries) == {
            "plugin.zip", "manifest.json",
        }, "unexpected artifact archive layout")
        require(0 < sum(entry.file_size for entry in entries) <= ARTIFACT_LIMIT, "artifact expands beyond bound")
        for entry in entries:
            require(not entry.is_dir() and not stat.S_ISLNK(entry.external_attr >> 16),
                    "invalid artifact member")
        dest.mkdir(mode=0o700, parents=True, exist_ok=False)
        for entry in entries:
            with (dest / entry.filename).open("xb") as output:
                output.write(archive.read(entry))
    manifest, _ = package.validate(dest, ctx["source"], ctx["platform"], ctx["run"], ctx["attempt"])
    # Canonical runtime-package accepts an earlier attempt for ordinary reruns.
    # A research timing pair must never mix attempt provenance.
    require(manifest["run_attempt"] == ctx["attempt"], "cross-attempt research package")
    return manifest


def call_api(path, deadline):
    remaining = deadline - time.monotonic()
    require(remaining > 0, "candidate rendezvous timed out")
    proc = subprocess.run(
        ["gh", "api", "--method", "GET", path],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=min(30, remaining), check=False,
    )
    require(proc.returncode == 0, "candidate rendezvous API failed")
    require(len(proc.stdout) <= ARTIFACT_LIMIT, "API response too large")
    return proc.stdout


def lookup(ctx, deadline):
    root = f"repos/{ctx['repo']}/actions/runs/{ctx['run']}"
    jobs = json.loads(call_api(f"{root}/attempts/{ctx['attempt']}/jobs?per_page=100", deadline))
    artifacts = json.loads(call_api(f"{root}/artifacts?per_page=100", deadline))
    return discover(jobs, artifacts, ctx)


def run_rendezvous(destination, receipt_path, timeout_seconds):
    ctx = identity(os.environ)
    started = time.monotonic()
    deadline = started + timeout_seconds
    while True:
        result = lookup(ctx, deadline)
        if result:
            break
        remaining = deadline - time.monotonic()
        require(remaining > 0, "candidate rendezvous timed out")
        time.sleep(min(5, remaining))
    producer_id, artifact_id = result
    found = extract_exact(
        call_api(f"repos/{ctx['repo']}/actions/artifacts/{artifact_id}/zip", deadline),
        destination, ctx,
    )
    require(lookup(ctx, deadline) == result, "candidate artifact changed during download")
    receipt = {
        "schema": SCHEMA, "run_id": ctx["run"], "run_attempt": ctx["attempt"],
        "source_sha": ctx["source"], "platform_version": ctx["platform"],
        "artifact_id": artifact_id, "producer_job_id": producer_id,
        "plugin_sha256": found["plugin_sha256"],
        "elapsed_ms": round((time.monotonic() - started) * 1000),
    }
    with receipt_path.open("x", encoding="utf-8") as stream:
        json.dump(receipt, stream, sort_keys=True)
    print(json.dumps(receipt, sort_keys=True))


def self_test():
    ctx = identity(dict(
        GITHUB_SHA="a" * 40, GITHUB_RUN_ID="123", GITHUB_RUN_ATTEMPT="2",
        GITHUB_REPOSITORY="example/markflow", STARTER_PLATFORM_VERSION="2026.3",
    ))
    job = dict(name=PRODUCER, head_sha=ctx["source"], run_id=123,
               run_attempt=2, id=5, status="completed", conclusion="success")
    artifact = dict(name=ctx["name"], id=7, expired=False, size_in_bytes=1000)
    def doc(key, entries):
        return {key: entries, "total_count": len(entries)}
    def find(jobs, artifacts):
        return discover(doc("jobs", jobs), doc("artifacts", artifacts), ctx)
    def rejects(action):
        try:
            action()
        except (ValueError, OSError, zipfile.BadZipFile):
            return
        raise AssertionError("accepted invalid research evidence")
    assert find([], []) is None
    assert find([dict(job, status="in_progress")], [artifact]) is None
    assert find([job], []) is None
    assert find([job], [artifact]) == (5, 7)
    rejects(lambda: find([job, job], [artifact]))
    rejects(lambda: find([job], [artifact, artifact]))
    rejects(lambda: find([dict(job, conclusion="failure")], [artifact]))
    rejects(lambda: find([dict(job, run_attempt=1)], [artifact]))
    rejects(lambda: find([dict(job, head_sha="b" * 40)], [artifact]))
    rejects(lambda: find([dict(job, run_id=321)], [artifact]))
    rejects(lambda: find([job], [dict(artifact, expired=True)]))
    rejects(lambda: find([job], [dict(artifact, size_in_bytes=0)]))
    rejects(lambda: find([job], [dict(artifact, size_in_bytes=ARTIFACT_LIMIT + 1)]))
    rejects(lambda: discover({"jobs": [job], "total_count": 2}, doc("artifacts", [artifact]), ctx))
    jar = io.BytesIO()
    with zipfile.ZipFile(jar, "w") as z:
        z.writestr("META-INF/plugin.xml", b"<idea-plugin>" + package.PLUGIN_ID + b"</idea-plugin>")
    plugin = io.BytesIO()
    with zipfile.ZipFile(plugin, "w") as z:
        z.writestr("MarkFlow/lib/main.jar", jar.getvalue())
    manifest = dict(schema=package.SCHEMA, source_sha=ctx["source"], platform_version=ctx["platform"],
                    run_id=ctx["run"], run_attempt=ctx["attempt"], plugin_archive="markflow.zip",
                    plugin_sha256=hashlib.sha256(plugin.getvalue()).hexdigest(),
                    main_jar="MarkFlow/lib/main.jar")
    def envelope(m, unsafe_name=None, payload=None):
        raw = io.BytesIO()
        with zipfile.ZipFile(raw, "w") as z:
            z.writestr("plugin.zip", payload if payload is not None else plugin.getvalue())
            z.writestr("manifest.json", json.dumps(m))
            if unsafe_name:
                z.writestr(unsafe_name, b"x")
        return raw.getvalue()
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        assert extract_exact(envelope(manifest), root/"good", ctx) == manifest
        rejects(lambda: extract_exact(envelope(manifest), root/"good", ctx))
        rejects(lambda: extract_exact(envelope(dict(manifest, run_attempt="1")), root/"old", ctx))
        rejects(lambda: extract_exact(envelope(dict(manifest, source_sha="b"*40)), root/"wrong", ctx))
        rejects(lambda: extract_exact(envelope(dict(manifest, platform_version="2026.2.3")), root/"sdk", ctx))
        rejects(lambda: extract_exact(envelope(dict(manifest, run_id="999")), root/"run", ctx))
        rejects(lambda: extract_exact(envelope(manifest, "../x"), root/"traversal", ctx))
        rejects(lambda: extract_exact(envelope(manifest, payload=b"x"), root/"digest", ctx))
        symlink_raw = io.BytesIO()
        with zipfile.ZipFile(symlink_raw, "w") as z:
            member = zipfile.ZipInfo("plugin.zip")
            member.create_system = 3
            member.external_attr = (stat.S_IFLNK | 0o777) << 16
            z.writestr(member, b"../../plugin.zip")
            z.writestr("manifest.json", json.dumps(manifest))
        rejects(lambda: extract_exact(symlink_raw.getvalue(), root/"symlink", ctx))
        rejects(lambda: discover(doc("jobs", [job]), {"artifacts": [artifact], "total_count": 2}, ctx))

    print("RESEARCH_RENDEZVOUS_POSITIVE_NEGATIVE_PASS")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["self-test", "resolve"])
    parser.add_argument("--destination", type=Path, default=Path("build/runtime-package"))
    parser.add_argument("--receipt", type=Path, default=Path("research-rendezvous.json"))
    parser.add_argument("--timeout-seconds", type=int, default=180)
    args = parser.parse_args()
    if args.mode == "self-test":
        self_test()
    else:
        require(0 < args.timeout_seconds <= 300, "invalid rendezvous timeout")
        run_rendezvous(args.destination, args.receipt, args.timeout_seconds)
