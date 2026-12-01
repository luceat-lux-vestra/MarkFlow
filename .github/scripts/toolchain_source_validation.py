"""Complete-source admission for trusted workflow maintenance, not patch exceptions."""
from __future__ import annotations

import re

SHA = re.compile(r"[0-9a-f]{40}\Z")
CODEQL = ".github/workflows/codeql.yml"
PUBLISHER = ".github/workflows/dependency-submission.yml"
SELECTOR = ".java-version"
RESOLVER = ".github/workflows/java-lts.yml"
LTS_OUTPUT = "$" + "{{ needs.java-lts.outputs.major }}"
RESOLVER_CALL = "  java-lts:\n    uses: $/.github/workflows/java-lts.yml\n    permissions: {}\n\n"
ACTION = re.compile(r"(?m)^([ \t]*(?:- )?uses: )([A-Za-z0-9_.-]+/[A-Za-z0-9_./-]+)@([0-9a-f]{40})(?:[ \t]+#[^\n]*)?$")
RUNNER = re.compile(r"(?m)^(    runs-on: )ubuntu-[0-9]+\.[0-9]+-arm$")
JAVA = re.compile(
    r"(?m)^      - name: Setup (?:supported )?Java[^\n]*\n"
    r"(?P<condition>        if: [^\n]+\n)?"
    r"(?P<action>        uses: actions/setup-java@[0-9a-f]{40}(?:[ \t]+#[^\n]*)?\n)"
    r"        with:\n          distribution: zulu\n"
    r"(?P<version>          java-version(?:-file: (?:[.]maintenance-source/)?[.]java-version|: '?[1-9][0-9]*'?))\n"
    r"          check-latest: true\n"
)
PROVISION = re.compile(
    r"(?m)^      - name: Fetch exact maintenance Java selector\n"
    r"(?P<condition>        if: [^\n]+\n)?"
    r"        uses: actions/checkout@(?P<pin>[0-9a-f]{40})(?:[ \t]+#[^\n]*)?\n"
    r"        with:\n          ref: \$\{\{ github.workflow_sha \}\}\n"
    r"          path: [.]maintenance-source\n          sparse-checkout: [.]java-version\n"
    r"          sparse-checkout-cone-mode: false\n          persist-credentials: false\n\n"
    r"      - name: Verify maintenance Java selector source\n"
    r"(?P<verify_condition>        if: [^\n]+\n)?"
    r"        env:\n          MAINTENANCE_SHA: \$\{\{ github.workflow_sha \}\}\n"
    r"        run: \|\n          set -euo pipefail\n"
    r'          test "\$\(git -C [.]maintenance-source rev-parse HEAD\)" = "\$MAINTENANCE_SHA"\n'
    r"          test -s [.]maintenance-source/[.]java-version\n\n"
)


def require(ok, message):
    if not ok:
        raise ValueError(message)


def action_pins(source):
    pins = {}
    for match in ACTION.finditer(source):
        pins.setdefault(match[2], set()).add(match[3])
    return pins


def normalize_dynamic(source, path):
    """Remove only the exact, reviewed LTS DAG additions for source comparison."""
    require(source.count(RESOLVER_CALL) == 1
            and source.count("    uses: $/.github/workflows/java-lts.yml") == 1
            and "\njobs:\n" + RESOLVER_CALL in source,
            "isolated local resolver call required")
    source = source.replace(RESOLVER_CALL, "", 1)
    job_id = "analyze" if path == CODEQL else "submitGraph"
    match = re.search(r"(?m)^  " + job_id + r":\n[\s\S]*?(?=^  [A-Za-z0-9_-]+:[ \t]*$|\Z)", source)
    require(match is not None, "trusted LTS consumer missing")
    job = match.group()
    needs = "    needs: [scan-guard, java-lts]\n" if path == CODEQL else "    needs: java-lts\n"
    require(job.count(needs) == 1 and len(re.findall(r"(?m)^    needs:", job)) == 1,
            "trusted LTS dependency drift")
    job = job.replace(needs, "    needs: scan-guard\n" if path == CODEQL else "", 1)
    env = "      JAVA_LTS_MAJOR: " + LTS_OUTPUT + "\n"
    require(job.count(env) == 1 and job.count("JAVA_LTS_MAJOR:") == 1, "trusted LTS environment drift")
    if path == PUBLISHER:
        require(job.count("    env:\n" + env) == 1, "publisher LTS environment drift")
        job = job.replace("    env:\n" + env, "", 1)
    else:
        job = job.replace(env, "", 1)
    selector = "          java-version: " + LTS_OUTPUT + "\n"
    require(job.count(selector) == 1 and "java-version-file:" not in job, "trusted LTS selector drift")
    job = job.replace(selector, "          java-version: 25\n", 1)
    source = source[:match.start()] + job + source[match.end():]
    if path == PUBLISHER:
        trigger = "      - '" + RESOLVER + "'\n"
        require(source.count(trigger) == 1 and "      - 'gradle.properties'\n" + trigger in source,
                "publisher lacks exact LTS resolver trigger")
        source = source.replace(trigger, "", 1)
    # Canonical comparison token only: never used as a runtime version.
    return normalize(source, path, candidate=False)


def normalize(source, path, *, candidate):
    require(isinstance(source, str) and source, "missing exact workflow source")
    require(path in {CODEQL, PUBLISHER}, "unsupported trusted workflow")
    if LTS_OUTPUT in source or RESOLVER_CALL in source:
        return normalize_dynamic(source, path)
    matches = list(JAVA.finditer(source))
    require(len(matches) == source.count("actions/setup-java@") == 1,
            "unsupported trusted Java setup contract")
    match = matches[0]
    provisions = list(PROVISION.finditer(source))
    native = "java-version-file:" in match["version"]
    start = match.start()
    if candidate or native:
        expected = ".maintenance-source/.java-version" if path == CODEQL else SELECTOR
        require(native and match["version"] == "          java-version-file: " + expected,
                "native Java selector required")
        if path == CODEQL:
            require(len(provisions) == 1, "exact maintenance selector checkout required")
            provision = provisions[0]
            require(provision.end() == match.start()
                    and provision["condition"] == provision["verify_condition"] == match["condition"],
                    "maintenance selector checkout/verification condition or placement drift")
            require(action_pins(source).get("actions/checkout") == {provision["pin"]},
                    "maintenance selector checkout pin differs from source checkout")
            start = provision.start()
        else:
            require(not provisions, "publisher must read its exact main source selector")
    else:
        require(not provisions and re.fullmatch(r"          java-version: (?:[1-9][0-9]*|'[1-9][0-9]*')", match["version"]),
                "unsupported historical numeric selector")
    # The original step name/condition and immutable action identity remain in
    # the comparison. Only the reviewed provision and its version input differ.
    normalized_step = source[match.start():match.end()].replace(match["version"],
                                                                 "          java-version-file: <native-selector>")
    source = source[:start] + normalized_step + source[match.end():]
    if path == PUBLISHER:
        trigger = "      - '.java-version'\n"
        anchor = "      - 'gradle.properties'\n"
        if candidate or native:
            require(source.count(trigger) == 1 and anchor + trigger in source,
                    "publisher lacks exact selector input trigger")
        else:
            require(trigger not in source, "unexpected historical selector trigger")
        source = source.replace(anchor + trigger, anchor)
    return RUNNER.sub(r"\1<explicit-arm64>", ACTION.sub(
        lambda m: m[1] + m[2] + "@<immutable-pin>", source))


def classify(pull, pages, expected_head, expected_base, base_source, head_source, path, relevant):
    require(SHA.fullmatch(expected_head or "") and SHA.fullmatch(expected_base or ""),
            "invalid exact PR revisions")
    require(isinstance(pull, dict) and isinstance(pull.get("head"), dict)
            and isinstance(pull.get("base"), dict), "missing PR metadata")
    require(pull["head"].get("sha") == expected_head and pull["base"].get("sha") == expected_base,
            "PR head/base changed during classification")
    count = pull.get("changed_files")
    require(type(count) is int and 0 < count <= 3000 and isinstance(pages, list)
            and pages and all(isinstance(p, list) for p in pages), "invalid PR file listing")
    entries = [entry for page in pages for entry in page]
    require(len(entries) == count, "incomplete PR changed-file listing")
    def safe(value):
        require(isinstance(value, str) and value and not value.startswith("/")
                and "\\" not in value and all(part not in {"", ".", ".."} for part in value.split("/")),
                "unsafe changed-file path")
        return value
    seen, changed = set(), set()
    for entry in entries:
        require(isinstance(entry, dict), "malformed changed-file entry")
        name = safe(entry.get("filename"))
        require(name not in seen, "duplicate changed-file entry")
        seen.add(name)
        status = entry.get("status")
        require(status in {"added", "modified", "removed", "renamed", "copied", "changed", "unchanged"},
                "unknown changed-file status")
        require(name != path or status == "modified", "unsupported trusted workflow change type")
        changed.add(name)
        if status in {"renamed", "copied"}:
            old = safe(entry.get("previous_filename"))
            require(old != path, "unsupported trusted workflow move")
            changed.add(old)
    require(isinstance(base_source, str) and base_source and isinstance(head_source, str) and head_source,
            "missing exact source")
    require((base_source != head_source) == (path in changed), "changed-file listing/source disagreement")
    if path in changed:
        require(LTS_OUTPUT not in base_source or LTS_OUTPUT in head_source,
                "trusted workflow must not regress to a static selector")
        require(normalize(base_source, path, candidate=False) == normalize(head_source, path, candidate=True),
                "trusted workflow semantics changed beyond reviewed maintenance inputs")
    return bool(changed & relevant)


def self_test():
    a, b, c = "a"*40, "b"*40, "c"*40
    pull = {"head": {"sha": a}, "base": {"sha": b}, "changed_files": 1}
    for path in (CODEQL, PUBLISHER):
        condition = "        if: matrix.language == 'java-kotlin'\n" if path == CODEQL else ""
        base = ("on:\n  push:\n    paths:\n      - 'gradle.properties'\n"
                "permissions: {}\njobs:\n  analyze:\n    runs-on: ubuntu-24.04-arm\n"
                "    permissions:\n      contents: read\n    steps:\n"
                f"      - uses: actions/checkout@{a}\n"
                "      - name: Setup Java\n" + condition
                + f"        uses: actions/setup-java@{a}\n"
                "        with:\n          distribution: zulu\n"
                "          java-version: 25\n          check-latest: true\n"
                f"      - uses: github/codeql-action/init@{a}\n"
                "        with:\n          languages: java-kotlin\n          upload: always\n")
        target = ".maintenance-source/.java-version" if path == CODEQL else SELECTOR
        head = base.replace("java-version: 25", "java-version-file: "+target)
        if path == CODEQL:
            provision = ("      - name: Fetch exact maintenance Java selector\n" + condition
                         + f"        uses: actions/checkout@{a}\n"
                         "        with:\n          ref: \u0024\u007b\u007b github.workflow_sha \u007d\u007d\n"
                         "          path: .maintenance-source\n          sparse-checkout: .java-version\n"
                         "          sparse-checkout-cone-mode: false\n          persist-credentials: false\n\n"
                         "      - name: Verify maintenance Java selector source\n" + condition
                         + "        env:\n          MAINTENANCE_SHA: \u0024\u007b\u007b github.workflow_sha \u007d\u007d\n"
                         "        run: |\n          set -euo pipefail\n"
                         '          test "$(git -C .maintenance-source rev-parse HEAD)" = "$MAINTENANCE_SHA"\n'
                         "          test -s .maintenance-source/.java-version\n\n")
            head = head.replace("      - name: Setup Java\n", provision+"      - name: Setup Java\n")
        else:
            head = head.replace("      - 'gradle.properties'\n", "      - 'gradle.properties'\n      - '.java-version'\n")
        head = head.replace(a, c).replace("ubuntu-24.04-arm", "ubuntu-26.04-arm")
        rows = [[{"filename": path, "status": "modified"}]]
        relevant = {path, SELECTOR}
        assert classify(pull, rows, a, b, base, head, path, relevant)
        assert classify(pull, rows, a, b, head, head.replace(c, a), path, relevant)
        assert classify(pull, [[{"filename": SELECTOR, "status": "modified"}]], a, b, head, head, path, relevant)
        assert not classify(pull, [[{"filename": "README.md", "status": "modified"}]], a, b, head, head, path, relevant)
        # The fixture uses the same exact consumer topology as production.
        dynamic_base = base.replace("jobs:\n  analyze:\n", "jobs:\n  " + ("analyze" if path == CODEQL else "submitGraph") + ":\n")
        if path == CODEQL:
            dynamic_base = dynamic_base.replace("    runs-on:", "    needs: scan-guard\n    env:\n      EXPECTED_SHA: fixture\n    runs-on:", 1)
        dynamic = dynamic_base.replace("jobs:\n", "jobs:\n" + RESOLVER_CALL, 1)
        if path == CODEQL:
            dynamic = dynamic.replace("    needs: scan-guard\n", "    needs: [scan-guard, java-lts]\n", 1)
            dynamic = dynamic.replace("    env:\n", "    env:\n      JAVA_LTS_MAJOR: " + LTS_OUTPUT + "\n", 1)
        else:
            dynamic = dynamic.replace("  submitGraph:\n", "  submitGraph:\n    needs: java-lts\n    env:\n      JAVA_LTS_MAJOR: " + LTS_OUTPUT + "\n", 1)
            dynamic = dynamic.replace("      - 'gradle.properties'\n", "      - 'gradle.properties'\n      - '" + RESOLVER + "'\n")
        dynamic = dynamic.replace("java-version: 25", "java-version: " + LTS_OUTPUT)
        assert classify(pull, rows, a, b, dynamic_base, dynamic, path, relevant)
        for changed_dynamic in (
            dynamic.replace("permissions: {}", "permissions: {contents: write}", 1),
            dynamic.replace("    uses: $/.github/workflows/java-lts.yml", "    uses: external/repo/.github/workflows/java-lts.yml@main"),
            dynamic.replace("JAVA_LTS_MAJOR: " + LTS_OUTPUT, "JAVA_LTS_MAJOR: 25"),
            dynamic.replace("java-version: " + LTS_OUTPUT, "java-version: 25"),
            dynamic.replace("check-latest: true", "check-latest: false"),
            dynamic_base,
        ):
            try:
                classify(pull, rows, a, b, dynamic, changed_dynamic, path, relevant)
            except ValueError:
                pass
            else:
                raise AssertionError("unsafe dynamic trusted source accepted")
        bad_sources = [
            head.replace("check-latest: true", "check-latest: false"),
            head.replace("contents: read", "contents: write"),
            head.replace("ubuntu-26.04-arm", "ubuntu-latest"),
            head.replace("upload: always", "upload: never"),
            head.replace("languages: java-kotlin", "languages: actions"),
            head.replace("actions/setup-java@", "actions/checkout@"),
            head.replace("        uses: actions/setup-java@", "      uses: actions/setup-java@"),
            head.replace("github/codeql-action/init@"+c, "github/codeql-action/init@v4"),
            head.replace("java-version-file: "+target, "java-version: 99"),
            head.replace("java-version-file: "+target, "java-version-file: other-version"),
        ]
        if path == CODEQL:
            bad_sources += [head.replace("github.workflow_sha", "github.sha"),
                            head.replace("persist-credentials: false", "persist-credentials: true"),
                            head.replace("sparse-checkout-cone-mode: false", "sparse-checkout-cone-mode: true"),
                            head.replace(condition, "        if: always()\n", 1)]
        else:
            bad_sources += [head.replace("      - '.java-version'\n", "")]
        cases = [(pull, rows, a, b, base, bad) for bad in bad_sources] + [
            (pull, rows, a, b, "", head),
            (pull, rows, a, c, base, head),
            (pull, rows, c, b, base, head),
            ({**pull, "changed_files": 2}, rows, a, b, base, head),
            (pull, [[{"filename": "../bad", "status": "modified"}]], a, b, base, head),
            (pull, [[{"filename": "x", "status": "renamed", "previous_filename": path}]], a, b, base, head),
            (pull, [[{"filename": path, "status": "removed"}]], a, b, base, head),
            (pull, [[{"filename": "README.md", "status": "modified"}]], a, b, base, head),
        ]
        for args in cases:
            try:
                classify(*args, path, relevant)
            except ValueError:
                pass
            else:
                raise AssertionError("unsafe trusted workflow change accepted")
