"""Complete-source admission for trusted workflow maintenance, not patch exceptions."""
from __future__ import annotations

import re

SHA = re.compile(r"[0-9a-f]{40}\Z")
CODEQL = ".github/workflows/codeql.yml"
PUBLISHER = ".github/workflows/dependency-submission.yml"
SELECTOR = ".java-version"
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


def normalize(source, path, *, candidate):
    require(isinstance(source, str) and source, "missing exact workflow source")
    require(path in {CODEQL, PUBLISHER}, "unsupported trusted workflow")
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
