#!/usr/bin/env bash
# Disposable fail-closed fixtures for producer, workflow-security, and live-policy checks.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
AUDIT="$SCRIPT_DIR/hardening-audit.sh"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/markflow-hardening.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT

copy_root() {
  local destination="$1"
  mkdir -p "$destination/.github" "$destination/docs/release"
  cp "$ROOT/.github/merge-gate-policy.json" "$destination/.github/"
  cp -R "$ROOT/.github/workflows" "$destination/.github/"
  cp -R "$ROOT/.github/scripts" "$destination/.github/"
  cp -R "$ROOT/.github/tools" "$destination/.github/"
  cp "$ROOT/docs/release/recovery.md" "$destination/docs/release/recovery.md"
}

expect_pass() {
  local root="$1" check="${2:-policy_producers}"
  bash "$AUDIT" --root "$root" --only "$check" --no-network >/dev/null
}

expect_fail() {
  local root="$1" check="$2" needle="$3" fixture="${4:-}"
  local output status=0
  if [ -n "$fixture" ]; then
    output="$(HARDENING_AUDIT_TOKEN=fixture GITHUB_REPOSITORY=fixture bash "$AUDIT" --root "$root" --only "$check" --ruleset-fixture "$fixture" 2>&1)" || status=$?
  else
    output="$(bash "$AUDIT" --root "$root" --only "$check" --no-network 2>&1)" || status=$?
  fi
  [ "$status" -ne 0 ] || { echo "fixture unexpectedly passed: ${root##*/} ($check); expected: $needle" >&2; return 1; }
  case "$output" in *"$needle"*) ;; *) echo "fixture failed for the wrong reason; expected: $needle" >&2; printf '%s\n' "$output" >&2; return 1 ;; esac
}

expect_live_fail() {
  local root="$1" check="$2" needle="$3"
  local output status=0
  output="$(env -u HARDENING_AUDIT_TOKEN GH_TOKEN=ordinary-token GITHUB_REPOSITORY=fixture bash "$AUDIT" --root "$root" --only "$check" 2>&1)" || status=$?
  [ "$status" -ne 0 ] || { echo "live fixture unexpectedly passed: $check" >&2; return 1; }
  case "$output" in *"$needle"*) ;; *) echo "live fixture failed for the wrong reason: $needle" >&2; printf '%s\n' "$output" >&2; return 1 ;; esac
}

baseline="$TMP/baseline"
copy_root "$baseline"
expect_pass "$baseline"
expect_pass "$baseline" workflow_security
expect_pass "$baseline" live_readback_boundary
expect_pass "$baseline" release_preflight

# Mutate only the named job's timeout. A changed layout must not silently turn
# the negative fixture into an unmodified positive fixture.
remove_job_timeout() {
  python3 -I - "$1" "$2" "$3" <<'PY'
import re
import sys
from pathlib import Path

path = Path(sys.argv[1])
job, timeout = sys.argv[2:]
lines = path.read_text(encoding="utf-8").splitlines(keepends=True)
starts = [i for i, line in enumerate(lines) if line.rstrip("\r\n") == f"  {job}:"]
if len(starts) != 1:
    raise SystemExit(f"expected exactly one job for timeout fixture: {job}")
start = starts[0]
end = next((i for i in range(start + 1, len(lines))
            if re.fullmatch(r"  [A-Za-z0-9_-]+:\r?\n?", lines[i])), len(lines))
matches = [i for i in range(start + 1, end)
           if lines[i].rstrip("\r\n") == f"    timeout-minutes: {timeout}"]
if len(matches) != 1:
    raise SystemExit(f"expected exactly one timeout for fixture: {job}={timeout}")
del lines[matches[0]]
path.write_text("".join(lines), encoding="utf-8")
PY
}

# Reusable job callers cannot set timeout-minutes; their real callee jobs must.
unbounded_native_callee="$TMP/unbounded-native-callee"
copy_root "$unbounded_native_callee"
remove_job_timeout "$unbounded_native_callee/.github/workflows/native-runtime-evidence.yml" target 30
expect_fail "$unbounded_native_callee" workflow_security "reusable call 'nativeEvidence' callee job 'target' has no positive timeout-minutes"

unbounded_starter_callee="$TMP/unbounded-starter-callee"
copy_root "$unbounded_starter_callee"
remove_job_timeout "$unbounded_starter_callee/.github/workflows/starter-driver-e2e.yml" package 30
expect_fail "$unbounded_starter_callee" workflow_security "reusable call 'starterEvidence' callee job 'package' has no positive timeout-minutes"
if remove_job_timeout "$unbounded_starter_callee/.github/workflows/starter-driver-e2e.yml" package 30 2>/dev/null; then
  echo "timeout fixture accepted missing original setting" >&2
  exit 1
fi

missing_reusable_callee="$TMP/missing-reusable-callee"
copy_root "$missing_reusable_callee"
sed -i 's@uses: ./.github/workflows/native-runtime-evidence.yml # zizmor: ignore\[self-repository\]@uses: ./.github/workflows/missing-runtime-evidence.yml # zizmor: ignore[self-repository]@' "$missing_reusable_callee/.github/workflows/build.yml"
expect_fail "$missing_reusable_callee" workflow_security "reusable call 'nativeEvidence' targets missing workflow"

unbounded_caller="$TMP/unbounded-caller"
copy_root "$unbounded_caller"
perl -0pi -e 's/(  nativeEvidence:\n    name: Native Runtime Evidence\n)/$1    timeout-minutes: 25\n/' "$unbounded_caller/.github/workflows/build.yml"
expect_fail "$unbounded_caller" workflow_security "reusable call 'nativeEvidence' must not declare timeout-minutes"

missing_workflow_call="$TMP/missing-workflow-call"
copy_root "$missing_workflow_call"
perl -0pi -e 's/^  workflow_call:\n//m' "$missing_workflow_call/.github/workflows/native-runtime-evidence.yml"
expect_fail "$missing_workflow_call" workflow_security "reusable call 'nativeEvidence' targets workflow without workflow_call"

external_reusable_callee="$TMP/external-reusable-callee"
copy_root "$external_reusable_callee"
sed -i 's|uses: ./.github/workflows/native-runtime-evidence.yml # zizmor: ignore\[self-repository\]|uses: owner/repo/.github/workflows/native-runtime-evidence.yml@deadbeef # zizmor: ignore[self-repository]|' "$external_reusable_callee/.github/workflows/build.yml"
expect_fail "$external_reusable_callee" workflow_security "reusable call 'nativeEvidence' has unverified workflow reference"

wrong_target="$TMP/wrong-target"
copy_root "$wrong_target"
jq '(.required[] | select(.context == "Merge Gate")).trigger = "pull_request_target"' \
  "$wrong_target/.github/merge-gate-policy.json" > "$wrong_target/.github/merge-gate-policy.json.tmp"
mv "$wrong_target/.github/merge-gate-policy.json.tmp" "$wrong_target/.github/merge-gate-policy.json"
expect_fail "$wrong_target" policy_producers "uses privileged pull_request_target"

caller_selected_ref="$TMP/caller-selected-ref"
copy_root "$caller_selected_ref"
perl -0pi -e 's/ref: \$\{\{ github\.event\.repository\.default_branch \}\}/ref: \$\{\{ github\.ref_name \}\}/' "$caller_selected_ref/.github/workflows/hardening-audit.yml"
expect_fail "$caller_selected_ref" live_readback_boundary "does not checkout the default branch"

renamed_component="$TMP/renamed-component"
copy_root "$renamed_component"
perl -0pi -e 's/    name: Build\n/    name: Renamed Build\n/' "$renamed_component/.github/workflows/build.yml"
expect_fail "$renamed_component" policy_producers "component 'Build' does not match job 'build' name 'Renamed Build'"

filtered="$TMP/filtered"
copy_root "$filtered"
perl -0pi -e "s/  pull_request:\n/  pull_request:\n    paths:\n      - 'webview\\/**'\n/" "$filtered/.github/workflows/build.yml"
expect_fail "$filtered" policy_producers "filters pull_request by path"

missing="$TMP/missing"
copy_root "$missing"
jq '.required[0].workflow = ".github/workflows/missing.yml"' \
  "$missing/.github/merge-gate-policy.json" > "$missing/.github/merge-gate-policy.json.tmp"
mv "$missing/.github/merge-gate-policy.json.tmp" "$missing/.github/merge-gate-policy.json"
expect_fail "$missing" policy_producers "missing workflow"

conditional_component="$TMP/conditional-component"
copy_root "$conditional_component"
perl -0pi -e 's/  build:\n    name: Build\n/  build:\n    name: Build\n    if: false\n/' "$conditional_component/.github/workflows/build.yml"
expect_fail "$conditional_component" policy_producers "Build lacks fail-closed shared-package/replacement execution guard"

metadata_reuse_guard="$TMP/metadata-reuse-guard"
copy_root "$metadata_reuse_guard"
perl -0pi -e 's/  metadataSafety:\n    name: PR Metadata Safety\n/  metadataSafety:\n    name: PR Metadata Safety\n    if: \$\{\{ needs.headEvidence.outputs.reuse_product_evidence != '\''true'\'' \}\}\n/' "$metadata_reuse_guard/.github/workflows/build.yml"
expect_fail "$metadata_reuse_guard" policy_producers "PR Metadata Safety must remain unconditional"

dependency_submission_reuse_guard="$TMP/dependency-submission-reuse-guard"
copy_root "$dependency_submission_reuse_guard"
perl -0pi -e 's/  dependencySubmissionValidation:\n    name: Dependency submission PR validation\n/  dependencySubmissionValidation:\n    name: Dependency submission PR validation\n    if: \$\{\{ needs.headEvidence.outputs.reuse_product_evidence != '\''true'\'' \}\}\n/' "$dependency_submission_reuse_guard/.github/workflows/build.yml"
expect_fail "$dependency_submission_reuse_guard" policy_producers "Dependency submission PR validation must remain unconditional"

continue_component="$TMP/continue-component"
copy_root "$continue_component"
perl -0pi -e 's/  test:\n    name: Test\n/  test:\n    name: Test\n    continue-on-error: true\n/' "$continue_component/.github/workflows/build.yml"
expect_fail "$continue_component" policy_producers "component 'Test' continues on error"

missing_component="$TMP/missing-component"
copy_root "$missing_component"
perl -0pi -e 's/needs: \[ headEvidence, build, test, inspectCode, verify, metadataSafety, dependencySubmissionValidation, dependencyReview, nativeEvidence, starterEvidence \]/needs: [ headEvidence, build, test, inspectCode, verify, metadataSafety, nativeEvidence, starterEvidence ]/' "$missing_component/.github/workflows/build.yml"
expect_fail "$missing_component" policy_producers "needs do not exactly match authoritative component jobs"

unrouted_native="$TMP/unrouted-native"
copy_root "$unrouted_native"
perl -0pi -e "s/(^    if: [^\n]*?)needs\.headEvidence\.outputs\.run_native == 'true'/\${1}true/m" "$unrouted_native/.github/workflows/build.yml"
expect_fail "$unrouted_native" policy_producers "conditional evidence 'nativeEvidence' is not gated by trusted-base route"

missing_self_repository_waiver="$TMP/missing-self-repository-waiver"
copy_root "$missing_self_repository_waiver"
perl -0pi -e 's/^(    uses: \.\/\.github\/workflows\/native-runtime-evidence\.yml) # zizmor: ignore\[self-repository\]$/$1/m' "$missing_self_repository_waiver/.github/workflows/build.yml"
expect_fail "$missing_self_repository_waiver" policy_producers "conditional evidence 'nativeEvidence' lost reviewed self-repository compatibility annotation"

missing_native_result="$TMP/missing-native-result"
copy_root "$missing_native_result"
perl -0pi -e 's/          NATIVE_RESULT: \$\{\{ needs\.nativeEvidence\.result \}\}/          NATIVE_RESULT: success/' "$missing_native_result/.github/workflows/build.yml"
expect_fail "$missing_native_result" policy_producers "does not inspect conditional evidence 'nativeEvidence' result"

no_always="$TMP/no-always"
copy_root "$no_always"
perl -0pi -e 's/    if: \$\{\{ always\(\) \}\}\n//' "$no_always/.github/workflows/build.yml"
expect_fail "$no_always" policy_producers "Merge Gate must use job-level always() condition"

aggregate_continue="$TMP/aggregate-continue"
copy_root "$aggregate_continue"
perl -0pi -e 's/  mergeGate:\n    name: Merge Gate\n/  mergeGate:\n    name: Merge Gate\n    continue-on-error: true\n/' "$aggregate_continue/.github/workflows/build.yml"
expect_fail "$aggregate_continue" policy_producers "Merge Gate must not continue on error"

noop="$TMP/noop"
copy_root "$noop"
perl -0pi -e 's/  mergeGate:\n.*\z/  mergeGate:\n    name: Merge Gate\n    needs: [ headEvidence, build, test, inspectCode, verify, metadataSafety, dependencySubmissionValidation, dependencyReview, nativeEvidence, starterEvidence ]\n    if: \$\{\{ always\(\) \}\}\n    runs-on: ubuntu-latest\n    timeout-minutes: 1\n    steps:\n      - name: Fake green\n        run: echo "passed"\n/s' "$noop/.github/workflows/build.yml"
expect_fail "$noop" policy_producers "fake or no-op job"

missing_result_check="$TMP/missing-result-check"
copy_root "$missing_result_check"
perl -0pi -e 's/          TEST_RESULT: \$\{\{ needs\.test\.result \}\}/          TEST_RESULT: success/' "$missing_result_check/.github/workflows/build.yml"
expect_fail "$missing_result_check" policy_producers "does not inspect component 'Test' result"

wrong_reuse_product_result="$TMP/wrong-reuse-product-result"
copy_root "$wrong_reuse_product_result"
sed -i '0,/product_expected=skipped/s//product_expected=success/' "$wrong_reuse_product_result/.github/workflows/build.yml"
expect_fail "$wrong_reuse_product_result" policy_producers "does not require skipped product jobs for proven reuse"

missing_metadata_fail_closed="$TMP/missing-metadata-fail-closed"
copy_root "$missing_metadata_fail_closed"
perl -0pi -e 's/if \[ "\$PR_METADATA_SAFETY_RESULT" != "success" \]; then/if false; then/' "$missing_metadata_fail_closed/.github/workflows/build.yml"
expect_fail "$missing_metadata_fail_closed" policy_producers "does not keep PR Metadata Safety fail-closed"

missing_dependency_submission_fail_closed="$TMP/missing-dependency-submission-fail-closed"
copy_root "$missing_dependency_submission_fail_closed"
perl -0pi -e 's/if \[ "\$DEPENDENCY_SUBMISSION_VALIDATION_RESULT" != "success" \]; then/if false; then/' "$missing_dependency_submission_fail_closed/.github/workflows/build.yml"
expect_fail "$missing_dependency_submission_fail_closed" policy_producers "does not keep Dependency submission PR validation fail-closed"

missing_prior_identity="$TMP/missing-prior-identity"
copy_root "$missing_prior_identity"
perl -0pi -e 's/if ! \[\[ "\$PRIOR_HEAD_SHA" =~ \^\[0-9a-f\]\{40\}\$ && "\$PRIOR_RUN_ID" =~ \^\[1-9\]\[0-9\]\*\$ \]\]; then/if false; then/' "$missing_prior_identity/.github/workflows/build.yml"
expect_fail "$missing_prior_identity" policy_producers "does not require exact prior evidence identity for reuse"

mutable="$TMP/mutable"
copy_root "$mutable"
perl -0pi -e 's#actions/checkout\@[0-9a-f]{40}#actions/checkout\@v7.0.1#' "$mutable/.github/workflows/build.yml"
expect_fail "$mutable" action_pinning "mutable action ref"

missing_permissions="$TMP/missing-permissions"
copy_root "$missing_permissions"
perl -0pi -e 's/\npermissions:\n  contents: read\n//' "$missing_permissions/.github/workflows/starter-driver-e2e.yml"
expect_fail "$missing_permissions" workflow_permissions "no workflow-level permissions"

unsafe_permissions="$TMP/unsafe-permissions"
copy_root "$unsafe_permissions"
perl -0pi -e 's/pull-requests: write/pull-requests: write-all/' "$unsafe_permissions/.github/workflows/pr-labeler.yml"
expect_fail "$unsafe_permissions" workflow_permissions "grants write-all"

workflow_scope_write="$TMP/workflow-scope-write"
copy_root "$workflow_scope_write"
perl -0pi -e 's/permissions:\n  contents: read\n/permissions:\n  contents: read\n  issues: write\n/' "$workflow_scope_write/.github/workflows/pr-labeler.yml"
expect_fail "$workflow_scope_write" workflow_permissions "workflow-level write permission"

inline_workflow_scope_write="$TMP/inline-workflow-scope-write"
copy_root "$inline_workflow_scope_write"
perl -0pi -e 's/permissions:\n  contents: read\n/permissions: { contents: read, issues: write }\n/' "$inline_workflow_scope_write/.github/workflows/pr-labeler.yml"
expect_fail "$inline_workflow_scope_write" workflow_permissions "unsupported workflow-level permissions form"

unsafe_privileged="$TMP/unsafe-privileged"
copy_root "$unsafe_privileged"
cat > "$unsafe_privileged/.github/workflows/unsafe.yml" <<'YAML'
name: Unsafe privileged fixture
on:
  pull_request_target:
permissions:
  contents: write
jobs:
  unsafe:
    runs-on: ubuntu-latest
    timeout-minutes: 5
    steps:
      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1
        with:
          ref: ${{ github.event.pull_request.head.sha }}
      - run: echo "${{ secrets.PUBLISH_TOKEN }}"
YAML
expect_fail "$unsafe_privileged" privileged_workflows "checks out code"

prerelease_publication="$TMP/prerelease-publication"
copy_root "$prerelease_publication"
perl -0pi -e 's/types: \[ released \]/types: [ prereleased, released ]/' "$prerelease_publication/.github/workflows/release.yml"
expect_fail "$prerelease_publication" release_preflight "release workflow must publish only from stable released events"

missing_codeql_dependency="$TMP/missing-codeql-dependency"
copy_root "$missing_codeql_dependency"
sed -i 's/needs: \[codeql-preflight, qodana-preflight, java-lts\]/needs: [missing-codeql-preflight, qodana-preflight, java-lts]/' "$missing_codeql_dependency/.github/workflows/release.yml"
grep -Fq 'needs: [missing-codeql-preflight, qodana-preflight, java-lts]' "$missing_codeql_dependency/.github/workflows/release.yml" ||
  { echo "missing-CodeQL negative fixture did not mutate the dual gate" >&2; exit 1; }
expect_fail "$missing_codeql_dependency" release_preflight "Marketplace publication must depend on BOTH exact-source CodeQL and Qodana preflights"

missing_qodana_dependency="$TMP/missing-qodana-dependency"
copy_root "$missing_qodana_dependency"
sed -i 's/needs: \[codeql-preflight, qodana-preflight, java-lts\]/needs: [codeql-preflight, missing-qodana-preflight, java-lts]/' "$missing_qodana_dependency/.github/workflows/release.yml"
grep -Fq 'needs: [codeql-preflight, missing-qodana-preflight, java-lts]' "$missing_qodana_dependency/.github/workflows/release.yml" ||
  { echo "missing-Qodana negative fixture did not mutate the dual gate" >&2; exit 1; }
expect_fail "$missing_qodana_dependency" release_preflight "Marketplace publication must depend on BOTH exact-source CodeQL and Qodana preflights"

missing_qodana_job="$TMP/missing-qodana-job"
copy_root "$missing_qodana_job"
sed -i 's/^  qodana-preflight:$/  missing-qodana-preflight:/' "$missing_qodana_job/.github/workflows/release.yml"
expect_fail "$missing_qodana_job" release_preflight "exact-source Qodana preflight job is missing"

publisher_dispatch_right="$TMP/publisher-dispatch-right"
copy_root "$publisher_dispatch_right"
sed -i '/^    name: Publish Plugin$/,/^    steps:$/s/^      actions: read$/      actions: write$/' "$publisher_dispatch_right/.github/workflows/release.yml"
expect_fail "$publisher_dispatch_right" release_preflight "Marketplace publication job must not hold CodeQL dispatch authority"

scanner_publication_right="$TMP/scanner-publication-right"
copy_root "$scanner_publication_right"
sed -i '/^  codeql-preflight:$/,/^  qodana-preflight:$/s/^      contents: read$/      contents: write$/' "$scanner_publication_right/.github/workflows/release.yml"
expect_fail "$scanner_publication_right" release_preflight "CodeQL preflight must not hold publication authority"

qodana_scanner_publication_right="$TMP/qodana-scanner-publication-right"
copy_root "$qodana_scanner_publication_right"
sed -i '/^  qodana-preflight:$/,/^  release:$/s/^      contents: read$/      contents: write$/' "$qodana_scanner_publication_right/.github/workflows/release.yml"
expect_fail "$qodana_scanner_publication_right" release_preflight "Qodana preflight must not hold publication authority"

historical_tag_verifier="$TMP/historical-tag-verifier"
copy_root "$historical_tag_verifier"
sed -i 's#python3 .release-policy/.github/scripts/release-codeql-gate.py#python3 .github/scripts/release-codeql-gate.py#' "$historical_tag_verifier/.github/workflows/release.yml"
expect_fail "$historical_tag_verifier" release_preflight "CodeQL preflight dispatch, source binding, or recovery guard missing"

historical_qodana_verifier="$TMP/historical-qodana-verifier"
copy_root "$historical_qodana_verifier"
sed -i 's#python3 .release-policy/.github/scripts/release-qodana-gate.py#python3 .github/scripts/release-qodana-gate.py#' "$historical_qodana_verifier/.github/workflows/release.yml"
expect_fail "$historical_qodana_verifier" release_preflight "Qodana preflight dispatch, source binding, or recovery guard missing"

mismatched_codeql_artifacts="$TMP/mismatched-codeql-artifacts"
copy_root "$mismatched_codeql_artifacts"
sed -i 's/name: release-codeql-/name: wrong-release-codeql-/' "$mismatched_codeql_artifacts/.github/workflows/codeql.yml"
expect_fail "$mismatched_codeql_artifacts" release_preflight "CodeQL raw SARIF/source artifact names disagree with release gate"

mismatched_qodana_artifacts="$TMP/mismatched-qodana-artifacts"
copy_root "$mismatched_qodana_artifacts"
sed -i 's/name: qodana-${{ env.EXPECTED_SHA }}-sarif/name: wrong-qodana-${{ env.EXPECTED_SHA }}-sarif/' "$mismatched_qodana_artifacts/.github/workflows/qodana-full.yml"
expect_fail "$mismatched_qodana_artifacts" release_preflight "Qodana raw SARIF/source artifact names disagree with release gate"

missing_release_environment="$TMP/missing-release-environment"
copy_root "$missing_release_environment"
perl -0pi -e 's/environment: jetbrains-marketplace/environment: unrestricted-release/' "$missing_release_environment/.github/workflows/release.yml"
expect_fail "$missing_release_environment" release_preflight "release job is not bound to jetbrains-marketplace environment"

missing_pending_anchor="$TMP/missing-pending-anchor"
copy_root "$missing_pending_anchor"
perl -0pi -e 's/Published identity requires its original pending identity\./published identity accepted without pending lock./' "$missing_pending_anchor/.github/workflows/release.yml"
expect_fail "$missing_pending_anchor" release_preflight "published release state is not anchored to the original pending identity"

missing_identity_equality="$TMP/missing-identity-equality"
copy_root "$missing_identity_equality"
perl -0pi -e 's/\[ "\$pending_canonical" = "\$published_canonical" \]/true/' "$missing_identity_equality/.github/workflows/release.yml"
expect_fail "$missing_identity_equality" release_preflight "pending/published release identity equality check is missing"

recovery_version_conflation="$TMP/recovery-version-conflation"
copy_root "$recovery_version_conflation"
perl -0pi -e 's/\(\.version == \(\.tag \| ltrimstr\("v"\)\)\)/(.version == .tag)/' "$recovery_version_conflation/docs/release/recovery.md"
expect_fail "$recovery_version_conflation" release_preflight "recovery runbook conflates release tag with effective plugin version"

missing_version_derivation="$TMP/missing-version-derivation"
copy_root "$missing_version_derivation"
perl -0pi -e 's/release_version="\$\{RELEASE_TAG#v\}"/release_version="1.0.0"/' "$missing_version_derivation/.github/workflows/release.yml"
expect_fail "$missing_version_derivation" release_preflight "effective plugin version is not derived from the release tag"

missing_signature_verify="$TMP/missing-signature-verify"
copy_root "$missing_signature_verify"
perl -0pi -e 's#\./gradlew verifyPluginSignature -PbuildVersion="\$RELEASE_VERSION"#echo "signature verification skipped"#' "$missing_signature_verify/.github/workflows/release.yml"
expect_fail "$missing_signature_verify" release_preflight "signature verification is missing"

unsigned_release_upload="$TMP/unsigned-release-upload"
copy_root "$unsigned_release_upload"
perl -0pi -e 's#RELEASE_ARTIFACT_PATH: \$\{\{ steps\.signed_artifact\.outputs\.path \}\}#RELEASE_ARTIFACT_PATH: \$\{\{ steps\.artifact\.outputs\.path \}\}#' "$unsigned_release_upload/.github/workflows/release.yml"
expect_fail "$unsigned_release_upload" release_preflight "GitHub Release upload is not bound to the verified signed artifact"

mutable_attestation="$TMP/mutable-attestation"
copy_root "$mutable_attestation"
perl -0pi -e 's#actions/attest\@[0-9a-f]{40}#actions/attest\@v4#' "$mutable_attestation/.github/workflows/release.yml"
expect_fail "$mutable_attestation" release_preflight "attestation action is not full-SHA pinned"

resigning_publish="$TMP/resigning-publish"
copy_root "$resigning_publish"
perl -0pi -e 's#publishPlugin -x signPlugin#publishPlugin#' "$resigning_publish/.github/workflows/release.yml"
expect_fail "$resigning_publish" release_preflight "release order must be sign -> signature verify -> signed identity -> attestation -> lock -> Marketplace publish -> signed GitHub upload"

ruleset_fixture="$TMP/rulesets.json"
jq -n '{
  main: {
    name: "main protection", enforcement: "active", bypass_actors: [],
    target: "branch",
    conditions: {ref_name: {include: ["~DEFAULT_BRANCH"], exclude: []}},
    rules: [{type: "required_status_checks", parameters: {
      strict_required_status_checks_policy: false,
      required_status_checks: [{context: "Test", integration_id: 15368}]
    }}]
  },
  release_tag: {
    name: "publication tags", enforcement: "active", bypass_actors: [],
    target: "tag",
    conditions: {ref_name: {include: ["refs/tags/v*"], exclude: []}},
    rules: [{type: "deletion"}, {type: "update"}]
  }
}' > "$ruleset_fixture"
expect_fail "$baseline" ruleset_sync "policy requires context 'Merge Gate'" "$ruleset_fixture"

status=0
output="$(HARDENING_AUDIT_TOKEN=fixture GITHUB_REPOSITORY=fixture bash "$AUDIT" --root "$baseline" --only release_tag_ruleset --ruleset-fixture "$ruleset_fixture" 2>&1)" || status=$?
[ "$status" -eq 0 ] || { echo "publication-tag ruleset fixture failed" >&2; printf '%s\n' "$output" >&2; exit 1; }

wrong_publication_scope="$TMP/wrong-publication-scope.json"
jq '.release_tag.conditions.ref_name.include = ["~ALL"]' "$ruleset_fixture" > "$wrong_publication_scope"
expect_fail "$baseline" release_tag_ruleset "include scope is not exactly 'refs/tags/v*'" "$wrong_publication_scope"

semantic_drift_fixture="$TMP/semantic-drift-rulesets.json"
jq -n '{
  main: {
    name: "main protection", enforcement: "active", bypass_actors: [],
    target: "branch",
    conditions: {ref_name: {include: ["~DEFAULT_BRANCH"], exclude: []}},
    rules: [
      {type: "deletion"}, {type: "non_fast_forward"}, {type: "required_linear_history"},
      {type: "pull_request", parameters: {
        required_approving_review_count: 0,
        dismiss_stale_reviews_on_push: false,
        required_review_thread_resolution: true,
        require_code_owner_review: false,
        require_last_push_approval: false,
        require_extra_approval_for_unattributed_changes: true,
        allowed_merge_methods: ["squash"]
      }},
      {type: "required_status_checks", parameters: {
        strict_required_status_checks_policy: false,
        required_status_checks: [
          {context: "Merge Gate", integration_id: 15368}
        ]
      }}
    ]
  },
  release_tag: {
    name: "publication tags", enforcement: "active", bypass_actors: [],
    target: "tag",
    conditions: {ref_name: {include: ["refs/tags/v*"], exclude: []}},
    rules: [{type: "deletion"}, {type: "update"}]
  }
}' > "$semantic_drift_fixture"
expect_fail "$baseline" ruleset_sync "review or squash-only parameters drifted" "$semantic_drift_fixture"

scope_exclude_fixture="$TMP/scope-exclude-rulesets.json"
jq '.main.conditions.ref_name.exclude = ["refs/heads/feature"] | .main.rules |= map(if .type == "pull_request" then .parameters.dismiss_stale_reviews_on_push = true else . end)' "$semantic_drift_fixture" > "$scope_exclude_fixture"
expect_fail "$baseline" ruleset_sync "exclude scope is not empty" "$scope_exclude_fixture"

strict_drift_fixture="$TMP/strict-drift-rulesets.json"
jq '.main.rules |= map(if .type == "pull_request" then .parameters.dismiss_stale_reviews_on_push = true elif .type == "required_status_checks" then .parameters.strict_required_status_checks_policy = true else . end)' "$semantic_drift_fixture" > "$strict_drift_fixture"
expect_fail "$baseline" ruleset_sync "strict policy drifted from declared policy" "$strict_drift_fixture"

scope_target_fixture="$TMP/scope-target-rulesets.json"
jq '.main.target = "tag" | .main.conditions.ref_name.exclude = [] | .main.rules |= map(if .type == "pull_request" then .parameters.dismiss_stale_reviews_on_push = true else . end)' "$semantic_drift_fixture" > "$scope_target_fixture"
expect_fail "$baseline" ruleset_sync "target is not 'branch'" "$scope_target_fixture"

incomplete_ruleset="$TMP/incomplete-ruleset.json"
jq -n '{main: {name: "main protection"}, release_tag: {name: "publication tags"}}' > "$incomplete_ruleset"
expect_fail "$baseline" ruleset_sync "omitted an authoritative field" "$incomplete_ruleset"

live_without_credential="$TMP/live-without-credential"
copy_root "$live_without_credential"
expect_live_fail "$live_without_credential" ruleset_sync "authoritative HARDENING_AUDIT_TOKEN is unavailable"
expect_live_fail "$live_without_credential" security_settings "authoritative HARDENING_AUDIT_TOKEN is unavailable"
expect_live_fail "$live_without_credential" actions_event_policies "authoritative HARDENING_AUDIT_TOKEN is unavailable"

missing_event_policy="$TMP/missing-event-policy"
copy_root "$missing_event_policy"
jq 'del(.actions_event_policies.retired)' "$missing_event_policy/.github/merge-gate-policy.json" > "$missing_event_policy/.github/merge-gate-policy.json.tmp"
mv "$missing_event_policy/.github/merge-gate-policy.json.tmp" "$missing_event_policy/.github/merge-gate-policy.json"
expect_fail "$missing_event_policy" policy_shape "Actions event-policy retirement declaration is incomplete or unsupported"

missing_security_policy="$TMP/missing-security-policy"
copy_root "$missing_security_policy"
jq 'del(.security_settings.secret_scanning_push_protection)' "$missing_security_policy/.github/merge-gate-policy.json" > "$missing_security_policy/.github/merge-gate-policy.json.tmp"
mv "$missing_security_policy/.github/merge-gate-policy.json.tmp" "$missing_security_policy/.github/merge-gate-policy.json"
expect_fail "$missing_security_policy" policy_shape "security_settings declaration is incomplete or unsupported"

missing_strict_policy="$TMP/missing-strict-policy"
copy_root "$missing_strict_policy"
jq 'del(.strict_required_status_checks_policy)' "$missing_strict_policy/.github/merge-gate-policy.json" > "$missing_strict_policy/.github/merge-gate-policy.json.tmp"
mv "$missing_strict_policy/.github/merge-gate-policy.json.tmp" "$missing_strict_policy/.github/merge-gate-policy.json"
expect_fail "$missing_strict_policy" policy_shape "strict_required_status_checks_policy must be an explicit boolean"

token_wrapper="$TMP/token-wrapper"
copy_root "$token_wrapper"
mock_bin="$TMP/mock-bin"
mkdir -p "$mock_bin"
cat > "$mock_bin/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
[ "${GH_TOKEN:-}" = designated-token ] || { echo "unexpected credential selected" >&2; exit 91; }
if [ "${1:-}" = api ] && [[ "${2:-}" == */rulesets\?includes_parents=false ]]; then
  if [ "${MOCK_DUPLICATE:-}" = 1 ]; then
    printf '%s\n' '[{"id":1,"name":"main protection"},{"id":2,"name":"main protection"}]'
  else
    printf '%s\n' '[{"id":1,"name":"main protection"}]'
  fi
elif [ "${1:-}" = api ] && [[ "${2:-}" == */rulesets/1 ]]; then
  printf '%s\n' '{"name":"main protection","target":"branch","enforcement":"active","bypass_actors":[],"conditions":{"ref_name":{"include":["~DEFAULT_BRANCH"],"exclude":[]}},"rules":[{"type":"deletion"},{"type":"non_fast_forward"},{"type":"required_linear_history"},{"type":"pull_request","parameters":{"required_approving_review_count":0,"dismiss_stale_reviews_on_push":true,"required_review_thread_resolution":true,"require_code_owner_review":false,"require_last_push_approval":false,"require_extra_approval_for_unattributed_changes":true,"allowed_merge_methods":["squash"]}},{"type":"required_status_checks","parameters":{"strict_required_status_checks_policy":false,"required_status_checks":[{"context":"Merge Gate","integration_id":15368}]}}]}'
elif [ "${1:-}" = api ] && [ "${2:-}" = "repos/fixture" ]; then
  if [ "${MOCK_SECURITY_DRIFT:-}" = 1 ]; then
    printf '%s\n' '{"visibility":"public","security_and_analysis":{"secret_scanning":{"status":"enabled"},"secret_scanning_push_protection":{"status":"disabled"}}}'
  else
    printf '%s\n' '{"visibility":"public","security_and_analysis":{"secret_scanning":{"status":"enabled"},"secret_scanning_push_protection":{"status":"enabled"}}}'
  fi
elif [ "${1:-}" = api ] && [ "${2:-}" = "repos/fixture/dependency-graph/sbom" ]; then
  printf '%s\n' '{"sbom":{}}'
elif [ "${1:-}" = api ] && [ "${2:-}" = "repos/fixture/dependabot/alerts?per_page=1" ]; then
  printf '%s\n' '[]'
elif [ "${1:-}" = api ] && [ "${2:-}" = "repos/fixture/automated-security-fixes" ]; then
  printf '%s\n' '{"enabled":true}'
elif [ "${1:-}" = api ] && [ "${2:-}" = "repos/fixture/private-vulnerability-reporting" ]; then
  printf '%s\n' '{"enabled":true}'
elif [ "${1:-}" = api ] && [ "${2:-}" = "repos/fixture/actions/permissions/workflow" ]; then
  printf '%s\n' '{"default_workflow_permissions":"read","can_approve_pull_request_reviews":false}'
elif [ "${1:-}" = api ] && [ "${2:-}" = "repos/fixture/code-scanning/default-setup" ]; then
  printf '%s\n' '{"state":"not-configured"}'
elif [ "${1:-}" = api ] && [ "${2:-}" = "repos/fixture/actions/policies" ]; then
  if [ "${MOCK_EVENT_POLICY_DRIFT:-}" = 1 ]; then
    printf '%s\n' '{"total_count":1,"policies":[{"id":5152,"name":"Allow audited failure triage workflow","target":"actions","enforcement":"active"}]}'
  else
    printf '%s\n' '{"total_count":0,"policies":[]}'
  fi
else
  echo "unexpected gh invocation" >&2
  exit 92
fi
EOF
chmod +x "$mock_bin/gh"
output="$(PATH="$mock_bin:$PATH" GITHUB_REPOSITORY=fixture HARDENING_AUDIT_TOKEN=designated-token GH_TOKEN=ordinary-token bash "$AUDIT" --root "$token_wrapper" --only ruleset_sync 2>&1)" || status=$?
[ "${status:-0}" -eq 0 ] || { echo "explicit credential wrapper fixture failed" >&2; printf '%s\n' "$output" >&2; exit 1; }

output="$(PATH="$mock_bin:$PATH" MOCK_DUPLICATE=1 GITHUB_REPOSITORY=fixture HARDENING_AUDIT_TOKEN=designated-token GH_TOKEN=ordinary-token bash "$AUDIT" --root "$token_wrapper" --only ruleset_sync 2>&1)" || status=$?
[ "${status:-0}" -ne 0 ] || { echo "duplicate ruleset identity fixture unexpectedly passed" >&2; exit 1; }
case "$output" in *"ruleset name 'main protection' is ambiguous"*) ;; *) echo "duplicate identity fixture failed for the wrong reason" >&2; printf '%s\n' "$output" >&2; exit 1 ;; esac

status=0
output="$(PATH="$mock_bin:$PATH" GITHUB_REPOSITORY=fixture HARDENING_AUDIT_TOKEN=designated-token GH_TOKEN=ordinary-token bash "$AUDIT" --root "$token_wrapper" --only security_settings 2>&1)" || status=$?
[ "$status" -eq 0 ] || { echo "security settings fixture failed" >&2; printf '%s\n' "$output" >&2; exit 1; }

status=0
output="$(PATH="$mock_bin:$PATH" MOCK_SECURITY_DRIFT=1 GITHUB_REPOSITORY=fixture HARDENING_AUDIT_TOKEN=designated-token GH_TOKEN=ordinary-token bash "$AUDIT" --root "$token_wrapper" --only security_settings 2>&1)" || status=$?
[ "$status" -ne 0 ] || { echo "security settings drift fixture unexpectedly passed" >&2; exit 1; }
case "$output" in *"secret_scanning_push_protection"*) ;; *) echo "security drift fixture failed for the wrong reason" >&2; printf '%s\n' "$output" >&2; exit 1 ;; esac

status=0
output="$(PATH="$mock_bin:$PATH" GITHUB_REPOSITORY=fixture HARDENING_AUDIT_TOKEN=designated-token GH_TOKEN=ordinary-token bash "$AUDIT" --root "$token_wrapper" --only actions_event_policies 2>&1)" || status=$?
[ "$status" -eq 0 ] || { echo "Actions event-policy fixture failed" >&2; printf '%s\n' "$output" >&2; exit 1; }

status=0
output="$(PATH="$mock_bin:$PATH" MOCK_EVENT_POLICY_DRIFT=1 GITHUB_REPOSITORY=fixture HARDENING_AUDIT_TOKEN=designated-token GH_TOKEN=ordinary-token bash "$AUDIT" --root "$token_wrapper" --only actions_event_policies 2>&1)" || status=$?
[ "$status" -ne 0 ] || { echo "retired Actions event-policy drift fixture unexpectedly passed" >&2; exit 1; }
case "$output" in *"retired Actions event policy 5152 still exists"*) ;; *) echo "event-policy drift fixture failed for the wrong reason" >&2; printf '%s\n' "$output" >&2; exit 1 ;; esac

echo "hardening-audit negative fixtures passed"