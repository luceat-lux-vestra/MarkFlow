#!/usr/bin/env python3
"""Fail-closed PR compatibility adapter for the trusted Gradle dependency publisher."""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

from toolchain_source_validation import PUBLISHER, RESOLVER, RESOLVER_CALL, LTS_OUTPUT, classify_composition, composition_source, self_test as source_self_test

SHA = re.compile(r"[0-9a-f]{40}\Z")
JOB = re.compile(r"^  ([A-Za-z0-9_-]+):\s*$", re.MULTILINE)
PIN_ACTIONS = ("actions/checkout", "actions/setup-java", "gradle/actions/dependency-submission")
RELEVANT_PATHS = frozenset({
    ".java-version",
    RESOLVER,
    ".github/scripts/toolchain_source_validation.py",
    "build.gradle.kts",
    "settings.gradle.kts",
    "gradle.properties",
    ".github/workflows/dependency-submission.yml",
    ".github/workflows/build.yml",
    ".github/scripts/trusted-dependency-submission-validation.py",
    ".github/scripts/check-dependency-submission.sh",
    "gradle/libs.versions.toml",
})
RUNTIME_CONFIGURATION = "intellijPlatformSandboxRuntimeClasspath"
RUNTIME_CONFIGURATION_PATTERN = f"^{RUNTIME_CONFIGURATION}$"
FILTER_LINE = f"dependency-graph-include-configurations: '{RUNTIME_CONFIGURATION_PATTERN}'"
RUNTIME_SCOPE_ENV_LINE = (
    f"DEPENDENCY_GRAPH_RUNTIME_INCLUDE_CONFIGURATIONS: '{RUNTIME_CONFIGURATION_PATTERN}'"
)


def require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def classify(repository, expected_head, expected_base, expected_merge, *, force_runtime=False):
    required = classify_composition(repository, expected_head, expected_base, expected_merge,
                                    PUBLISHER, RELEVANT_PATHS, force_runtime=force_runtime)
    check_contract(composition_source(repository, expected_merge, PUBLISHER),
                   composition_source(repository, expected_merge, ".github/workflows/build.yml"))
    return required


def extract_job(workflow: str, job_id: str) -> str:
    marker = re.search(rf"^  {re.escape(job_id)}:\s*$", workflow, re.MULTILINE)
    require(marker is not None, f"missing PR validation job {job_id}")
    tail = workflow[marker.end():]
    end = JOB.search(tail)
    return tail[:end.start()] if end else tail


def action_pin(text: str, action: str) -> str:
    pins = re.findall(
        rf"uses:\s*{re.escape(action)}@([0-9a-f]{{40}})(?:\s+#.*)?$",
        text, re.MULTILINE,
    )
    require(len(pins) == 1, f"expected exactly one {action} pin")
    return pins[0]


def check_contract(production: str, pr_workflow: str) -> None:
    require("  pull_request:" not in production and "  pull_request_target:" not in production,
            "production dependency publisher must not run on PR events")
    require("      contents: write" in production,
            "production publisher lost contents:write authority")
    require("dependency-graph: generate-and-submit" in production,
            "production publisher is not in generate-and-submit mode")
    require("cache-read-only: true" in production,
            "production publisher may write Gradle cache")
    require("dependency-graph-continue-on-failure: false" in production,
            "production publisher no longer fails closed")
    require(production.count(FILTER_LINE) == 1,
            "production publisher must submit only packaged runtime configuration")
    require(production.count(RUNTIME_SCOPE_ENV_LINE) == 1,
            "production publisher must classify packaged configuration as runtime scope")
    dynamic_verifier = (
        "python3 .github/scripts/trusted-dependency-submission-validation.py verify-main \\" in production
        and "--dir dependency-graph-reports \\" in production
        and '--head "$GITHUB_SHA"' in production
    )
    require(dynamic_verifier,
            "production publisher must verify exact-main packaged runtime graph provenance")
    require("python3 - <<'PY'" not in production,
            "production publisher must not duplicate dependency graph verification inline")

    job = extract_job(pr_workflow, "dependencySubmissionValidation")
    require("    permissions:\n      contents: read\n      pull-requests: read\n" in job,
            "PR dependency adapter permissions must be explicitly read-only")
    require(re.search(r"^\s+\S+:\s*write(?:\s+#.*)?$", job, re.MULTILINE) is None,
            "PR dependency adapter gained write authority")
    require("dependency-graph: generate-and-upload" in job,
            "PR dependency adapter must use generate-and-upload")
    require("dependency-graph: generate-and-submit" not in job,
            "PR dependency adapter must never submit")
    require("cache-read-only: true" in job,
            "PR dependency adapter may write Gradle cache")
    require("dependency-graph-continue-on-failure: false" in job,
            "PR dependency adapter no longer fails closed")
    require("dependency-graph-report-dir: dependency-graph-reports-pr" in job,
            "PR dependency adapter report directory drifted")
    require(job.count(FILTER_LINE) == 1,
            "PR adapter must mirror packaged runtime configuration filter")
    require(job.count(RUNTIME_SCOPE_ENV_LINE) == 1,
            "PR adapter must mirror packaged runtime scope classification")
    for source, job_id in ((production, "submitGraph"), (pr_workflow, "dependencySubmissionValidation")):
        consumer = extract_job(source, job_id)
        require(source.count(RESOLVER_CALL) == 1
                and "\njobs:\n" + RESOLVER_CALL in "\n" + source
                and consumer.count("          java-version: " + LTS_OUTPUT + "\n") == 1
                and consumer.count("      JAVA_LTS_MAJOR: " + LTS_OUTPUT + "\n") == 1
                and consumer.count("          check-latest: true\n") == 1
                and consumer.count("          distribution: zulu\n") == 1
                and "java-version-file:" not in consumer
                and re.findall(r"(?m)^    needs: (.+)$", consumer)
                    == (["java-lts"] if job_id == "submitGraph" else ["[ headEvidence, java-lts ]"]),
                "publisher and PR adapter must share the exact run-level LTS selector")
    for action in PIN_ACTIONS:
        pin = action_pin(production, action)
        if action == "actions/checkout":
            pins = re.findall(r"uses:\s*actions/checkout@([0-9a-f]{40})(?:\s+#.*)?$", job, re.MULTILINE)
            require(pins == [pin, pin], "exact HEAD and composition checkout pins must match production")
            steps = re.split(r"(?m)^      - ", job)
            def checkout_step(name: str) -> str:
                matches = [step for step in steps if step.startswith(f"name: {name}\n")]
                require(len(matches) == 1, f"missing or ambiguous checkout step {name}")
                step = matches[0]
                require(action_pin(step, action) == pin, f"checkout pin drift: {name}")
                require(step.count("persist-credentials:") == 1
                        and "          persist-credentials: false" in step.splitlines(),
                        f"checkout credentials must not persist: {name}")
                return step

            head = checkout_step("Fetch exact validation source")
            require(all(line in head.splitlines() for line in (
                "          repository: ${{ github.event_name == 'pull_request' && github.event.pull_request.head.repo.full_name || github.repository }}",
                "          ref: ${{ github.event_name == 'pull_request' && github.event.pull_request.head.sha || inputs.target_sha || github.sha }}",
            )), "PR dependency adapter must checkout the exact requested source")
            step = checkout_step("Fetch exact runtime validation composition")
            require(all(line in step.splitlines() for line in (
                "        if: ${{ github.event_name == 'pull_request' && needs.headEvidence.outputs.metadata_replay != 'true' }}",
                "          repository: ${{ github.repository }}",
                "          ref: ${{ github.sha }}",
                "          path: .adapter-composition",
                "          fetch-depth: 2",
                "          persist-credentials: false",
            )), "exact composition checkout contract drift")
            require("sparse-checkout:" not in step and "filter:" not in step,
                    "composition checkout must contain parent blobs without lazy authenticated fetch")
        else:
            require(pin == action_pin(job, action),
                    f"PR adapter {action} pin does not match production publisher")


def production_eligible(graph: dict, source_sha: str) -> bool:
    return graph.get("sha") == source_sha and graph.get("ref") == "refs/heads/main"


def validate_packaged_runtime_scope(resolved: dict[str, dict]) -> tuple[int, int]:
    development: list[tuple[str, dict]] = []
    runtime = 0
    for coordinate, node in resolved.items():
        require(isinstance(node, dict), f"malformed dependency node: {coordinate}")
        scope = node.get("scope")
        require(scope in {"runtime", "development"},
                f"dependency node has invalid scope: {coordinate}={scope}")
        package_url = node.get("package_url")
        require(isinstance(package_url, str) and package_url.startswith("pkg:"),
                f"dependency node lacks package URL: {coordinate}")
        if scope == "development":
            development.append((coordinate, node))
        else:
            runtime += 1

    require(len(development) == 1,
            f"packaged runtime graph leaked development dependencies: {len(development)} found")
    dev_coordinate, dev_node = development[0]
    require(dev_node.get("relationship") == "direct",
            "Gradle build-tool node must remain a direct dependency")
    require(str(dev_node.get("package_url", "")).startswith("pkg:maven/org.gradle/gradle-core@"),
            f"unexpected development dependency leaked into packaged runtime graph: {dev_coordinate}")
    return runtime, len(development)


def verify_main_graph(directory: Path, expected_head: str) -> dict:
    require(SHA.fullmatch(expected_head or "") is not None, "invalid protected-main HEAD")
    files = sorted(directory.rglob("*.json"))
    require(len(files) == 1, f"expected exactly one dependency graph report, got {len(files)}")
    data = json.loads(files[0].read_text(encoding="utf-8"))
    require(isinstance(data, dict), "dependency graph report is not an object")
    require(data.get("sha") == expected_head, "dependency graph source SHA is not exact main HEAD")
    require(data.get("ref") == "refs/heads/main", "dependency graph ref is not protected main")
    manifests = data.get("manifests")
    require(isinstance(manifests, dict) and manifests, "dependency graph has no manifests")
    resolved: dict[str, dict] = {}
    for manifest in manifests.values():
        require(isinstance(manifest, dict), "malformed dependency graph manifest")
        nodes = manifest.get("resolved")
        require(isinstance(nodes, dict), "dependency graph manifest lacks resolved dependencies")
        resolved.update(nodes)
    require(resolved, "packaged runtime dependency graph is empty")
    direct = sum(isinstance(node, dict) and node.get("relationship") == "direct"
                 for node in resolved.values())
    require(direct >= 1, "packaged runtime dependency graph has no direct dependency")
    runtime, development = validate_packaged_runtime_scope(resolved)
    return {
        "source_sha": expected_head,
        "event_ref": "refs/heads/main",
        "manifests": len(manifests),
        "resolved": len(resolved),
        "direct": direct,
        "runtime": runtime,
        "development": development,
        "configuration": RUNTIME_CONFIGURATION,
        "production_evidence": True,
    }


def verify_graph(directory: Path, expected_head: str, event_ref: str) -> dict:
    require(SHA.fullmatch(expected_head or "") is not None, "invalid expected PR HEAD")
    require(isinstance(event_ref, str) and event_ref.startswith("refs/pull/"),
            "dependency fixture did not run in pull_request ref context")
    require(event_ref != "refs/heads/main",
            "PR dependency fixture cannot use protected-main provenance")
    files = sorted(directory.rglob("*.json"))
    require(len(files) == 1, f"expected exactly one dependency graph report, got {len(files)}")
    data = json.loads(files[0].read_text(encoding="utf-8"))
    require(isinstance(data, dict), "dependency graph report is not an object")
    require(data.get("sha") == expected_head, "dependency graph source SHA is not exact PR HEAD")
    require(data.get("ref") == event_ref, "dependency graph ref is not the PR event ref")
    require(not production_eligible(data, expected_head),
            "PR dependency graph was admitted as production evidence")
    manifests = data.get("manifests")
    require(isinstance(manifests, dict) and manifests, "dependency graph has no manifests")
    resolved: dict[str, dict] = {}
    for manifest in manifests.values():
        require(isinstance(manifest, dict), "malformed dependency graph manifest")
        nodes = manifest.get("resolved")
        require(isinstance(nodes, dict), "dependency graph manifest lacks resolved dependencies")
        resolved.update(nodes)
    require(resolved, "packaged runtime dependency graph is empty")
    direct = sum(isinstance(node, dict) and node.get("relationship") == "direct"
                 for node in resolved.values())
    require(direct >= 1, "packaged runtime dependency graph has no direct dependency")
    runtime, development = validate_packaged_runtime_scope(resolved)
    return {
        "source_sha": expected_head,
        "event_ref": event_ref,
        "manifests": len(manifests),
        "resolved": len(resolved),
        "direct": direct,
        "runtime": runtime,
        "development": development,
        "configuration": RUNTIME_CONFIGURATION,
        "production_evidence": False,
    }


def self_test() -> None:
    import tempfile
    sha = "a" * 40
    coordinate = "example:runtime:1.0"
    source_self_test()

    prod = (
        "on:\n  push:\npermissions: {}\njobs:\n  submitGraph:\n"
        "    permissions:\n      contents: write\n    steps:\n"
        "      - uses: actions/checkout@" + "1" * 40 + "\n"
        "      - uses: actions/setup-java@" + "2" * 40 + "\n"
        "        with:\n          java-version-file: .java-version\n"
        "      - uses: gradle/actions/dependency-submission@" + "3" * 40 + "\n"
        "        env:\n          " + RUNTIME_SCOPE_ENV_LINE + "\n"
        "        with:\n          cache-read-only: true\n"
        "          " + FILTER_LINE + "\n"
        "          dependency-graph: generate-and-submit\n"
        "          dependency-graph-continue-on-failure: false\n"
        "      - name: Verify submitted graph coverage and provenance\n"
        "        run: |\n"
        "          set -euo pipefail\n"
        "          python3 .github/scripts/trusted-dependency-submission-validation.py verify-main \\\n"
        "            --dir dependency-graph-reports \\\n"
        "            --head \"$GITHUB_SHA\"\n"
    )
    pr = (
        "jobs:\n  dependencySubmissionValidation:\n"
        "    permissions:\n      contents: read\n      pull-requests: read\n"
        "    steps:\n"
        "      - name: Fetch exact validation source\n"
        "        uses: actions/checkout@" + "1" * 40 + "\n"
        "        with:\n"
        "          repository: ${{ github.event_name == 'pull_request' && github.event.pull_request.head.repo.full_name || github.repository }}\n"
        "          ref: ${{ github.event_name == 'pull_request' && github.event.pull_request.head.sha || inputs.target_sha || github.sha }}\n"
        "          persist-credentials: false\n"
        "      - name: Fetch exact runtime validation composition\n"
        "        if: ${{ github.event_name == 'pull_request' && needs.headEvidence.outputs.metadata_replay != 'true' }}\n"
        "        uses: actions/checkout@" + "1" * 40 + "\n"
        "        with:\n"
        "          repository: ${{ github.repository }}\n"
        "          ref: ${{ github.sha }}\n"
        "          path: .adapter-composition\n"
        "          fetch-depth: 2\n"
        "          persist-credentials: false\n"
        "      - uses: actions/setup-java@" + "2" * 40 + "\n"
        "        with:\n          java-version-file: .java-version\n"
        "      - uses: gradle/actions/dependency-submission@" + "3" * 40 + "\n"
        "        env:\n          " + RUNTIME_SCOPE_ENV_LINE + "\n"
        "        with:\n          cache-read-only: true\n"
        "          " + FILTER_LINE + "\n"
        "          dependency-graph: generate-and-upload\n"
        "          dependency-graph-report-dir: dependency-graph-reports-pr\n"
        "          dependency-graph-continue-on-failure: false\n"
    )
    prod = prod.replace("jobs:\n", "jobs:\n" + RESOLVER_CALL, 1).replace(
        "  submitGraph:\n", "  submitGraph:\n    needs: java-lts\n    env:\n      JAVA_LTS_MAJOR: " + LTS_OUTPUT + "\n")
    pr = pr.replace("jobs:\n", "jobs:\n" + RESOLVER_CALL, 1).replace(
        "  dependencySubmissionValidation:\n", "  dependencySubmissionValidation:\n    needs: [ headEvidence, java-lts ]\n    env:\n      JAVA_LTS_MAJOR: " + LTS_OUTPUT + "\n")
    prod, pr = (source.replace("java-version-file: .java-version\n",
                              "distribution: zulu\n          java-version: " + LTS_OUTPUT + "\n          check-latest: true\n")
                for source in (prod, pr))
    check_contract(prod, pr)
    for mutated in (
        pr.replace("          ref: ${{ github.sha }}", "          ref: main"),
        pr.replace("          fetch-depth: 2", "          fetch-depth: 1"),
        pr.replace("          fetch-depth: 2", "          fetch-depth: 2\n          filter: blob:none"),
        pr.replace("          path: .adapter-composition", "          path: other"),
        pr.replace("          persist-credentials: false", "          persist-credentials: true"),
        pr.replace("          persist-credentials: false", "          persist-credentials: true", 1),
        pr.replace("          path: .adapter-composition\n          fetch-depth: 2\n          persist-credentials: false",
                   "          path: .adapter-composition\n          fetch-depth: 2\n          persist-credentials: true"),
        pr.replace("          persist-credentials: false", "          persist-credentials: false\n          persist-credentials: true", 1),
        pr.replace("          persist-credentials: false", "          fetch-depth: 1", 1),
        pr.replace("        uses: actions/checkout@" + "1" * 40,
                   "        uses: actions/checkout@" + "4" * 40, 1),
        pr.replace("      - name: Fetch exact validation source", "      - name: Unbound validation source", 1),
        pr.replace("dependency-graph: generate-and-upload", "dependency-graph: generate-and-submit"),
        pr.replace("contents: read", "contents: write", 1),
        pr.replace("cache-read-only: true", "cache-read-only: false"),
        pr.replace("java-version: " + LTS_OUTPUT, "java-version: 25"),
        pr.replace("JAVA_LTS_MAJOR: " + LTS_OUTPUT, "JAVA_LTS_MAJOR: 25"),
        pr.replace("needs: [ headEvidence, java-lts ]", "needs: [ headEvidence ]"),
        pr.replace(FILTER_LINE, "dependency-graph-include-configurations: '.*'"),
        pr.replace(RUNTIME_SCOPE_ENV_LINE, "DEPENDENCY_GRAPH_RUNTIME_INCLUDE_CONFIGURATIONS: '.*'"),
        pr.replace("gradle/actions/dependency-submission@" + "3" * 40,
                   "gradle/actions/dependency-submission@" + "4" * 40),
    ):
        try:
            check_contract(prod, mutated)
        except ValueError:
            pass
        else:
            raise AssertionError("unsafe PR dependency adapter contract was accepted")

    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        resolved = {
            "org.gradle:gradle-core:9.9.1": {
                "package_url": "pkg:maven/org.gradle/gradle-core@9.9.1",
                "relationship": "direct",
                "scope": "development",
            },
            coordinate: {
                "package_url": "pkg:maven/example/runtime@1.0",
                "relationship": "direct",
                "scope": "runtime",
            },
            "example:child:1.0": {
                "package_url": "pkg:maven/example/child@1.0",
                "relationship": "indirect",
                "scope": "runtime",
            },
        }
        graph = {
            "sha": sha,
            "ref": "refs/pull/7/merge",
            "manifests": {"root": {"resolved": resolved}},
        }
        (root / "graph.json").write_text(json.dumps(graph), encoding="utf-8")
        result = verify_graph(root, sha, "refs/pull/7/merge")
        assert result["resolved"] == 3 and result["direct"] == 2 and result["runtime"] == 2
        assert result["development"] == 1
        assert result["production_evidence"] is False
        graph["ref"] = "refs/heads/main"
        (root / "graph.json").write_text(json.dumps(graph), encoding="utf-8")
        main_result = verify_main_graph(root, sha)
        assert main_result["resolved"] == 3 and main_result["direct"] == 2 and main_result["runtime"] == 2
        assert main_result["development"] == 1
        assert main_result["production_evidence"] is True
        graph["ref"] = "refs/pull/7/merge"
        (root / "graph.json").write_text(json.dumps(graph), encoding="utf-8")
        try:
            verify_graph(root, sha, "refs/heads/main")
        except ValueError:
            pass
        else:
            raise AssertionError("protected-main provenance was accepted for PR fixture")
        graph["sha"] = "b" * 40
        (root / "graph.json").write_text(json.dumps(graph), encoding="utf-8")
        try:
            verify_graph(root, sha, "refs/pull/7/merge")
        except ValueError:
            pass
        else:
            raise AssertionError("wrong source SHA was accepted")

        graph["sha"] = sha
        graph["ref"] = "refs/pull/7/merge"
        graph["manifests"]["root"]["resolved"][coordinate]["scope"] = "development"
        (root / "graph.json").write_text(json.dumps(graph), encoding="utf-8")
        try:
            verify_graph(root, sha, "refs/pull/7/merge")
        except ValueError:
            pass
        else:
            raise AssertionError("non-Gradle development dependency leak was accepted")

    print("trusted dependency-submission PR adapter self-tests passed")


def main() -> int:
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="command", required=True)
    classify_p = sub.add_parser("classify")
    classify_p.add_argument("--repository", type=Path, required=True)
    classify_p.add_argument("--head", required=True)
    classify_p.add_argument("--base", required=True)
    classify_p.add_argument("--merge", required=True)
    classify_p.add_argument("--force-runtime", action="store_true")
    contract_p = sub.add_parser("check-contract")
    contract_p.add_argument("--production", type=Path, required=True)
    contract_p.add_argument("--pr-workflow", type=Path, required=True)
    verify_p = sub.add_parser("verify")
    verify_p.add_argument("--dir", type=Path, required=True)
    verify_p.add_argument("--head", required=True)
    verify_p.add_argument("--event-ref", required=True)
    verify_main_p = sub.add_parser("verify-main")
    verify_main_p.add_argument("--dir", type=Path, required=True)
    verify_main_p.add_argument("--head", required=True)
    sub.add_parser("self-test")
    args = parser.parse_args()
    try:
        if args.command == "classify":
            required = classify(args.repository, args.head, args.base, args.merge, force_runtime=args.force_runtime)
            print("required=" + str(required).lower())
        elif args.command == "check-contract":
            check_contract(
                args.production.read_text(encoding="utf-8"),
                args.pr_workflow.read_text(encoding="utf-8"),
            )
        elif args.command == "verify":
            print(json.dumps(
                verify_graph(args.dir, args.head, args.event_ref),
                sort_keys=True,
            ))
        elif args.command == "verify-main":
            print(json.dumps(
                verify_main_graph(args.dir, args.head),
                sort_keys=True,
            ))
        else:
            self_test()
    except (ValueError, OSError, KeyError, TypeError, json.JSONDecodeError) as exc:
        print(f"::error::Trusted dependency-submission PR validation rejected: {exc}",
              file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
