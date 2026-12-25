#!/usr/bin/env python3
"""Fail-closed local consistency and scheduled authoritative upstream drift check."""
import argparse
import hashlib
from datetime import date
from http.client import HTTPException, HTTPResponse
import json
import re
from pathlib import Path
from urllib.request import HTTPRedirectHandler, build_opener, urlopen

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
JAVA_LTS_AUTHORITY = ("https://api.azul.com/metadata/v1/zulu/packages/"
                      "?support_term=lts&release_status=ga&availability_types=CA"
                      "&java_package_type=jdk&os=linux&arch=x86&archive_type=tar.gz"
                      "&javafx_bundled=false&latest=true&page_size=100")

RESOLVER_CALL = "  java-lts:\n    uses: $/.github/workflows/java-lts.yml\n    permissions: {}\n"
LTS_OUTPUT = "$" + "{{ needs.java-lts.outputs.major }}"


def verify_resolver(source):
    # Canonical resolver is identical to the reviewed EG azul-lts/v3 contract;
    # Git blob identity binds all permissions, trigger, output and shell content.
    raw = source.encode("utf-8")
    blob = hashlib.sha1(f"blob {len(raw)}\0".encode("ascii") + raw).hexdigest()
    require(blob == "d2a799a78d2b672fdce554fc2690a9476555c93a", "canonical Java LTS resolver drift")


LTS_INPUT = "$" + "{{ inputs.java_lts }}"
REUSABLE = {
    ".github/workflows/native-runtime-evidence.yml",
    ".github/workflows/starter-driver-e2e.yml",
}
LOCAL_CALL = re.compile(r"(?m)^    uses: (?:\./|\$/)([.]github/workflows/[A-Za-z0-9_-]+[.]ya?ml)(?:[ \t]+#.*)?$")


def workflow_jobs(text):
    require("\njobs:\n" in text or text.startswith("jobs:\n"), "jobs missing")
    section = text.split("jobs:\n", 1)[1]
    return re.split(r"(?m)^  [A-Za-z0-9_-]+:[ \t]*$", section)[1:]


def direct_resolver(text):
    require(text.count(RESOLVER_CALL) == 1
            and len([m for m in LOCAL_CALL.finditer(text) if m[1] == RESOLVER]) == 1,
            "Java LTS resolver must be a unique isolated local job")


def resolver_dependency(job):
    needs = re.findall(r"(?m)^    needs: ([^\n]+)$", job)
    require(len(needs) == 1 and "java-lts" in
            [n.strip() for n in needs[0].strip("[]").split(",")],
            "Java LTS consumer lacks direct resolver dependency")


# Status functions suppress GitHub's implicit success() condition. A direct
# resolver consumer may explicitly tolerate an optional skipped dependency,
# but only with the complete reviewed conjunction of mandatory successes.
OPTIONAL_DEPENDENCY_GUARD = (
    "    if: " + "$" + "{{ !cancelled() && needs.headEvidence.result == 'success'"
    " && needs.java-lts.result == 'success' }}"
)


def fail_closed(block, indent, *, direct=False):
    conditions = re.findall(r"(?m)^" + " " * indent + r"if:[^\n]*", block)
    require(len(conditions) <= 1
            and not re.search(r"(?m)^" + " " * indent + r"continue-on-error:", block),
            "Java LTS selector may not bypass failure")
    if not conditions or not re.search(r"(?:always|failure|cancelled)\(", conditions[0]):
        return
    require(direct and indent == 4 and conditions[0] == OPTIONAL_DEPENDENCY_GUARD,
            "Java LTS selector may not bypass failure")
    resolver_dependency(block)
    needs = re.findall(r"(?m)^    needs: ([^\n]+)$", block)
    require("headEvidence" in [n.strip() for n in needs[0].strip("[]").split(",")],
            "Optional-dependency guard lacks direct head evidence")


def java_consumers(path, text):
    jobs = workflow_jobs(text)
    reusable = path in REUSABLE
    observed = 0
    if reusable:
        require(re.findall(r"(?m)^  (workflow_call|workflow_dispatch|push|pull_request|pull_request_target|schedule|repository_dispatch|workflow_run):", text)
                == ["workflow_call"]
                and text.count("      java_lts:\n        required: true\n        type: string\n") == 1
                and "    uses: $/.github/workflows/java-lts.yml" not in text,
                "Java LTS reusable workflow must require forwarded input only")
    selector = LTS_INPUT if reusable else LTS_OUTPUT
    for job in jobs:
        for step in re.split(r"(?m)^      - ", job)[1:]:
            if not re.search(r"(?m)^        uses: actions/setup-java@[0-9a-f]{40}(?:[ \t]+#[^\n]*)?$", step):
                continue
            observed += 1
            require(re.findall(r"(?m)^          java-version: ([^\n]+)$", step) == [selector]
                    and not re.search(r"(?m)^          (?:java-version-file|architecture|java-package):", step)
                    and re.findall(r"(?m)^          check-latest: ([^\n]+)$", step) == ["true"]
                    and re.findall(r"(?m)^          distribution: ([^\n]+)$", step) == ["zulu"]
                    and re.findall(r"(?m)^      JAVA_LTS_MAJOR: ([^\n]+)$", job) == [selector],
                    f"{path}: Java LTS selector drift")
            fail_closed(job, 4, direct=not reusable)
            fail_closed(step, 8)
            if not reusable:
                resolver_dependency(job)
    require(observed == text.count("actions/setup-java@"), f"{path}: unsupported Java setup declaration")
    if observed and not reusable:
        direct_resolver(text)
    return observed


def forwarded_callers(path, text):
    calls = set()
    for job in workflow_jobs(text):
        matches = [m[1] for m in LOCAL_CALL.finditer(job) if m[1] in REUSABLE]
        if not matches:
            continue
        require(len(matches) == 1, "ambiguous reusable consumer")
        direct_resolver(text)
        resolver_dependency(job)
        fail_closed(job, 4)
        require(re.findall(r"(?m)^      java_lts: ([^\n]+)$", job) == [LTS_OUTPUT],
                f"{path}: reusable Java LTS input must be exact resolver output")
        calls.add(matches[0])
    return calls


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
    require(not (ROOT / ".java-version").exists() and "java-build-lts" not in entries,
            "static Java version authority returned")
    require(entries["github-hosted-arm64"]["strategy"] == "UPDATE_PR",
            "ARM64 runner owner drift")
    channel = entries["java-build-lts-channel"]
    require(channel["strategy"] == "CHANNEL" and channel["source"] == RESOLVER
            and channel["authority"] == JAVA_LTS_AUTHORITY
            and channel["provenance"] == {"resolver": "azul-lts/v3", "resolver_path": RESOLVER},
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
    dynamic_paths = set(channel["source_paths"])
    observed_dynamic_paths = {RESOLVER}
    observed_callees = set()
    for path in sorted((ROOT / ".github/workflows").glob("*.yml")):
        p = str(path.relative_to(ROOT))
        text = read(p)
        runners = re.findall(r"^\s*runs-on:\s*(ubuntu-[\d.]+-arm)\s*$", text, re.M)
        if runners:
            require(p in runner_paths and set(runners) == {runner}, f"runner ownership drift: {p}")
        if java_consumers(p, text):
            observed_dynamic_paths.add(p)
        calls = forwarded_callers(p, text)
        if calls:
            observed_dynamic_paths.add(p)
            observed_callees.update(calls)
    require(observed_callees == REUSABLE, "missing reusable Java LTS caller authority")
    require(dynamic_paths == observed_dynamic_paths and len(dynamic_paths) == len(channel["source_paths"]),
            "Dynamic Java ownership paths differ from actual consumers/callers")
    for p in runner_paths:
        labels = re.findall(r"ubuntu-\d+\.\d+-arm", read(p))
        require(labels and set(labels) == {runner}, f"ARM64 declaration/fixture mismatch: {p}")
    require('package-ecosystem: "gomod"' in read(".github/dependabot.yml")
            and 'directory: "/.github/tools/actionlint"' in read(".github/dependabot.yml"),
            "actionlint native updater absent")
    print(json.dumps({"node": node, "runner": runner, "java": "latest-lts"}, sort_keys=True))
    return node, runner, "latest-lts"


def fetch(url):
    with urlopen(url, timeout=25) as response:
        return response.read().decode("utf-8")


# The local opt-in check executes the same immutable parser bytes that the
# canonical v3 workflow embeds. Never load a second module or cached bytecode.
AZUL_LTS_V3_PARSER_SHA256 = "7a0fb177eaf255dddf1dd0e174e42614e530e6d9a81d2ddcf33f57cbea853289"

def verified_azul_lts_v3_source(raw):
    require(hashlib.sha256(raw).hexdigest() == AZUL_LTS_V3_PARSER_SHA256,
            "immutable azul-lts/v3 parser bytes changed")
    return raw.decode("utf-8")


_azul_parser_path = Path(__file__).with_name("azul_lts_v3.py").resolve()
_azul_source = verified_azul_lts_v3_source(_azul_parser_path.read_bytes())
_azul_namespace = {"__name__": "_markflow_azul_lts_v3_verified", "__file__": str(_azul_parser_path)}
exec(compile(_azul_source, str(_azul_parser_path), "exec"), _azul_namespace)
MAX_RESPONSE_BYTES = _azul_namespace["MAX_RESPONSE_BYTES"]


def parse_azul_lts(data):
    return int(_azul_namespace["parse_azul_lts"](data))


class NoAzulRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise ValueError("unexpected Azul metadata redirect")


class AzulMetadataError(ValueError):
    pass


class _AzulChunkLineStream:
    """Observe stdlib HTTPResponse payload reads and validate chunk delimiters.

    The standard decoder tolerates a missing trailer terminator and discards
    the two bytes following a chunk without checking CRLF. This narrow guard
    tracks its already-open Azul stream's size/line and payload-read boundaries;
    it does not implement another decoder, opener, redirect, or TLS policy.
    Unexpected decoder behavior fails closed.
    """
    def __init__(self, stream):
        self.stream = stream
        self.state = "size"
        self.remaining = 0
        self.line_bytes = 0

    def readline(self, size=-1):
        if self.state not in {"size", "trailers"}:
            raise HTTPException("unexpected Azul chunk line")
        # Enforce a line cap even if a future decoder passes an unlimited
        # readline size; default HTTPResponse's own limit remains in effect.
        size = 65537 if size < 0 else min(size, 65537)
        line = self.stream.readline(size)
        if len(line) > 65536:
            raise HTTPException("Azul chunk line exceeds cap")
        self.line_bytes += len(line)
        if self.line_bytes > MAX_RESPONSE_BYTES:
            raise HTTPException("Azul chunk framing exceeds cap")
        if not line.endswith(b"\r\n"):
            raise HTTPException("Azul chunk or trailer line lacks CRLF")
        if self.state == "size":
            token = line[:-2].partition(b";")[0]
            if not re.fullmatch(rb"[0-9A-Fa-f]+", token):
                raise HTTPException("invalid Azul chunk size")
            self.remaining = int(token, 16)
            if self.remaining > MAX_RESPONSE_BYTES:
                raise HTTPException("Azul metadata chunk too large")
            self.state = "payload" if self.remaining else "trailers"
        elif line == b"\r\n":
            self.state = "done"
        return line

    def read(self, size=-1):
        if self.state == "payload":
            if size < 0 or size > self.remaining:
                raise HTTPException("unexpected Azul chunk payload read")
            data = self.stream.read(size)
            self.remaining -= len(data)
            if not self.remaining:
                self.state = "delimiter"
            return data
        if self.state == "delimiter" and size == 2:
            data = self.stream.read(size)
            if data != b"\r\n":
                raise HTTPException("Azul chunk payload lacks final CRLF")
            self.state = "size"
            return data
        raise HTTPException("unexpected Azul chunk body read")

    def readinto(self, buffer):
        # CPython 3.9 may decode chunks via readinto rather than read.
        # Reuse the same bounded payload/delimiter state and accounting.
        data = self.read(len(buffer))
        buffer[:len(data)] = data
        return len(data)

    def __getattr__(self, name):
        return getattr(self.stream, name)


def read_azul_body(response, limit=MAX_RESPONSE_BYTES):
    """Require successful metadata status and complete bounded body framing."""
    if response.status != 200:
        raise AzulMetadataError("Azul metadata HTTP status is not 200")
    # HTTPResponse may produce a partial header map without raising; do not
    # treat a lost/malformed declaration as a valid EOF-delimited response.
    if response.headers.defects:
        raise AzulMetadataError("invalid Azul metadata HTTP response headers")
    lengths = response.headers.get_all("Content-Length", [])
    transfers = response.headers.get_all("Transfer-Encoding", [])
    expected = None
    if transfers and (len(transfers) != 1
                      or transfers[0].strip(" \t").lower() != "chunked"
                      or not response.chunked):
        raise AzulMetadataError("unsupported or ambiguous Azul metadata transfer encoding")
    if lengths:
        if len(lengths) != 1 or transfers:
            raise AzulMetadataError("ambiguous Azul metadata response length")
        value = lengths[0].strip(" \t")
        if not re.fullmatch(r"[0-9]+", value):
            raise AzulMetadataError("invalid Azul metadata response length")
        try:
            expected = int(value)
        except ValueError as exc:
            raise AzulMetadataError("invalid Azul metadata response length") from exc
        if expected > limit:
            raise AzulMetadataError("Azul metadata response too large")
    chunk_lines = None
    if transfers:
        # Keep HTTPResponse's existing chunk payload decoder/size checks.
        # The final trailer delimiter must actually have been read, not
        # inferred from EOF after a syntactically valid JSON payload.
        if not isinstance(response, HTTPResponse) or response.fp is None:
            raise AzulMetadataError("Azul chunk framing cannot be verified")
        chunk_lines = _AzulChunkLineStream(response.fp)
        response.fp = chunk_lines
    try:
        data = response.read(limit + 1)
    except HTTPException as exc:
        raise AzulMetadataError("incomplete Azul metadata response") from exc
    if len(data) > limit:
        raise AzulMetadataError("Azul metadata response too large")
    if chunk_lines is not None and (chunk_lines.state != "done" or not response.isclosed()):
        raise AzulMetadataError("incomplete Azul metadata chunk terminator")
    # HTTPResponse.read(amount) can return a short read without IncompleteRead.
    # A valid JSON prefix is not a complete declared HTTP response.
    if expected is not None and len(data) != expected:
        raise AzulMetadataError("incomplete Azul metadata response")
    return data


def fetch_azul_lts():
    # The canonical CI lookup does not follow redirects. The optional local
    # check keeps this exact authority and reads only its bounded raw bytes.
    try:
        with build_opener(NoAzulRedirect()).open(JAVA_LTS_AUTHORITY, timeout=25) as response:
            require(response.geturl() == JAVA_LTS_AUTHORITY, "unexpected Azul metadata redirect")
            data = read_azul_body(response)
    except AzulMetadataError:
        raise
    except (HTTPException, ValueError) as exc:
        raise AzulMetadataError("invalid Azul metadata HTTP response") from exc
    return parse_azul_lts(data)


def upstream(current):
    actual = (
        parse_node_lts(json.loads(fetch("https://nodejs.org/dist/index.json"))),
        parse_runner_catalog(fetch("https://raw.githubusercontent.com/actions/runner-images/main/README.md")),
        fetch_azul_lts(),
    )
    print(json.dumps({"observed": current, "upstream_targets": actual}))
    node, runner, java = actual
    pkg = json.loads(read("webview/package.json"))
    major = int(node.split(".")[0])
    require(major >= int(pkg["engines"]["node"][2:]), "Node LTS below supported floor")
    require(pkg["devDependencies"]["@types/node"].startswith(f"^{major}."),
            "Node LTS types major needs ordinary Dependabot/compatibility review")
    require(current == ("lts/*", runner, "latest-lts"),
            "runner drift: ordinary reviewed migration required")
    require(type(java) is int and java >= int(re.search(r"(?m)^pluginJavaRelease = (\d+)$", read("gradle.properties"))[1]),
            "upstream LTS below supported plugin target")


def self_test():
    fixture = ("name: publisher\njobs:\n" + RESOLVER_CALL +
               "  job:\n    needs: java-lts\n    env:\n      JAVA_LTS_MAJOR: " + LTS_OUTPUT + "\n    steps:\n"
               "      - name: Setup Java\n        uses: actions/setup-java@" + "b"*40 + "\n"
               "        with:\n          distribution: zulu\n"
               "          java-version: " + LTS_OUTPUT + "\n          check-latest: true\n")
    publisher = ".github/workflows/dependency-submission.yml"
    assert java_consumers(publisher, fixture) == 1
    optional = fixture.replace("    needs: java-lts\n",
                               "    needs: [headEvidence, java-lts, starterEvidence]\n"
                               + OPTIONAL_DEPENDENCY_GUARD + "\n")
    assert java_consumers(publisher, optional) == 1
    for unsafe in (
        optional.replace(" && needs.java-lts.result == 'success'", ""),
        optional.replace("needs.java-lts.result == 'success'", "needs.java-lts.result == 'skipped'"),
        optional.replace("needs.java-lts.result == 'success'", "needs.java-lts.result == 'failure'"),
        optional.replace("needs.java-lts.result == 'success'", "needs.java-lts.result == 'cancelled'"),
        optional.replace(" && needs.java-lts.result", " || needs.java-lts.result"),
        optional.replace("headEvidence, java-lts, starterEvidence", "headEvidence, starterEvidence"),
        optional.replace("headEvidence, java-lts, starterEvidence", "java-lts, starterEvidence"),
        optional.replace("!cancelled()", "always()"),
        optional.replace("    env:", "    continue-on-error: true\n    env:"),
        optional.replace("        uses: actions/setup-java@", "        if: always()\n        uses: actions/setup-java@"),
    ):
        try:
            java_consumers(publisher, unsafe)
        except ValueError:
            pass
        else:
            raise AssertionError("unsafe optional-dependency Java LTS fixture accepted")
    reusable = ".github/workflows/native-runtime-evidence.yml"
    pure = fixture.replace(RESOLVER_CALL, "").replace("name: publisher\n", "name: pure\non:\n  workflow_call:\n    inputs:\n      java_lts:\n        required: true\n        type: string\n").replace("    needs: java-lts\n", "").replace(LTS_OUTPUT, LTS_INPUT)
    assert java_consumers(reusable, pure) == 1
    caller = ("name: caller\njobs:\n" + RESOLVER_CALL + "  evidence:\n    needs: java-lts\n    uses: $/" + reusable
              + "\n    with:\n      java_lts: " + LTS_OUTPUT + "\n")
    assert forwarded_callers("caller", caller) == {reusable}
    for fn, source in (
        (lambda t: java_consumers(publisher, t), fixture.replace("needs: java-lts", "needs: missing")),
        (lambda t: java_consumers(publisher, t), fixture.replace("java-version: " + LTS_OUTPUT, "java-version: 25")),
        (lambda t: java_consumers(publisher, t), fixture.replace("JAVA_LTS_MAJOR: " + LTS_OUTPUT, "JAVA_LTS_MAJOR: 25")),
        (lambda t: java_consumers(publisher, t), fixture.replace("permissions: {}", "permissions: {contents: write}")),
        (lambda t: java_consumers(publisher, t), fixture.replace("check-latest: true", "check-latest: false")),
        (lambda t: java_consumers(publisher, t), fixture.replace("    needs: java-lts", "    needs: java-lts\n    if: always()")),
        (lambda t: java_consumers(reusable, t), pure.replace("  workflow_call:", "  workflow_dispatch:\n  workflow_call:")),
        (lambda t: java_consumers(reusable, t), pure.replace("required: true", "required: false")),
        (lambda t: forwarded_callers("caller", t), caller.replace("java_lts: " + LTS_OUTPUT, "java_lts: 25")),
        (lambda t: forwarded_callers("caller", t), caller.replace("needs: java-lts", "needs: missing")),
        (lambda t: forwarded_callers("caller", t), caller.replace("permissions: {}", "permissions: {contents: write}")),
        (verify_resolver, read(RESOLVER).replace("permissions: {}", "permissions: {contents: write}")),
    ):
        try:
            fn(source)
        except ValueError:
            pass
        else:
            raise AssertionError("unsafe Java LTS fixture accepted")
    try:
        NoAzulRedirect().redirect_request(None, None, 302, "Found", {}, JAVA_LTS_AUTHORITY)
    except ValueError:
        pass
    else:
        raise AssertionError("Azul metadata redirect accepted")
    package = {"java_version": [25, 0, 1], "availability_type": "CA"}
    assert parse_azul_lts(json.dumps([
        package, {"java_version": [21], "availability_type": "CA",
                  "release_status": "ga", "support_term": "lts"}
    ]).encode()) == 25
    assert parse_azul_lts(b'[{"java_version":[1],"availability_type":"CA"}]') == 1
    for unsafe in (
        {}, [], [package] * 100, [package, None], [{}],
        [{"java_version": [25]}],
        [{**package, "java_version": []}],
        [{**package, "java_version": [0]}],
        [{**package, "java_version": [True]}],
        [{**package, "java_version": [25.0]}],
        [{**package, "java_version": [25, -1]}],
        [{**package, "java_version": [25, "0"]}],
        [{**package, "java_version": [25, 0.5]}],
        [{**package, "availability_type": "SA"}],
        [{**package, "availability_type": None}],
        [{**package, "release_status": "ea"}],
        [{**package, "support_term": "sts"}],
        [{**package, "support_term": None}],
    ):
        try:
            parse_azul_lts(json.dumps(unsafe).encode())
        except ValueError:
            pass
        else:
            raise AssertionError("invalid Azul LTS package fixture accepted")
    for metadata, expected in (
        (b'[{"java_version":[25,0,5],"availability_type":"CA","other":2.5e1}]', 25),
        (b'[{"java_version":[25e0],"availability_type":"CA"}]', None),
        (b'[{"java_version":[25,0e0],"availability_type":"CA"}]', None),
        (b'[{"java_version":[25,-0],"availability_type":"CA"}]', None),
        (b'[{"java_version":[25,-0e0],"availability_type":"CA"}]', None),
        (b'[{"java_version":[25,0.0],"availability_type":"CA"}]', None),
        (b'[{"java_version":[25,true],"availability_type":"CA"}]', None),
        (b'[{"java_version":[25,NaN],"availability_type":"CA"}]', None),
        (b'[{"java_version":[25,01],"availability_type":"CA"}]', None),
        (b'[{"java_version":[25],"availability_type":"CA"}] extra', None),
        (b'[{"java_version":[25e0],"java_version":[25],"availability_type":"CA"}]', None),
        (b'[{"java_version":[25],"availability_type":"CA","release_status":"ea","release_status":"ga"}]', None),
        (b'[{"java_version":[25],"availability_type":"CA","other":{"k":1,"k":1}}]', None),
        (b"", None),
        (b" " * (MAX_RESPONSE_BYTES + 1), None),
    ):
        try:
            observed = parse_azul_lts(metadata)
        except ValueError:
            if expected is not None:
                raise
        else:
            assert expected is not None and observed == expected
    try:
        verified_azul_lts_v3_source(_azul_parser_path.read_bytes() + b"# altered\n")
    except ValueError:
        pass
    else:
        raise AssertionError("altered Azul parser bytes accepted")
    # Exercise the real stdlib HTTP response framing, not just a mock read.
    from io import BytesIO

    # Exercise the readinto adapter even on runtimes whose HTTPResponse
    # normally reads via read(). CPython 3.9 uses this path for actual chunks.
    guard = _AzulChunkLineStream(BytesIO(b"3\r\nabc\r\n0\r\n\r\n"))
    assert guard.readline() == b"3\r\n"
    payload = bytearray(3)
    assert guard.readinto(memoryview(payload)[:2]) == 2
    assert guard.readinto(memoryview(payload)[2:]) == 1
    assert payload == b"abc" and guard.state == "delimiter"
    assert guard.read(2) == b"\r\n"
    assert guard.readline() == b"0\r\n" and guard.readline() == b"\r\n"
    assert guard.state == "done"
    guard = _AzulChunkLineStream(BytesIO(b"2\r\nab\r\n"))
    guard.readline()
    try:
        guard.readinto(bytearray(3))
    except HTTPException:
        pass
    else:
        raise AssertionError("oversized Azul readinto accepted")

    class FixtureSocket:
        def __init__(self, raw):
            self.raw = raw

        def makefile(self, *args, **kwargs):
            return BytesIO(self.raw)

    def framed(headers, body, status=b"200 OK"):
        wire = b"HTTP/1.1 " + status + b"\r\n" + headers + b"\r\n" + body
        response = HTTPResponse(FixtureSocket(wire))
        response.begin()
        return response

    body = json.dumps([package]).encode("utf-8")
    length = f"Content-Length: {len(body)}\r\n".encode("ascii")
    chunk = f"{len(body):x}\r\n".encode("ascii") + body + b"\r\n"
    multi_chunk = b"2;x=y\r\n" + body[:2] + b"\r\n" + f"{len(body)-2:x}\r\n".encode() + body[2:] + b"\r\n"
    for headers, payload in (
        (length, body),
        (b"", body),
        (b"Transfer-Encoding: chunked\r\n", chunk + b"0\r\n\r\n"),
        (b"transfer-encoding: ChUnKeD\r\n", chunk + b"0\r\n\r\n"),
        (b"Transfer-Encoding: chunked\r\n", chunk + b"0\r\nX-Example: complete\r\n\r\n"),
        (b"Transfer-Encoding: chunked\r\n", multi_chunk + b"0\r\n\r\n"),
    ):
        with framed(headers, payload) as response:
            assert parse_azul_lts(read_azul_body(response, len(body))) == 25
    for status in (b"201 Created", b"204 No Content", b"206 Partial Content",
                   b"302 Found", b"307 Temporary Redirect"):
        with framed(length, body, status=status) as response:
            try:
                read_azul_body(response, len(body))
            except AzulMetadataError:
                pass
            else:
                raise AssertionError("non-200 Azul metadata response accepted")
    # The standalone v3 CLI requires a transport-owned status trailer. The
    # local HTTP reader separately checks response.status before raw parsing.
    parse_curl_azul_lts = _azul_namespace["parse_curl_azul_lts"]
    assert parse_curl_azul_lts(body + b"\n200\n") == "25"
    assert parse_curl_azul_lts(body.ljust(MAX_RESPONSE_BYTES, b" ") + b"\n200\n") == "25"
    for invalid in (body, body + b"\n206\n", body + b"\n302\n", body + b"\n307\n",
                    body + b"\n404\n", body + b"\n000\n",
                    body + b"\n200\n\n", body + b"200",
                    b" " * (MAX_RESPONSE_BYTES + 1) + b"\n200\n"):
        try:
            parse_curl_azul_lts(invalid)
        except ValueError:
            pass
        else:
            raise AssertionError("invalid Azul curl status record accepted")
    # Header parser defects must not silently turn a malformed declared
    # response into accepted EOF framing.
    malformed_headers = b"Invalid-Header-Without-Colon\r\n" + f"Content-Length: {len(body) + 10}\r\n".encode()
    with framed(malformed_headers, body) as response:
        assert response.headers.defects and response.headers.get("Content-Length") is None
        try:
            read_azul_body(response, len(body) + 10)
        except AzulMetadataError:
            pass
        else:
            raise AssertionError("malformed Azul headers accepted")
    with framed(length, body) as response:
        response.headers.replace_header("Content-Length", "9" * 5000)
        try:
            read_azul_body(response, len(body))
        except AzulMetadataError:
            pass
        else:
            raise AssertionError("oversized Azul response length accepted")
    for headers, payload, limit in (
        (f"Content-Length: {len(body) + 10}\r\n".encode("ascii"), body, len(body) + 10),
        (b"Content-Length: not-a-number\r\n", body, len(body)),
        (length + length, body, len(body)),
        (length + b"Transfer-Encoding: chunked\r\n", chunk + b"0\r\n\r\n", len(body)),
        (length, body, len(body) - 1),
        (b"", body, len(body) - 1),
        (b"Transfer-Encoding: chunked\r\n", chunk, len(body)),
        (b"Transfer-Encoding: chunked\r\n", chunk + b"0\r\n", len(body)),
        (b"Transfer-Encoding: chunked\r\n", chunk + b"0\r\n\n", len(body)),
        (b"Transfer-Encoding: chunked\r\n", chunk + b"0\r\nX-Example: partial\r\n", len(body)),
        (b"Transfer-Encoding: chunked\r\n", chunk + b"0\n\r\n", len(body)),
        (b"Transfer-Encoding: chunked\r\n", chunk[:-2] + b"xx0\r\n\r\n", len(body)),
        (b"Transfer-Encoding: chunked\r\n", chunk + b"+0\r\n\r\n", len(body)),
        (b"Transfer-Encoding: chunked\r\n", chunk + b"0\r\nX-Long: " + b"x" * 65536 + b"\r\n\r\n", len(body)),
        (b"Transfer-Encoding: chunked\r\n", multi_chunk[:-2] + b"xx0\r\n\r\n", len(body)),
        (b"Transfer-Encoding: chunked\r\n", b"f" * 5000 + b"\r\n", len(body)),
        (b"Transfer-Encoding: gzip\r\n", body, len(body)),
        # Trailing whitespace can leave stdlib's chunked flag false despite
        # the normalized header token: do not then parse raw bytes as JSON.
        (b"Transfer-Encoding: chunked \r\n", body, len(body)),
        (b"Transfer-Encoding: gzip, chunked\r\n", body, len(body)),
        (b"Transfer-Encoding: chunked\r\nTransfer-Encoding: gzip\r\n",
         chunk + b"0\r\n\r\n", len(body)),
        (b"Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n",
         chunk + b"0\r\n\r\n", len(body)),
    ):
        try:
            with framed(headers, payload) as response:
                read_azul_body(response, limit)
        except AzulMetadataError:
            pass
        else:
            raise AssertionError("invalid Azul metadata response framing accepted")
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
