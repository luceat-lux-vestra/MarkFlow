#!/usr/bin/env python3
"""Fail-closed local consistency and scheduled authoritative upstream drift check."""
import argparse
from datetime import date
import json
import re
from pathlib import Path
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[2]


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read(path):
    return (ROOT / path).read_text(encoding="utf-8")


def parse_node_lts(data):
    require(isinstance(data, list), "invalid Node release index")
    versions = [tuple(map(int, row["version"][1:].split(".")))
                for row in data if isinstance(row.get("lts"), str)
                and row["lts"] and re.fullmatch(r"v\d+\.\d+\.\d+", row.get("version", ""))]
    require(versions, "no LTS release found")
    return ".".join(map(str, max(versions)))


def parse_runner_catalog(data):
    versions = []
    for line in data.splitlines():
        if not line.startswith("| Ubuntu ") or "| arm64 |" not in line:
            continue
        if re.search(r"\b(?:preview|beta|deprecated)\b", line, re.I):
            continue
        label = re.search(r"\| arm64 \| `ubuntu-(\d+)\.(\d+)-arm` \|", line)
        if label:
            versions.append(tuple(map(int, label.groups())))
    require(versions, "no GA Ubuntu ARM64 label found in provider catalog")
    major, minor = max(versions)
    return f"ubuntu-{major}.{minor:02}-arm"


def java_consumers(path, text):
    """Bind each native setup-java input to its actual preceding checkout."""
    require("\njobs:\n" in text, f"{path}: jobs missing")
    jobs = re.split(r"(?m)^  [A-Za-z0-9_-]+:\s*$", text.split("\njobs:\n", 1)[1])[1:]
    observed = 0
    for job in jobs:
        checkouts = []
        for step in re.split(r"(?m)^      - ", job)[1:]:
            action = re.search(r"(?m)^        uses: (actions/[^@\s]+)@[0-9a-f]{40}(?:[ \t]+#[^\n]*)?$", step)
            if not action:
                continue
            conditions = re.findall(r"(?m)^        if: ([^\n]+)$", step)
            require(len(conditions) <= 1, f"{path}: ambiguous step condition")
            condition = conditions[0] if conditions else None
            if action[1] == "actions/checkout":
                destinations = re.findall(r"(?m)^          path: ([^\s#]+)$", step)
                require(len(destinations) <= 1, f"{path}: ambiguous checkout path")
                dest = destinations[0] if destinations else "."
                checkouts.append((dest, condition, step))
            elif action[1] == "actions/setup-java":
                observed += 1
                file = re.findall(r"(?m)^          java-version-file: ([^\s#]+)$", step)
                require(len(file) == 1 and file[0] in {".java-version", ".maintenance-source/.java-version"}
                        and not re.search(r"(?m)^          java-version:", step)
                        and re.findall(r"(?m)^          check-latest: ([^\n]+)$", step) == ["true"]
                        and re.findall(r"(?m)^          distribution: ([^\n]+)$", step) == ["zulu"],
                        f"{path}: Java selector drift")
                historical = path not in {".github/workflows/dependency-submission.yml",
                                          ".github/workflows/gradle-cache-seed.yml",
                                          ".github/workflows/qodana-full.yml"}
                if path == ".github/workflows/build.yml" and "steps.dependency-scope.outputs.required" in (condition or ""):
                    historical = False
                expected = ".maintenance-source/.java-version" if historical else ".java-version"
                require(file[0] == expected, f"{path}: wrong maintenance selector source")
                owners = [(dest, cond, source) for dest, cond, source in checkouts
                          if dest == "." or file[0].startswith(dest + "/")]
                require(owners, f"{path}: no selector checkout")
                dest, cond, source = owners[-1]
                require(cond is None or cond == condition, f"{path}: selector checkout condition mismatch")
                require("          persist-credentials: false\n" in source
                        and not re.search(r"(?m)^        continue-on-error:|^          filter:", source),
                        f"{path}: selector checkout trust drift")
                if historical or path == ".github/workflows/qodana-full.yml":
                    require(re.findall(r"(?m)^          ref: (.+)$", source) == ["\u0024\u007b\u007b github.workflow_sha \u007d\u007d"],
                            f"{path}: selector is not bound to active workflow revision")
                if historical:
                    require(dest == ".maintenance-source"
                            and re.findall(r"(?m)^          sparse-checkout: (.+)$", source) == [".java-version"]
                            and "          sparse-checkout-cone-mode: false\n" in source,
                            f"{path}: selector sparse checkout drift")
    require(observed == text.count("actions/setup-java@"), f"{path}: unsupported Java setup declaration")
    return observed


def local():
    raw_entries = json.loads(read(".github/dependency-update-policy.json"))["entries"]
    entries = {e["id"]: e for e in raw_entries}
    require(len(entries) == len(raw_entries), "duplicate lifecycle owner")
    for entry in entries.values():
        require(all((ROOT / p).is_file() or (ROOT / p).is_dir() for p in entry["source_paths"]),
                f"{entry['id']}: missing source")
        if entry["strategy"] == "REVIEWED_FREEZE":
            revisit = entry["revisit"]
            require(revisit.get("constraint") == "EVIDENCE"
                    and date.fromisoformat(revisit["review_by"]) > date.today()
                    and all(revisit.get(key) for key in ("rationale", "evidence", "trigger")),
                    f"{entry['id']}: expired or incomplete review")
    node = read(".nvmrc").strip()
    require(node == "lts/*" and entries["renderer-node"]["strategy"] == "CHANNEL"
            and entries["renderer-node"]["provenance"]["selector"] == node,
            "renderer Node must use newest-LTS channel")
    pkg = json.loads(read("webview/package.json"))
    lock = json.loads(read("webview/package-lock.json"))["packages"][""]
    require(re.fullmatch(r">=\d+", pkg["engines"]["node"]), "Node engine must allow future LTS")
    require(pkg["engines"] == lock["engines"] and pkg["devDependencies"] == lock["devDependencies"],
            "renderer lock root mismatch")
    runner = entries["github-hosted-arm64"]["provenance"]["label"]
    require(re.fullmatch(r"ubuntu-\d+\.\d+-arm", runner), "invalid ARM64 runner label")
    require(re.findall(r"^    - (ubuntu-\d+\.\d+-arm)$", read(".github/actionlint.yaml"), re.M) == [runner],
            "actionlint compatibility label mismatch")
    frozen = entries["visual-arm64-evidence-runner"]
    visual_label = frozen["provenance"]["label"]
    visual_job = frozen["provenance"]["job"]
    visual_path = frozen["source"]
    require(frozen["strategy"] == "REVIEWED_FREEZE" and visual_job == "visual"
            and visual_path == ".github/workflows/starter-driver-e2e.yml"
            and re.fullmatch(r"ubuntu-\d+\.\d+-arm", visual_label)
            and visual_label != runner, "invalid visual evidence exception")
    selector = entries["java-build-lts"]
    java_text = read(".java-version")
    require(re.fullmatch(r"[1-9][0-9]*\n?", java_text), "invalid native Java major")
    java = int(java_text)
    require(entries["github-hosted-arm64"]["strategy"] == "UPDATE_PR"
            and selector["strategy"] == "UPDATE_PR"
            and selector["source"] == ".java-version"
            and selector["provenance"] == {"selector_file": ".java-version"},
            "Java requires one native file, not duplicate version provenance")
    gradle = read("build.gradle.kts")
    require(gradle.count('jvmToolchain(providers.fileContents(layout.projectDirectory.file(".java-version")).asText.map { it.trim().toInt() }.get())') == 1
            and not re.search(r"jvmToolchain\(\s*\d+", gradle),
            "Gradle must consume the native Java selector")
    runner_paths = set(entries["github-hosted-arm64"]["source_paths"])
    require("matrix.runner" not in read(visual_path), "Starter runner must not come from dynamic matrix")
    java_paths = set(selector["source_paths"])
    observed_java_paths = {".java-version", "build.gradle.kts"}
    for path in sorted((ROOT / ".github/workflows").glob("*.yml")):
        p = str(path.relative_to(ROOT))
        text = read(p)
        runners = re.findall(r"^\s*runs-on:\s*(ubuntu-[\d.]+-arm)\s*$", text, re.M)
        if runners:
            expected_labels = {runner, visual_label} if p == visual_path else {runner}
            require(p in runner_paths and set(runners) == expected_labels, f"runner ownership drift: {p}")
            if p == visual_path:
                jobs = re.split(r"^  ([A-Za-z0-9_-]+):\s*$", text, flags=re.M)
                frozen_jobs = [name for name, block in zip(jobs[1::2], jobs[2::2])
                               if re.search(r"^    runs-on: " + re.escape(visual_label) + r"$", block, re.M)]
                require(frozen_jobs == [visual_job] and runners.count(visual_label) == 1,
                        "only deterministic visual capture may use the frozen runner")
        if java_consumers(p, text):
            observed_java_paths.add(p)
    require(java_paths == observed_java_paths and len(java_paths) == len(selector["source_paths"]),
            "Java ownership paths differ from actual consumers")
    for p in runner_paths:
        labels = re.findall(r"ubuntu-\d+\.\d+-arm", read(p))
        expected_labels = {runner, visual_label} if p in frozen["source_paths"] else {runner}
        require(labels and set(labels) == expected_labels, f"ARM64 declaration/fixture mismatch: {p}")
    require('package-ecosystem: "gomod"' in read(".github/dependabot.yml")
            and 'directory: "/.github/tools/actionlint"' in read(".github/dependabot.yml"),
            "actionlint native updater absent")
    print(json.dumps({"node": node, "runner": runner, "java": java}, sort_keys=True))
    return node, runner, java


def fetch(url):
    with urlopen(url, timeout=25) as response:
        return response.read().decode("utf-8")


def upstream(current):
    actual = (
        parse_node_lts(json.loads(fetch("https://nodejs.org/dist/index.json"))),
        parse_runner_catalog(fetch("https://raw.githubusercontent.com/actions/runner-images/main/README.md")),
        json.loads(fetch("https://api.adoptium.net/v3/info/available_releases"))["most_recent_lts"],
    )
    print(json.dumps({"observed": current, "upstream_targets": actual}))
    node, runner, java = actual
    pkg = json.loads(read("webview/package.json"))
    major = int(node.split(".")[0])
    require(major >= int(pkg["engines"]["node"][2:]), "Node LTS below supported floor")
    require(pkg["devDependencies"]["@types/node"].startswith(f"^{major}."),
            "Node LTS types major needs ordinary Dependabot/compatibility review")
    require(current[0] == "lts/*" and current[1:] == (runner, java),
            "runner or Java LTS drift: ordinary reviewed migration required")


def self_test():
    fixture = ("name: publisher\njobs:\n  job:\n    steps:\n"
               "      - name: Checkout\n        uses: actions/checkout@" + "a"*40 + "\n"
               "        with:\n          persist-credentials: false\n"
               "      - name: Setup Java\n        uses: actions/setup-java@" + "b"*40 + "\n"
               "        with:\n          distribution: zulu\n"
               "          java-version-file: .java-version\n          check-latest: true\n")
    publisher = ".github/workflows/dependency-submission.yml"
    assert java_consumers(publisher, fixture) == 1
    for bad in (fixture.replace("check-latest: true", "check-latest: false"),
                fixture.replace("java-version-file: .java-version", "java-version: 25"),
                fixture.replace("persist-credentials: false", "persist-credentials: true"),
                fixture.replace("java-version-file: .java-version", "java-version-file: other-version")):
        try:
            java_consumers(publisher, bad)
        except ValueError:
            pass
        else:
            raise AssertionError("unsafe Java fixture accepted")
    assert parse_node_lts([{"version":"v27.0.0","lts":False},
                           {"version":"v26.13.1","lts":"LTS"},
                           {"version":"v24.99.0","lts":"older"}]) == "26.13.1"
    assert parse_runner_catalog("| Ubuntu 26.04 Arm64 | arm64 | `ubuntu-26.04-arm` | image |\n"
                                "| Ubuntu 28.04 Arm64 beta | arm64 | `ubuntu-28.04-arm` | image |") == "ubuntu-26.04-arm"
    for fn, value in ((parse_node_lts, []), (parse_runner_catalog, "missing")):
        try:
            fn(value)
        except ValueError:
            pass
        else:
            raise AssertionError("missing upstream metadata accepted")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--upstream", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        self_test()
    current = local()
    if args.upstream:
        upstream(current)
    print("Toolchain lifecycle contract: PASS")
