#!/usr/bin/env python3
"""Exact same-run SDK distribution producer/consumer for real IDE evidence."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tempfile
from zipfile import ZipFile

SCHEMA = "markflow-runtime-package/v1"
ROOT = "MarkFlow"
PLUGIN_ID = b"<id>com.algorist.markflow</id>"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def platform_default():
    lines = Path("gradle.properties").read_text(encoding="utf-8").splitlines()
    values = [m.group(1) for line in lines
              if (m := re.fullmatch(r"platformVersion\s*=\s*([0-9]+(?:\.[0-9]+)+)\s*", line))]
    require(len(values) == 1, "Expected one explicit primary SDK property")
    return values[0]


def check_context(source, platform, run_id, attempt):
    require(re.fullmatch(r"[0-9a-f]{40}", source), "Invalid source SHA")
    require(re.fullmatch(r"[0-9]+(?:\.[0-9]+)+", platform), "Invalid SDK version")
    require(re.fullmatch(r"[1-9][0-9]*", run_id), "Invalid run ID")
    require(re.fullmatch(r"[1-9][0-9]*", attempt), "Invalid run attempt")


def archive_files(path):
    """Require the current all-JAR distribution layout; reject unknown layouts."""
    files, main, seen = {}, [], set()
    with ZipFile(path) as archive:
        for entry in archive.infolist():
            name = entry.filename
            require(name not in seen, "Duplicate archive entry")
            seen.add(name)
            require(not stat.S_ISLNK(entry.external_attr >> 16), "Symlink in package")
            if entry.is_dir():
                require(name in {ROOT + "/", ROOT + "/lib/"}, "Unexpected directory")
                continue
            require(re.fullmatch(ROOT + r"/lib/[A-Za-z0-9_.+-]+\.jar", name), "Unexpected package entry")
            data = archive.read(entry)
            with ZipFile(io.BytesIO(data)) as jar:
                require(jar.testzip() is None, "Corrupt plugin JAR")
                if "META-INF/plugin.xml" in jar.namelist() and PLUGIN_ID in jar.read("META-INF/plugin.xml"):
                    main.append(name)
            files[name] = data
    require(len(main) == 1, "Expected exactly one MarkFlow plugin descriptor")
    return files, main[0]


def manifest_for(archive, source, platform, run_id, attempt):
    check_context(source, platform, run_id, attempt)
    _, main = archive_files(archive)
    require(re.fullmatch(r"[A-Za-z0-9_.+-]+\.zip", archive.name), "Unsafe distribution filename")
    return {"schema": SCHEMA, "source_sha": source, "platform_version": platform,
            "run_id": run_id, "run_attempt": attempt, "plugin_archive": archive.name,
            "plugin_sha256": digest(archive), "main_jar": main}


def validate(directory, source, platform, run_id, attempt):
    check_context(source, platform, run_id, attempt)
    path = directory / "plugin.zip"
    m = json.loads((directory / "manifest.json").read_text(encoding="utf-8"))
    require(m.get("schema") == SCHEMA, "Package schema mismatch")
    for key, value in (("source_sha", source), ("platform_version", platform), ("run_id", run_id)):
        require(m.get(key) == value, "Package " + key + " mismatch")
    produced_attempt = m.get("run_attempt", "")
    require(isinstance(produced_attempt, str) and re.fullmatch(r"[1-9][0-9]*", produced_attempt)
            and int(produced_attempt) <= int(attempt), "Invalid producer attempt")
    require(isinstance(m.get("plugin_archive"), str)
            and re.fullmatch(r"[A-Za-z0-9_.+-]+\.zip", m["plugin_archive"]), "Unsafe archive name")
    require(m.get("plugin_sha256") == digest(path), "Package digest mismatch")
    files, main = archive_files(path)
    require(m.get("main_jar") == main, "Main JAR identity mismatch")
    return m, files


def actual_context(args):
    source = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    require(source == args.source, "Exact checkout mismatch")
    return args.source, args.platform, os.environ["GITHUB_RUN_ID"], os.environ["GITHUB_RUN_ATTEMPT"]


def produce(args):
    ctx = actual_context(args)
    archives = list(Path("build/distributions").glob("*.zip"))
    require(len(archives) == 1 and archives[0].is_file(), "Expected one built distribution")
    m = manifest_for(archives[0], *ctx)
    args.directory.mkdir(parents=True, exist_ok=False)
    shutil.copyfile(archives[0], args.directory / "plugin.zip")
    (args.directory / "manifest.json").write_text(json.dumps(m, sort_keys=True) + "\n", encoding="utf-8")
    print(json.dumps(m, sort_keys=True))


def consume(args):
    m, files = validate(args.directory, *actual_context(args))
    if args.consumer == "starter":
        output = Path("build/e2e-package")
        output.mkdir(parents=True, exist_ok=False)
        shutil.copyfile(args.directory / "plugin.zip", output / "plugin.zip")
        fields = {k: m[k] for k in ("source_sha", "plugin_archive", "plugin_sha256", "platform_version")}
        require(re.fullmatch(r"[a-z0-9-]+(?:,[a-z0-9-]+)*", args.scenarios or ""), "Invalid scenario declaration")
        fields["scenario_sets"] = args.scenarios
        (output / "manifest.txt").write_text("".join(f"{k}={v}\n" for k, v in fields.items()), encoding="utf-8")
        distributions = Path("build/distributions")
        distributions.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(output / "plugin.zip", distributions / m["plugin_archive"])
    else:
        extracted = args.directory / "extracted"
        extracted.mkdir(exist_ok=False)
        for name, data in files.items():
            target = extracted / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        with open(os.environ["GITHUB_ENV"], "a", encoding="utf-8") as env:
            env.write("ORG_GRADLE_PROJECT_nativePackagedPlugin=true\n")
            env.write("MARKFLOW_EXPECTED_CANONICAL_PLATFORM=" + m["platform_version"] + "\n")
            env.write("NATIVE_PACKAGE_SHA256=" + m["plugin_sha256"] + "\n")
            env.write("NATIVE_PACKAGE_MAIN_JAR=" + Path(m["main_jar"]).name + "\n")
    print(json.dumps(m, sort_keys=True))


def self_test():
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        source, platform, run_id, attempt = "a" * 40, "2026.3", "123", "1"
        jar = io.BytesIO()
        with ZipFile(jar, "w") as z:
            z.writestr("META-INF/plugin.xml", b"<idea-plugin>" + PLUGIN_ID + b"</idea-plugin>")
        dist = root / "MarkFlow-test.zip"
        with ZipFile(dist, "w") as z:
            z.writestr(ROOT + "/lib/main.jar", jar.getvalue())
        m = manifest_for(dist, source, platform, run_id, attempt)
        shutil.copyfile(dist, root / "plugin.zip")
        manifest = root / "manifest.json"
        manifest.write_text(json.dumps(m), encoding="utf-8")
        assert validate(root, source, platform, run_id, "2")[0] == m

        def reject(action):
            try:
                action()
            except (ValueError, OSError):
                return
            raise AssertionError("Accepted invalid runtime package")

        reject(lambda: validate(root, "b" * 40, platform, run_id, attempt))
        reject(lambda: validate(root, source, "2026.2.3", run_id, attempt))
        reject(lambda: validate(root, source, platform, "124", attempt))
        for field, value in (("run_attempt", "3"), ("plugin_sha256", "0" * 64),
                             ("plugin_archive", "../escape.zip"), ("main_jar", "wrong.jar")):
            manifest.write_text(json.dumps({**m, field: value}), encoding="utf-8")
            reject(lambda: validate(root, source, platform, run_id, attempt))
        manifest.write_text(json.dumps(m), encoding="utf-8")
        with ZipFile(dist, "a") as z:
            z.writestr("../escape.jar", jar.getvalue())
        reject(lambda: archive_files(dist))
        (root / "plugin.zip").write_bytes(b"corrupt")
        reject(lambda: validate(root, source, platform, run_id, attempt))
    print("Runtime package positive and negative controls PASS")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("command", choices=["platform", "produce", "consume", "self-test"])
    parser.add_argument("--directory", type=Path, default=Path("build/runtime-package"))
    parser.add_argument("--source")
    parser.add_argument("--platform")
    parser.add_argument("--consumer", choices=["native", "starter"])
    parser.add_argument("--scenarios")
    args = parser.parse_args()
    if args.command == "platform":
        print(platform_default())
    elif args.command == "self-test":
        self_test()
    elif args.command == "produce":
        produce(args)
    else:
        require(args.consumer is not None, "Missing consumer")
        consume(args)


if __name__ == "__main__":
    main()
