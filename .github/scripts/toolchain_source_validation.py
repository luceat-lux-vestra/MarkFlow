"""Complete-source admission for trusted workflow maintenance, not patch exceptions."""
from __future__ import annotations

import re
import subprocess
import tempfile
from pathlib import Path
from unittest.mock import patch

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


def classify_delta(entries, base_source, head_source, path, relevant):
    require(isinstance(entries, list) and len(entries) <= 3000,
            "invalid or over-budget exact changed-file inventory")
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


def git_bytes(repository, *args):
    try:
        return subprocess.check_output(["git", "-C", str(repository), *args])
    except subprocess.CalledProcessError as exc:
        raise ValueError("exact composition Git read failed") from exc


def composition_source(repository, revision, path):
    require(SHA.fullmatch(revision or ""), "invalid source revision")
    return git_bytes(repository, "show", revision + ":" + path).decode("utf-8")


def exact_delta(repository, before, after):
    # No rename inference: a move is an explicit deletion/addition, so neither
    # side can disappear from the scope or bypass trusted workflow validation.
    data = git_bytes(repository, "diff", "--no-ext-diff", "--no-textconv",
                     "--no-renames", "--name-status", "-z", before, after, "--")
    if not data:
        return []
    require(data.endswith(b"\0"), "incomplete exact Git path inventory")
    fields = data[:-1].split(b"\0")
    require(len(fields) % 2 == 0, "malformed exact Git path inventory")
    statuses = {b"A": "added", b"M": "modified", b"D": "removed", b"T": "changed"}
    require(all(fields[i] in statuses for i in range(0, len(fields), 2)),
            "unsupported exact Git path status")
    return [{"status": statuses[fields[i]], "filename": fields[i+1].decode("utf-8")}
            for i in range(0, len(fields), 2)]


def classify_composition(repository, expected_head, expected_base, expected_merge, path, relevant, *, force_runtime=False):
    require(all(SHA.fullmatch(x or "") for x in (expected_head, expected_base, expected_merge)),
            "invalid exact composition revisions")
    require(git_bytes(repository, "rev-parse", "HEAD").decode().strip() == expected_merge,
            "composition checkout mismatch")
    parents = git_bytes(repository, "rev-list", "--parents", "-n", "1", expected_merge).decode().split()
    require(parents == [expected_merge, expected_base, expected_head],
            "composition parents mismatch")
    base_source = composition_source(repository, expected_base, path)
    merged_source = composition_source(repository, expected_merge, path)
    # The path list and semantic comparison describe the SAME base-to-merge
    # delta, not a mutable PR diff or a comparison against the branch tip's
    # divergent head. Only the merged workflow is the target composition.
    required = classify_delta(exact_delta(repository, expected_base, expected_merge),
                              base_source, merged_source, path, relevant)
    # Mandatory semantic admission above always runs. A forced or already
    # required runtime proof needs no further narrowing scan.
    if force_runtime or required:
        return True
    # The runtime adapter still executes over the exact PR HEAD. If the target
    # branch supplied relevant changes not present there, require runtime proof
    # rather than treating the two source views as interchangeable.
    head_source = composition_source(repository, expected_head, path)
    head_delta = exact_delta(repository, expected_head, expected_merge)
    # This second delta is for scope only, not maintenance admission: the
    # merged workflow has already been checked against its trusted base.
    # A bounded optional scan can only make the route more conservative.
    # Its size must not reject otherwise valid mandatory proof.
    return (len(head_delta) > 3000 or head_source != merged_source
            or any(row["filename"] in relevant for row in head_delta))


def composition_self_test():
    with tempfile.TemporaryDirectory(prefix="markflow-composition-") as directory:
        root = Path(directory)
        repository = root / "source"
        repository.mkdir()

        def git(*args):
            return git_bytes(repository, *args).decode().strip()

        def write(path, source):
            file = repository / path
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(source, encoding="utf-8")

        def commit(message):
            git("add", "--all")
            git("commit", "-q", "-m", message)
            return git("rev-parse", "HEAD")

        def rejects(check):
            try:
                check()
            except ValueError:
                return
            raise AssertionError("invalid composition accepted")

        git("init", "-q", "--initial-branch=base")
        git("config", "user.name", "Composition Fixture")
        git("config", "user.email", "fixture@example.invalid")
        git("config", "commit.gpgsign", "false")
        for path in (CODEQL, PUBLISHER):
            write(path, "ancestor workflow\n")
        write("README.md", "ancestor\n")
        commit("ancestor")
        git("checkout", "-q", "-b", "head")
        write("README.md", "head-only change\n")
        head = commit("head")
        git("checkout", "-q", "base")
        for path in (CODEQL, PUBLISHER):
            write(path, "trusted target-only workflow\n")
        base = commit("target")
        git("merge", "-q", "--no-ff", "--no-edit", "head")
        merge = git("rev-parse", "HEAD")

        # Match the production depth-two checkout, including both parents.
        shallow = root / "shallow"
        git_bytes(root, "clone", "-q", "--no-tags", "--depth=2",
                  "--branch", "base", repository.as_uri(), str(shallow))
        assert exact_delta(shallow, base, merge) == [
            {"status": "modified", "filename": "README.md"}]
        for path in (CODEQL, PUBLISHER):
            relevant = {path}
            assert composition_source(shallow, base, path) == composition_source(shallow, merge, path)
            assert composition_source(shallow, head, path) != composition_source(shallow, merge, path)
            assert classify_composition(shallow, head, base, merge, path, relevant)
            # The forced route performs the exact mandatory delta only.
            actual_delta = exact_delta
            def scoped_delta(repo, before, after):
                assert before == base, "forced route attempted optional narrowing"
                return actual_delta(repo, before, after)
            with patch(__name__ + ".exact_delta", side_effect=scoped_delta):
                assert classify_composition(shallow, head, base, merge, path, relevant, force_runtime=True)
            # An oversized optional scope cannot stop full runtime proof.
            def large_optional(repo, before, after):
                if before == head:
                    return [{"status": "added", "filename": "extra/" + str(i)} for i in range(3001)]
                return actual_delta(repo, before, after)
            with patch(__name__ + ".exact_delta", side_effect=large_optional):
                assert classify_composition(shallow, head, base, merge, path, relevant)
            rejects(lambda: classify_composition(shallow, base, head, merge, path, relevant))
            rejects(lambda: classify_composition(shallow, head, base, head, path, relevant))
            rejects(lambda: classify_composition(shallow, base, head, merge, path, relevant, force_runtime=True))

        git("checkout", "-q", "-b", "ordinary")
        write("README.md", "ordinary source-only change\n")
        ordinary = commit("ordinary")
        git("checkout", "-q", "base")
        git("merge", "-q", "--no-ff", "--no-edit", "ordinary")
        ordinary_merge = git("rev-parse", "HEAD")
        for path in (CODEQL, PUBLISHER):
            assert not classify_composition(repository, ordinary, merge, ordinary_merge, path, {path})
            # All workflow bytes are equal here. Only the oversized optional
            # path set should change the narrowing result to full proof.
            actual_delta = exact_delta
            def large_ordinary_optional(repo, before, after):
                if before == ordinary:
                    return [{"status": "added", "filename": "extra/" + str(i)} for i in range(3001)]
                return actual_delta(repo, before, after)
            with patch(__name__ + ".exact_delta", side_effect=large_ordinary_optional):
                assert classify_composition(repository, ordinary, merge, ordinary_merge, path, {path})

        git("checkout", "-q", "-b", "unsafe")
        write(CODEQL, "unreviewed workflow semantics\n")
        unsafe = commit("unsafe")
        git("checkout", "-q", "base")
        git("merge", "-q", "--no-ff", "--no-edit", "unsafe")
        unsafe_merge = git("rev-parse", "HEAD")
        rejects(lambda: classify_composition(repository, unsafe, ordinary_merge, unsafe_merge, CODEQL, {CODEQL}))
        rejects(lambda: classify_composition(repository, unsafe, ordinary_merge, unsafe_merge, CODEQL, {CODEQL}, force_runtime=True))


def self_test():
    composition_self_test()
    a, b, c = "a"*40, "b"*40, "c"*40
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
        assert classify_delta(rows[0], base, head, path, relevant)
        assert classify_delta(rows[0], head, head.replace(c, a), path, relevant)
        assert classify_delta([{"filename": SELECTOR, "status": "modified"}], head, head, path, relevant)
        assert not classify_delta([{"filename": "README.md", "status": "modified"}], head, head, path, relevant)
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
        assert classify_delta(rows[0], dynamic_base, dynamic, path, relevant)
        for changed_dynamic in (
            dynamic.replace("permissions: {}", "permissions: {contents: write}", 1),
            dynamic.replace("    uses: $/.github/workflows/java-lts.yml", "    uses: external/repo/.github/workflows/java-lts.yml@main"),
            dynamic.replace("JAVA_LTS_MAJOR: " + LTS_OUTPUT, "JAVA_LTS_MAJOR: 25"),
            dynamic.replace("java-version: " + LTS_OUTPUT, "java-version: 25"),
            dynamic.replace("check-latest: true", "check-latest: false"),
            dynamic_base,
        ):
            try:
                classify_delta(rows[0], dynamic, changed_dynamic, path, relevant)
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
        cases = [(rows[0], base, bad) for bad in bad_sources] + [
            (rows[0], "", head),
            (rows[0] * 2, base, head),
            ([{"filename": "../bad", "status": "modified"}], base, head),
            ([{"filename": "x", "status": "renamed", "previous_filename": path}], base, head),
            ([{"filename": path, "status": "removed"}], base, head),
            ([{"filename": "README.md", "status": "modified"}], base, head),
        ]
        for args in cases:
            try:
                classify_delta(*args, path, relevant)
            except ValueError:
                pass
            else:
                raise AssertionError("unsafe trusted workflow change accepted")
