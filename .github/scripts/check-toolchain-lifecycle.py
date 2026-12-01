#!/usr/bin/env python3
"""Fail-closed local consistency and scheduled authoritative upstream drift check."""
import argparse
import hashlib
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


RESOLVER = ".github/workflows/java-lts.yml"
RESOLVER_CALL = "  java-lts:\n    uses: $/.github/workflows/java-lts.yml\n    permissions: {}\n"
LTS_OUTPUT = "$" + "{{ needs.java-lts.outputs.major }}"


def verify_resolver(source):
    # Canonical versioned resolver is identical to the reviewed EG v1 contract;
    # Git blob identity binds all permissions, trigger, output and shell content.
    raw = source.encode("utf-8")
    blob = hashlib.sha1(f"blob {len(raw)}\0".encode("ascii") + raw).hexdigest()
    require(blob == "00f2397d37f525d56e73bf16a537f9b6df02af60", "canonical Java LTS resolver drift")


def java_consumers(path, text, *, dynamic=False):
    """Bind each native setup-java input to its actual preceding checkout."""
    require("\njobs:\n" in text, f"{path}: jobs missing")
    jobs = re.split(r"(?m)^  [A-Za-z0-9_-]+:\s*$", text.split("\njobs:\n", 1)[1])[1:]
    observed = 0
    if dynamic:
        require(text.count(RESOLVER_CALL) == 1
                and len(re.findall(r"(?m)^    uses: (?:\./|\$/)\.github/workflows/java-lts\.yml(?:[ \t]+#.*)?$", text)) == 1,
                f"{path}: Java LTS resolver must be a unique isolated local job")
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
                if dynamic:
                    require(re.findall(r"(?m)^          java-version: ([^\n]+)$", step) == [LTS_OUTPUT]
                            and not re.search(r"(?m)^          (?:java-version-file|architecture|java-package):", step)
                            and re.findall(r"(?m)^          check-latest: ([^\n]+)$", step) == ["true"]
                            and re.findall(r"(?m)^          distribution: ([^\n]+)$", step) == ["zulu"],
                            f"{path}: Java LTS output selector drift")
                    needs = re.findall(r"(?m)^    needs: ([^\n]+)$", job)
                    require(len(needs) == 1 and "java-lts" in
                            [n.strip() for n in needs[0].strip("[]").split(",")]
                            and re.findall(r"(?m)^      JAVA_LTS_MAJOR: ([^\n]+)$", job) == [LTS_OUTPUT]
                            and not re.search(r"(?m)^    (?:if:.*(?:always|failure|cancelled)\(|continue-on-error:)", job)
                            and not re.search(r"(?m)^        (?:if:.*(?:always|failure|cancelled)\(|continue-on-error:)", step),
                            f"{path}: Java LTS consumer must fail closed on direct resolver output")
                    continue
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
                    visual = (path == ".github/workflows/starter-driver-e2e.yml"
                              and re.search(r"(?m)^    name: Deterministic Visual Acceptance$", job))
                    expected_sparse = ("          sparse-checkout: |\n"
                                       "            .java-version\n"
                                       "            .github/dependency-update-policy.json\n"
                                       if visual else "          sparse-checkout: .java-version\n")
                    require(dest == ".maintenance-source"
                            and source.count("          sparse-checkout: ") == 1
                            and expected_sparse + "          sparse-checkout-cone-mode: false\n" in source,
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
    visual_path = ".github/workflows/starter-driver-e2e.yml"
    selector = entries["java-build-lts"]
    java_text = read(".java-version")
    require(re.fullmatch(r"[1-9][0-9]*\n?", java_text), "invalid native Java major")
    java = int(java_text)
    require(entries["github-hosted-arm64"]["strategy"] == "UPDATE_PR"
            and selector["strategy"] == "UPDATE_PR"
            and selector["source"] == ".java-version"
            and selector["provenance"] == {"selector_file": ".java-version"},
            "Java requires one native file, not duplicate version provenance")
    channel = entries["java-build-lts-channel"]
    require(channel["strategy"] == "CHANNEL" and channel["source"] == RESOLVER
            and channel["authority"] == "https://api.adoptium.net/v3/info/available_releases"
            and channel["provenance"] == {"resolver": "adoptium-lts/v1", "resolver_path": RESOLVER},
            "Java LTS channel owner drift")
    verify_resolver(read(RESOLVER))
    gradle = read("build.gradle.kts")
    require(gradle.count("jvmToolchain(resolvedBuildJava)") == 1
            and 'providers.environmentVariable("JAVA_LTS_MAJOR")' in gradle
            and "actualBuildJava == resolvedBuildJava" in gradle
            and "resolvedBuildJava >= pluginJavaRelease" in gradle
            and not re.search(r"jvmToolchain\(\s*\d+|\.java-version", gradle),
            "Gradle must consume the actual selected build JDK, not a fixed major")
    target = entries["plugin-java-target"]
    props = read("gradle.properties")
    release = re.findall(r"(?m)^pluginJavaRelease = ([1-9][0-9]*)$", props)
    since = re.findall(r"(?m)^pluginSinceBuild = ([1-9][0-9]*)$", props)
    require(len(release) == len(since) == 1 and target["strategy"] == "REVIEWED_FREEZE"
            and target["provenance"] == {"property": "pluginJavaRelease", "platform_since_build": since[0]}
            and set(target["source_paths"]) == {"gradle.properties", "build.gradle.kts", "qodana.yml"}
            and re.findall(r'(?m)^projectJDK: "([1-9][0-9]*)"$', read("qodana.yml")) == release,
            "Plugin Java compatibility target ownership drift")
    require(all(s in gradle for s in (
        'providers.gradleProperty("pluginJavaRelease")',
        "JvmTarget.fromTarget(pluginJavaRelease.toString())",
        'freeCompilerArgs.add("-Xjdk-release=$pluginJavaRelease")',
        "options.release.set(pluginJavaRelease)", "val maximumMajor = pluginJavaRelease + 44",
        "major <= maximumMajor && minor != 65535",
        'tasks.named("buildPlugin").configure { dependsOn(verifyPluginBytecodeTarget) }')),
        "Plugin Java compatibility target enforcement drift")
    runner_paths = set(entries["github-hosted-arm64"]["source_paths"])
    require("matrix.runner" not in read(visual_path), "Starter runner must not come from dynamic matrix")
    java_paths = set(selector["source_paths"])
    observed_java_paths = {".java-version"}
    dynamic_paths = set(channel["source_paths"])
    observed_dynamic_paths = {RESOLVER}
    require(not (dynamic_paths & java_paths), "duplicate Java channel ownership")
    for path in sorted((ROOT / ".github/workflows").glob("*.yml")):
        p = str(path.relative_to(ROOT))
        text = read(p)
        runners = re.findall(r"^\s*runs-on:\s*(ubuntu-[\d.]+-arm)\s*$", text, re.M)
        if runners:
            require(p in runner_paths and set(runners) == {runner}, f"runner ownership drift: {p}")
        dynamic = p in dynamic_paths and p != RESOLVER
        if java_consumers(p, text, dynamic=dynamic):
            (observed_dynamic_paths if dynamic else observed_java_paths).add(p)
    require(java_paths == observed_java_paths and len(java_paths) == len(selector["source_paths"]),
            "Transitional Java ownership paths differ from actual consumers")
    require(dynamic_paths == observed_dynamic_paths and len(dynamic_paths) == len(channel["source_paths"]),
            "Dynamic Java ownership paths differ from actual consumers")
    for p in runner_paths:
        labels = re.findall(r"ubuntu-\d+\.\d+-arm", read(p))
        require(labels and set(labels) == {runner}, f"ARM64 declaration/fixture mismatch: {p}")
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
    dynamic = fixture.replace("jobs:\n", "jobs:\n" + RESOLVER_CALL)
    dynamic = dynamic.replace("  job:\n    steps:", "  job:\n    needs: java-lts\n    env:\n      JAVA_LTS_MAJOR: " + LTS_OUTPUT + "\n    steps:")
    dynamic = dynamic.replace("java-version-file: .java-version", "java-version: " + LTS_OUTPUT)
    assert java_consumers(publisher, dynamic, dynamic=True) == 1
    for bad in (
        dynamic.replace("needs: java-lts", "needs: missing"),
        dynamic.replace("java-version: " + LTS_OUTPUT, "java-version: 25"),
        dynamic.replace("JAVA_LTS_MAJOR: " + LTS_OUTPUT, "JAVA_LTS_MAJOR: 25"),
        dynamic.replace("permissions: {}", "permissions: {contents: write}"),
        dynamic.replace("check-latest: true", "check-latest: false"),
        dynamic.replace("    needs: java-lts", "    needs: java-lts\n    if: always()"),
        dynamic.replace("uses: $/.github/workflows/java-lts.yml", "uses: external/repo/.github/workflows/java-lts.yml@main"),
    ):
        try:
            java_consumers(publisher, bad, dynamic=True)
        except ValueError:
            pass
        else:
            raise AssertionError("unsafe dynamic Java fixture accepted")
    verify_resolver(read(RESOLVER))
    try:
        verify_resolver(read(RESOLVER).replace("permissions: {}", "permissions: {contents: write}"))
    except ValueError:
        pass
    else:
        raise AssertionError("unsafe resolver permissions accepted")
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
