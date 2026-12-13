#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

die() {
  echo "repository-hardening-contract: $*" >&2
  exit 1
}

# Action dependencies own their immutable pins in the workflow declarations.
# Verify identity, count, full SHA and consistent pin without duplicating a
# volatile dependency version in this separate contract.
immutable_action_pin() {
  local action="$1" expected_count="$2" workflow="$3" lines pins
  lines="$(grep -E "^[[:space:]]+uses:[[:space:]]+$action@" "$workflow")" || return 1
  [ "$(printf '%s\n' "$lines" | wc -l | tr -d '[:space:]')" = "$expected_count" ] || return 1
  if printf '%s\n' "$lines" | grep -Ev "^[[:space:]]+uses:[[:space:]]+$action@[0-9a-f]{40}([[:space:]]+#.*)?[[:space:]]*$" >/dev/null; then
    return 1
  fi
  pins="$(printf '%s\n' "$lines" | sed -E 's/^[^@]+@([0-9a-f]{40}).*$/\1/' | sort -u)"
  [ "$(printf '%s\n' "$pins" | wc -l | tr -d '[:space:]')" = 1 ] || return 1
  printf '%s\n' "$pins"
}

# Regression controls for the declaration-based pin contract. Synthetic SHA
# values are test-only and must never serve as production dependency authority.
(
  pin="$(printf '%040d' 1)"
  next_pin="$(printf '%040d' 2)"
  sample="$(printf '        uses: actions/example@%s # v1\n' "$pin")"
  [ "$(immutable_action_pin 'actions/example' 1 /dev/stdin <<<"$sample")" = "$pin" ] ||
    die "immutable-action validation rejected a valid pin"
  [ "$(immutable_action_pin 'actions/example' 1 /dev/stdin <<<"$(printf '        uses: actions/example@%s # v2' "$next_pin")")" = "$next_pin" ] ||
    die "immutable-action validation rejected a valid update"
  for bad in "        uses: actions/example@v1" "        uses: other/example@$pin" "$sample"$'\n'"$sample"; do
    if immutable_action_pin 'actions/example' 1 /dev/stdin <<<"$bad" >/dev/null; then
      die "immutable-action validation accepted a malformed/duplicate pin"
    fi
  done
  if immutable_action_pin 'actions/example' 2 /dev/stdin <<<"$sample"$'\n'"        uses: actions/example@$next_pin" >/dev/null; then
    die "immutable-action validation accepted inconsistent pins"
  fi
)

owned_runtime_probe="src/main/kotlin/com/algorist/markflow/editor/native/OwnedNativeFileEditorRuntimeProbe.kt"
[ -f "$owned_runtime_probe" ] || die "#584 production owned-FileEditor runtime evidence source is missing"
projection_probe="src/main/kotlin/com/algorist/markflow/editor/native/NativeProjectionProbe.kt"
projection_parity_probe="src/main/kotlin/com/algorist/markflow/editor/native/NativeMarkdownParityProbe.kt"
[ -f "$projection_probe" ] || die "#584 production projection evidence source is missing"
[ -f "$projection_parity_probe" ] || die "#584 projection parity evidence source is missing"
grep -Fq 'SELECTED_SHELL = "MARKFLOW_OWNED_NATIVE_FILE_EDITOR_PRODUCTION"' "$projection_probe" ||
  die "#584 projection evidence no longer targets the production owned FileEditor shell"
grep -Fq 'MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID' "$projection_probe" ||
  die "#584 projection evidence no longer opens the production owned FileEditor provider"
grep -Fq 'NativeMarkFlowProductionLifecycle.ownedController' "$projection_probe" ||
  die "#584 projection evidence no longer consumes production owned presentation"
grep -Fq 'headingSourceLineReplacement=true' "$projection_probe" ||
  die "#584 projection evidence no longer records production heading source-line replacement"
if grep -Fq 'PLATFORM_TEXT_EDITOR_AUGMENTATION' "$projection_probe"; then
  die "#584 projection evidence regressed to the superseded platform-augmentation shell"
fi
if grep -Eq 'PLATFORM_TEXT_EDITOR_TYPE_ID|FileEditorProviderManager|created is TextEditor' "$projection_parity_probe"; then
  die "#584 projection parity evidence regained FileEditor-shell authority"
fi
grep -Fq 'EditorFactory.getInstance().createEditor' "$projection_parity_probe" ||
  die "#584 projection parity evidence no longer uses shell-neutral raw native Editor fixtures"
no_jcef_probe="src/main/kotlin/com/algorist/markflow/editor/native/NoJcefNativeEditingProbe.kt"
[ -f "$no_jcef_probe" ] || die "#584 no-JCEF production owned-FileEditor evidence source is missing"
grep -Fq 'SELECTED_SHELL = "MARKFLOW_OWNED_NATIVE_FILE_EDITOR_PRODUCTION"' "$no_jcef_probe" ||
  die "#584 no-JCEF evidence no longer targets the production owned FileEditor shell"
grep -Fq 'MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID' "$no_jcef_probe" ||
  die "#584 no-JCEF evidence no longer opens the production owned FileEditor provider"
grep -Fq 'NativeMarkFlowProductionLifecycle.ownedController' "$no_jcef_probe" ||
  die "#584 no-JCEF evidence no longer proves production owned presentation lifecycle"
if grep -Fq 'PLATFORM_TEXT_EDITOR_AUGMENTATION' "$no_jcef_probe"; then
  die "#584 no-JCEF evidence regressed to the superseded platform-augmentation shell"
fi
native_editing_probe="src/main/kotlin/com/algorist/markflow/editor/native/NativeEditingProbe.kt"
[ -f "$native_editing_probe" ] || die "#584 native editing evidence source is missing"
grep -Fq 'SELECTED_SHELL = "MARKFLOW_OWNED_NATIVE_FILE_EDITOR_PRODUCTION"' "$native_editing_probe" ||
  die "#584 native editing evidence no longer targets the production owned FileEditor shell"
grep -Fq 'MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID' "$native_editing_probe" ||
  die "#584 native editing evidence no longer selects the production owned FileEditor provider"
grep -Fq 'NativeMarkFlowProductionLifecycle.ownedController' "$native_editing_probe" ||
  die "#584 native editing evidence no longer proves production owned presentation lifecycle"
if grep -Fq 'PLATFORM_TEXT_EDITOR_AUGMENTATION' "$native_editing_probe"; then
  die "#584 native editing evidence regressed to the superseded platform-augmentation shell"
fi
native_editing_parity_probe="src/main/kotlin/com/algorist/markflow/editor/native/NativeMarkdownEditingParityProbe.kt"
[ -f "$native_editing_parity_probe" ] || die "#584 native editing parity evidence source is missing"
grep -Fq 'MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID' "$native_editing_parity_probe" ||
  die "#584 native editing parity no longer selects the production owned FileEditor provider"
grep -Fq 'NativeMarkFlowProductionLifecycle.ownedController' "$native_editing_parity_probe" ||
  die "#584 native editing parity no longer proves production owned presentation lifecycle"
if grep -Eq 'PLATFORM_TEXT_EDITOR_TYPE_ID|selectPlatformTextProvider' "$native_editing_parity_probe"; then
  die "#584 native editing parity regressed to the superseded platform text-editor shell"
fi
[ ! -e "src/main/kotlin/com/algorist/markflow/editor/native/Leap2OwnedShellProbe.kt" ] || die "#584 obsolete #556 shell-proof source returned"
if grep -R -Eq 'Leap2OwnedShellProbe|markflow\.leap2OwnedShellProbe|markflow\.leap2OwnedNativeFileEditor\.enabled|runIdeForLeap2OwnedShell|leap2-owned-shell-probe' src build.gradle.kts .github/workflows .github/scripts --exclude='repository-hardening-contract.sh'; then
  die "#584 proof-era owned-shell symbol/property/task/path was reintroduced"
fi
if grep -R -Eq 'NativeEditorShellProbe|markflow\.nativeEditorShellProbe|runIdeForNativeEditorShellProbe|native-editor-shell-probe' src build.gradle.kts .github/workflows; then
  die "#584 superseded platform-augmentation shell proof was reintroduced"
fi
if grep -R -Eq 'MarkdownPreviewLifecycleGuard|StaleMarkdownPreviewPanelPolicy|markflow\.353\.lifecycle\.trace|MARKFLOW_JCEF_GUARD' src --exclude='repository-hardening-contract.sh'; then
  die "#643 historical bundled-Markdown lifecycle patch was reintroduced into the product/evidence surface"
fi
production_lifecycle="src/main/kotlin/com/algorist/markflow/editor/native/NativeMarkFlowProductionLifecycle.kt"
[ -f "$production_lifecycle" ] || die "#584 production lifecycle source is missing"
presentation_controller="src/main/kotlin/com/algorist/markflow/editor/native/NativePresentationController.kt"
raw_html_test="src/test/kotlin/com/algorist/markflow/editor/native/NativeRawHtmlPresentationControllerTest.kt"
grep -Fq 'rawHtmlPresentation?.let(Disposer::dispose)' "$presentation_controller" ||
  die "#584 raw-HTML child no longer leaves the IntelliJ Disposer tree clean"
if grep -Fq 'rawHtmlPresentation?.dispose()' "$presentation_controller"; then
  die "#584 raw-HTML child regressed to direct dispose without Disposer-tree cleanup"
fi
grep -Fq 'testParentPresentationControllerDisposesRawHtmlThroughDisposerTree' "$raw_html_test" ||
  die "#584 raw-HTML parent lifecycle regression test is missing"
if grep -R -Fq 'NativeMarkFlowEditorFactoryListener' src/main/kotlin src/main/resources/META-INF; then
  die "#584 superseded generic EditorFactoryListener attachment path was reintroduced"
fi
if grep -R -Fq 'skipAutomaticProductionAttachment' src/main/kotlin; then
  die "#584 obsolete generic-attachment probe suppression helper was reintroduced"
fi

grep -Fq 'private fun attachController(editor: Editor)' "$production_lifecycle" ||
  die "#584 owned lifecycle lost its private controller attachment primitive"
grep -Fq 'private fun releaseController(editor: Editor)' "$production_lifecycle" ||
  die "#584 owned lifecycle lost its private controller release primitive"
grep -Fq 'internal fun hasControllerForDiagnostics(editor: Editor)' "$production_lifecycle" ||
  die "#584 owned lifecycle lost bounded controller-leak diagnostics"
for retired_api in 'fun attach(editor: Editor)' 'fun release(editor: Editor)' 'fun refreshAll()'; do
  if grep -Fq "$retired_api" "$production_lifecycle"; then
    die "#584 superseded generic production lifecycle API returned: $retired_api"
  fi
done
if grep -R -Fq 'NativeMarkFlowProductionLifecycle.controller(' src --exclude='NativeMarkFlowProductionLifecycle.kt'; then
  die "#584 controller object escaped the owned lifecycle through a generic lookup"
fi
if grep -R -Eq 'NativeMarkFlowProductionLifecycle\.(attach|release|refreshAll)\(' src; then
  die "#584 superseded generic lifecycle consumer returned"
fi
grep -Fq 'NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics' "$owned_runtime_probe" ||
  die "#584 production runtime evidence lost bundled-editor controller leak detection"

wrapper="gradle/wrapper/gradle-wrapper.properties"
wrapper_gradle="$(sed -n 's#^distributionUrl=.*gradle-\([0-9][0-9.]*\)-bin\.zip$#\1#p' "$wrapper")"
wrapper_sha="$(sed -n 's/^distributionSha256Sum=//p' "$wrapper")"

grep -Eq '^distributionUrl=https\\://services\.gradle\.org/distributions/gradle-[0-9][0-9.]*-bin\.zip$' "$wrapper" || die "Gradle wrapper distributionUrl must use the official services.gradle.org binary distribution"
[ -n "$wrapper_gradle" ] || die "Gradle wrapper distribution version could not be parsed"
[[ "$wrapper_sha" =~ ^[0-9a-f]{64}$ ]] || die "Gradle wrapper distributionSha256Sum is missing or malformed"
if [ "$wrapper_gradle" = "9.8.1" ] && [ "$wrapper_sha" != "dce76f55f8e251a3a1f130eb120f30b3d271de2b76c9b0729d316b5a1b6dc01f" ]; then
  die "Gradle 9.8.1 distribution checksum does not match the reviewed upstream checksum"
fi

assert_recovery_target_validation() {
  local workflow="$1" label="$2"
  grep -q 'name: Validate dispatched target' "$workflow" || die "$label has no pre-checkout recovery target validation"
  grep -q 'Recovery target is not an exact 40-hex commit SHA' "$workflow" || die "$label does not require an exact commit SHA"
  grep -q 'merge_base_commit.sha' "$workflow" || die "$label does not prove recovery target ancestry"
  grep -q 'Recovery target is not the current default branch or one of its ancestors' "$workflow" || die "$label does not fail closed on non-main recovery targets"
}

assert_pr_only_source_trigger() {
  local workflow="$1" label="$2"
  grep -Eq '^  pull_request:([[:space:]]|$)' "$workflow" || die "$label must retain pull_request validation"
  grep -Eq '^  workflow_dispatch:([[:space:]]|$)' "$workflow" || die "$label must retain manual recovery"
  if grep -Eq '^  push:([[:space:]]|$)' "$workflow"; then
    die "$label must not rerun pre-merge source validation on push"
  fi
}

assert_reusable_source_trigger() {
  local workflow="$1" label="$2"
  grep -Eq '^  workflow_call:([[:space:]]|$)' "$workflow" || die "$label missing workflow_call"
  if grep -Eq '^  workflow_dispatch:([[:space:]]|$)' "$workflow"; then
    die "$label must use its separate manual entrypoint, never direct version input"
  fi
  if grep -Eq '^  (pull_request|pull_request_target|push):([[:space:]]|$)' "$workflow"; then
    die "$label cannot duplicate top-level PR/push workflow triggers"
  fi
}

# Negative controls use rewindable temporary regular files because each
# guard performs multiple grep passes (a process substitution pipe is consumed).
trigger_fixture_dir="$(mktemp -d)"
trap 'rm -rf "$trigger_fixture_dir"' EXIT
printf 'on:\n  pull_request:\n  workflow_dispatch:\n' > "$trigger_fixture_dir/valid.yml"
printf 'on:\n  pull_request:\n  push: # regression\n  workflow_dispatch:\n' > "$trigger_fixture_dir/push.yml"
printf 'on:\n  workflow_dispatch:\n' > "$trigger_fixture_dir/missing-pr.yml"
printf 'on:\n  workflow_call:\n' > "$trigger_fixture_dir/call-valid.yml"
printf 'on:\n  workflow_call:\n  pull_request:\n  workflow_dispatch:\n' > "$trigger_fixture_dir/call-extra-pr.yml"
printf 'on:\n  workflow_dispatch:\n' > "$trigger_fixture_dir/call-missing.yml"
assert_reusable_source_trigger "$trigger_fixture_dir/call-valid.yml" "call fixture"
if ( assert_reusable_source_trigger "$trigger_fixture_dir/call-extra-pr.yml" "double PR fixture" ) 2>/dev/null; then
  die "reusable guard accepted duplicate top-level PR execution"
fi
if ( assert_reusable_source_trigger "$trigger_fixture_dir/call-missing.yml" "missing call fixture" ) 2>/dev/null; then
  die "reusable guard accepted missing workflow_call"
fi
assert_pr_only_source_trigger "$trigger_fixture_dir/valid.yml" "PR-only fixture"
if ( assert_pr_only_source_trigger "$trigger_fixture_dir/push.yml" "forbidden push fixture" ) 2>/dev/null; then
  die "PR-only trigger guard accepted a reintroduced push event"
fi
if ( assert_pr_only_source_trigger "$trigger_fixture_dir/missing-pr.yml" "missing PR fixture" ) 2>/dev/null; then
  die "PR-only trigger guard accepted a missing PR event"
fi

assert_ephemeral_workflow_lifecycle() {
  local workflow="$1" label="$2" name
  name="$(basename "$workflow")"

  if [[ ! "$name" =~ ^(research|temporary|tmp|experiment)[-_].*\.ya?ml$ ]]; then
    return 0
  fi

  head -n 20 "$workflow" | grep -Eq '^[[:space:]]*#[[:space:]]*lifecycle-owner:[[:space:]]*[^[:space:]].*$' ||
    die "$label requires non-empty # lifecycle-owner: header metadata"
  head -n 20 "$workflow" | grep -Eq '^[[:space:]]*#[[:space:]]*lifecycle-retire:[[:space:]]*[^[:space:]].*$' ||
    die "$label requires non-empty # lifecycle-retire: header metadata"
}

cat > "$trigger_fixture_dir/research-lifecycle-valid.yml" <<'EOF'
# lifecycle-owner: issue #439
# lifecycle-retire: delete after bounded research evidence is recorded
name: lifecycle fixture
EOF
cat > "$trigger_fixture_dir/research-lifecycle-missing-owner.yml" <<'EOF'
# lifecycle-owner:
# lifecycle-retire: delete after bounded research evidence is recorded
name: lifecycle fixture
EOF
cat > "$trigger_fixture_dir/experiment-lifecycle-missing-retire.yaml" <<'EOF'
# lifecycle-owner: issue #439
# lifecycle-retire:
name: lifecycle fixture
EOF
cat > "$trigger_fixture_dir/ci-maintained-fixture.yml" <<'EOF'
name: maintained workflow fixture
EOF

assert_ephemeral_workflow_lifecycle "$trigger_fixture_dir/research-lifecycle-valid.yml" "valid ephemeral workflow fixture"
if ( assert_ephemeral_workflow_lifecycle "$trigger_fixture_dir/research-lifecycle-missing-owner.yml" "missing-owner fixture" ) 2>/dev/null; then
  die "ephemeral workflow lifecycle guard accepted a missing owner"
fi
if ( assert_ephemeral_workflow_lifecycle "$trigger_fixture_dir/experiment-lifecycle-missing-retire.yaml" "missing-retirement fixture" ) 2>/dev/null; then
  die "ephemeral workflow lifecycle guard accepted a missing retirement condition"
fi
assert_ephemeral_workflow_lifecycle "$trigger_fixture_dir/ci-maintained-fixture.yml" "maintained workflow fixture"

for workflow in .github/workflows/*.yml .github/workflows/*.yaml; do
  [ -e "$workflow" ] || continue
  assert_ephemeral_workflow_lifecycle "$workflow" "$(basename "$workflow")"
done

# Stage D approved CI optimization: CodeQL must not run on PRs or pushes.
# Keep weekly default-branch scanning and manual exact-SHA release evidence.
assert_codeql_schedule_manual_only() {
  local workflow="$1"
  grep -Eq '^  schedule:([[:space:]]|$)' "$workflow" || die "CodeQL must retain weekly schedule"
  grep -Eq '^  workflow_dispatch:([[:space:]]|$)' "$workflow" || die "CodeQL must retain manual candidate scan"
  if grep -Eq '^  (pull_request|pull_request_target|push):([[:space:]]|$)' "$workflow"; then
    die "CodeQL PR/push scanning has been intentionally retired; use schedule and dispatch only"
  fi
}
printf 'on:\n  schedule:\n  workflow_dispatch:\n' > "$trigger_fixture_dir/codeql-schedule-manual.yml"
printf 'on:\n  schedule:\n  workflow_dispatch:\n  pull_request:\n' > "$trigger_fixture_dir/codeql-pr-regression.yml"
assert_codeql_schedule_manual_only "$trigger_fixture_dir/codeql-schedule-manual.yml"
if ( assert_codeql_schedule_manual_only "$trigger_fixture_dir/codeql-pr-regression.yml" ) 2>/dev/null; then
  die "CodeQL trigger guard accepted PR-trigger regression"
fi
assert_codeql_schedule_manual_only .github/workflows/codeql.yml

assert_codeql_schedule_noop_guard() {
  local workflow="$1"
  grep -Fq 'name: CodeQL schedule guard' "$workflow" ||
    die "CodeQL scheduled scans must have an unchanged-main guard"
  grep -Fq 'if [ "$GITHUB_EVENT_NAME" != "schedule" ]; then' "$workflow" ||
    die "CodeQL manual/release dispatch must bypass the schedule-only skip decision"
  grep -Fq 'echo "should_scan=true" >> "$GITHUB_OUTPUT"' "$workflow" ||
    die "CodeQL explicit dispatch must always authorize a full scan"
  grep -Fq 'event=schedule&status=success&branch=main&per_page=100' "$workflow" ||
    die "CodeQL schedule guard must compare against successful main schedule history"
  grep -Fq '.head_sha == $sha' "$workflow" ||
    die "CodeQL schedule guard must use exact protected-main SHA equality"
  grep -Fq 'needs: [scan-guard, java-lts]' "$workflow" ||
    die "CodeQL analyze matrix must depend on the schedule guard"
  grep -Fq "if: needs.scan-guard.outputs.should_scan == 'true'" "$workflow" ||
    die "CodeQL analyze matrix can run only when the guard authorizes it"
}

assert_codeql_schedule_noop_guard .github/workflows/codeql.yml
cp .github/workflows/codeql.yml "$trigger_fixture_dir/codeql-guard-regression.yml"
sed -i 's/\.head_sha == \$sha/.head_branch == "main"/' "$trigger_fixture_dir/codeql-guard-regression.yml"
if ( assert_codeql_schedule_noop_guard "$trigger_fixture_dir/codeql-guard-regression.yml" ) 2>/dev/null; then
  die "CodeQL schedule no-op guard accepted non-exact source identity"
fi

build_workflow=".github/workflows/build.yml"
# R2A #104 Stage A: keep PR-time Qodana authority unchanged while adding a
# trusted recurring/manual exact-protected-main-SHA full-scan evidence path.
qodana_full_workflow=".github/workflows/qodana-full.yml"
qodana_sarif_verifier=".github/scripts/check-qodana-sarif.py"
[ -f "$qodana_full_workflow" ] || die "trusted full Qodana workflow is missing"
[ -f "$qodana_sarif_verifier" ] || die "Qodana SARIF verifier is missing"
python3 "$qodana_sarif_verifier" --self-test >/dev/null ||
  die "Qodana SARIF verifier negative controls failed"
grep -Eq '^  schedule:([[:space:]]|$)' "$qodana_full_workflow" ||
  die "trusted full Qodana must retain scheduled protected-main scanning"
grep -Eq '^  workflow_dispatch:([[:space:]]|$)' "$qodana_full_workflow" ||
  die "trusted full Qodana must retain manual exact-SHA scanning"
if grep -Eq '^  (pull_request|pull_request_target|push):([[:space:]]|$)' "$qodana_full_workflow"; then
  die "trusted full Qodana must not execute from PR or push authority"
fi
grep -Fq 'run-name: Qodana source ${{ inputs.candidate_sha || github.sha }}' "$qodana_full_workflow" ||
  die "trusted full Qodana lost exact-source run identity"
grep -Fq 'event=schedule&status=success&branch=main&per_page=100' "$qodana_full_workflow" ||
  die "Qodana schedule no-op guard lost successful-main evidence lookup"
grep -Fq '.head_sha == $sha' "$qodana_full_workflow" ||
  die "Qodana schedule no-op guard lost exact protected-main SHA matching"
grep -Fq 'git merge-base --is-ancestor "$EXPECTED_SHA" origin/main' "$qodana_full_workflow" ||
  die "trusted full Qodana no longer restricts candidate SHA to protected-main history"
grep -Fq 'ref: ${{ env.EXPECTED_SHA }}' "$qodana_full_workflow" ||
  die "trusted full Qodana does not checkout the selected exact SHA"
qodana_full_pin="$(immutable_action_pin 'JetBrains/qodana-action' 1 "$qodana_full_workflow")" ||
  die "trusted full Qodana must use exactly one immutable standalone action pin"
grep -Fq -- '--image jetbrains/qodana-jvm-community:2026.2 --clear-cache' "$qodana_full_workflow" ||
  die "trusted full Qodana image/reproducibility contract drifted"
grep -Fq 'use-caches: false' "$qodana_full_workflow" ||
  die "trusted full Qodana must preserve production no-cache analysis semantics"
grep -Fq 'python3 .github/scripts/check-qodana-sarif.py' "$qodana_full_workflow" ||
  die "trusted full Qodana does not independently verify SARIF"
grep -Fq 'qodana-${{ env.EXPECTED_SHA }}-sarif' "$qodana_full_workflow" ||
  die "trusted full Qodana lost exact-SHA SARIF retention"
grep -Fq 'qodana-source-${{ env.EXPECTED_SHA }}' "$qodana_full_workflow" ||
  die "trusted full Qodana lost exact-SHA provenance retention"
grep -Fq '"sarif_sha256": hashlib.sha256(sarif.read_bytes()).hexdigest()' "$qodana_full_workflow" ||
  die "trusted full Qodana provenance lost SARIF digest binding"
grep -Fq '"qodana_config_sha256": hashlib.sha256(config.read_bytes()).hexdigest()' "$qodana_full_workflow" ||
  die "trusted full Qodana provenance lost Qodana-config digest binding"
# Stage A must not weaken or bypass the existing PR Inspect-code authority.
grep -Fq '      - name: Qodana - Code Inspection' "$build_workflow" ||
  die "Stage A must preserve PR-time Qodana inspection"
grep -Fq 'needs.inspectCode.result' "$build_workflow" ||
  die "Stage A must preserve Inspect code as Merge Gate input"
if grep -Fq 'alias(libs.plugins.qodana)' build.gradle.kts ||
   grep -Eq '^qodana[[:space:]]*=' gradle/libs.versions.toml; then
  die "Product/Starter Gradle configuration must not depend on the CI-only Qodana scanner plugin"
fi
qodana_pr_pin="$(immutable_action_pin 'JetBrains/qodana-action' 1 "$build_workflow")" ||
  die "PR-time Qodana authority must use exactly one immutable standalone action pin"
[ "$qodana_pr_pin" = "$qodana_full_pin" ] || die "PR-time and trusted full Qodana action pins must agree"
grep -Fq -- '--image jetbrains/qodana-jvm-community:2026.2 --clear-cache' "$build_workflow" ||
  die "PR-time Qodana authority lost its pinned scanner image"

# R2A #104 Stage B: independent CodeQL AND Qodana evidence must gate Marketplace
# publication, without giving the preflight jobs signing/release-write authority.
# This remains AFTER public GitHub Release creation; Stage D is not authorized.
qodana_release_gate=".github/scripts/release-qodana-gate.py"
release_workflow=".github/workflows/release.yml"
hardening_audit_workflow=".github/workflows/hardening-audit.yml"
[ -f "$qodana_release_gate" ] || die "Stage B Qodana release verifier is missing"
grep -Fq 'python3 .github/scripts/release-qodana-gate.py --self-test' "$hardening_audit_workflow" ||
  die "Stage B Qodana negative controls must execute in Hardening audit"
if ! python3 -I - "$release_workflow" "$qodana_release_gate" <<'PY'
import re
import sys
from pathlib import Path

release = Path(sys.argv[1]).read_text(encoding="utf-8")
gate = Path(sys.argv[2]).read_text(encoding="utf-8")

def require(condition, reason):
    if not condition:
        raise AssertionError(reason)

def validate(source):
    require(source.count("\njobs:\n") == 1, "release jobs are ambiguous")
    require("on:\n  release:\n    types: [ released ]\n" in source,
            "release event timing must remain explicit")
    require(re.search(r"(?m)^permissions:\n  contents: read\s*$", source),
            "root release permissions must stay read-only")
    section = source.split("\njobs:\n", 1)[1]
    matches = list(re.finditer(r"(?m)^  ([a-z][a-z0-9-]*):\s*$", section))
    require([m.group(1) for m in matches] ==
            ["java-lts", "codeql-preflight", "qodana-preflight", "release"],
            "dual-preflight job names/order drifted")
    jobs = {m.group(1): section[m.start():(matches[i + 1].start()
                                if i + 1 < len(matches) else len(section))]
            for i, m in enumerate(matches)}
    require("\n".join(line for line in jobs["java-lts"].splitlines()
                      if line.strip() and not line.lstrip().startswith("#")).strip() ==
            "java-lts:\n    uses: $/.github/workflows/java-lts.yml\n    permissions: {}",
            "release Java LTS resolver must be isolated and local")
    for name, verifier in (
        ("codeql-preflight", "release-codeql-gate.py"),
        ("qodana-preflight", "release-qodana-gate.py"),
    ):
        job = jobs[name]
        perms = re.search(r"(?m)^    permissions:\n((?:^      [^\n]+\n)+)", job)
        require(perms is not None and perms.group(1) ==
                "      contents: read\n      actions: write\n",
                name + ": permission escalation")
        require("    environment:" not in job and "secrets." not in job
                and "    needs:" not in job, name + ": elevated authority")
        require(job.count("          ref: main\n") == 1
                and job.count("          path: .release-policy\n") == 1
                and job.count("          ref: ${{ github.event.release.tag_name }}\n") == 1
                and job.count("          persist-credentials: false\n") == 2,
                name + ": trusted policy vs tagged source drift")
        require(job.count(".release-policy/.github/scripts/" + verifier) == 1,
                name + ": wrong policy verifier")
        require("name: Detect existing published recovery identity" in job
                and "steps.recovery.outputs.skip != 'true'" in job,
                name + ": recovery bypass or inversion")
        require("    runs-on: ubuntu-26.04-arm\n" in job
                and "    timeout-minutes: 90\n" in job,
                name + ": scanner execution bounds changed")
    publish = jobs["release"]
    require(re.findall(r"(?m)^    needs:.*$", publish) ==
            ["    needs: [codeql-preflight, qodana-preflight, java-lts]"],
            "Marketplace publication no longer requires both scanners")
    require("    environment: jetbrains-marketplace\n" in publish
            and "      contents: write\n" in publish
            and "      id-token: write\n" in publish,
            "privileged publication environment drift")
    require("run: ./gradlew publishPlugin -x signPlugin" in publish
            and "name: Release provenance preflight for signed artifact" in publish,
            "existing signed-artifact authority changed")
    require("release-qodana-gate.py" not in publish
            and "release-codeql-gate.py" not in publish,
            "privileged job must not perform scanner verification")

validate(release)
for required in ("def verify_source(", "def verify_run(", "def verify_jobs(",
                 "def verify_artifacts(", "def verify_bundle(",
                 "def verify_evidence(", "def eligible_run(", "def find_runs(",
                 "def intentional_schedule_skip(", "def select_run(",
                 "def dispatch(", "def run_preflight(", "def self_test(",
                 "check-qodana-sarif.py", "qodana_config_sha256",
                 "sarif_sha256", "run_attempt", "high_critical"):
    require(required in gate, "Qodana release evidence proof missing: " + required)
for forbidden in ("gh release ", "publishPlugin", "PUBLISH_TOKEN", "PRIVATE_KEY"):
    require(forbidden not in gate, "Qodana release verifier has publication authority")

# Mutate each security boundary independently; the validation must refuse each.
def reject(mutant, label):
    try:
        validate(mutant)
    except AssertionError:
        return
    raise AssertionError("release policy guard accepted " + label)

def global_change(old, new, label):
    require(release.count(old) == 1, "negative fixture ambiguous: " + label)
    reject(release.replace(old, new, 1), label)

def qodana_change(old, new, label):
    left, mark, right = release.partition("  qodana-preflight:\n")
    require(bool(mark) and right.count(old) == 1,
            "Qodana fixture ambiguous: " + label)
    reject(left + mark + right.replace(old, new, 1), label)

global_change("needs: [codeql-preflight, qodana-preflight, java-lts]",
              "needs: [codeql-preflight, java-lts]", "missing Qodana gate")
global_change("needs: [codeql-preflight, qodana-preflight, java-lts]",
              "needs: [codeql-preflight, qodana-preflight]", "missing Java LTS gate")
global_change("  qodana-preflight:\n", "  missing-qodana-preflight:\n",
              "missing Qodana job")
global_change("  codeql-preflight:\n", "  missing-codeql-preflight:\n",
              "missing CodeQL job")
global_change("    environment: jetbrains-marketplace\n",
              "    environment: not-protected\n", "missing protected environment")
global_change("    types: [ released ]\n", "    types: [ created ]\n",
              "changed release event boundary")
qodana_change("      contents: read\n      actions: write\n",
              "      contents: write\n      actions: write\n",
              "preflight write access")
qodana_change("    name: Exact-source Qodana publication preflight\n",
              "    name: Exact-source Qodana publication preflight\n"
              "    environment: jetbrains-marketplace\n",
              "preflight signing authority")
qodana_change("          ref: main\n",
              "          ref: ${{ github.event.release.tag_name }}\n",
              "tagged untrusted verifier")
qodana_change(".release-policy/.github/scripts/release-qodana-gate.py",
              ".release-policy/.github/scripts/release-codeql-gate.py",
              "wrong Qodana verifier")
qodana_change("steps.recovery.outputs.skip != 'true'",
              "steps.recovery.outputs.skip == 'true'",
              "inverted published recovery")
print("Stage B dual release Qodana/CodeQL gate negative controls passed")
PY
then
  die "Stage B dual release-preflight contract failed"
fi

assert_gradle_catalog_trigger() {
  local workflow="$1" label="$2" count
  count="$(grep -oF '"gradle/**"' "$workflow" | wc -l)"
  [ "$count" = "1" ] || die "$label must classify gradle/** exactly once"
}

assert_webview_dependency_trigger() {
  local workflow="$1" label="$2"
  # Check the actual source-routing lists, not the number of textual mentions.
  # Fixtures and documentation may legitimately repeat these strings.
  python3 -I - "$workflow" <<'PY' || die "$label must route package.json and package-lock.json to both native and Starter proofs"
import ast
import sys
from pathlib import Path

tree = ast.parse(Path(sys.argv[1]).read_text(encoding="utf-8"))
authorities = {}
for statement in tree.body:
    if not isinstance(statement, ast.Assign):
        continue
    for target in statement.targets:
        if not isinstance(target, ast.Name) or target.id not in ("NATIVE", "STARTER"):
            continue
        if target.id in authorities:
            raise SystemExit(f"duplicate classifier authority: {target.id}")
        try:
            paths = ast.literal_eval(statement.value)
        except (ValueError, TypeError, SyntaxError, MemoryError, RecursionError) as exc:
            raise SystemExit(f"{target.id} is not a static literal: {exc}")
        if not isinstance(paths, list) or not all(isinstance(p, str) for p in paths):
            raise SystemExit(f"{target.id} must be a literal list of paths")
        authorities[target.id] = paths

for authority in ("NATIVE", "STARTER"):
    if authority not in authorities:
        raise SystemExit(f"missing {authority} routing authority")
    for dependency in ("webview/package.json", "webview/package-lock.json"):
        if authorities[authority].count(dependency) != 1:
            raise SystemExit(f"{authority} must include exactly one {dependency}")
PY
}

assert_gradle_managed_node() {
  local workflow="$1" label="$2"
  if grep -Fq 'actions/setup-node@' "$workflow"; then
    die "$label must exercise Gradle-managed renderer Node provisioning instead of actions/setup-node"
  fi
}

[ "$(tr -d '[:space:]' < .nvmrc)" = "lts/*" ] || die "renderer Node must follow newest LTS"
grep -Fq 'https://nodejs.org/dist/index.json' build.gradle.kts || die "renderer LTS must resolve official upstream release metadata"
grep -Fq 'inputs.property("rendererNodeVersion", rendererNodeVersion)' build.gradle.kts || die "resolved Node version must participate in renderer cache inputs"
jq -e '.engines.node | test("^>=[0-9]+$")' webview/package.json >/dev/null || die "renderer engine must not cap future LTS versions"
grep -Fq 'url = uri("https://nodejs.org/dist/")' build.gradle.kts || die "Gradle renderer build must resolve Node from the official distribution repository"
grep -Fq 'artifact("v[revision]/[artifact]-v[revision]-[classifier].[ext]")' build.gradle.kts || die "Gradle renderer Node repository must use the pinned distribution artifact pattern"
grep -Fq 'val provisionRendererNode = tasks.register<Sync>("provisionRendererNode")' build.gradle.kts || die "Gradle renderer build must own Node provisioning"
grep -Fq 'dependsOn(provisionRendererNode)' build.gradle.kts || die "renderer Node verification must depend on Gradle provisioning"
grep -Fq 'rendererNodeExecutable.get().asFile.absolutePath' build.gradle.kts || die "renderer tasks must execute the Gradle-provisioned Node binary"
grep -Fq 'environment("PATH", rendererNodePath.get())' build.gradle.kts || die "renderer npm tasks must expose the Gradle-provisioned Node binary to child scripts"
grep -Fq 'val testWebviewSource = tasks.register<Exec>("testWebviewSource")' build.gradle.kts || die "webview source tests must be available through the Gradle-managed Node toolchain"
grep -Fq 'val testWebviewDependencyContract = tasks.register<Exec>("testWebviewDependencyContract")' build.gradle.kts || die "cheap webview dependency contract task is missing"
grep -Fq '"test:dependency-contract": "node --test tests/renderer-dependency-contract.test.mjs"' webview/package.json || die "cheap webview dependency contract must run the role-based renderer contract"
[ -f 'webview/tests/renderer-dependency-contract.test.mjs' ] || die "role-based renderer dependency contract is missing"
grep -Fq 'import katex from "katex";' webview/tests/renderer-dependency-contract.test.mjs || die "renderer dependency contract must exercise the installed KaTeX runtime"
grep -Fq 'browser-derived-renderer-backends.ts' webview/tests/renderer-dependency-contract.test.mjs || die "renderer dependency contract must stay bound to production backend semantics"
grep -Fq 'disabledForTestTasks.add("integrationTest")' build.gradle.kts || die "Kover onCheck coverage must not pull Starter/Driver integrationTest into ordinary check/build"
[ -f '.run/Build Plugin.run.xml' ] || die "shared Build Plugin run configuration is missing"
grep -Fq 'name="Build Plugin"' '.run/Build Plugin.run.xml' || die "shared build-only run configuration must be named Build Plugin"
grep -Fq '<option value="buildPlugin" />' '.run/Build Plugin.run.xml' || die "shared Build Plugin run configuration must invoke Gradle buildPlugin"
if grep -Fq '<option value="build" />' '.run/Build Plugin.run.xml' \
  || grep -Fq '<option value="check" />' '.run/Build Plugin.run.xml' \
  || grep -Fq '<option value="integrationTest" />' '.run/Build Plugin.run.xml'; then
  die "shared Build Plugin run configuration must not invoke build/check/Starter E2E"
fi
[ ! -e '.run/Build.run.xml' ] || die "stale shared Build -> build configuration must be removed"
[ -f '.run/Run E2E.run.xml' ] || die "shared Run E2E configuration is missing"
grep -Fq '<option value="integrationTest" />' '.run/Run E2E.run.xml' || die "shared Run E2E configuration must invoke integrationTest"
if grep -Fq 'commandLine("node"' build.gradle.kts || grep -Fq 'commandLine("npm"' build.gradle.kts; then
  die "renderer Gradle tasks must not depend on PATH-resolved node/npm executables"
fi
grep -Fq 'run: ./gradlew testWebviewSource' .github/workflows/build.yml || die "Build workflow must run webview source tests through Gradle-managed Node"

assert_gradle_managed_node ".github/workflows/build.yml" "Build workflow"
assert_gradle_managed_node ".github/workflows/release.yml" "Release workflow"
assert_gradle_managed_node ".github/workflows/starter-driver-e2e.yml" "Starter Driver workflow"
assert_gradle_managed_node ".github/workflows/native-runtime-evidence.yml" "Native Runtime Evidence workflow"

canonical_router=".github/scripts/pr-ci-evidence-scope.py"
python3 -I "$canonical_router" --self-test || die "canonical evidence router fixtures failed"
assert_gradle_catalog_trigger "$canonical_router" "canonical PR classifier"

for workflow in \
  ".github/workflows/starter-driver-e2e.yml" \
  ".github/workflows/native-runtime-evidence.yml"; do
  assert_reusable_source_trigger "$workflow" "$(basename "$workflow")"
done
assert_webview_dependency_trigger "$canonical_router" "canonical PR classifier"

# Negative controls remove each dependency from either literal authority list,
# leaving the classifier's self-test/example strings unchanged. A textual-count
# check can accidentally pass; the actual scope check must refuse every case.
for authority in NATIVE STARTER; do
  for dependency in webview/package.json webview/package-lock.json; do
    fixture="$trigger_fixture_dir/router-missing-${authority}-${dependency##*/}.py"
    cp "$canonical_router" "$fixture"
    python3 -I - "$fixture" "$authority" "$dependency" <<'PY'
import sys
from pathlib import Path

path = Path(sys.argv[1])
authority, dependency = sys.argv[2:]
lines = path.read_text(encoding="utf-8").splitlines(keepends=True)
needle = '"' + dependency + '"'
matches = [i for i, line in enumerate(lines) if line.startswith(authority + " = [")]
if len(matches) != 1 or lines[matches[0]].count(needle) != 1:
    raise SystemExit("unexpected classifier list layout; cannot construct negative control")
i = matches[0]
line = lines[i]
if needle + "," in line:
    lines[i] = line.replace(needle + ",", "", 1)
elif "," + needle in line:
    lines[i] = line.replace("," + needle, "", 1)
else:
    raise SystemExit("cannot remove required classifier route")
path.write_text("".join(lines), encoding="utf-8")
PY
    if ( assert_webview_dependency_trigger "$fixture" "missing $authority/$dependency" ) 2>/dev/null; then
      die "canonical classifier guard accepted missing $authority/$dependency"
    fi
  done
done

grep -Fq '".github/workflows/build.yml"' "$canonical_router" || die "topology edits must route both authorities"

native_evidence_workflow=".github/workflows/native-runtime-evidence.yml"
for callable in native-runtime-evidence starter-driver-e2e; do
  dispatch=".github/workflows/$callable-dispatch.yml"
  grep -q '^  workflow_dispatch:$' "$dispatch" || die "$callable lost manual exact-SHA recovery entrypoint"
  grep -Fq "uses: $/.github/workflows/$callable.yml" "$dispatch" || die "$callable manual entrypoint lost canonical callee"
  grep -Fq '      java_lts: ${{ needs.java-lts.outputs.major }}' "$dispatch" || die "$callable manual entrypoint lost LTS forwarding"
done
grep -q '^      target_sha:$' "$native_evidence_workflow" || die "Native runtime evidence recovery trigger has no target_sha input"
grep -Fq 'needs.target.outputs.source_sha' "$native_evidence_workflow" || die "Native runtime evidence jobs do not share the resolved exact source SHA"
assert_recovery_target_validation "$native_evidence_workflow" "Native runtime evidence"

for job in \
  derived_renderer \
  native_derived_presentation \
  native_editing \
  owned_file_editor_runtime \
  native_host_resources \
  native_image_import \
  native_projection \
  no_jcef_native_editing; do
  grep -Eq "^  ${job}:" "$native_evidence_workflow" || die "Native runtime evidence lost probe job: $job"
done

for semantic_probe in \
  'markflow-derived-renderer-probe' \
  'markflow.nativeDerivedPresentationProbe.output' \
  'runIdeForNativeEditingProbe' \
  'runIdeForOwnedNativeFileEditorRuntimeProbe' \
  'runIdeForOwnedNativeFileEditorRuntimeNoJcefProbe' \
  'runIdeForNativeHostResourcesProbe' \
  'markflow.nativeImageImportProbe.output' \
  'runIdeForNativeProjectionProbe' \
  'runIdeForNoJcefNativeEditingProbe'; do
  grep -Fq "$semantic_probe" "$native_evidence_workflow" || die "Native runtime evidence lost semantic probe: $semantic_probe"
done

# Every consumer uses the event-bound ref and verifies the exact resolved
# identity before running source code. The PR-only producer uses PR context.
grep -Fq 'ref: ${{ github.event.pull_request.head.sha }}' "$native_evidence_workflow" ||
  die "Native package producer lost direct PR checkout"
exact_native_checkout_count="$(grep -Fc 'ref: ${{ github.event_name == '\''pull_request'\'' && github.event.pull_request.head.sha || (github.event_name == '\''workflow_dispatch'\'' && inputs.target_sha || github.sha) }}' "$native_evidence_workflow")"
[ "$exact_native_checkout_count" = 8 ] ||
  die "Native runtime evidence does not pin every probe checkout to the event-bound source SHA"
[ "$(grep -Fc '      - name: Verify resolved exact source checkout' "$native_evidence_workflow")" = 8 ] ||
  die "Native runtime evidence lacks per-probe exact identity checks"
assert_native_cache_read_only() {
  local workflow="$1"
  [ "$(grep -c '^cache-mode: read$' "$workflow" || true)" = 1 ] &&
  [ "$(grep -Ec '^[[:space:]]*cache-mode:' "$workflow" || true)" = 1 ] ||
    die "Native workflow must grant read-only cache access without job overrides: $workflow"
}
for workflow in "$native_evidence_workflow" .github/workflows/native-runtime-evidence-dispatch.yml; do
  assert_native_cache_read_only "$workflow"
  for mutation in missing write override; do
    fixture="$trigger_fixture_dir/native-cache-$mutation.yml"
    case "$mutation" in
      missing) sed '/^cache-mode: read$/d' "$workflow" > "$fixture" ;;
      write) sed 's/^cache-mode: read$/cache-mode: write/' "$workflow" > "$fixture" ;;
      override) { cat "$workflow"; printf '\n    cache-mode: write\n'; } > "$fixture" ;;
    esac
    if ( assert_native_cache_read_only "$fixture" ) 2>/dev/null; then
      die "Native cache guard accepted $mutation"
    fi
  done
done


grep -Fq 'pull-requests: read' "$native_evidence_workflow" ||
  die "Native runtime evidence changed-file router lacks pull-request read permission"
grep -Fq 'pulls/$PR_NUMBER/files?per_page=100' "$native_evidence_workflow" ||
  die "Native runtime evidence no longer routes from the complete PR changed-file list"
for topology_path in \
  ".github/scripts/runtime-package.py" \
  ".github/workflows/build.yml" \
  ".github/scripts/pr-ci-evidence-scope.py" \
  ".github/scripts/replacement-head-evidence-reuse.py" \
  ".github/scripts/replacement-head-evidence-proof.py"; do
  grep -Fq "\"$topology_path\"" "$native_evidence_workflow" ||
    die "Native runtime evidence no longer conservatively routes canonical topology: $topology_path"
done
for job in \
  derived_renderer \
  native_derived_presentation \
  native_editing \
  owned_file_editor_runtime \
  native_host_resources \
  native_image_import \
  native_projection \
  no_jcef_native_editing; do
  grep -Fq "run_${job}:" "$native_evidence_workflow" ||
    die "Native runtime evidence lost router output name for $job"
  grep -Fq "steps.route.outputs.run_${job}" "$native_evidence_workflow" ||
    die "Native runtime evidence lost router output binding for $job"
  grep -Fq "needs.target.outputs.run_${job} == 'true'" "$native_evidence_workflow" ||
    die "Native runtime evidence $job no longer honors per-probe path routing"
done

[ ! -e .github/workflows/run-ui-tests.yml ] || die "obsolete Robot UI workflow must stay deleted"
if grep -Eq 'runIdeForUiTests|robotServerPlugin|robot-server\.port' build.gradle.kts; then
  die "obsolete Robot UI test infrastructure remains in build.gradle.kts"
fi

starter_workflow=".github/workflows/starter-driver-e2e.yml"
release_candidate_parent_workflow=".github/workflows/release-candidate-starter-e2e.yml"
release_repeat_workflow=".github/workflows/release-candidate-repeat.yml"
full_differential_workflow=".github/workflows/full-differential-acceptance.yml"
[ -f "$release_candidate_parent_workflow" ] || die "#527 dedicated release-candidate parent workflow is missing"
[ -f "$release_repeat_workflow" ] || die "#348 automatic release-candidate repeat workflow is missing"
[ -f "$full_differential_workflow" ] || die "#353 canonical full differential workflow is missing"
[ ! -e .github/workflows/full-differential-acceptance-post-main.yml ] || die "#353 obsolete post-main push workflow must stay deleted"
grep -Eq '^  workflow_dispatch:([[:space:]]|$)' "$full_differential_workflow" || die "#353 full differential must retain manual exact-SHA execution"
grep -Eq '^  schedule:([[:space:]]|$)' "$full_differential_workflow" || die "#353 full differential must retain temporary stabilization cadence"
grep -Fq "cron: '17 18 1,15 * *'" "$full_differential_workflow" || die "#353 stabilization cadence must remain twice monthly until explicitly retired"
if grep -Eq '^  (pull_request|pull_request_target|push):([[:space:]]|$)' "$full_differential_workflow"; then
  die "#353 full corpus must not return to ordinary PR/push CI"
fi
grep -Fq 'target_sha:' "$full_differential_workflow" || die "#353 manual full corpus lost exact-SHA input"
grep -Fq 'Full differential target must be an exact 40-character commit SHA' "$full_differential_workflow" || die "#353 manual full corpus no longer rejects mutable/ambiguous refs"
grep -Fq 'name: Fetch trusted policy source' "$full_differential_workflow" || die "#353 policy job lost its protected-main executable policy checkout"
grep -Fq 'ref: refs/heads/main' "$full_differential_workflow" || die "#353 policy job no longer pins executable policy to protected main"
grep -Fq 'name: Materialize selected candidate corpus as inert data' "$full_differential_workflow" || die "#353 policy job lost API-only candidate corpus materialization"
grep -Fq 'gh api --method GET "repos/${GITHUB_REPOSITORY}/contents/${path}"' "$full_differential_workflow" || die "#353 candidate corpus must come from the GitHub Contents API"
grep -Fq -- '-f ref="$REQUESTED_SHA"' "$full_differential_workflow" || die "#353 candidate corpus API reads must bind to the exact requested SHA"
grep -Fq 'base64 --decode > "$dest"' "$full_differential_workflow" || die "#353 candidate corpus API payload is not materialized as inert bytes"
grep -Fq 'CANDIDATE_CORPUS_ROOT: ${{ steps.corpus.outputs.root }}' "$full_differential_workflow" || die "#353 trusted selector lost candidate corpus root binding"
[ "$(grep -Fc 'python3 .github/scripts/targeted-e2e-selection.py --root "$CANDIDATE_CORPUS_ROOT"' "$full_differential_workflow" || true)" -eq 2 ] ||
  die "#353 policy selection must execute only the trusted selector against API-materialized candidate data"
if grep -Fq 'name: Fetch selected candidate as data' "$full_differential_workflow" ||
   grep -Fq 'path: candidate-source' "$full_differential_workflow" ||
   grep -Fq 'ref: ${{ steps.source.outputs.source_sha }}' "$full_differential_workflow" ||
   grep -Fq 'git -C candidate-source rev-parse HEAD' "$full_differential_workflow"; then
  die "#353 policy job must not checkout the input-selected candidate"
fi
if grep -Fq 'name: Fetch exact source for cadence decision' "$full_differential_workflow"; then
  die "#353 policy job must not replace trusted policy source with the selected candidate"
fi
if grep -Fq 'python3 .github/scripts/targeted-e2e-selection.py --self-test' "$full_differential_workflow"; then
  die "#353 policy job must not run the selector without an explicit candidate data root"
fi
grep -Fq 'event=schedule&status=completed' "$full_differential_workflow" || die "#353 scheduled cadence no longer anchors its no-change guard to the previous scheduled attempt"
grep -Fq 'git diff --name-only "$previous_sha" "$SOURCE_SHA"' "$full_differential_workflow" || die "#353 scheduled cadence no longer checks changes since the previous scheduled SHA"
grep -Fq 'src/main/' "$full_differential_workflow" || die "#353 scheduled relevant-change guard lost production sources"
grep -Fq 'src/integrationTest/' "$full_differential_workflow" || die "#353 scheduled relevant-change guard lost real-IDE acceptance sources"
grep -Fq 'fixtures/differential-acceptance/' "$full_differential_workflow" || die "#353 scheduled relevant-change guard lost acceptance fixtures"
grep -Fq 'run_full=false' "$full_differential_workflow" || die "#353 scheduled no-change path no longer skips the expensive corpus"
grep -Fq "if: needs.policy.outputs.run_full == 'true'" "$full_differential_workflow" || die "#353 expensive jobs no longer honor cadence policy"
grep -Fq 'cache-read-only: true' "$full_differential_workflow" || die "#353 full differential must not write Gradle cache state"
[ "$(grep -Fc '    runs-on: ubuntu-26.04-arm' "$full_differential_workflow" || true)" = "3" ] ||
  die "#353 full differential policy/package/acceptance jobs must all use ARM64"
grep -Fq 'name: Install ARM64 Skiko EGL runtime' "$full_differential_workflow" ||
  die "#353 full differential ARM64 runtime bootstrap is missing"
grep -Fq '[ "$(uname -m)" = "aarch64" ] && [ "$RUNNER_ARCH" = "ARM64" ]' "$full_differential_workflow" ||
  die "#353 full differential no longer verifies actual ARM64 execution"
grep -Fq 'sudo apt-get install -y --no-install-recommends libegl1' "$full_differential_workflow" ||
  die "#353 full differential lost native EGL provisioning"
grep -Fq 'STARTER_SHARD: full-differential-acceptance' "$full_differential_workflow" || die "#353 full differential lost the bounded JCEF AppArmor identity"
full_differential_watchdog=".github/scripts/run-full-differential-with-watchdog.sh"
[ -x "$full_differential_watchdog" ] || die "#353 full differential watchdog is missing or not executable"
bash "$full_differential_watchdog" --self-test >/dev/null || die "#353 full differential watchdog self-test failed"
grep -Fq 'MARKFLOW_WATCHDOG_IDLE_SECONDS:-180' "$full_differential_watchdog" || die "#353 watchdog lost the three-minute active-phase inactivity bound"
grep -Fq 'MARKFLOW_WATCHDOG_STARTUP_SECONDS:-900' "$full_differential_watchdog" || die "#353 watchdog lost the fifteen-minute startup bound"
grep -Fq 'MARKFLOW_WATCHDOG_TOTAL_SECONDS:-5100' "$full_differential_watchdog" || die "#353 watchdog lost the 85-minute absolute bound"
grep -Fq 'MARKFLOW_WATCHDOG_REPORT_SECONDS:-60' "$full_differential_watchdog" || die "#353 watchdog lost the one-minute console keepalive cadence"
grep -Fq 'FULL_DIFFERENTIAL_HEARTBEAT' "$full_differential_watchdog" || die "#353 watchdog no longer emits live progress to the Actions log"
grep -Fq 'phase="$(awk -F' "$full_differential_watchdog" || die "#353 watchdog no longer parses progress phases"
grep -Fq '[ "$phase" = "test-start" ] || [ "$phase" = "starter-launch" ]' "$full_differential_watchdog" || die "#353 watchdog no longer preserves the startup allowance before IDE readiness"
grep -Fq 'FULL_DIFFERENTIAL_PROCESS_GROUP' "$full_differential_watchdog" || die "#353 watchdog lost process-group identity diagnostics"
grep -Fq '[ "$child_pgid" != "$child_pid" ]' "$full_differential_watchdog" || die "#353 watchdog no longer fails closed when setsid isolation is broken"
grep -Fq '[ "$child_pgid" = "$wrapper_pgid" ]' "$full_differential_watchdog" || die "#353 watchdog no longer protects the runner shell process group"
grep -Fq 'kill -TERM -- "-$child_pid"' "$full_differential_watchdog" || die "#353 watchdog no longer terminates the whole Gradle/IDE process group"
grep -Fq 'kill -KILL -- "-$child_pid"' "$full_differential_watchdog" || die "#353 watchdog no longer escalates stuck process cleanup"
grep -Fq 'MARKFLOW_DIFFERENTIAL_PROGRESS_FILE="$progress_file"' "$full_differential_workflow" || die "#353 full differential no longer exports heartbeat location"
grep -Fq 'run-full-differential-with-watchdog.sh' "$full_differential_workflow" || die "#353 full differential bypasses the fail-fast watchdog"
grep -Fq -- '-PdifferentialContract=acceptance' "$full_differential_workflow" || die "#353 full differential no longer executes the acceptance contract"
grep -Fq -- '-PdifferentialContract=controlled-capture' "$full_differential_workflow" || die "#353 controlled-provider diagnostic lost its canonical full-corpus route"
grep -Fq 'controlled_reference:' "$full_differential_workflow" || die "#353 controlled-provider diagnostic lost its explicit manual opt-in"
targeted_case_arg_count="$(grep -Fc -- '-PdifferentialCaseIds=' "$full_differential_workflow")"
[ "$targeted_case_arg_count" -eq 1 ] ||
  die "#353 targeted diagnostics must own the only differential case-subset argument"
grep -Fq 'if [ "$RUN_MODE" = targeted ]; then' "$full_differential_workflow" ||
  die "#353 targeted differential mode lost its explicit bounded route"
grep -Fq 'if [ "$contract" = "capture" ]; then' "$full_differential_workflow" ||
  die "#353 targeted differential capture lost its isolated execution branch"
grep -Fq -- '-PdifferentialContract=capture "-PdifferentialCaseIds=$TARGETED_CASE_IDS"' "$full_differential_workflow" ||
  die "#353 targeted differential subset is not bound exclusively to capture mode"
grep -Fq -- '-PdifferentialContract=controlled-capture --stacktrace' "$full_differential_workflow" ||
  die "#353 controlled full-corpus route must not consume targeted case IDs"
grep -Fq -- '-PdifferentialContract=acceptance --stacktrace' "$full_differential_workflow" ||
  die "#353 canonical 89-case acceptance route must not consume targeted case IDs"
grep -Fq 'MarkFlowStarterDifferentialManifestTest' "$full_differential_workflow" || die "#353 full differential no longer executes the differential manifest suite"
grep -Fq '.captured_unverified == 89' "$full_differential_workflow" || die "#353 full differential failure diagnostics no longer distinguish complete capture from review failure"
grep -Fq '.full_differential_acceptance == true' "$full_differential_workflow" || die "#353 full differential no longer requires the reviewed final verdict"
grep -Fq '.release_eligible == false' "$full_differential_workflow" || die "#353 full differential must not bypass #348/#309 release gates"
grep -Fq 'if: ${{ always() }}' "$full_differential_workflow" || die "#353 full differential must retain artifacts even on fail-closed review runs"
grep -Fq 'name: Stage stable full differential evidence' "$full_differential_workflow" ||
  die "#353 full differential no longer snapshots stable failure evidence before upload"
grep -Fq 'build/full-differential-upload/**' "$full_differential_workflow" ||
  die "#353 full differential upload no longer uses the immutable staging bundle"
grep -Fq "find build/test-results/integrationTest -maxdepth 1 -type f -name '*.xml'" "$full_differential_workflow" ||
  die "#353 full differential no longer copies only stable JUnit XML results"
if grep -Fq 'build/test-results/integrationTest/**' "$full_differential_workflow"; then
  die "#353 full differential must not upload transient Gradle binary/in-progress results directly"
fi
grep -Fq 'run_attempt=$GITHUB_RUN_ATTEMPT' "$full_differential_workflow" ||
  die "#353 full differential failure bundle lost attempt identity"

starter_diagnostics=".github/scripts/check-starter-driver-diagnostics.py"
[ -f "$starter_diagnostics" ] || die "Starter/Driver diagnostics gate is missing"
python3 "$starter_diagnostics" --self-test >/dev/null || die "Starter/Driver diagnostics self-test failed"
grep -Fq '".github/scripts/check-starter-driver-diagnostics.py"' "$canonical_router" || die "Starter diagnostics changes are not routed"
grep -q 'check-starter-driver-diagnostics.py --self-test' "$starter_workflow" || die "Starter workflow does not execute diagnostics negative controls"
if grep -q 'repeat_count:' "$starter_workflow"; then
  die "Starter workflow must not repeat the full acceptance suite in ordinary CI"
fi
if grep -q -- '--rerun-tasks' "$starter_workflow"; then
  die "Starter workflow must not force the Gradle task graph to rerun"
fi
if grep -Eq 'for[[:space:]]+pass[[:space:]]+in' "$starter_workflow"; then
  die "Starter workflow must not implement ordinary-CI pass loops"
fi
grep -q -- '--root "$pass_dir"' "$starter_workflow" || die "Starter workflow does not validate each retained shard independently"
grep -q -- '--output "$pass_dir/diagnostics.json"' "$starter_workflow" || die "Starter workflow does not persist structured diagnostics for each pass"
grep -q 'build/e2e-evidence/\*\*' "$starter_workflow" || die "Starter workflow does not upload pass-scoped diagnostics evidence"


grep -Fq "STARTER_PLATFORM_VERSION: '2026.3'" "$starter_workflow" || die "Starter full-product authority must stay pinned to stable IDEA 2026.3"
if grep -Eq '263\.4732\.28|eap2|EAP2' "$starter_workflow"; then
  die "Starter full-product workflow must not regress to the historical 2026.3 EAP probe"
fi
[ "$(grep -Fc './gradlew buildPlugin ' "$starter_workflow" || true)" = "1" ] || die "Starter workflow must package the candidate plugin exactly once"
[ "$(grep -Fc -- '-x buildPlugin' "$starter_workflow" || true)" -ge "2" ] || die "Starter shard/repeat jobs must explicitly forbid packaged-plugin rebuilds"
immutable_action_pin 'actions/download-artifact' 4 "$starter_workflow" >/dev/null || die "Starter workflow must use a consistent immutable exact-artifact download action pin"
grep -Fq "STARTER_SCENARIO_SETS: 'canonical,core-editing,ordinary-markdown,derived-content,lifecycle,visual-acceptance,full-differential-acceptance'" "$starter_workflow" || die "Starter package manifest does not freeze the maintained semantic and visual acceptance sets"
starter_selector=".github/scripts/targeted-e2e-selection.py"
[ -f "$starter_selector" ] || die "Starter validated matrix selector is missing"
grep -Fq 'test_matrix: ${{ steps.selection.outputs.test_matrix }}' "$starter_workflow" ||
  die "Starter package job no longer publishes the validated matrix"
grep -Fq 'matrix: ${{ fromJSON(needs.package.outputs.test_matrix) }}' "$starter_workflow" ||
  die "Starter shard job no longer consumes the validated matrix"
grep -Fq -- '--workflow starter' "$starter_workflow" ||
  die "Starter workflow no longer obtains its matrix from the validated selector"
python3 "$starter_selector" --self-test >/dev/null ||
  die "Starter validated matrix selector self-test failed"
python3 "$starter_selector" --root . --self-test >/dev/null ||
  die "Trusted selector explicit-root compatibility self-test failed"
starter_full_matrix="$(python3 "$starter_selector" --workflow starter --mode full | sed -n 's/^test_matrix=//p')"
[ -n "$starter_full_matrix" ] || die "Starter selector did not emit the full matrix"
if ! python3 -I - "$starter_full_matrix" <<'PY'
import json
import sys

prefix = "com.algorist.markflow.e2e."
expected = {
    "canonical": {
        "suites": prefix + "MarkFlowStarterFullProductJourneyTest",
    },
    "core-editing": {
        "suites": "|".join([
            prefix + "MarkFlowStarterSharedCoreSmokeTest",
            prefix + "MarkFlowStarterHeadingRobotTest",
        ]),
    },
    "ordinary-markdown": {
        "suites": prefix + "MarkFlowStarterSharedOrdinaryMarkdownTest",
    },
    "derived-content": {
        "suites": "|".join([
            prefix + "MarkFlowStarterSharedJcefDerivedContentTest",
            prefix + "MarkFlowStarterDifferentialManifestTest",
        ]),
    },
    "lifecycle": {
        "suites": "|".join([
            prefix + "MarkFlowStarterSplitEditorTest",
            prefix + "MarkFlowStarterDegradedPathTest",
        ]),
    },
}

payload = json.loads(sys.argv[1])
entries = payload.get("include")
if not isinstance(entries, list) or len(entries) != len(expected):
    raise SystemExit("full Starter matrix inventory drifted")

actual = {}
for entry in entries:
    if not isinstance(entry, dict) or set(entry) != {"shard", "suites"}:
        raise SystemExit("full Starter matrix entry schema drifted")
    shard = entry["shard"]
    if shard in actual:
        raise SystemExit(f"duplicate Starter shard: {shard}")
    actual[shard] = {"suites": entry["suites"]}

if actual != expected:
    raise SystemExit(f"full Starter matrix drifted: {actual!r}")

derived = set(actual["derived-content"]["suites"].split("|"))
for forbidden in (
    prefix + "MarkFlowStarterProductionWiringTest",
    prefix + "MarkFlowStarterDifferentialPreviewSmokeTest",
):
    if forbidden in derived:
        raise SystemExit(f"derived-content regressed to duplicate isolated JCEF lifecycle: {forbidden}")
PY
then
  die "Starter validated/generated full matrix contract drifted"
fi
# #669: the existing ordinary shard must execute every original proof under one owner.
ordinary_shared_test="src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterSharedOrdinaryMarkdownTest.kt"
[ -f "$ordinary_shared_test" ] || die "Shared ordinary Markdown suite missing"
grep -Fq 'MarkFlowStarterHardLineBreakTest()::proveInOpenProject' "$ordinary_shared_test" || die "Shared ordinary suite lost hard-line-break proof"
grep -Fq 'MarkFlowStarterListIndentTest()::proveInOpenProject' "$ordinary_shared_test" || die "Shared ordinary suite lost list-indent proof"
grep -Fq 'MarkFlowStarterTableTest()::proveInOpenProject' "$ordinary_shared_test" || die "Shared ordinary suite lost table proof"
grep -Fq 'MarkFlowStarterTaskListTest()::proveInOpenProject' "$ordinary_shared_test" || die "Shared ordinary suite lost task-list proof"
grep -Fq 'markflow-starter-shared-ordinary/v1' "$starter_diagnostics" || die "Shared ordinary exact-cover diagnostic gate missing"
core_shared_test="src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterSharedCoreSmokeTest.kt"
[ -f "$core_shared_test" ] || die "Shared Core Smoke suite missing"
grep -Fq 'MarkFlowStarterSmokeTest()::proveThematicBreakInOpenProject' "$core_shared_test" || die "Shared Core Smoke lost thematic-break proof"
grep -Fq 'MarkFlowStarterSmokeTest()::provePersistenceInOpenProject' "$core_shared_test" || die "Shared Core Smoke lost persistence proof"
grep -Fq 'MarkFlowStarterSmokeTest()::proveReferenceDefinitionInOpenProject' "$core_shared_test" || die "Shared Core Smoke lost reference-definition proof"
grep -Fq 'markflow-starter-shared-core/v1' "$starter_diagnostics" || die "Shared Core Smoke exact-cover diagnostic gate missing"
heading_robot_test="src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterHeadingRobotTest.kt"
grep -Fq 'build/e2e-evidence/core-editing/heading-robot' "$heading_robot_test" || die "Heading Robot evidence must be retained by its owning shard"
grep -Fq 'addSystemProperty("ide.browser.jcef.enabled", false)' "$heading_robot_test" || die "Heading Robot must retain independent no-JCEF IDE lifecycle"
grep -Fq 'export MARKFLOW_DIFFERENTIAL_PROGRESS_FILE="$pass_dir/manifest-progress.tsv"' "$starter_workflow" || die "Manifest timing evidence must be retained by its owning shard"

if grep -Fq 'release_candidate_repeat:' "$starter_workflow"; then
  die "#348 manual release-candidate repeat control must stay retired"
fi
if grep -Fq 'name: Release candidate canonical repeat' "$starter_workflow"; then
  die "#348 independent repeat must stay outside the parent Starter workflow"
fi

grep -Fq 'name: Release Candidate Starter E2E' "$release_candidate_parent_workflow" ||
  die "#527 dedicated release-candidate parent workflow identity drifted"
grep -Eq '^  workflow_dispatch:([[:space:]]|$)' "$release_candidate_parent_workflow" ||
  die "#527 release-candidate parent must remain explicit manual-only dispatch"
if grep -Eq '^  (workflow_call|pull_request|pull_request_target|push|schedule|repository_dispatch):([[:space:]]|$)' "$release_candidate_parent_workflow"; then
  die "#527 release-candidate parent must not gain implicit trigger paths"
fi
grep -Fq 'target_sha:' "$release_candidate_parent_workflow" ||
  die "#527 release-candidate parent lost exact-SHA declaration input"
grep -Fq 'Release candidate dispatch must run from protected main' "$release_candidate_parent_workflow" ||
  die "#527 release-candidate parent lost protected-main guard"
grep -Fq 'Release candidate target must equal the dispatch main HEAD' "$release_candidate_parent_workflow" ||
  die "#527 release-candidate parent lost exact dispatch-SHA binding"
grep -Fq 'uses: ./.github/workflows/starter-driver-e2e.yml' "$release_candidate_parent_workflow" ||
  die "#527 release-candidate parent must reuse maintained Starter authority"
grep -Fq 'name: Starter Driver E2E' "$release_candidate_parent_workflow" ||
  die "#527 reusable Starter parent job identity drifted"
grep -Fq '  contents: read' "$release_candidate_parent_workflow" ||
  die "#527 release-candidate parent must retain read-only contents"
grep -Fq '  actions: read' "$release_candidate_parent_workflow" ||
  die "#527 release-candidate parent must retain read-only actions"
if grep -Eq '^[[:space:]]+[A-Za-z0-9_-]+:[[:space:]]+write([[:space:]]|$)' "$release_candidate_parent_workflow"; then
  die "#527 release-candidate parent must not gain write permissions"
fi

grep -Eq '^  workflow_run:([[:space:]]|$)' "$release_repeat_workflow" ||
  die "#348 repeat must be triggered by workflow_run"

[ "$(grep -Fc '# zizmor: ignore[dangerous-triggers]' "$release_repeat_workflow" || true)" = "1" ] ||
  die "#348 workflow_run must keep exactly one reviewed dangerous-trigger waiver"
grep -Fq 'workflow_run: # zizmor: ignore[dangerous-triggers] -- #527 accepts only the dedicated successful first-attempt same-repository main release-candidate parent and revalidates SHA/artifact identity' "$release_repeat_workflow" ||
  die "#527 workflow_run dangerous-trigger waiver lost its reviewed dedicated-parent rationale"
grep -Fq 'workflows: [Release Candidate Starter E2E]' "$release_repeat_workflow" ||
  die "#527 repeat must listen only to the dedicated release-candidate parent"
grep -Fq 'types: [completed]' "$release_repeat_workflow" ||
  die "#348 repeat must wait for parent completion"
if grep -Eq '^  (pull_request|pull_request_target|push|workflow_dispatch|schedule|repository_dispatch):([[:space:]]|$)' "$release_repeat_workflow"; then
  die "#348 repeat must not expose alternate trigger paths"
fi
grep -Fq "github.event.workflow_run.conclusion == 'success'" "$release_repeat_workflow" ||
  die "#348 repeat lost successful-parent gating"
grep -Fq "github.event.workflow_run.event == 'workflow_dispatch'" "$release_repeat_workflow" ||
  die "#348 repeat lost trusted standalone-parent gating"
grep -Fq '.path == ".github/workflows/release-candidate-starter-e2e.yml" and' "$release_repeat_workflow" ||
  die "#527 repeat no longer revalidates dedicated parent workflow path identity"
if grep -Fq '.name == "Release Candidate Starter E2E" and' "$release_repeat_workflow"; then
  die "#527 repeat must not trust mutable REST run name as workflow identity"
fi
grep -Fq "github.event.workflow_run.head_branch == 'main'" "$release_repeat_workflow" ||
  die "#348 repeat lost protected-main provenance gating"
grep -Fq 'github.event.workflow_run.head_repository.full_name == github.repository' "$release_repeat_workflow" ||
  die "#348 repeat lost same-repository provenance gating"
grep -Fq 'github.event.workflow_run.run_attempt == 1' "$release_repeat_workflow" ||
  die "#348 repeat must not auto-accept rerun parent attempts"
grep -Fq '[ "$GITHUB_RUN_ATTEMPT" = "1" ]' "$release_repeat_workflow" ||
  die "#348 repeat must fail closed when its own failed run is rerun"
grep -Fq 'CANDIDATE_SHA: ${{ github.event.workflow_run.head_sha }}' "$release_repeat_workflow" ||
  die "#348 repeat is not pinned to workflow_run.head_sha"
grep -Fq 'PARENT_RUN_ID: ${{ github.event.workflow_run.id }}' "$release_repeat_workflow" ||
  die "#348 repeat lost parent run identity"
grep -Fq 'run-id: ${{ github.event.workflow_run.id }}' "$release_repeat_workflow" ||
  die "#348 repeat does not consume the parent run artifact"
grep -Fq 'name: starter-driver-plugin-${{ github.event.workflow_run.id }}' "$release_repeat_workflow" ||
  die "#348 repeat artifact name is not bound to the parent run"
grep -Fq 'job_conclusion "Starter Driver E2E / Package exact Starter plugin"' "$release_repeat_workflow" ||
  die "#527 repeat no longer validates the dedicated parent's exact package job"
grep -Fq 'job_conclusion "Starter Driver E2E / Real IDE Starter Driver (canonical)"' "$release_repeat_workflow" ||
  die "#527 repeat no longer validates the dedicated parent's canonical job"
grep -Fq 'ref: ${{ env.CANDIDATE_SHA }}' "$release_repeat_workflow" ||
  die "#348 repeat checkout is not exact-SHA pinned"
grep -Fq 'job_conclusion "Starter Driver E2E / Starter Driver E2E Gate"' "$release_repeat_workflow" ||
  die "#348 repeat does not prove the dedicated parent stable-shard gate"
grep -Fq 'job_conclusion "Starter Driver E2E / Deterministic Visual Acceptance Gate"' "$release_repeat_workflow" ||
  die "#348 repeat does not prove the dedicated parent visual gate"
grep -Fq 'job_conclusion "Starter Driver E2E / Targeted E2E Diagnostic Gate"' "$release_repeat_workflow" ||
  die "#348 repeat cannot distinguish bounded targeted diagnostics"
grep -Fq 'parent_run_id=$PARENT_RUN_ID' "$release_repeat_workflow" ||
  die "#348 repeat evidence lost parent run provenance"
grep -Fq 'candidate_sha=$CANDIDATE_SHA' "$release_repeat_workflow" ||
  die "#348 repeat evidence lost exact candidate provenance"
grep -Fq 'plugin_sha256=$E2E_PLUGIN_SHA256' "$release_repeat_workflow" ||
  die "#348 repeat evidence lost packaged-plugin identity"
grep -Fq 'E2E_PLUGIN_PATH="build/distributions/release-candidate-plugin.zip"' "$release_repeat_workflow" ||
  die "#348 repeat must use a fixed local plugin path"
grep -Fq 'export E2E_PLUGIN_PATH E2E_PLUGIN_SHA256' "$release_repeat_workflow" ||
  die "#348 repeat plugin identity must remain process-local to the canonical execution step"
if grep -Eq 'E2E_PLUGIN_(PATH|SHA256)=.*GITHUB_ENV' "$release_repeat_workflow"; then
  die "#348 repeat must not propagate parent artifact-derived plugin identity through GITHUB_ENV"
fi
grep -Fq '  contents: read' "$release_repeat_workflow" ||
  die "#348 repeat must use read-only repository contents permission"
grep -Fq '  actions: read' "$release_repeat_workflow" ||
  die "#348 repeat requires only read access to parent artifacts"
if grep -Eq '^[[:space:]]+[A-Za-z0-9_-]+:[[:space:]]+write([[:space:]]|$)' "$release_repeat_workflow"; then
  die "#348 repeat must not gain write permissions"
fi
[ "$(grep -Fc -- '-x buildPlugin' "$release_repeat_workflow" || true)" = "1" ] ||
  die "#348 repeat must execute against the parent artifact without rebuilding it"
[ "$(grep -Fc -- '-PstarterPackagedPlugin=true' "$release_repeat_workflow" || true)" = "1" ] ||
  die "#348 repeat must activate the exact packaged-plugin Gradle consumer"
grep -Fq 'name: Starter Driver E2E Gate' "$starter_workflow" || die "Starter workflow has no aggregate stable-shard gate"
grep -Fq -- '--required-suite "$suite"' "$starter_workflow" || die "Starter shard diagnostics are not scoped to their declared suites"
grep -Fq 'MarkFlowStarterFullProductJourneyTest' "$starter_diagnostics" || die "Starter diagnostics do not recognize the canonical full-product journey"

grep -Fq 'required_suites=required_suites' "$starter_diagnostics" || die "Starter diagnostics do not apply shard-scoped required suites"

# #353 genuine platform Markdown Preview uses JCEF. Keep every maintained
# Linux Starter shard on ARM64 with native EGL and the scoped AppArmor profile.
awk '
  /^  shards:$/ { in_shards=1; next }
  in_shards && /^  [A-Za-z0-9_-]+:$/ { exit }
  in_shards && $0 == "    runs-on: ubuntu-26.04-arm" { found=1 }
  END { exit !found }
' "$starter_workflow" || die "Starter shards must use the explicit current-GA ARM64 runner"
if grep -R -n -E '^[[:space:]]+(runs-on|runner): ubuntu-24\.04$' .github/workflows; then
  die "Explicit x64 Ubuntu 24.04 runner remains after ARM64 completion"
fi
shared_jcef_test="src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterSharedJcefDerivedContentTest.kt"
[ -f "$shared_jcef_test" ] ||
  die "#451 production shared-JCEF derived-content suite is missing"
grep -Fq "MarkFlowStarterSharedJcefDerivedContentTest" "$starter_diagnostics" ||
  die "#451 Starter diagnostics lost the shared JCEF derived-content suite"
grep -Fq 'MarkFlowStarterProductionWiringTest().proveInOpenProject(' "$shared_jcef_test" ||
  die "#451 shared suite no longer executes the original Production Wiring proof body"
grep -Fq 'MarkFlowStarterDifferentialPreviewSmokeTest().proveInOpenProject(' "$shared_jcef_test" ||
  die "#451 shared suite no longer executes the original bundled Preview Smoke proof body"
# #353 Stage D remains a bounded capture probe, not full acceptance.
manifest_test="src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterDifferentialManifestTest.kt"
differential_bridge="src/main/kotlin/com/algorist/markflow/editor/native/NativeDifferentialPreviewE2EBridge.kt"
grep -Fq 'schema=markflow-controlled-reference-generic-dom/v2' "$manifest_test" ||
  die "#353 controlled generic DOM evidence schema lost diagnostic surface inventory"
grep -Fq 'mermaid_surface_gate=DIAGNOSTIC_ONLY_NO_ASSUMED_SVG' "$manifest_test" ||
  die "#353 controlled Mermaid probe regressed to assuming one renderer surface"
grep -Fq "'same_origin_iframe_count='" "$manifest_test" ||
  die "#353 controlled Mermaid probe lost same-origin iframe inventory"
grep -Fq "'shadow_root_count='" "$manifest_test" ||
  die "#353 controlled Mermaid probe lost shadow-root inventory"
grep -Fq "'deep_visible_canvas_count='" "$manifest_test" ||
  die "#353 controlled Mermaid probe lost canvas surface inventory"
if grep -Fq 'source Mermaid SVG not rendered' "$manifest_test"; then
  die "#353 controlled diagnostic must not treat top-level SVG absence as renderer failure"
fi
[ "$(grep -Fc 'addSystemProperty("ide.browser.jcef.jsQueryPoolSize", 0)' "$manifest_test" || true)" = "1" ] ||
  die "#353 full differential must keep exactly one production-faithful zero-sized JCEF JS query pool override"
grep -Fq 'Starter.calculateVmOptions() injects 10_000 before per-run patches.' "$manifest_test" ||
  die "#353 JCEF query-pool override lost the Starter default-ordering rationale"
grep -Fq 'if (contract == "acceptance" || controlledFullCorpus) {' "$manifest_test" ||
  die "#353 JCEF query-pool override must remain scoped to authoritative acceptance or the explicit controlled diagnostic"
if grep -Fq 'addSystemProperty("ide.browser.jcef.jsQueryPoolSize", "0")' "$manifest_test"; then
  die "#353 JCEF query-pool override regressed to the early applyVMOptionsPatch form"
fi
if grep -Fq 'addSystemProperty("ide.browser.jcef.jsQueryPoolSize", "10000")' "$manifest_test"; then
  die "#353 pathological 10000-entry JCEF JS query pool must not return"
fi
controlled_reference_bridge="src/main/kotlin/com/algorist/markflow/editor/native/NativeControlledReferencePreviewE2EBridge.kt"
[ -f "$controlled_reference_bridge" ] || die "#353 controlled bundled-Markdown reference bridge is missing"
if grep -Fq 'provider.createHtmlPanel(' "$controlled_reference_bridge"; then
  die "#353 controlled reference must not restore a static dependency on Experimental createHtmlPanel"
fi
grep -Fq 'MarkdownHtmlPanelProvider::class.java.getMethod(' "$controlled_reference_bridge" ||
  die "#353 controlled reference lost the fail-closed bundled-provider factory boundary"
grep -Fq '"createHtmlPanel"' "$controlled_reference_bridge" ||
  die "#353 controlled reference no longer resolves the exact bundled-provider factory"
grep -Fq 'Project::class.java' "$controlled_reference_bridge" ||
  die "#353 controlled reference factory lost the Project parameter identity"
grep -Fq 'VirtualFile::class.java' "$controlled_reference_bridge" ||
  die "#353 controlled reference factory lost the VirtualFile parameter identity"
grep -Fq 'MARKFLOW_DIFFERENTIAL_PROGRESS_FILE' "$manifest_test" ||
  die "#353 full differential test lost workflow-visible heartbeat output"
grep -Fq 'heartbeat("case-start", entry.id)' "$manifest_test" ||
  die "#353 full differential test no longer marks case progress before blocking Driver calls"
grep -Fq 'heartbeat("case-complete", entry.id)' "$manifest_test" ||
  die "#353 full differential test no longer marks successful case completion"
for phase in case-opened case-native-ready case-native-evidence-complete case-reference-open case-reference-visible case-reference-painted case-evidence-complete case-cleanup-start case-cleanup-complete; do
  grep -Fq "heartbeat(\"$phase\", entry.id)" "$manifest_test" ||
    die "#353 full differential lost intra-case heartbeat phase: $phase"
done
grep -Fq 'FULL_CORPUS_REFERENCE_BLANK_RECOVERY_ONCE' "$manifest_test" ||
  die "#353 full differential lost bounded blank Preview recovery"
grep -Fq 'initial_result=BLANK_AFTER_20S' "$manifest_test" ||
  die "#353 Preview recovery no longer retains the first blank observation"
grep -Fq 'recovery_attempts=1' "$manifest_test" ||
  die "#353 Preview recovery must remain single-attempt and fail closed"
grep -Fq 'preview.restoreNative(remoteEditor)' "$manifest_test" ||
  die "#353 Preview recovery no longer cycles through the authoritative native editor"
grep -Fq 'Bundled Preview recovery altered authoritative source state' "$manifest_test" ||
  die "#353 Preview recovery lost source/stamp/caret/unsaved invariants"
grep -Fq 'Bundled JCEF paints after single recovery' "$manifest_test" ||
  die "#353 Preview recovery no longer requires a genuine nonblank second paint"
grep -Fq 'Bundled Preview panel detached for recovery:' "$manifest_test" ||
  die "#353 Preview recovery no longer proves the old JCEF panel was disposed before retry"
grep -Fq 'preview.nativeShowing(remote) &&' "$manifest_test" ||
  die "#353 Preview recovery no longer requires native editor visibility before retry"
grep -Fq '!preview.referencePanelAttached(remote)' "$manifest_test" ||
  die "#353 Preview recovery no longer waits for the current bundled Preview panel to detach before retry"
grep -Fq 'detached_before_retry=true' "$manifest_test" ||
  die "#353 Preview recovery no longer retains lifecycle evidence for the detached panel"
# #646: native-close authority is the exact JCEF CefBrowser state. A late
# test-owned lifespan handler races JBCefBrowserBase's built-in onBeforeClose,
# which may remove later handlers during dispatch.
[ "$(grep -Fc 'preview.detachedReferenceBrowserClosed()' "$manifest_test")" -eq 2 ] ||
  die "#646 recovery/cleanup must both gate on JCEF-owned CefBrowser.isClosed state"
grep -Fq 'fun detachedReferenceBrowserClosed(): Boolean' "$differential_bridge" ||
  die "#646 bundled Preview bridge lost deterministic native-close observation"
grep -Fq 'lastDetachedReferenceCefBrowser?.isClosed == true' "$differential_bridge" ||
  die "#646 native-close authority no longer reads the exact tracked CefBrowser"
grep -Fq '"cef_is_closed=" + nativeClosed' "$differential_bridge" ||
  die "#646 lifecycle evidence no longer records JCEF native closed state"
grep -Fq '"jbcef_disposed=" + (browser?.isDisposed ?: false)' "$differential_bridge" ||
  die "#646 wrapper-disposed state must remain diagnostic and fail closed when untracked"
if grep -Fq 'armDetachedReferenceBrowserCloseMarker' "$manifest_test" "$differential_bridge"; then
  die "#646 race-prone native-close marker seam was reintroduced"
fi
if grep -Fq 'getter = { Files.exists(recoveryCloseMarker) }' "$manifest_test" ||
   grep -Fq 'getter = { Files.exists(cleanupCloseMarker) }' "$manifest_test"; then
  die "#646 native-close acceptance regressed to callback-written marker files"
fi
grep -Fq 'FULL_CORPUS_CASE_EDITOR_LIFECYCLE_CLOSE' "$manifest_test" ||
  die "#353 manifest capture lost per-case editor/JCEF lifecycle cleanup"
grep -Fq 'FULL_CORPUS_CASE_EDITOR_LIFECYCLE_SINGLE_OWNER' "$manifest_test" ||
  die "#353 full corpus no longer documents the single lifecycle owner boundary"
if grep -Fq 'markFlow.close(editor)' "$manifest_test"; then
  die "#353 primary case editor must not be UI-closed before finally owns Preview detach/FileEditor disposal"
fi
grep -Fq 'markFlow.closeMarkdown(remote, entry.id + ".md")' "$manifest_test" ||
  die "#353 case cleanup no longer closes the exact retained native Editor"
grep -Fq 'Bundled Preview panel detached before close:' "$manifest_test" ||
  die "#353 case cleanup no longer requires Preview panel detach before FileEditor close"
grep -Fq '!preview.referencePanelAttached(remote)' "$manifest_test" ||
  die "#353 case cleanup no longer proves the bundled JCEF panel detached"
grep -Fq 'reference-lifecycle.txt' "$manifest_test" ||
  die "#353 case cleanup no longer persists bundled Preview lifecycle evidence"
grep -Fq 'fun referencePanelAttached(editor: Editor): Boolean' "src/main/kotlin/com/algorist/markflow/editor/native/NativeDifferentialPreviewE2EBridge.kt" ||
  die "#353 bundled Preview bridge lost panel attachment observation"
grep -Fq 'fun previewLifecycleEvidence(editor: Editor): String' "src/main/kotlin/com/algorist/markflow/editor/native/NativeDifferentialPreviewE2EBridge.kt" ||
  die "#353 bundled Preview bridge lost lifecycle diagnostics"
grep -Fq 'getEditors(file)' "src/main/kotlin/com/algorist/markflow/editor/native/NativeDifferentialPreviewE2EBridge.kt" ||
  die "#353 bundled Preview bridge regressed to selected-editor lifecycle lookup"
grep -Fq 'fun closeMarkdown(editor: Editor, fileName: String)' "src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowIdeDriver.kt" ||
  die "#353 retained-editor Markdown lifecycle close helper is missing"
grep -Fq 'fun close(editor: JEditorUiComponent)' "src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowIdeDriver.kt" ||
  die "#353 generic Starter editor close helper is missing"
grep -Fq 'FileEditor/native Editor lifecycle closes:' "src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowIdeDriver.kt" ||
  die "#353 generic Starter close no longer proves exact platform lifecycle disposal"
if grep -Fq 'driver.invokeAction("CloseContent"' "src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowIdeDriver.kt"; then
  die "#353 Starter close must not depend on global UI CloseContent/JEditorUiComponent disappearance"
fi
grep -Fq 'manager.closeFile(file)' "src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowIdeDriver.kt" ||
  die "#353 exact-file cleanup no longer closes the VirtualFile through FileEditorManager"
grep -Fq '!manager.isFileOpen(file) && remoteEditor.isDisposed()' "src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowIdeDriver.kt" ||
  die "#353 exact-file cleanup no longer waits for both FileEditor and native Editor disposal"
grep -Fq 'rendererLifecycle.liveRuntimeCount()' "$manifest_test" ||
  die "#353 full corpus no longer proves MarkFlow JCEF runtime release between cases"
grep -Fq 'MarkFlow derived JCEF runtime returns to baseline:' "$manifest_test" ||
  die "#353 case cleanup no longer waits for the renderer runtime baseline"
[ -f "src/main/kotlin/com/algorist/markflow/renderer/jcef/JcefDerivedRendererLifecycleE2EBridge.kt" ] ||
  die "#353 JCEF lifecycle diagnostic bridge is missing"
grep -Fq 'runtimeProvider = ::createRendererRuntimeOrNull' "src/main/kotlin/com/algorist/markflow/editor/native/NativeMarkFlowProductionLifecycle.kt" ||
  die "Native production lifecycle no longer lazily creates the optional derived JCEF runtime"
if grep -Fq 'runtime = createRendererRuntimeOrNull()' "src/main/kotlin/com/algorist/markflow/editor/native/NativeMarkFlowProductionLifecycle.kt"; then
  die "Native production lifecycle must not eagerly create JCEF for every Markdown editor"
fi
grep -Fq 'testDerivedRuntimeIsLazyReusedAndDisposedOnce' "src/test/kotlin/com/algorist/markflow/editor/native/NativeDerivedPresentationControllerTest.kt" ||
  die "Lazy derived-runtime lifecycle regression test is missing"
if grep -Fq 'close(selectNativeMarkdown(fileName))' "src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowIdeDriver.kt"; then
  die "#353 lifecycle cleanup must not reopen/reselect Markdown or toggle Preview layout before close"
fi
grep -Fq 'Case lifecycle close observed source identity drift:' "$manifest_test" ||
  die "#353 case cleanup lost source/stamp/unsaved fail-closed identity checks"
visual_bridge="src/main/kotlin/com/algorist/markflow/editor/native/NativeVisualAcceptanceE2EBridge.kt"
ordinary_presentation="src/main/kotlin/com/algorist/markflow/editor/native/NativeOrdinaryPresentationController.kt"
projection_bridge="src/main/kotlin/com/algorist/markflow/editor/native/NativeProjectionE2EBridge.kt"
projection_bridge_test="src/test/kotlin/com/algorist/markflow/editor/native/MarkFlowOwnedNativeFileEditorProviderTest.kt"
[ -f "$projection_bridge" ] || die "#571 production projection bridge is missing"
[ -f "$projection_bridge_test" ] || die "#571 owned projection bridge regression test is missing"
grep -Fq 'return NativeMarkFlowProductionLifecycle.ownedController(editor) != null' "$projection_bridge" ||
  die "#571 production projection attachment proof no longer requires the owned lifecycle registry"
grep -Fq 'checkNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor))' "$projection_bridge" ||
  die "#571 production projection queries no longer require owned-controller presentation"
if grep -Fq 'FileEditorManager.getInstance(project)' "$projection_bridge" ||
  grep -Fq '.filterIsInstance<MarkFlowOwnedNativeFileEditor>()' "$projection_bridge"; then
  die "#571 production projection bridge must not infer split-editor ownership from FileEditorManager enumeration"
fi
if grep -Fq 'NativeMarkFlowProductionLifecycle.controller(editor)' "$projection_bridge"; then
  die "#571 production projection bridge must not accept generic transitional/test controllers"
fi
if grep -Fq 'TextEditorWithPreview' "$projection_bridge"; then
  die "#571 production projection bridge must not observe bundled Markdown FileEditor state"
fi
grep -Fq 'testProjectionBridgeRequiresOwnedLifecycleRegistration' "$projection_bridge_test" ||
  die "#571 owned projection bridge lost generic-controller rejection / owned-lifecycle regression coverage"
grep -Fq 'val owned = MarkFlowOwnedNativeFileEditor(project, file)' "$projection_bridge_test" ||
  die "#571 projection regression no longer proves the real owned FileEditor lifecycle boundary"
markdown_anchor_ledger="fixtures/differential-acceptance/markdown-anchors.tsv"
[ -f "$markdown_anchor_ledger" ] || die "reviewed Markdown source-anchor ledger missing"
grep -Fq 'markdown-anchors.tsv' "$manifest_test" ||
  die "Full differential harness no longer consumes reviewed Markdown source anchors"
grep -Fq 'Reviewed Markdown source anchor drifted' "$manifest_test" ||
  die "Markdown source anchors no longer fail closed on fixture drift"
grep -Fq 'reviewedMarkdownAnchorGitBlobSha' "webview/tests/differential-acceptance-corpus.test.mjs" ||
  die "Markdown source-anchor ledger lost its reviewed snapshot pin"
grep -Fq 'NativeMarkFlowProductionLifecycle.ownedController(editor)' "$differential_bridge" ||
  die "#584 differential native path no longer requires owned-controller lookup"
if grep -Fq 'NativeMarkFlowProductionLifecycle.controller(editor)' "$differential_bridge"; then
  die "#584 differential native path still accepts generic transitional/test controllers"
fi
grep -Fq 'val reviewAnchorLine = reviewedSourceAnchorLines[entry.id]' "$manifest_test" ||
  die "#353 reviewed native capture no longer derives the manifest-owned review anchor"
grep -Fq 'nativeSourceAnchorViewport(remoteEditor, reviewAnchorLine)' "$manifest_test" ||
  die "#353 reviewed native capture no longer proves the generalized source anchor is in the viewport"
grep -Fq 'fun nativeSourceAnchorViewport(editor: Editor, line: Int)' "$differential_bridge" ||
  die "#353 native source-anchor viewport bridge is missing"
source_anchor_navigator="src/main/kotlin/com/algorist/markflow/editor/native/MarkdownPreviewSourceAnchorNavigator.kt"
[ -f "$source_anchor_navigator" ] ||
  die "#353 shared Markdown Preview source-anchor navigator is missing"
grep -Fq 'owned.scrollToSourceAnchor()' "$manifest_test" ||
  die "#353 controlled reference no longer reissues bundled source navigation after paint"
grep -Fq 'fun scrollToSourceAnchor(): String' "$controlled_reference_bridge" ||
  die "#353 controlled reference lost post-paint source-anchor navigation"
grep -Fq 'MarkdownPreviewSourceAnchorNavigator.reResolveCurrentDom(state.cef, offset)' "$controlled_reference_bridge" ||
  die "#353 controlled reference no longer uses the shared source-anchor navigator"
grep -Fq 'fun reResolveReferenceSourceAnchor(editor: Editor, line: Int): String' "$differential_bridge" ||
  die "#353 reviewed bundled Preview lost the panel-ready source-anchor seam"
grep -Fq 'preview.reResolveReferenceSourceAnchor(remoteEditor, reviewAnchorLine)' "$manifest_test" ||
  die "#353 reviewed acceptance no longer invokes panel-ready source re-resolution"
grep -Fq 'MarkdownPreviewSourceAnchorNavigator.reResolveCurrentDom(' "$differential_bridge" ||
  die "#353 reviewed bundled Preview no longer uses the shared source-anchor navigator"
if sed -n '/fun showReferenceAtSourceLine(editor: Editor, line: Int): String/,/fun reResolveReferenceSourceAnchor(editor: Editor, line: Int): String/p' "$differential_bridge" |
  grep -Fq 'previewPanel('; then
  die "#353 initial bundled Preview navigation must remain panel-independent"
fi
panel_ready_line="$(grep -n 'heartbeat("case-reference-panel-ready", entry.id)' "$manifest_test" | head -n1 | cut -d: -f1)"
reresolve_line="$(grep -n 'preview.reResolveReferenceSourceAnchor(remoteEditor, reviewAnchorLine)' "$manifest_test" | head -n1 | cut -d: -f1)"
[ -n "$panel_ready_line" ] && [ -n "$reresolve_line" ] && [ "$reresolve_line" -gt "$panel_ready_line" ] ||
  die "#353 reviewed source re-resolution must occur after bundled Preview panel readiness"
grep -Fq 'controller.currentScrollElement = null' "$source_anchor_navigator" ||
  die "#353 shared navigator no longer clears stale bundled ScrollController state"
grep -Fq 'controller.scrollTo($sourceOffset, false)' "$source_anchor_navigator" ||
  die "#353 shared navigator no longer re-resolves the current DOM source offset"
if grep -Fq 'currentScrollElement = null' "$controlled_reference_bridge" "$differential_bridge"; then
  die "#353 pinned ScrollController workaround must remain centralized"
fi
grep -Fq '"scrollToLine", Editor::class.java, Int::class.javaPrimitiveType' "$differential_bridge" ||
  die "#353 reviewed bundled Preview bypassed real platform source-line navigation"
if grep -Fq 'scrollToMarkdownSrcOffset(offset, false)' "$controlled_reference_bridge"; then
  die "#353 controlled reference regressed to deprecated cached-element source scrolling"
fi
grep -Fq '"source-anchor-viewport"' "$manifest_test" ||
  die "#353 controlled reference lost source-position DOM viewport proof"
grep -Fq 'target_visible=true' "$manifest_test" ||
  die "#353 reviewed source-anchor evidence no longer fails closed off-screen"
grep -Fq 'preview.sourceAnchorViewportNegativeControls()' "$manifest_test" ||
  die "#353 native source viewport negative controls no longer execute"
grep -Fq 'fun sourceAnchorViewportNegativeControls(): Boolean' "$manifest_test" ||
  die "#353 source viewport negative controls no longer appear in the Remote interface"
grep -Fq 'fun sourceAnchorViewportNegativeControls(): Boolean' "$differential_bridge" ||
  die "#353 source viewport negative controls no longer have a bridge implementation"
grep -Fq 'preview-source-anchor-viewport.txt' "$manifest_test" ||
  die "#353 ordinary bundled Preview source-anchor artifact is missing"

grep -Fq 'val expectedNonComparableIds = setOf(' "$manifest_test" ||
  die "#353 full-corpus Preview comparability inventory is no longer explicit"
for case_id in md-raw-html-hostile mermaid-agentflow; do
  grep -Fq "\"$case_id\"" "$manifest_test" ||
    die "#353 full-corpus Preview comparability inventory lost $case_id"
done
grep -Fq 'nonComparableIds == expectedNonComparableIds' "$manifest_test" ||
  die "#353 full-corpus Preview comparability no longer fails closed on manifest drift"
grep -Fq 'entry.id in expectedNonComparableIds' "$manifest_test" ||
  die "#353 reviewed acceptance no longer honors manifest-declared Preview unavailability"
if grep -Fq 'entry.classification == "degraded" &&' "$manifest_test"; then
  die "#353 Preview availability must not be inferred from product classification"
fi
grep -Fq 'intellij_preview=NOT_APPLICABLE_BY_MANIFEST' "$manifest_test" ||
  die "#353 non-comparable Preview disposition evidence is missing"

[ -f "$manifest_test" ] || die "Stage D real-manifest capture consumer is missing"
grep -Fq 'MarkFlowStarterDifferentialManifestTest' "$starter_diagnostics" ||
  die "Starter diagnostics silently dropped Stage D manifest suite"
grep -Fq 'full_differential_acceptance' "$manifest_test" ||
  die "Stage D partial coverage must never be promoted to full acceptance"
grep -Fq '"NOT_EXECUTED"' "$manifest_test" ||
  die "Stage D must retain unexecuted cases in its inventory"
grep -Fq '"CAPTURED_UNVERIFIED"' "$manifest_test" ||
  die "Stage D captures must not be treated as geometry acceptance"
grep -Fq 'rasterGeometryNegativeControls()' "$manifest_test" ||
  die "Stage D no longer executes native raster negative controls"
grep -Fq 'native-raster-geometry.txt' "$manifest_test" ||
  die "Stage D dropped intrinsic/display raster geometry artifact"
grep -Fq 'fun nativeRasterGeometry(editor: Editor)' "src/main/kotlin/com/algorist/markflow/editor/native/NativeDifferentialPreviewE2EBridge.kt" ||
  die "Stage D lost real inlay raster geometry bridge"
# #353 E18: genuine native scrolling to both raster edges is a required
# source-neutral Starter regression; prevent silently reverting to one screenshot.
for edge in TOP BOTTOM; do
  grep -Fq '"native-scroll-" + edge.lowercase() + ".txt"' "$manifest_test" ||
    die "Stage E18 dropped native raster scroll evidence for $edge"
  grep -Fq '"edge_visible=true"' "$manifest_test" ||
    die "Stage E18 no longer gates actual raster edge reachability"
done
grep -Fq 'rasterScrollNegativeControls()' "$manifest_test" ||
  die "Stage E18 scroll-edge geometry negative controls missing"
grep -Fq 'fun nativeRasterScrollProbe(editor: Editor, index: Int, edge: String)' "src/main/kotlin/com/algorist/markflow/editor/native/NativeDifferentialPreviewE2EBridge.kt" ||
  die "Stage E18 dropped real editor scroll-probe bridge"
grep -Fq 'restoreNativeVerticalScroll(remoteEditor, beforeScroll)' "$manifest_test" ||
  die "Stage E18 no longer restores source capture scroll position"
# #353 Stage E1: preserve source-anchored heading instrumentation (not preview parity).
grep -Fq 'nativeHeadingGeometryNegativeControls()' "$manifest_test" ||
  die "Stage E1 lost deterministic heading source-span negative controls"
grep -Fq 'md-atx-headings-h1-h6,mermaid-flowchart-minimal,mermaid-gantt' "$manifest_test" ||
  die "Stage E2 no longer captures the #352 Gantt diagnostic in bounded CI"
grep -Fq ',md-setext-headings,md-unordered-list,mermaid-sequence' "$manifest_test" ||
  die "Stage E17 lost Setext/list/sequence cases from the single-session differential cohort"
grep -Fq ',mermaid-class,mermaid-state,mermaid-flowchart-large--block-01' "$manifest_test" ||
  die "#352 lost class/state/wide Mermaid layout cases from the single-session cohort"
grep -Fq ',mermaid-flowchart-large--block-02' "$manifest_test" ||
  die "#352 lost the tall/second large-flowchart Mermaid layout case"
grep -Fq '#352 default layout cohort was silently reduced' "$manifest_test" ||
  die "#352 runtime default-cohort guard is missing"
grep -Fq 'mermaidSizeMode == "ACTUAL_SIZE_SCROLL"' "src/main/kotlin/com/algorist/markflow/editor/native/NativeDerivedPresentationController.kt" ||
  die "#352 ACTUAL_SIZE_SCROLL no longer preserves explicit detail mode"
grep -Fq '1523 to 2390' "src/test/kotlin/com/algorist/markflow/editor/native/NativeDerivedPresentationControllerTest.kt" ||
  die "#352 lost tall ACTUAL_SIZE_SCROLL dimension regression"
grep -Fq 'nativeRasterHorizontalScrollProbe' "$manifest_test" ||
  die "#352 lost real wide-raster horizontal reachability probe"
grep -Fq 'mermaid-actual-native-raster-geometry.txt' "$manifest_test" ||
  die "#352 lost real ACTUAL_SIZE_SCROLL geometry evidence"
grep -Fq '#352 target Mermaid block has no unique installed raster' "$manifest_test" ||
  die "#352 multi-block Mermaid cases lost source-owned raster selection"
grep -Fq 'targetRasterIndex' "$manifest_test" ||
  die "#352 scroll probe reverted to a file-level single-raster assumption"
grep -Fq 'native-heading-source-geometry.txt' "$manifest_test" ||
  die "Stage E1 dropped source-anchored heading geometry evidence"
grep -Fq 'measuredHeadings == 6' "$manifest_test" ||
  die "Stage E1 no longer requires all H1-H6 installed heading inlays"
grep -Fq 'fun nativeHeadingSourceGeometry(editor: Editor)' "src/main/kotlin/com/algorist/markflow/editor/native/NativeDifferentialPreviewE2EBridge.kt" ||
  die "Stage E1 lost production-inlay source-geometry bridge"
# #353 Stage E2: browser DOM measurements must be source-identical and retained.
grep -Fq 'val dom = driver.ui.jcef()' "$manifest_test" ||
  die "Stage E2 dropped actual JCEF DOM platform-reference acquisition"
grep -Fq 'intellij-heading-dom-geometry.txt' "$manifest_test" ||
  die "Stage E2 dropped real reference heading geometry artifact"
grep -Fq 'source-heading-relative-drift.tsv' "$manifest_test" ||
  die "Stage E2 dropped native/reference source-anchor delta ledger"
grep -Fq 'headingSourceIdentityNegativeControls()' "$manifest_test" ||
  die "Stage E2 lost adversarial heading comparator checks"
grep -Fq 'DIAGNOSTIC_ONLY_NO_REVIEWED_THRESHOLD' "$manifest_test" ||
  die "Stage E2 must not silently certify unreviewed DOM drift tolerance"
# Native heading presentation has one product policy. Historical A/B and Preview-pilot
# implementations are not compatibility surfaces and must not return as hidden constructor modes.
heading_controller="src/main/kotlin/com/algorist/markflow/editor/native/NativeHeadingPresentationController.kt"
ordinary_controller="src/main/kotlin/com/algorist/markflow/editor/native/NativeOrdinaryPresentationController.kt"
presentation_controller="src/main/kotlin/com/algorist/markflow/editor/native/NativePresentationController.kt"
heading_test="src/test/kotlin/com/algorist/markflow/editor/native/NativeOrdinaryPresentationTest.kt"
grep -Fq 'testCustomSingleLineHeadingFoldReplacesOriginalEditorLineHeight' "$heading_test" ||
  die "Heading source-line replacement lost single-line geometry coverage"
grep -Fq 'testCustomHeadingFoldCoexistsWithPlatformSyntaxFoldAndSourceReveal' "$heading_test" ||
  die "Heading replacement lost foreign-fold coexistence coverage"
grep -Fq 'testCustomHeadingAndVerifiedBlankLineFoldDoesNotDoubleAllocateHeight' "$heading_test" ||
  die "Heading replacement lost verified blank-row geometry coverage"
grep -Fq 'testCustomTwoLineHeadingFoldLeftClickOwnershipAndForeignSyntaxPreservation' "$heading_test" ||
  die "Heading replacement lost click/reveal ownership coverage"
grep -Fq 'testHeadingCustomFoldRendererUsesCurrentLafTypographyAndPaintsPixels' "$heading_test" ||
  die "Heading renderer lost current-editor typography/paint coverage"
grep -Fq 'testNativeHeadingLayoutMetricsFollowCurrentEditorSizeAndLaf' "$heading_test" ||
  die "Heading layout metrics lost current-editor font derivation coverage"
grep -Fq 'fun horizontalPadding(editor: Editor)' "$heading_controller" ||
  die "Heading horizontal geometry is no longer derived from current editor metrics"
grep -Fq 'internal fun nativeHeadingFont(editor: Editor, level: Int)' "$heading_controller" ||
  die "Heading typography no longer has one production font authority"
grep -Fq 'UIManager.getFont("Label.font")' "$heading_controller" ||
  die "Heading typography no longer derives its family from current Look and Feel"
grep -Fq 'fun verticalPadding(level: Int, bodyFontPx: Float)' "$heading_controller" ||
  die "Heading vertical rhythm no longer derives from live editor font size"
grep -Fq 'internal object NativeHeadingCustomFoldLinePlanner' "$heading_controller" ||
  die "Heading replacement lost fail-closed full-line eligibility checks"
grep -Fq 'testHeadingCustomFoldLinePlannerRejectsNonblankAndMultilineCases' "$heading_test" ||
  die "Heading line planner lost negative controls"
grep -Fq 'testSourceReplacingHeadingControllerOwnedClickRestoreAndInactiveReattach' "$heading_test" ||
  die "Heading controller lost guarded reveal/reattach coverage"
grep -Fq 'testSourceReplacingHeadingUsesRealEditorMouseHitTestingForSourceReveal' "$heading_test" ||
  die "Heading controller lost real editor mouse-route evidence"
if grep -Eq 'NativeHeadingPreviewTypographyPilot|NativeHeadingInlayRenderer|NativeHeadingParagraphGapRenderer|sourceLineReplacement|nativeEditorTypography|previewPilotParagraphGap' "$heading_controller"; then
  die "Historical heading pilot/additive policy returned to the production controller"
fi
if grep -Eq 'headingSourceLineReplacement|headingNativeEditorTypography|headingPreviewPilotGap' "$ordinary_controller" "$presentation_controller" "$production_lifecycle"; then
  die "Heading product policy must not be selectable through production wiring flags"
fi
if grep -Fq 'markflow.starter.headingLegacyBaselinePilot' "$production_lifecycle"; then
  die "Production heading behavior must not depend on Starter-only VM properties"
fi
if grep -Fq 'file.name == "md-atx-headings-h1-h6.md"' "$production_lifecycle"; then
  die "Production heading behavior must not depend on an evidence fixture filename"
fi
grep -Fq 'GANTT_RENDER_WIDTH_VIEWPORT_MISMATCH' "$manifest_test" ||
  die "Stage E7 lost native-viewport Gantt width regression"
grep -Fq 'mermaid_presentation_width=' "src/main/kotlin/com/algorist/markflow/editor/native/NativeDifferentialPreviewE2EBridge.kt" ||
  die "Stage E7 evidence no longer exposes the normalized Mermaid presentation width"
if grep -Fq 'CANDIDATE_GANTT_MIN_INTRINSIC_WIDTH_800' "$manifest_test"; then
  die "Stage E7 retained obsolete fixed intrinsic-width acceptance"
fi

# #628/#645 native list geometry must remain derived from the shared live-editor/LAF contract.
list_presentation="src/main/kotlin/com/algorist/markflow/editor/native/NativeListPresentationController.kt"
presentation_layout_policy="src/main/kotlin/com/algorist/markflow/editor/native/NativePresentationLayoutPolicy.kt"
[ -f "$presentation_layout_policy" ] ||
  die "#645 shared native presentation layout policy is missing"
if grep -Eq 'private const val (MIN_WIDTH|OUTER_PADDING|DEPTH_INDENT|MARKER_GAP)[[:space:]]*=' "$list_presentation"; then
  die "#628 native list geometry regressed to fixed device-pixel layout constants"
fi
if grep -Eq 'const val|visibleArea\.height' "$presentation_layout_policy"; then
  die "#645 shared layout policy must stay live-metric-derived and width-axis-correct"
fi
grep -Fq 'fun typographicGutter(): Int' "$presentation_layout_policy" ||
  die "#645 shared layout policy lost editor-typographic gutter authority"
grep -Fq 'fun indentPixels(depth: Int): Int' "$presentation_layout_policy" ||
  die "#645 shared layout policy lost editor/tab-derived indentation authority"
grep -Fq 'fun availableContentWidth(' "$presentation_layout_policy" ||
  die "#645 shared layout policy lost live viewport/intrinsic width authority"
if grep -Fq 'intrinsicWidth = intrinsicWidth()' "$presentation_layout_policy"; then
  die "#645 measured-width path must not eagerly measure intrinsic content"
fi
grep -Fq 'val layoutPolicy = NativePresentationLayoutPolicy(editor)' "$list_presentation" ||
  die "#645 list renderer bypassed the shared native layout policy"
if grep -Eq 'nativeListTypographicGutter|nativeListIndentPixels' "$list_presentation"; then
  die "#645 list-local layout helper authority was reintroduced"
fi
grep -Fq 'UIManager.getIcon(CHECKBOX_ICON_KEY)' "$list_presentation" ||
  die "#628 task checkbox geometry no longer consults the current Look and Feel"

# #645 blockquote chrome must consume the shared live-editor layout policy without fixed pixel geometry.
blockquote_presentation="src/main/kotlin/com/algorist/markflow/editor/native/NativeBlockQuotePresentationController.kt"
grep -Fq 'private val layoutPolicy = NativePresentationLayoutPolicy(editor)' "$blockquote_presentation" ||
  die "#645 blockquote renderer bypassed the shared native layout policy"
grep -Fq 'layoutPolicy.availableContentWidth' "$blockquote_presentation" ||
  die "#645 blockquote width no longer uses shared viewport/component/intrinsic authority"
grep -Fq 'intrinsicContentWidth(layout)' "$blockquote_presentation" ||
  die "#645 blockquote detached/pre-layout width lost intrinsic content fallback"
if grep -Eq 'private const val (MIN_WIDTH|OUTER_HORIZONTAL_MARGIN|BAR_LEFT_PADDING|BAR_WIDTH|CONTENT_PADDING|NESTED_LEVEL_INDENT|NESTED_BAR_VERTICAL_INSET|LIST_MARKER_GAP|VERTICAL_PADDING|ARC)[[:space:]]*=' "$blockquote_presentation"; then
  die "#645 blockquote chrome regressed to fixed device-pixel geometry"
fi

# #645 fenced and indented code share editor-derived chrome and retain #630 viewport relayout.
grep -Fq 'fun codeBlockChrome(): NativeCodeBlockChrome' "$presentation_layout_policy" ||
  die "#645 shared code chrome authority missing"
for code_owner in NativeFencedCodePresentationController NativeIndentedCodePresentationController; do
  code_presentation="src/main/kotlin/com/algorist/markflow/editor/native/$code_owner.kt"
  grep -Fq 'private val layoutPolicy = NativePresentationLayoutPolicy(editor)' "$code_presentation" ||
    die "#645 code renderer bypassed shared layout policy: $code_owner"
  grep -Fq 'layoutPolicy.codeBlockChrome()' "$code_presentation" ||
    die "#645 code renderer bypassed shared chrome: $code_owner"
  grep -Fq 'layoutPolicy.availableContentWidth(chrome.outerMargin)' "$code_presentation" ||
    die "#645 code renderer lost shared width authority: $code_owner"
  grep -Fq 'chrome.intrinsicWidth(' "$code_presentation" ||
    die "#645 code renderer lost intrinsic fallback: $code_owner"
  grep -Fq 'chrome.textWidth(targetRegion.width)' "$code_presentation" ||
    die "#645 code renderer lost paint/measurement width agreement: $code_owner"
  grep -Fq 'editor.scrollingModel.addVisibleAreaListener(visibleAreaListener)' "$code_presentation" ||
    die "#630 code viewport listener missing: $code_owner"
  grep -Fq 'editor.scrollingModel.removeVisibleAreaListener(visibleAreaListener)' "$code_presentation" ||
    die "#630 code viewport listener disposal missing: $code_owner"
  if grep -Eq 'private const val (MIN_WIDTH|OUTER_MARGIN|HORIZONTAL_PADDING|VERTICAL_PADDING|HEADER_GAP|ARC)[[:space:]]*=' "$code_presentation"; then
    die "#645 code chrome regressed to fixed device-pixel geometry: $code_owner"
  fi
done

# #638 JCEF startup lifetime: distinct entry-load and ready-handshake policy, configured through Registry.
jcef_runtime="src/main/kotlin/com/algorist/markflow/renderer/jcef/JcefDerivedRendererRuntime.kt"
jcef_descriptor="src/main/resources/META-INF/markflow-jcef.xml"
grep -Fq 'markflow.renderer.jcef.entryLoadTimeoutMs' "$jcef_descriptor" ||
  die "#638 entry-load timeout is no longer declared as runtime Registry policy"
grep -Fq 'markflow.renderer.jcef.readyHandshakeTimeoutMs' "$jcef_descriptor" ||
  die "#638 ready-handshake timeout is no longer declared as runtime Registry policy"
grep -Fq 'Registry.intValue(ENTRY_LOAD_TIMEOUT_REGISTRY_KEY)' "$jcef_runtime" ||
  die "#638 entry-load timeout no longer comes from Registry policy"
grep -Fq 'Registry.intValue(READY_HANDSHAKE_TIMEOUT_REGISTRY_KEY)' "$jcef_runtime" ||
  die "#638 ready-handshake timeout no longer comes from Registry policy"
grep -Fq 'Phase.READY_HANDSHAKE' "$jcef_runtime" ||
  die "#638 startup no longer separates cold entry loading from ready handshake"
grep -Fq 'retryable = false' "$jcef_runtime" ||
  die "#638 terminal startup failure no longer fails closed"
if grep -Fq 'STARTUP_READY_DEADLINE_MILLIS' "$jcef_runtime"; then
  die "#638 startup lifetime regressed to a Kotlin magic deadline"
fi

# #352 E7: Gantt layout must consume the native editor presentation width, never hidden
# JCEF parent geometry or a repository-fixed drawing canvas.
if grep -Eq 'gantt:.*useWidth:[[:space:]]*[0-9]+' "webview/src/app/runtime-settings.ts"; then
  die "Stage E7 reintroduced a fixed Mermaid Gantt drawing width"
fi
grep -Fq 'presentationWidthPx' "webview/src/app/browser-derived-renderer-backends.ts" ||
  die "Stage E7 renderer no longer consumes host presentation width"
grep -Fq 'Gantt drawing width comes from the native presentation width' "webview/tests/runtime-settings.test.mjs" ||
  die "Stage E7 Gantt config missing host-width regression controls"
# #352 production fix must retain the default Mermaid FIT raster-density ceiling.
grep -Fq 'MAX_MERMAID_FIT_RASTER_UPSCALE = 2.0' "src/main/kotlin/com/algorist/markflow/editor/native/NativeDerivedPresentationController.kt" ||
  die "Stage E4 lost bounded PNG fit scaling"
grep -Fq 'testDefaultMermaidFitDoesNotMagnifySmallRasterBeyondTwoTimes' "src/test/kotlin/com/algorist/markflow/editor/native/NativeDerivedPresentationControllerTest.kt" ||
  die "Stage E4 lost Gantt intrinsic-raster and size-mode regression"
# #353 E3 known-defect repros must fail AFTER saving the three source-identical pairs.
grep -Fq 'candidateRasterScaleNegativeControls()' "$manifest_test" ||
  die "Stage E3 lost Gantt x2 boundary adversarial control"
# Stage E6: same-source visible paragraphs are explicit DOM text ranges, not
# outer CSS boxes or guessed scroll offsets, and remain diagnostic-only.
grep -Fq 'source-following-text-line-drift.tsv' "$manifest_test" ||
  die "Stage E6 lost genuine following-content text range comparison"
grep -Fq 'intellij-following-paragraph-dom-geometry.txt' "$manifest_test" ||
  die "Stage E6 dropped genuine bundled Preview paragraph DOM evidence"
grep -Fq 'followingTextAnchorNegativeControls()' "$manifest_test" ||
  die "Stage E6 lost wrong-source/collapsed-range/non-Preview controls"
grep -Fq 'DIAGNOSTIC_NATIVE_LOGICAL_LINE_VS_JCEF_TEXT_RANGE' "$manifest_test" ||
  die "Stage E6 cannot assert unreviewed font-baseline parity"

# Historical Stage E19 A/B heading paint diagnostics were removed with the single-policy cutover.
# Product quality is guarded by production metric tests and deterministic visual acceptance.
# Stage E5 supersedes the invalid source-line-to-DOM-top numeric guard.
# Source positions remain diagnostic, while native inlay boxes and Preview DOM
# boxes have their own independently measured, source-joined ledger.
grep -Fq 'PREVIEW_DIAGNOSTIC_ONLY_MARKFLOW_FIRST' "$manifest_test" ||
  die "Stage E5 lost the MarkFlow-first Preview-reference policy"
if grep -Fq 'HEADING_LAYOUT_ANCHOR_CONTRACT_UNREVIEWED' "$manifest_test"; then
  die "Reviewed #350 Heading geometry must not be re-blocked on non-normative Preview coordinates"
fi
grep -Fq 'source-heading-rendered-box-drift.tsv' "$manifest_test" ||
  die "Stage E5 dropped installed native-inlay vs bundled DOM box evidence"
grep -Fq 'renderedHeadingBoxNegativeControls()' "$manifest_test" ||
  die "Stage E5 dropped source identity, collapsed-box or wrong-DOM controls"
if grep -Fq 'CANDIDATE_H1_H6_MAX_DRIFT_TWO_LINES' "$manifest_test"; then
  die "Stage E5 must not present source-line-vs-DOM-top deltas as accepted heading parity"
fi
grep -Fq 'CANDIDATE_GANTT_MAX_UPSCALE_X2' "$manifest_test" ||
  die "Stage E3 lost deterministic Gantt upscaling gate"
grep -Fq 'candidate-structural-failures.tsv' "$manifest_test" ||
  die "Stage E3 lost retained failure ledger"
# Bounded capture may complete with a separately retained, unreviewed
# source-baseline acceptance blocker, but genuine capture/structural defects
# still fail. Full #353 release acceptance must remain independently strict.
grep -Fq 'check(captureFailures.isEmpty())' "$manifest_test" ||
  die "Stage D unexpected structural capture defects must remain fail-closed"
grep -Fq 'if (contract == "acceptance")' "$manifest_test" ||
  die "Full #353 acceptance contract selector is missing"
grep -Fq 'check(structuralFailures.isEmpty() &&' "$manifest_test" ||
  die "Full #353 acceptance must reject every unresolved structural finding"
grep -Fq 'Full #353 acceptance cannot be reduced with differentialCaseIds' "$manifest_test" ||
  die "Full #353 acceptance must reject partial case selection"
grep -Fq 'inventory.map { it.id }' "$manifest_test" ||
  die "Full #353 acceptance must execute the entire expanded inventory"
grep -Fq 'NOT_APPLICABLE_BY_MANIFEST' "$manifest_test" ||
  die "Manifest-declared non-Preview cases lost explicit disposition"
acceptance_ledger="fixtures/differential-acceptance/acceptance-ledger.tsv"
[ -f "$acceptance_ledger" ] ||
  die "Full #353 repository-owned acceptance ledger is missing"
expected_acceptance_header=$'case_id\tmanifest_case_id\tsource_sha256\tblock_sha256\tclassification\tvisual_reference_expectation\treview_result\tevidence_source_head\tevidence_run_id\treview_note'
[ "$(head -n 1 "$acceptance_ledger")" = "$expected_acceptance_header" ] ||
  die "Full #353 acceptance ledger schema drifted"
grep -Fq 'parseReviewedAcceptanceLedger' "$manifest_test" ||
  die "Full #353 acceptance lost source-bound reviewed-ledger parsing"
grep -Fq 'acceptanceLedgerNegativeControls()' "$manifest_test" ||
  die "Full #353 acceptance lost reviewed-ledger adversarial controls"
grep -Fq 'Reviewed acceptance ledger coverage mismatch' "$manifest_test" ||
  die "Full #353 acceptance no longer requires complete expanded-case ledger coverage"
grep -Fq 'Reviewed acceptance source bytes drifted' "$manifest_test" ||
  die "Full #353 acceptance no longer binds review decisions to exact source bytes"
grep -Fq 'Reviewed acceptance Mermaid block drifted' "$manifest_test" ||
  die "Full #353 acceptance no longer binds expanded Mermaid block identity"
grep -Fq 'reviewResult != "ACCEPT"' "$manifest_test" ||
  die "Full #353 acceptance no longer rejects explicit reviewed failures"
grep -Fq 'output.resolve("acceptance.json")' "$manifest_test" ||
  die "Full #353 acceptance no longer emits a distinct final reviewed verdict"
grep -Fq '\"full_differential_acceptance\":true' "$manifest_test" ||
  die "Full #353 final verdict cannot signal reviewed full-corpus acceptance"
grep -Fq 'runTimeout = if (contract != "capture") 75.minutes else 12.minutes' "$manifest_test" ||
  die "Full #353 acceptance/controlled corpus lost its 75-minute Starter lifetime or bounded capture lost its 12-minute limit"
grep -Fq '"controlled-capture"' "$manifest_test" ||
  die "#353 manifest lost the explicit unreviewed controlled-provider contract"
grep -Fq '"markflow-353-full-manifest-real-pairs"' "$manifest_test" ||
  die "Full #353 Starter launch lost its distinct diagnostic identity"
grep -Fq 'timeout-minutes: 100' "$full_differential_workflow" ||
  die "Full #353 workflow no longer leaves job cleanup headroom beyond the 85-minute watchdog bound"
grep -Fq 'val hasDerivedPresentation =' "$visual_bridge" ||
  die "#353 visual bridge lost its derived-presentation refresh discriminator"
grep -Fq '(controller.derivedEvidenceSnapshot()?.derivedFragments ?: 0) > 0' "$visual_bridge" ||
  die "#353 visual bridge no longer derives refresh suppression from the real native plan"
grep -Fq 'if (!hasDerivedPresentation) {' "$visual_bridge" ||
  die "#353 visual bridge no longer suppresses layout refresh for derived rendering"
grep -Fq 'NativeMarkFlowProductionLifecycle.refreshOwned()' "$visual_bridge" ||
  die "#571 visual bridge lost required owned-only ordinary layout refresh after viewport normalization"
if grep -Fq 'NativeMarkFlowProductionLifecycle.refreshAll()' "$visual_bridge"; then
  die "#571 production visual bridge must not refresh non-owned presentation controllers"
fi
if grep -Fq 'full_differential_acceptance:' "$starter_workflow" ||
  grep -Fq 'Full Differential Acceptance Evidence' "$starter_workflow"; then
  die "Starter workflow must not duplicate the canonical full differential workflow"
fi
grep -Fq '\"full_differential_acceptance\":false' "$manifest_test" ||
  die "Incomplete Stage D capture cannot claim full visual acceptance"
grep -Fq '\"release_eligible\":false' "$manifest_test" ||
  die "Unreviewed Stage D capture cannot authorize release"
differential_test="src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterDifferentialPreviewSmokeTest.kt"
[ -f "$differential_test" ] && [ -f "$differential_bridge" ] ||
  die "bundled Markdown Preview real-E2E consumer or bridge missing"
grep -Fq "preview.showReferenceAtSourceLine(sourceEditor, sourceLine)" "$differential_test" ||
  die "Bundled Preview lost source-anchor navigation through retained Editor"
grep -Fq "Embedded Browser is suspended" "$differential_bridge" ||
  die "Bundled Preview lost fail-closed suspended-browser guard"
# #353/#642: fail-closed sandboxed-JCEF AppArmor identity comes from Starter itself.
jcef_profile_script=".github/scripts/install-starter-jcef-apparmor.sh"
starter_ide_provisioner="src/integrationTest/kotlin/com/algorist/markflow/e2e/StarterIdeProvisioner.kt"
starter_ide_version="src/integrationTest/kotlin/com/algorist/markflow/e2e/StarterIdeVersion.kt"
starter_ide_version_test="src/integrationTest/kotlin/com/algorist/markflow/e2e/StarterIdeVersionTest.kt"
[ -f "$jcef_profile_script" ] || die "Starter-resolved JCEF userns profile installer missing"
[ -f "$starter_ide_provisioner" ] || die "Starter IDE pre-launch provisioner missing"
[ -f "$starter_ide_version" ] || die "shared Starter IDE identity policy missing"
bash "$jcef_profile_script" --self-test >/dev/null ||
  die "JCEF AppArmor profile unsafe-path/exact-identity self-test failed"
grep -Fq 'TestContainer.resolveIDE(target.ideInfo)' "$starter_ide_provisioner" ||
  die "Starter IDE policy no longer consumes Starter installed-IDE authority"
grep -Fq 'val target = starterTestCase(platformVersion, projectRoot)' "$starter_ide_provisioner" ||
  die "Starter provisioner bypassed the shared release/EAP target policy"
grep -Fq 'testCase = starterTestCase(version, project)' "$manifest_test" ||
  die "Full differential runtime bypassed the shared Starter target policy"
grep -Fq 'testCase = starterTestCase(version, project)' "src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterDifferentialPreviewSmokeTest.kt" ||
  die "Differential smoke runtime bypassed the shared Starter target policy"
grep -Fq 'testCase = starterTestCase(version, productionProject)' "src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterSharedJcefDerivedContentTest.kt" ||
  die "Shared JCEF derived-content runtime bypassed the shared Starter target policy"
grep -Fq 'expectedIdeaExecutable' "src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterSharedJcefDerivedContentTest.kt" ||
  die "Shared JCEF derived-content runtime no longer forwards exact Starter executable authority"
grep -Fq 'installedIde.installationPath.toRealPath()' "$starter_ide_provisioner" ||
  die "Starter IDE policy no longer records the canonical installed path"
grep -Fq 'target.ideInfo.executableFileName' "$starter_ide_provisioner" ||
  die "Starter IDE policy reconstructed the executable name instead of using IdeInfo"
grep -Fq 'resolvedBuild == installedIde.build' "$starter_ide_provisioner" ||
  die "Starter IDE metadata no longer cross-checks installer and installed build identity"
grep -Fq 'binDirectory.resolve("$executableFileName.sh")' "$starter_ide_version" ||
  die "Starter executable authority lost the pinned Linux .sh launcher fallback"
grep -Fq 'starterAppArmorProfileMatches' "$manifest_test" ||
  die "Full differential runtime no longer verifies exact AppArmor profile identity"
grep -Fq 'starterAppArmorProfileMatches' "src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterDifferentialPreviewSmokeTest.kt" ||
  die "Differential smoke no longer verifies exact AppArmor profile identity"
grep -Fq 'profile_list_contains_exact' "$jcef_profile_script" ||
  die "JCEF AppArmor installer no longer verifies exact profile identity"
grep -Fq 'idea_apparmor_current=$executable ()' "$starter_ide_version_test" ||
  die "Starter AppArmor runtime matcher lost malformed-mode negative controls"
grep -Fq 'provisionStarterIde' "$starter_workflow" ||
  die "Starter workflow no longer pre-provisions the exact IDE"
grep -Fq 'provisionStarterIde' "$full_differential_workflow" ||
  die "Full differential workflow no longer pre-provisions the exact IDE"
[ "$(grep -Fc 'jvmArgs(starterWorkerJvmArgs)' build.gradle.kts)" -eq 2 ] ||
  die "Starter provisioner and integration-test worker no longer share one JVM export contract"
grep -Fq 'Install Starter-resolved sandboxed JCEF AppArmor profile (derived-content only)' "$starter_workflow" ||
  die "Starter has no scoped JCEF AppArmor setup"
grep -Fq 'build/starter-ide/installed-ide.properties' "$starter_workflow" ||
  die "Starter JCEF policy no longer consumes provisioned IDE metadata"
grep -Fq 'build/starter-ide/installed-ide.properties' "$full_differential_workflow" ||
  die "Full differential JCEF policy no longer consumes provisioned IDE metadata"
grep -Fq "if: matrix.shard == 'derived-content'" "$starter_workflow" ||
  die "Matrix JCEF profile installer must remain restricted to derived-content"
grep -Fq 'STARTER_SHARD: full-differential-acceptance' "$full_differential_workflow" ||
  die "Full differential JCEF setup lost its explicit scoped shard identity"
grep -Fq 'derived-content|full-differential-acceptance' "$jcef_profile_script" ||
  die "JCEF profile installer scope allowlist drifted"
grep -Fq '[[ "${RUNNER_OS:-}" == Linux && "${RUNNER_ARCH:-}" == ARM64 ]] || exit 1' "$jcef_profile_script" ||
  die "JCEF AppArmor installer must remain ARM64-only after Linux runner migration"
grep -Fq 'profile "$executable" flags=(unconfined)' "$jcef_profile_script" ||
  die "JCEF policy no longer targets only the Starter-resolved executable"
grep -Fq 'realpath -e -- "$executable_path"' "$jcef_profile_script" ||
  die "JCEF policy no longer canonicalizes the Starter-resolved executable"
grep -Fq '[[ "$executable" == "$installation/"* ]]' "$jcef_profile_script" ||
  die "JCEF policy lost installed-IDE containment"
grep -Fq '[[ "$installation" == "$workspace/"* ]]' "$jcef_profile_script" ||
  die "JCEF policy lost CI-workspace containment"
if grep -Eq '/home/runner/work/|IU-[0-9]+\.[0-9]+\.[0-9]+|STARTER_PLATFORM_VERSION[^\n]*==[^\n]*20[0-9]{2}' "$jcef_profile_script"; then
  die "JCEF AppArmor installer reintroduced runner/build/version literals"
fi
grep -Fq 'userns,' "$jcef_profile_script" ||
  die "JCEF AppArmor profile lost userns permission"
grep -Fq '/sys/kernel/security/apparmor/profiles' "$jcef_profile_script" ||
  die "JCEF AppArmor installer no longer verifies loaded kernel policy"
differential_preview_bridge="src/main/kotlin/com/algorist/markflow/editor/native/NativeDifferentialPreviewE2EBridge.kt"
differential_preview_test="src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterDifferentialPreviewSmokeTest.kt"
grep -Fq 'fun jcefRuntimeEvidence()' "$differential_preview_bridge" ||
  die "JCEF preview runtime evidence reporter was removed"
grep -Fq 'jcef-runtime-evidence.txt' "$differential_preview_test" ||
  die "JCEF first-failure evidence no longer retained"
for diagnostic_file in 'side-by-side.png' 'diff.png' 'metrics.json'; do
  grep -Fq "output.resolve(\"$diagnostic_file\")" "$differential_preview_test" ||
    die "Real bundled-preview diagnostic artifact $diagnostic_file was removed"
done
grep -Fq '"differential_pass":false' "$differential_preview_test" ||
  die "Unregistered real-preview raw pixels must not be promoted to parity PASS"
grep -Fq 'raw_pixel_registration' "$differential_preview_test" ||
  die "Preview differential diagnostics lost explicit raw-pixel limitation"


if grep -Eq '(sysctl.*apparmor_restrict|ide\.browser\.jcef\.sandbox\.enable.*false|--no-sandbox)' "$jcef_profile_script"; then
  die "JCEF installer contains global sandbox bypass"
fi

visual_test="src/integrationTest/kotlin/com/algorist/markflow/e2e/MarkFlowStarterVisualAcceptanceTest.kt"
visual_goldens="src/integrationTest/resources/visual-goldens"
[ -f "$visual_test" ] || die "deterministic visual acceptance test is missing"
[ -f "$visual_goldens/README.md" ] || die "visual golden policy documentation is missing"
grep -Fq 'name: Deterministic Visual Acceptance' "$starter_workflow" || die "Starter workflow has no separate deterministic visual job"
grep -Fq 'name: Native runtime evidence gate' "$native_evidence_workflow" || die "native reusable proof gate missing"
grep -Fq 'Native evidence requested but no probe selected' "$native_evidence_workflow" || die "native reusable proof gate permits zero selected probes"
grep -Fq 'name: Deterministic Visual Acceptance Gate' "$starter_workflow" || die "Starter workflow has no separate visual acceptance gate"
for gated_job in visual-gate gate; do
  actual_guard="$(awk -v wanted="$gated_job" '
    $0 == "  " wanted ":" { getline; print; exit }
  ' "$starter_workflow")"
  [ "$actual_guard" = "    if: \${{ always() && (github.event_name != 'pull_request' || github.event.pull_request.draft == false) && (github.event_name != 'workflow_dispatch' || inputs.mode != 'targeted') }}" ] ||
    die "$gated_job must skip intentionally unvalidated Draft PRs and targeted diagnostics while failing closed for Ready/full execution"
done
targeted_guard="$(awk '
  $0 == "  targeted-gate:" { getline; print; exit }
' "$starter_workflow")"
[ "$targeted_guard" = "    if: \${{ always() && github.event_name == 'workflow_dispatch' && inputs.mode == 'targeted' }}" ] ||
  die "Targeted E2E diagnostic gate lost its targeted-only dispatch guard"
awk '
  $0 == "  targeted-gate:" { in_targeted=1; next }
  in_targeted && /^  [A-Za-z0-9_-]+:$/ { exit }
  in_targeted && $0 == "    name: Targeted E2E Diagnostic Gate" { found=1 }
  END { exit !found }
' "$starter_workflow" ||
  die "Targeted E2E diagnostic gate identity is missing or drifted"
# #362: Paired x64/ARM64 negative controls found a missing Liberation Sans
# fallback on ARM64. Keep the strict reviewed x64 PNG goldens unchanged;
# require EGL and real ARM CPU before capture; font identity is a mandatory gate even for diagnostic captures.
# The visual capture and gate follow the same current GA ARM64 owner.
visual_runner="$(jq -er '.entries[] | select(.id == "github-hosted-arm64" and .strategy == "UPDATE_PR") | .provenance.label' .github/dependency-update-policy.json)"
[[ "$visual_runner" =~ ^ubuntu-[0-9]+\.[0-9]+-arm$ ]] || die "Invalid current GA ARM64 runner owner"
for visual_job in visual visual-gate; do
  awk -v wanted="$visual_job" -v label="$visual_runner" '
    $0 == "  " wanted ":" { in_visual=1; next }
    in_visual && /^  [A-Za-z0-9_-]+:$/ { exit }
    in_visual && $0 == "    runs-on: " label { found=1 }
    END { exit !found }
  ' "$starter_workflow" || die "$visual_job does not use the current owned $visual_runner runner"
done
# Require the ARM visual job itself to prove native EGL, matching font bytes
# and retained provenance. Other shards cannot satisfy this visual contract.
awk '
  /^  visual:$/ { in_visual=1; next }
  in_visual && /^  [A-Za-z0-9_-]+:$/ { exit }
  in_visual && /name: Install ARM64 visual EGL and probe Liberation Sans/ { named=1 }
  in_visual && /RUNNER_ARCH.*ARM64/ { arch=1 }
  in_visual && /sudo apt-get install -y --no-install-recommends libegl1 fonts-liberation/ { packages=1 }
  in_visual && /ldconfig -p \| grep -F libEGL.so.1/ { egl=1 }
  in_visual && /fc-cache -f/ { font_cache=1 }
  in_visual && /fc-match -f/ && /Arial/ { font_probe=1 }
  in_visual && /expected_sha=.*font_file_sha256/ && /[.]maintenance-source\/[.]github\/dependency-update-policy[.]json/ { pinned=1 }
  in_visual && /sha256sum.*resolved_path/ { actual=1 }
  in_visual && /name: Run deterministic representative visual acceptance/ { capture=1 }
  in_visual && /^      - name:/ { in_font_gate=0 }
  in_visual && /name: Require reviewed visual font identity/ && capture { gate=1; in_font_gate=1 }
  in_visual && in_font_gate && /if:.*always\(\)/ { gate_always=1 }
  in_visual && in_font_gate && /actual_sha.*=.*expected_sha/ { comparison=1 }
  in_visual && in_font_gate && /exit 1/ { gate_fail=1 }
  in_visual && in_font_gate && /continue-on-error:/ { gate_bypass=1 }
  in_visual && /name: Upload visual diagnostics/ && gate { upload=1 }
  in_visual && /fontconfig_version=.*fc-match --version 2>&1/ { fontconfig_provenance=1 }
  in_visual && /visual-font-provenance.txt/ { retention=1 }
  END { exit !(named && arch && packages && egl && font_cache && font_probe && pinned && actual && capture && gate && gate_always && comparison && gate_fail && !gate_bypass && upload && fontconfig_provenance && retention) }
' "$starter_workflow" || die "ARM64 visual oracle lacks pinned EGL / Liberation Sans or fail-closed provenance"
# Fail closed if ARM-native browser and EGL requirements are silently removed.
immutable_action_pin 'browser-actions/setup-chrome' 1 "$build_workflow" >/dev/null || die "ARM64 browser acceptance lacks immutable Chrome for Testing setup action"
grep -Fq 'chrome-version: 156.0.8078.80' ".github/workflows/build.yml" || die "ARM64 browser acceptance Chrome for Testing version drifted"
grep -Fq 'install-dependencies: true' ".github/workflows/build.yml" || die "ARM64 Chrome for Testing runtime dependencies are not explicitly provisioned"
grep -Fq 'CHROME_BIN: ${{ steps.setup-chrome.outputs.chrome-path }}' ".github/workflows/build.yml" || die "ARM64 browser acceptance does not consume the setup-chrome executable path"
grep -Fq '[[ "$version" == *"156.0.8078.80"* ]]' ".github/workflows/build.yml" || die "ARM64 browser acceptance does not verify the installed Chrome for Testing version"
grep -Fq -- 'exec "$CHROME_BIN" --no-sandbox "\$@"' ".github/workflows/build.yml" || die "ARM64 CfT CI wrapper does not apply the required no-sandbox flag"
grep -Fq 'CHROME_BIN: ${{ runner.temp }}/markflow-chrome-no-sandbox' ".github/workflows/build.yml" || die "webview source tests do not use the CI-only CfT wrapper"
! grep -Fq 'sudo apt-get install -y chromium-browser' ".github/workflows/build.yml" || die "legacy Snap-backed chromium-browser provisioning is still present"
! grep -Fq 'CHROME_BIN: /snap/bin/chromium' ".github/workflows/build.yml" || die "legacy Snap Chromium path is still present"
for native_workflow in "$starter_workflow" "$native_evidence_workflow"; do
  grep -Fq 'sudo apt-get install -y --no-install-recommends libegl1' "$native_workflow" || die "$native_workflow lacks required ARM64 Skiko EGL runtime"
  grep -Fq 'ldconfig -p | grep -F libEGL.so.1' "$native_workflow" || die "$native_workflow does not prove EGL availability"
done
grep -Fq 'Xvfb :99 -screen 0 1920x1080x24 -dpi 96' "$starter_workflow" || die "visual acceptance Xvfb envelope is not pinned"
grep -Fq 'MarkFlowStarterVisualAcceptanceTest' "$starter_workflow" || die "Starter workflow does not execute the visual acceptance suite"
grep -Fq 'PER_CHANNEL_TOLERANCE = 8' "$visual_test" || die "visual comparator per-channel tolerance drifted"
grep -Fq 'MAX_DIFFERING_PIXEL_RATIO = 0.0002' "$visual_test" || die "visual comparator changed-pixel tolerance drifted"
grep -Fq 'CAPTURE_WIDTH = 1200' "$visual_test" || die "visual acceptance fixed capture width drifted"
grep -Fq 'CAPTURE_HEIGHT = 760' "$visual_test" || die "visual acceptance fixed capture height drifted"
grep -Fq 'comparatorRejectsMeaningfulPerturbation' "$visual_test" || die "visual comparator negative control is missing"
grep -Fq 'candidate.svg' "$visual_test" || die "visual acceptance does not retain reviewable baseline candidates"
grep -Fq 'private const val TARGET_VIEWPORT_WIDTH = 1200' "$visual_bridge" || die "visual acceptance viewport width drifted"
grep -Fq 'private const val TARGET_VIEWPORT_HEIGHT = 760' "$visual_bridge" || die "visual acceptance viewport height drifted"
grep -Fq '"viewport=${editor.scrollingModel.visibleArea.width}x${editor.scrollingModel.visibleArea.height}"' "$visual_bridge" || die "visual environment identity no longer records the editor viewport"
grep -Fq 'bounds.width == CAPTURE_WIDTH && bounds.height == CAPTURE_HEIGHT' "$visual_test" || die "visual capture no longer requires the exact pinned viewport"
grep -Fq 'lafManager.currentUIThemeLookAndFeel = lightTheme' "$visual_bridge" || die "visual acceptance no longer pins the default Light UI theme"
grep -Fq 'colors.setGlobalScheme(defaultScheme)' "$visual_bridge" || die "visual acceptance no longer pins the default editor color scheme"
grep -Fq '@Suppress("UsePropertyAccessSyntax")' "$visual_bridge" || die "visual acceptance lost the narrow synthetic-property suppression for EditorColorsManager"
grep -Fq 'check(manager.getSelectedEditor(file) === ownedFileEditor)' "$visual_bridge" || die "visual acceptance no longer verifies the selected owned MarkFlow FileEditor"
if grep -Fq 'manager.setSelectedEditor(' "$visual_bridge"; then
  die "visual diagnostic bridge must not mutate FileEditor selection"
fi
grep -Fq '.filterIsInstance<MarkFlowOwnedNativeFileEditor>()' "$visual_bridge" || die "visual acceptance no longer resolves the exact owned FileEditor"
grep -Fq 'NativeMarkFlowProductionLifecycle.ownedController(editor)' "$visual_bridge" || die "visual acceptance no longer requires owned-controller presentation"
grep -Fq 'NativeMarkFlowProductionLifecycle.refreshOwned()' "$visual_bridge" || die "visual acceptance no longer refreshes owned controllers only"
if grep -Fq 'TextEditorWithPreview' "$visual_bridge"; then
  die "production visual acceptance must not fall back to bundled Markdown FileEditor"
fi
grep -Fq 'fun prepareEditorChromeBeforeOpen()' "$visual_bridge" || die "visual acceptance no longer pins inspection chrome before editor creation"
grep -Fq 'fun normalizeEditorChromeForCapture(editor: Editor): Int' "$visual_bridge" || die "visual acceptance no longer normalizes IDE chrome before capture"
grep -Fq 'getNotificationsOfType(Notification::class.java, project)' "$visual_bridge" || die "visual acceptance project notification normalization drifted"
grep -Fq 'getNotificationsOfType(Notification::class.java, null)' "$visual_bridge" || die "visual acceptance application notification normalization drifted"
grep -Fq 'EditorSettingsExternalizable.getInstance().isShowInspectionWidget = false' "$visual_bridge" || die "visual acceptance no longer disables the inspection widget"
grep -Fq 'markupModel.setErrorStripeRenderer(null)' "$visual_bridge" || die "visual acceptance error-stripe renderer normalization drifted"
grep -Fq 'markupModel.setErrorStripeVisible(false)' "$visual_bridge" || die "visual acceptance error-stripe visibility normalization drifted"
grep -Fq 'scrollPane.setStatusComponent(null)' "$visual_bridge" || die "visual acceptance status-component normalization drifted"
grep -Fq 'check(scrollPane.statusComponent == null)' "$visual_bridge" || die "visual acceptance no longer verifies status-component removal"
grep -Fq '"error_stripe_renderer=${(editor.markupModel as? EditorMarkupModel)?.errorStripeRenderer != null}"' "$visual_bridge" || die "visual environment identity no longer records error-stripe renderer state"
grep -Fq '"error_stripe_visible=${(editor.markupModel as? EditorMarkupModel)?.isErrorStripeVisible == true}"' "$visual_bridge" || die "visual environment identity no longer records error-stripe visibility"
grep -Fq '"status_component=${((editor as? EditorEx)?.scrollPane as? JBScrollPane)?.statusComponent != null}"' "$visual_bridge" || die "visual environment identity no longer records status-component state"
grep -Fq 'EditorFactory.getInstance().addEditorFactoryListener(' "$visual_bridge" || die "visual acceptance no longer installs pre-editor table-inlay normalization"
grep -Fq 'PLATFORM_MARKDOWN_TABLE_INLAY_PROVIDER_CLASS' "$visual_bridge" || die "visual acceptance bundled Markdown table-inlay provider identity drifted"
grep -Fq 'PLATFORM_MARKDOWN_TABLE_INLAY_KEY_NAME = "MarkdownDisableTableInlaysKey"' "$visual_bridge" || die "visual acceptance bundled Markdown table-inlay key identity drifted"
grep -Fq 'Key.findKeyByName(PLATFORM_MARKDOWN_TABLE_INLAY_KEY_NAME)' "$visual_bridge" || die "visual acceptance no longer resolves the platform-owned table-inlay key instance"
grep -Fq 'event.editor.putUserData(platformMarkdownTableInlayKey, true)' "$visual_bridge" || die "visual acceptance no longer disables bundled Markdown table inlays at editor creation"
grep -Fq 'check(editor.getUserData(platformMarkdownTableInlayKey) == true)' "$visual_bridge" || die "visual acceptance no longer fails closed on bundled Markdown table-inlay suppression"
grep -Fq '"platform_markdown_table_inlays=${editor.getUserData(platformMarkdownTableInlayKey) != true}"' "$visual_bridge" || die "visual environment identity no longer records bundled Markdown table-inlay state"
if grep -Fq 'setTrafficLightIconVisible' "$visual_bridge"; then
  die "visual acceptance must not depend on experimental traffic-light visibility APIs"
fi
grep -Fq '"inspection_widget=${EditorSettingsExternalizable.getInstance().isShowInspectionWidget}"' "$visual_bridge" || die "visual environment identity no longer records inspection-widget state"
grep -Fq 'visual.prepareEditorChromeBeforeOpen()' "$visual_test" || die "visual acceptance no longer disables inspection chrome before opening each editor"
grep -Fq 'visual.normalizeEditorChromeForCapture(editor.editor)' "$visual_test" || die "visual capture no longer normalizes IDE chrome"
grep -Fq 'visual.environmentIdentity(editor.editor)' "$visual_test" || die "visual capture no longer records post-normalization environment identity"
grep -Fq 'HighlighterLayer.ADDITIONAL_SYNTAX + 1' "$ordinary_presentation" || die "maintained link semantics lost deterministic precedence over bundled Markdown markup"
grep -Fq '"linkSemanticHighlighters=${linkSemantic.highlighters}"' "$visual_bridge" || die "visual evidence no longer records exact maintained link highlighter ownership"
grep -Fq '"linkDeterministicLayers=${linkSemantic.deterministicLayers}"' "$visual_bridge" || die "visual evidence no longer proves the maintained link precedence layer"
grep -Fq '"linkSemanticReady=${linkSemantic.ready}"' "$visual_bridge" || die "visual evidence no longer records maintained link readiness"
grep -Fq 'evidence.getValue("linkDeterministicLayers") == 1' "$visual_test" || die "typography visual readiness no longer requires deterministic link precedence"
grep -Fq 'evidence.getValue("linkSemanticReady") == 1' "$visual_test" || die "typography visual readiness no longer fails closed on maintained link semantics"
grep -Fq 'PLATFORM_MARKDOWN_CODE_FENCE_BACKGROUND_KEY_NAME = "MARKDOWN_CODE_FENCE_BACKGROUND"' "$visual_bridge" || die "visual evidence lost the platform Markdown code-fence background identity"
grep -Fq 'highlighter.customRenderer != null' "$visual_bridge" || die "visual evidence no longer proves the platform code-fence custom renderer"
grep -Fq 'fence.sourceRange.intersects(highlighter.startOffset, highlighter.endOffset)' "$visual_bridge" || die "platform code-fence readiness regressed to parser-range identity instead of semantic intersection"
grep -Fq '"platformFenceBackgroundIntersectingModels=${platformFenceBackground.intersectingModels}"' "$visual_bridge" || die "visual evidence no longer records platform code-fence semantic intersection"
grep -Fq '"platformFenceHighlighterStartOffset=${platformFenceBackground.highlighterStartOffset}"' "$visual_bridge" || die "visual evidence no longer retains the real platform code-fence range"
grep -Fq '"platformFenceBackgroundReady=${platformFenceBackground.ready}"' "$visual_bridge" || die "visual evidence no longer records platform code-fence background readiness"
grep -Fq 'evidence.getValue("platformFenceBackgroundIntersectingModels") == 1' "$visual_test" || die "code visual readiness no longer requires semantic intersection with the platform background pass"
grep -Fq 'evidence.getValue("platformFenceBackgroundReady") == 1' "$visual_test" || die "code visual readiness no longer waits for the platform code-fence background pass"
grep -Fq 'actualRoot.resolve("${spec.name}.evidence.txt")' "$visual_test" || die "visual acceptance no longer retains final per-case readiness evidence"
grep -Fq 'robot.waitForIdle()' "$visual_test" || die "visual capture no longer waits for notification removal to repaint"
if grep -Eq 'cp .*candidate.*src/integrationTest/resources/visual-goldens|mv .*candidate.*src/integrationTest/resources/visual-goldens' "$starter_workflow"; then
  die "visual workflow must never auto-accept generated baselines"
fi


# The $/ self-repository spelling is valid on GitHub but unsupported by
# actionlint v1.7.12 (rhysd/actionlint#711). Its local reusable workflow checks
# must remain active; zizmor may ignore only these exact two known invocations.
waivers="$(grep -Fc '# zizmor: ignore[self-repository]' "$build_workflow" || true)"
[ "$waivers" = "2" ] || die "reviewed local reusable workflow compatibility exceptions must total exactly two"
for called in native-runtime-evidence starter-driver-e2e; do
  grep -Fq "uses: ./.github/workflows/$called.yml # zizmor: ignore[self-repository]" "$build_workflow" || die "$called lost its scoped compatibility guard"
done
docs_scope=".github/scripts/docs-only-scope.py"
[ -f "$docs_scope" ] || die "docs-only scope classifier is missing"
python3 "$docs_scope" --self-test >/dev/null || die "docs-only scope classifier fixtures failed"
dependency_fast_lane_scope=".github/scripts/dependency-pr-fast-lane.py"
[ -f "$dependency_fast_lane_scope" ] || die "dependency fast-lane classifier is missing"
python3 "$dependency_fast_lane_scope" --self-test >/dev/null || die "dependency fast-lane classifier fixtures failed"

# R2A #104 Stage C: the Qodana applicability classifier is observational only.
# It must execute from the exact trusted PR base, fail closed on uncertainty and
# self-change, and must not influence Inspect code or Merge Gate until a
# separately approved Stage D.
qodana_shadow_scope=".github/scripts/pr-qodana-shadow-scope.py"
[ -f "$qodana_shadow_scope" ] || die "Qodana Stage C shadow classifier is missing"
python3 "$qodana_shadow_scope" --self-test >/dev/null || die "Qodana Stage C shadow classifier fixtures failed"
shadow_self_change="$(printf 'modified\t.github/scripts/pr-qodana-shadow-scope.py\t\n' | python3 "$qodana_shadow_scope" --expected-count 1)"
grep -Fq 'qodana_required=true' <<<"$shadow_self_change" || die "Qodana shadow classifier can self-exempt its own changes"
grep -Fq 'reason=qodana-relevant:.github/scripts/pr-qodana-shadow-scope.py' <<<"$shadow_self_change" || die "Qodana shadow self-change reason is not deterministic"
grep -Fq 'qodana_shadow_candidate=false' <<<"$shadow_self_change" || die "Qodana shadow classifier can candidate-exempt its own changes"
grep -Fq 'qodana_shadow_candidate_family=none' <<<"$shadow_self_change" || die "Qodana shadow self-change candidate family is not fail-closed"
grep -Fq 'qodana_shadow_candidate_reason=not-candidate:out-of-family:.github/scripts/pr-qodana-shadow-scope.py' <<<"$shadow_self_change" || die "Qodana shadow self-change candidate reason is not deterministic"
grep -Fq 'WEBVIEW_CANDIDATE_RESULT_MULTISET_SHA256 = (' "$qodana_shadow_scope" || die "Qodana v2 candidate lost its accepted exact-pair result evidence identity"
grep -Fq '6ec345939dd269216719b2914a605f6c88ca957caa26978b32edd4e767f0c6be' "$qodana_shadow_scope" || die "Qodana v2 candidate result evidence digest drifted"
grep -Fq '797629df3664819f5a09f9d07bb06db90e257029a7719e625c8e416d39764691' "$qodana_shadow_scope" || die "Qodana v2 candidate normalized SARIF evidence digest drifted"
shadow_webview_candidate="$(printf 'modified\twebview/src/renderer/derived-renderer-bootstrap.ts\t\nmodified\twebview/tests/native-renderer-capture-architecture.test.mjs\t\n' | python3 "$qodana_shadow_scope" --expected-count 2)"
grep -Fq 'qodana_required=true' <<<"$shadow_webview_candidate" || die "Qodana v2 candidate must not change existing required semantics"
grep -Fq 'qodana_shadow_candidate=true' <<<"$shadow_webview_candidate" || die "Qodana v2 candidate no longer recognizes the measured WebView renderer/test family"
grep -Fq 'qodana_shadow_candidate_family=webview-renderer-ts-test' <<<"$shadow_webview_candidate" || die "Qodana v2 candidate family is not deterministic"
grep -Fq 'fetch_content "$BASE_SHA" ".github/scripts/pr-qodana-shadow-scope.py"' "$build_workflow" || die "Build does not load Qodana shadow policy from the trusted PR base"
grep -Fq 'qodana_shadow_required=true' "$build_workflow" || die "Qodana shadow classifier lacks fail-closed required default"
grep -Fq 'qodana_shadow_required: ${{ steps.change-scope.outputs.qodana_shadow_required }}' "$build_workflow" || die "head evidence does not export Qodana shadow decision"
grep -Fq 'qodana_shadow_reason: ${{ steps.change-scope.outputs.qodana_shadow_reason }}' "$build_workflow" || die "head evidence does not export Qodana shadow reason"
grep -Fq 'qodana_shadow_changed_count: ${{ steps.change-scope.outputs.qodana_shadow_changed_count }}' "$build_workflow" || die "head evidence does not export Qodana shadow changed-file count"
grep -Fq 'qodana_shadow_classifier_source: ${{ steps.change-scope.outputs.qodana_shadow_classifier_source }}' "$build_workflow" || die "head evidence does not export Qodana shadow trusted source identity"
grep -Fq 'qodana_shadow_candidate=false' "$build_workflow" || die "Qodana v2 shadow candidate lacks a fail-closed default"
grep -Fq 'qodana_shadow_candidate_family=none' "$build_workflow" || die "Qodana v2 shadow candidate family lacks a fail-closed default"
grep -Fq 'qodana_shadow_candidate: ${{ steps.change-scope.outputs.qodana_shadow_candidate }}' "$build_workflow" || die "head evidence does not export Qodana v2 shadow candidate"
grep -Fq 'qodana_shadow_candidate_family: ${{ steps.change-scope.outputs.qodana_shadow_candidate_family }}' "$build_workflow" || die "head evidence does not export Qodana v2 candidate family"
grep -Fq 'qodana_shadow_candidate_reason: ${{ steps.change-scope.outputs.qodana_shadow_candidate_reason }}' "$build_workflow" || die "head evidence does not export Qodana v2 candidate reason"
grep -Fq 'qodana_shadow_candidate_changed_count: ${{ steps.change-scope.outputs.qodana_shadow_candidate_changed_count }}' "$build_workflow" || die "head evidence does not export Qodana v2 candidate changed-file count"
grep -Fq 'authority: observational only; Inspect code and Merge Gate ignore this decision' "$build_workflow" || die "Qodana Stage C shadow output lost its explicit non-authority notice"
[ "$(grep -Fc 'needs.headEvidence.outputs.qodana_shadow_' "$build_workflow" || true)" = "0" ] || die "Stage C Qodana shadow output must not control downstream jobs"
grep -Fq '      - name: Qodana - Code Inspection' "$build_workflow" || die "Stage C must preserve PR-time Qodana inspection"
grep -Fq 'needs.inspectCode.result' "$build_workflow" || die "Stage C must preserve Inspect code as Merge Gate input"

replacement_reuse_scope=".github/scripts/replacement-head-evidence-reuse.py"
[ -f "$replacement_reuse_scope" ] || die "#467 replacement-head evidence-reuse classifier is missing"
python3 -I "$replacement_reuse_scope" --self-test >/dev/null || die "#467 replacement-head evidence-reuse fixtures failed"
grep -Fq 'if expected_count != 1' "$replacement_reuse_scope" || die "#467 replacement classifier must require exactly one correction file"
grep -Fq '".github/scripts/replacement-head-evidence-reuse.py"' "$canonical_router" || die "#467 evidence-reuse classifier changes are not conservatively routed"
replacement_hardening_workflow=".github/workflows/hardening-audit.yml"
for hardening_only_path in \
  ".github/scripts/repository-hardening-contract.sh" \
  ".github/scripts/hardening-audit.sh" \
  ".github/scripts/check-gradle-cache-seed.sh"; do
  grep -Fq "$hardening_only_path" "$replacement_hardening_workflow" ||
    die "#467 allowed hardening-only path is no longer executed by Hardening Audit: $hardening_only_path"
  build_mentions="$(grep -Fc "$hardening_only_path" "$build_workflow" || true)"
  [ "$build_mentions" -eq 1 ] ||
    die "#467 hardening-only path must appear exactly once in Build as trusted-base verifier input: $hardening_only_path"
  trusted_fetch_line="$(grep -F "$hardening_only_path" "$build_workflow" | grep -F 'fetch_content "$BASE_SHA"' || true)"
  [ -n "$trusted_fetch_line" ] ||
    die "#467 hardening-only path may only enter Build as trusted-base verifier input: $hardening_only_path"
done
replacement_proof_scope=".github/scripts/replacement-head-evidence-proof.py"
[ -f "$replacement_proof_scope" ] || die "#467 replacement-head evidence proof is missing"
python3 -I "$replacement_proof_scope" --self-test >/dev/null || die "#467 replacement-head evidence proof fixtures failed"
grep -Fq '".github/scripts/replacement-head-evidence-proof.py"' "$canonical_router" || die "#467 evidence-proof changes are not conservatively routed"
grep -Fq 'fetch_content "$BASE_SHA" ".github/scripts/replacement-head-evidence-proof.py"' "$build_workflow" || die "#467 Build does not execute the proof from the trusted PR base"
grep -Fq 'reuse_product_evidence: ${{ steps.replacement-evidence.outputs.reuse_product_evidence }}' "$build_workflow" || die "#467 Build does not publish replacement evidence reuse"
replacement_reuse_guards="$(grep '^    if:' "$build_workflow" | grep -Fc "needs.headEvidence.outputs.reuse_product_evidence != 'true'")"
[ "$replacement_reuse_guards" -eq 7 ] || die "#467 product-evidence reuse must guard exactly five core jobs plus Native and Starter"
grep -Fq 'REUSE_PRODUCT_EVIDENCE: ${{ needs.headEvidence.outputs.reuse_product_evidence }}' "$build_workflow" || die "#467 Merge Gate is not bound to the reuse proof"
grep -Fq 'Replacement evidence reuse lacks exact prior evidence identity.' "$build_workflow" || die "#467 Merge Gate does not require prior evidence identity"
grep -Fq 'current replacement Hardening authority was verified by Head validation evidence' "$build_workflow" || die "#467 Merge Gate does not record current-head hardening proof"
grep -Fq 'commits[-1] != args.head_sha' "$replacement_proof_scope" || die "#467 proof is not bound to current PR commit history"
grep -Fq 'pr = gh_json(args.repository, f"pulls/{args.pr_number}")' "$replacement_proof_scope" || die "#467 proof does not read authoritative current PR identity"
grep -Fq 'run.get("head_branch") != head_ref' "$replacement_proof_scope" || die "#467 prior Build evidence is not bound to the current PR head branch"
grep -Fq 'run_created < pr_created_at' "$replacement_proof_scope" || die "#467 prior Build evidence is not bounded to the current PR lifetime"
grep -Fq 'TRUST_FRAMEWORK_PATHS = HARDENING_AUTHORITY_PATHS | frozenset' "$replacement_proof_scope" || die "#467 proof does not freeze the trusted hardening framework before the prior HEAD"
grep -Fq 'for path in TRUST_FRAMEWORK_PATHS' "$replacement_proof_scope" || die "#467 proof does not compare trusted framework content identities"
grep -Fq 'len(files) != 1' "$replacement_proof_scope" || die "#467 replacement proof must accept exactly one correction file"
grep -Fq 'TRUSTED_AUDIT_CHECKS = (' "$replacement_proof_scope" || die "#467 proof lacks a fixed trusted-base audit check set"
grep -Fq '["--root", args.workspace, "--only", check, "--no-network"]' "$replacement_proof_scope" || die "#467 proof does not execute fixed trusted-base audit checks"
grep -Fq 'run_trusted_authority(args.trusted_repository_contract, [], args.workspace)' "$replacement_proof_scope" || die "#467 proof does not execute the trusted-base repository contract"
grep -Fq 'run_trusted_authority(args.trusted_gradle_cache_seed, [], args.workspace)' "$replacement_proof_scope" || die "#467 proof does not execute the trusted-base cache-seed contract"
grep -Fq 'name: Fetch replacement proof workspace' "$build_workflow" || die "#467 Build does not checkout the exact replacement workspace for trusted verification"
grep -Fq 'ref: ${{ github.event.pull_request.head.sha }}' "$build_workflow" || die "#467 replacement proof workspace is not exact-HEAD bound"
for trusted_authority in hardening-audit.sh repository-hardening-contract.sh check-gradle-cache-seed.sh; do
  trusted_authority_fetch="$(grep -F ".github/scripts/$trusted_authority" "$build_workflow" | grep -F 'fetch_content "$BASE_SHA"' || true)"
  [ -n "$trusted_authority_fetch" ] ||
    die "#467 Build does not load trusted-base authority: $trusted_authority"
done
grep -Fq 'actions/workflows/hardening-audit.yml/runs?event=pull_request&head_sha=' "$replacement_proof_scope" || die "#467 proof does not require exact-head Hardening audit"
grep -Fq '"Native Runtime Evidence / Native runtime evidence gate"' "$replacement_proof_scope" || die "#467 proof does not require prior Native gate"
grep -Fq '"Starter Driver E2E / Starter Driver E2E Gate"' "$replacement_proof_scope" || die "#467 proof does not require prior Starter gate"

grep -Fq "github.event.action == 'edited' && 'metadata' || 'validation'" "$build_workflow" || die "Build workflow does not isolate metadata-edit concurrency from head validation"

head_evidence_job="$(awk '
  /^  headEvidence:$/ { on=1 }
  on && /^  build:$/ { exit }
  on { print }
' "$build_workflow")"
[ -n "$head_evidence_job" ] || die "Head validation evidence job could not be located"
grep -q '^    name: Head validation evidence$' <<<"$head_evidence_job" || die "head validation evidence job name drifted"
grep -q 'name: Head validation anchor' <<<"$head_evidence_job" || die "head validation evidence has no canonical-run anchor"
anchor_guard="$(awk '/^      - name: Head validation anchor$/ { getline; print; exit }' <<<"$head_evidence_job")"
[ "$anchor_guard" = "        if: \${{ steps.metadata-replay.outputs.metadata_replay == 'false' && (github.event_name != 'pull_request' || github.event.action != 'edited') }}" ] || die "canonical Fast anchor must exclude all edited runs"
grep -Fq 'name: Resolve integrated metadata replay' <<<"$head_evidence_job" || die "metadata replay route missing"
grep -Fq '      checks: read' <<<"$head_evidence_job" || die "integrated replay lacks native check read permission"
grep -Fq 'metadata_replay=false' <<<"$head_evidence_job" || die "fresh validation route missing"
grep -Fq 'Unknown metadata replay route.' "$build_workflow" || die "Merge Gate does not reject missing replay route"
grep -Fq 'Metadata replay lacks independent exact producer identity.' "$build_workflow" || die "Merge Gate does not require replay producer identity"
grep -Fq 'metadata_replay: ${{ steps.metadata-replay.outputs.metadata_replay }}' <<<"$head_evidence_job" || die "metadata replay route not exported"
grep -Fq 'node "$tmp/authority.cjs" --integrated-replay "$tmp/policy.json"' <<<"$head_evidence_job" || die "trusted integrated replay proof missing"
grep -Fq 'name: Fresh edited composition validation' <<<"$head_evidence_job" || die "edited fresh proof marker missing"
grep -Fq 'name: Metadata replay evidence admitted' <<<"$head_evidence_job" || die "admitted replay marker missing"
grep -Fq 'name: Verified replacement product evidence admitted' <<<"$head_evidence_job" || die "positive replacement admission marker missing"
grep -Fq "steps.replacement-evidence.outputs.reuse_product_evidence == 'true'" <<<"$head_evidence_job" || die "replacement admission marker must require positive proof"
grep -Fq 'name: Recheck edited PR identity before gate completion' "$build_workflow" || die "edited identity recheck missing"
grep -Fq 'name: Reject superseded title before product validation' <<<"$head_evidence_job" || die "pre-product title supersession verdict missing"
grep -Fq 'name: Reject superseded title at gate completion' "$build_workflow" || die "final title supersession verdict missing"
grep -Fq 'name: Reject superseded producer before product validation' <<<"$head_evidence_job" || die "pre-product producer supersession verdict missing"
grep -Fq 'name: Reject superseded producer at gate completion' "$build_workflow" || die "final producer supersession verdict missing"
grep -Fq '.truncated==false' <<<"$head_evidence_job" || die "authority absence must use complete immutable trees"
grep -Fq 'node "$tmp/authority.cjs" --integrated-recheck "$tmp/policy.json" >> "$GITHUB_OUTPUT"' "$build_workflow" || die "gate must revalidate admitted producer attempt"
grep -Fq 'name: Require revalidated replay producer' "$build_workflow" || die "gate must require explicit replay revalidation success"
grep -Fq 'name: Verify live runtime validation composition' "$build_workflow" || die "runtime adapters must bind the live exact composition"
grep -Fq 'python3 .adapter-composition/.github/scripts/trusted-codeql-runtime-validation.py classify' "$build_workflow" || die "CodeQL scope must use exact composition classifier"
grep -Fq 'python3 .adapter-composition/.github/scripts/trusted-dependency-submission-validation.py classify' "$build_workflow" || die "dependency scope must use exact composition classifier"
grep -Fq 'name: Remove isolated composition checkout before runtime proofs' "$build_workflow" || die "composition checkout must not contaminate runtime proof"
grep -Fq -- '--integrated-final-attempt "$tmp/policy.json"' "$build_workflow" || die "gate must use common final attempt verifier"
grep -Fq 'producer_revalidated=true|producer_superseded=true|title_stale=true)' "$build_workflow" || die "gate must accept only explicit final producer verdicts"
[ "$(grep -Fc -- '--ready-fast "$EXPECTED_JOB"' "$build_workflow")" -eq 2 ] || die "both Fast consumers must use the common trusted producer classifier"
[ "$(grep -Fc 'scope_args+=(--force-runtime)' "$build_workflow")" -eq 2 ] || die "fresh edited proofs must bypass optional scope narrowing"

grep -Fq 'Fresh edited event uses full product validation; mutable PR files cannot reduce its scope.' "$build_workflow" || die "fresh edited product route must not use mutable file classification"
grep -Fq 'Fresh edited event schedules both specialized proofs.' "$build_workflow" || die "fresh edited evidence route must schedule both proofs"
[ "$(grep -Fc 'verdict=required=true' "$build_workflow")" -eq 2 ] || die "fresh edited events must retain both adapter runtime proofs"
for child in .github/workflows/native-runtime-evidence.yml .github/workflows/starter-driver-e2e.yml; do
  grep -Fq "github.event.action == 'edited' && 'metadata' || 'validation'" "$child" || die "child workflow must isolate edited and validation concurrency: $child"
  grep -Fq "cancel-in-progress: \${{ github.event.action != 'edited' }}" "$child" || die "edited child workflow must not cancel current evidence: $child"
done
grep -Fq 'if [ "$EVENT_NAME" != "pull_request" ] || [ "$EVENT_ACTION" = "edited" ]; then' .github/workflows/native-runtime-evidence.yml || die "fresh edited Native routing must schedule all probes"
node .github/scripts/pr-metadata-authority.cjs --integrated-self-test || die "integrated metadata replay fixtures failed"
# The integrated DAG has seven head-bound jobs, not five. Enforce each
# producer's exact dependency so adding another head-bound caller cannot
# invalidate the contract or mask a missing dependency elsewhere.

[ "$(grep -c '^  scope:$' "$build_workflow" || true)" = "0" ] || die "docs-only classification must not depend on a non-required scope job"
grep -Fq 'docs_only: ${{ steps.change-scope.outputs.docs_only }}' <<<"$head_evidence_job" || die "head evidence does not export its trusted docs-only classification"
grep -Fq 'dependency_fast_lane: ${{ steps.change-scope.outputs.dependency_fast_lane }}' <<<"$head_evidence_job" || die "head evidence does not export trusted dependency fast-lane classification"
grep -Fq 'dependency_ecosystem: ${{ steps.change-scope.outputs.dependency_ecosystem }}' <<<"$head_evidence_job" || die "head evidence does not export trusted dependency ecosystem"
grep -Fq 'docs_only: ${{ needs.headEvidence.outputs.docs_only }}' "$build_workflow" || die "Build component does not preserve the docs-only output contract"
grep -q '^        id: change-scope$' <<<"$head_evidence_job" || die "classifier is not owned by head validation evidence"
grep -q '^        id: change-scope$' "$build_workflow" || die "required head-evidence classifier step is missing"
grep -Fq 'EXPECTED_COUNT: ${{ github.event.pull_request.changed_files }}' "$build_workflow" || die "Build workflow does not bind docs-only classification to GitHub changed-file count"
grep -Fq 'fetch_content "$BASE_SHA" ".github/scripts/docs-only-scope.py"' "$build_workflow" || die "Build workflow does not load docs-only policy from the trusted PR base"
grep -Fq 'fetch_content "$BASE_SHA" ".github/scripts/dependency-pr-fast-lane.py"' "$build_workflow" || die "Build workflow does not load dependency fast-lane policy from the trusted PR base"
grep -Fq 'PR_ACTOR: ${{ github.event.pull_request.user.login }}' "$build_workflow" || die "dependency fast lane is not bound to the authoritative PR actor"
grep -Fq 'HEAD_SHA: ${{ github.event.pull_request.head.sha }}' "$build_workflow" || die "dependency fast lane does not compare exact PR head dependency metadata"
grep -Fq 'dependency_fast_lane=false' "$build_workflow" || die "dependency fast lane lacks fail-closed default"
grep -Fq 'Trusted dependency fast lane makes Native/Starter full-product evidence non-applicable.' "$build_workflow" || die "dependency fast lane does not explicitly route Native/Starter non-applicable"
grep -Fq 'pulls/$PR_NUMBER/files?per_page=100' "$build_workflow" || die "Build workflow does not enumerate PR changed files"
grep -Fq '[.status, .filename, (.previous_filename // "")] | @tsv' "$build_workflow" || die "Build workflow does not preserve rename/copy provenance for docs-only classification"
grep -Fq 'gh api --paginate' "$build_workflow" || die "Build workflow changed-file enumeration is not paginated"
[ "$(grep -Fc '    needs: [ build ]' "$build_workflow" || true)" = "0" ] || die "independent validation jobs must not wait for Build"
assert_head_evidence_dependencies() {
  local workflow="$1" job dependency
  for job in build test inspectCode verify dependencySubmissionValidation dependencyReview nativeEvidence starterEvidence; do
    dependency="$(awk -v wanted="$job" '
      $0 == "  " wanted ":" { on=1; next }
      on && /^  [A-Za-z0-9_-]+:/ { exit }
      on && /^    needs:/ { print; exit }
    ' "$workflow")"
    case "$job" in
      build|test|inspectCode|verify|dependencySubmissionValidation) expected='    needs: [ headEvidence, java-lts ]' ;;
      nativeEvidence|starterEvidence) expected='    needs: [ headEvidence, java-lts, build ]' ;;
      *) expected='    needs: [ headEvidence ]' ;;
    esac
    [ "$dependency" = "$expected" ] ||
      die "$job bypasses or serializes the required head evidence"
  done
}

assert_head_evidence_dependencies "$build_workflow"

# Canonical Build owns the primary package, both runtime authorities consume it.
grep -Fq 'runtime_package_id: ${{ steps.runtime_upload.outputs.artifact-id }}' "$build_workflow" || die "Build lost exact package artifact identity"
[ "$(grep -Fc 'primary_artifact_id: ${{ needs.build.outputs.runtime_package_id }}' "$build_workflow")" = 2 ] || die "Both runtime authorities must consume the same canonical package"
grep -Fq 'artifact-ids: ${{ inputs.primary_artifact_id }}' "$starter_workflow" || die "Starter lost exact canonical artifact download"
grep -Fq 'runtime-package.py consume --consumer starter' "$starter_workflow" || die "Starter does not verify the common package"
grep -Fq "github.event_name != 'pull_request' && steps.reuse_verify.outputs.reused != 'true'" "$starter_workflow" || die "Starter PR must not rebuild"
grep -Fq 'floor_package_id: ${{ steps.floor_upload.outputs.artifact-id }}' "$native_evidence_workflow" || die "Native compatibility producer identity missing"
python3 .github/scripts/check-owned-native-probe-contract.py "$native_evidence_workflow" .github/scripts/run-owned-native-file-editor-probe.sh || die "Native package route contract or negative controls failed"
[ "$(grep -Fc 'artifact-ids: ${{ needs.target.outputs.primary_package_id }}' "$native_evidence_workflow")" = 5 ] || die "Native primary consumers must bind exact artifact identity"
[ "$(grep -Fc 'artifact-ids: ${{ needs.target.outputs.floor_package_id }}' "$native_evidence_workflow")" = 3 ] || die "Native floor consumers must bind exact artifact identity"
grep -Fq 'check(expected.isNotEmpty() && installed == expected)' build.gradle.kts || die "Native sandbox package bytes are not verified"
grep -Fq 'PACKAGED_NATIVE_REBUILD_FORBIDDEN' build.gradle.kts || die "Native packaged graph does not reject rebuilds"
python3 .github/scripts/runtime-package.py self-test || die "Runtime package negative controls failed"
grep -Fq 'val resolvedPlatformVersion = providers.gradleProperty("platformVersion")' build.gradle.kts || die "canonical platform must come from Gradle"
grep -Fq 'providers.environmentVariable("MARKFLOW_EXPECTED_CANONICAL_PLATFORM").orNull?.let { expected ->' build.gradle.kts || die "canonical platform assertion missing"
grep -Fq 'check(expected.isNotBlank() && actual == expected)' build.gradle.kts || die "canonical platform assertion must fail closed"
grep -Fq 'intellijIdea(resolvedPlatformVersion)' build.gradle.kts || die "package dependency must use the checked platform provider"
grep -Fq 'bash .github/scripts/validate-ci-package.sh' "$build_workflow" || die "standalone PR Build lacks canonical validation"
grep -Fq 'WORKFLOW_SHA: ${{ github.workflow_sha }}' "$build_workflow" || die "dispatch validator lacks exact workflow identity"
grep -Fq 'contents/.github/scripts/validate-ci-package.sh?ref=$WORKFLOW_SHA' "$build_workflow" || die "dispatch validator is not fetched from executing workflow"
grep -Fq 'bash "$DISPATCH_VALIDATOR"' "$build_workflow" || die "dispatch Build lacks canonical validation"
python3 .github/scripts/validate-ci-package-test.py || die "shared canonical package controls failed"

# Negative controls: remove the required dependency from each authoritative
# job separately. Every omission must be detected, even when other jobs retain
# their correct headEvidence dependency.
for head_bound_job in build test inspectCode verify dependencySubmissionValidation dependencyReview nativeEvidence starterEvidence; do
  fixture="$trigger_fixture_dir/missing-head-${head_bound_job}.yml"
  cp "$build_workflow" "$fixture"
  python3 -I - "$fixture" "$head_bound_job" <<'PY'
import re
import sys
from pathlib import Path

path = Path(sys.argv[1])
job = sys.argv[2]
lines = path.read_text(encoding="utf-8").splitlines(keepends=True)
start_matches = [i for i, line in enumerate(lines) if line.rstrip("\r\n") == f"  {job}:"]
if len(start_matches) != 1:
    raise SystemExit(f"unexpected job layout for {job}")
start = start_matches[0]
stop = next((i for i in range(start + 1, len(lines))
             if re.fullmatch(r"  [A-Za-z0-9_-]+:\r?\n?", lines[i])), len(lines))
expected = ("    needs: [ headEvidence, java-lts, build ]" if job in {"nativeEvidence", "starterEvidence"}
            else "    needs: [ headEvidence, java-lts ]"
            if job in {"build", "test", "inspectCode", "verify", "dependencySubmissionValidation"}
            else "    needs: [ headEvidence ]")
needs = [i for i in range(start + 1, stop)
         if lines[i].rstrip("\r\n") == expected]
if len(needs) != 1:
    raise SystemExit(f"missing/duplicated dependency for {job}")
del lines[needs[0]]
path.write_text("".join(lines), encoding="utf-8")
PY
  if ( assert_head_evidence_dependencies "$fixture" ) 2>/dev/null; then
    die "head validation dependency guard accepted missing headEvidence for $head_bound_job"
  fi
done
[ "$(grep -Fc '      - name: Docs-only fast path' "$build_workflow" || true)" = "4" ] || die "every product-validation component must materialize a docs-only success path"
[ "$(grep -Fc '      - name: Metadata-only event fast path' "$build_workflow" || true)" = "4" ] || die "every product-validation component must materialize a metadata-only success path"
[ "$(grep -Fc '      - name: Dependency fast lane' "$build_workflow" || true)" = "2" ] || die "Inspect code and Verify plugin must materialize dependency fast-lane success paths"
[ "$(grep -Fc '      - name: Run dependency fast-lane checks' "$build_workflow" || true)" = "1" ] || die "Test must materialize exactly one dependency fast-lane validation path"
grep -Fq './gradlew testWebviewDependencyContract' "$build_workflow" || die "npm fast lane does not execute the cheap dependency contract"
grep -Fq './gradlew testClasses integrationTestClasses' "$build_workflow" || die "Gradle fast lane does not compile unit/integration test sources"
# Scope the guard to each authoritative product job, not routing inputs.
for component in build test inspectCode verify; do
  docs_guard="$(awk -v job="$component" '
    $0 == "  " job ":" { in_job=1; next }
    in_job && /^  [A-Za-z0-9_-]+:$/ { exit }
    in_job && $0 == "      - name: Docs-only fast path" { in_step=1; next }
    in_step && /^      - name:/ { exit }
    in_step && /^        if:/ { print; exit }
  ' "$build_workflow")"
  grep -Fq "needs.headEvidence.outputs.docs_only == 'true'" <<<"$docs_guard" ||
    die "$component docs-only fast path must consume trusted head classification"
done
[ "$(grep -Fc 'needs.build.outputs.docs_only' "$build_workflow" || true)" = "0" ] || die "product validation must not use the serial Build docs-only output"

step_if() {
  local step_name="$1"
  awk -v wanted="$step_name" '
    $0 == "      - name: " wanted { found=1; next }
    found && /^        if:/ { print; exit }
    found && /^      - name:/ { exit }
  ' "$build_workflow"
}
build_plugin_if="$(step_if "Build plugin")"
[ -n "$build_plugin_if" ] || die "Build plugin has no step-level guard"
grep -Fq "env.SHARED_RUNTIME_PACKAGE == 'true'" <<<"$build_plugin_if" || die "Build omits shared package production"
grep -Fq "needs.headEvidence.outputs.docs_only != 'true'" <<<"$build_plugin_if" || die "Build plugin is not guarded by head-evidence docs-only classification"
grep -Fq "needs.headEvidence.outputs.metadata_replay != 'true'" <<<"$build_plugin_if" || die "Build plugin is not suppressed on metadata-only events"
if grep -Fq "needs.headEvidence.outputs.dependency_fast_lane != 'true'" <<<"$build_plugin_if"; then
  die "Build plugin/package evidence must remain mandatory in the dependency fast lane"
fi
for heavy_step in "Run Tests" "Qodana - Code Inspection" "Run Plugin Verification tasks"; do
  heavy_if="$(step_if "$heavy_step")"
  [ -n "$heavy_if" ] || die "$heavy_step has no step-level guard"
  grep -Fq "needs.headEvidence.outputs.docs_only != 'true'" <<<"$heavy_if" || die "$heavy_step is not guarded by trusted head-evidence docs-only output"
  grep -Fq "needs.headEvidence.outputs.metadata_replay != 'true'" <<<"$heavy_if" || die "$heavy_step is not suppressed on metadata-only events"
  grep -Fq "needs.headEvidence.outputs.dependency_fast_lane != 'true'" <<<"$heavy_if" || die "$heavy_step is not suppressed by trusted dependency fast-lane classification"
done

if grep -qi 'codecov' "$build_workflow"; then
  die "required Build workflow must not hide a non-authoritative external Codecov upload"
fi
squash_guard=".github/scripts/check-squash-message-safety.py"
[ -f "$squash_guard" ] || die "squash message safety guard is missing"
python3 "$squash_guard" --self-test >/dev/null || die "squash message safety guard fixtures failed"
grep -Fq 'types: [opened, synchronize, reopened, edited, ready_for_review]' "$build_workflow" || die "required Build workflow does not revalidate final-gate readiness and metadata edits"
grep -q '^  workflow_dispatch:$' "$build_workflow" || die "required Build workflow has no exact-SHA recovery trigger"
grep -q '^      target_sha:$' "$build_workflow" || die "required Build recovery trigger has no target_sha input"
[ ! -e .github/workflows/pr-metadata-safety.yml ] || die "standalone PR Metadata Safety workflow must stay deleted after graph consolidation"

# #695 staged independent metadata authority: retain the original required gate
# until native enforcement and composition-bound pending behavior are proven.
metadata_candidate=".github/workflows/pr-metadata-authority.yml"
[ -f "$metadata_candidate" ] || die "staged metadata authority workflow missing"
grep -Fxq 'name: Build' "$build_workflow" || die "canonical Build workflow name drifted"
if grep -q '^run-name:' "$build_workflow"; then die "canonical Build must retain stable workflow name"; fi
grep -Fxq '      - name: Product identity PR-${{ github.event.pull_request.number }} BR-${{ github.event.pull_request.base.ref }} BASE-${{ github.event.pull_request.base.sha }} HEAD-${{ github.event.pull_request.head.sha }} MERGE-${{ github.sha }} REPOS-${{ github.event.pull_request.base.repo.id }}-${{ github.event.pull_request.head.repo.id }} DRAFT-${{ github.event.pull_request.draft }} ACTION-${{ github.event.action }} ATTEMPT-${{ github.run_attempt }}' "$build_workflow" || die "canonical producer composition step identity drifted"
composition_step="$(awk '/^      - name: Product identity PR-/ { print; getline; print; getline; print; exit }' "$build_workflow")"
grep -Fxq '        if: ${{ github.event_name == '"'"'pull_request'"'"' && steps.metadata-replay.outputs.metadata_replay == '"'"'false'"'"' }}' <<<"$composition_step" || die "canonical product marker event guard drifted"
grep -Fxq '        run: echo "Canonical product composition identity recorded."' <<<"$composition_step" || die "canonical product marker execution drifted"
grep -Fq 'types: [opened, synchronize, reopened, edited, ready_for_review]' "$metadata_candidate" || die "staged metadata event coverage drifted"
grep -Fq '    name: PR Metadata Authority' "$metadata_candidate" || die "staged metadata authority name drifted"
grep -Fq 'ref: ${{ github.event.pull_request.head.sha }}' "$metadata_candidate" || die "staged metadata authority checkout identity drifted"
grep -Fq 'persist-credentials: false' "$metadata_candidate" || die "staged metadata authority retains credentials"
grep -Fq 'run: node .github/scripts/pr-metadata-authority.cjs' "$metadata_candidate" || die "staged metadata authority executable missing"
if grep -Eq '(^[[:space:]]+if:|:[[:space:]]*write|pull_request_target|workflow_dispatch|workflow_run)' "$metadata_candidate"; then
  die "staged metadata authority has conditional bypass, write permissions or unexpected event"
fi
node .github/scripts/pr-metadata-authority.cjs --self-test || die "staged metadata authority fixtures failed"
jq -e '([.required[].context] == ["Merge Gate"]) and ([.advisory[] | select(.context == "PR Metadata Authority" and .workflow == ".github/workflows/pr-metadata-authority.yml" and .job == "metadataAuthority")] | length == 1)' .github/merge-gate-policy.json >/dev/null || die "staged metadata authority must remain advisory until enforcement acceptance"

[ ! -e .github/workflows/dependency-review.yml ] || die "standalone Dependency Review workflow must stay deleted after graph consolidation"

metadata_job="$(awk '
  /^  metadataSafety:$/ { on=1; print; next }
  on && /^  [A-Za-z0-9_-]+:$/ { exit }
  on { print }
' "$build_workflow")"
[ -n "$metadata_job" ] || die "integrated PR Metadata Safety job could not be located"
grep -q '^    name: PR Metadata Safety$' <<<"$metadata_job" || die "PR Metadata Safety component name drifted"
grep -q 'Verify canonical squash metadata policy' <<<"$metadata_job" || die "PR Metadata Safety does not verify the checked-out canonical squash policy"
grep -Fq '.github/merge-gate-policy.json' <<<"$metadata_job" || die "PR Metadata Safety does not bind squash semantics to the canonical repository policy"
grep -Fq '.repository_settings.squash_merge_commit_title == "PR_TITLE"' <<<"$metadata_job" || die "PR Metadata Safety does not require canonical PR_TITLE squash titles"
grep -Fq '.repository_settings.squash_merge_commit_message == "BLANK"' <<<"$metadata_job" || die "PR Metadata Safety does not require canonical blank squash bodies"
if grep -Eq 'gh api|HARDENING_AUDIT_TOKEN|squash_merge_commit_title // empty|squash_merge_commit_message // empty' <<<"$metadata_job"; then
  die "PR Metadata Safety must not attempt privileged live repository-settings readback"
fi
grep -q 'Reject squash-title CI-skip directives' <<<"$metadata_job" || die "PR Metadata Safety does not reject unsafe squash titles"
grep -Fq 'PR_TITLE: ${{ github.event.pull_request.title }}' <<<"$metadata_job" || die "squash guard does not inspect PR title"
if grep -Fq 'PR_BODY:' <<<"$metadata_job"; then
  die "PR body must not be treated as squash commit-message authority"
fi
grep -q 'python3 .github/scripts/check-squash-message-safety.py' <<<"$metadata_job" || die "PR Metadata Safety does not invoke squash message safety guard"
jq -e '.repository_settings.squash_merge_commit_title == "PR_TITLE" and .repository_settings.squash_merge_commit_message == "BLANK"' .github/merge-gate-policy.json >/dev/null || die "canonical squash metadata policy must use PR_TITLE with a blank commit body"

dependency_submission_validation_job="$(awk '
  /^  dependencySubmissionValidation:$/ { on=1 }
  on && /^  dependencyReview:$/ { exit }
  on { print }
' "$build_workflow")"
[ -n "$dependency_submission_validation_job" ] || die "Dependency submission PR validation job could not be located"
grep -q '^    name: Dependency submission PR validation$' <<<"$dependency_submission_validation_job" || die "Dependency submission PR validation component name drifted"
grep -Fq '      contents: read' <<<"$dependency_submission_validation_job" || die "Dependency submission PR validation lost contents:read"
grep -Fq '      pull-requests: read' <<<"$dependency_submission_validation_job" || die "Dependency submission PR validation lost pull-requests:read"
if grep -Eq '^      [A-Za-z0-9_-]+: write([[:space:]]|$)' <<<"$dependency_submission_validation_job"; then
  die "Dependency submission PR validation gained write authority"
fi
grep -Fq 'dependency-graph: generate-and-upload' <<<"$dependency_submission_validation_job" || die "Dependency submission PR validation is not in generate-and-upload mode"
if grep -Fq 'dependency-graph: generate-and-submit' <<<"$dependency_submission_validation_job"; then
  die "Dependency submission PR validation must never submit"
fi
grep -Fq 'persist-credentials: false' <<<"$dependency_submission_validation_job" || die "Dependency submission PR validation persists checkout credentials"

dependency_job="$(awk '
  /^  dependencyReview:$/ { on=1 }
  on && /^  mergeGate:$/ { exit }
  on { print }
' "$build_workflow")"
[ -n "$dependency_job" ] || die "integrated Dependency Review job could not be located"
grep -q '^    name: Dependency Review$' <<<"$dependency_job" || die "Dependency Review component name drifted"
immutable_action_pin 'actions/dependency-review-action' 1 /dev/stdin <<<"$dependency_job" >/dev/null || die "Dependency Review must use exactly one immutable action pin"
grep -q 'fail-on-severity: moderate' <<<"$dependency_job" || die "Dependency Review severity gate drifted"

merge_gate_job="$(awk '
  /^  mergeGate:$/ { on=1 }
  on { print }
' "$build_workflow")"
[ -n "$merge_gate_job" ] || die "Merge Gate job could not be located"
grep -q '^    name: Merge Gate$' <<<"$merge_gate_job" || die "Merge Gate required context name drifted"
grep -Fq 'needs: [ headEvidence, build, test, inspectCode, verify, metadataSafety, dependencySubmissionValidation, dependencyReview, nativeEvidence, starterEvidence ]' <<<"$merge_gate_job" || die "Merge Gate component dependency set drifted"
grep -Fq 'if: ${{ always() }}' <<<"$merge_gate_job" || die "Merge Gate does not use always()"
grep -Fq 'needs.build.result' <<<"$merge_gate_job" || die "Merge Gate does not inspect Build result"
grep -Fq 'needs.test.result' <<<"$merge_gate_job" || die "Merge Gate does not inspect Test result"
grep -Fq 'needs.inspectCode.result' <<<"$merge_gate_job" || die "Merge Gate does not inspect Inspect code result"
grep -Fq 'needs.verify.result' <<<"$merge_gate_job" || die "Merge Gate does not inspect Verify plugin result"
grep -Fq 'needs.metadataSafety.result' <<<"$merge_gate_job" || die "Merge Gate does not inspect PR Metadata Safety result"
grep -Fq 'needs.dependencySubmissionValidation.result' <<<"$merge_gate_job" || die "Merge Gate does not inspect Dependency submission PR validation result"
grep -Fq 'needs.dependencyReview.result' <<<"$merge_gate_job" || die "Merge Gate does not inspect Dependency Review result"
for proof in nativeEvidence starterEvidence; do
  grep -Fq "needs.$proof.result" <<<"$merge_gate_job" || die "Merge Gate does not inspect $proof"
done
grep -Fq 'needs.headEvidence.result' <<<"$merge_gate_job" || die "Merge Gate does not verify head router"
grep -Fq 'if [ "$result" != "$expected" ]; then' <<<"$merge_gate_job" || die "Merge Gate does not verify conditional job result"
grep -Fq 'REUSE_PRODUCT_EVIDENCE: ${{ needs.headEvidence.outputs.reuse_product_evidence }}' <<<"$merge_gate_job" || die "Merge Gate does not bind product result expectations to replacement-evidence proof"
grep -Fq 'PRIOR_HEAD_SHA: ${{ needs.headEvidence.outputs.prior_head_sha }}' <<<"$merge_gate_job" || die "Merge Gate does not bind prior evidence HEAD"
grep -Fq 'PRIOR_RUN_ID: ${{ needs.headEvidence.outputs.prior_run_id }}' <<<"$merge_gate_job" || die "Merge Gate does not bind prior evidence run"
grep -Fq 'product_expected=skipped' <<<"$merge_gate_job" || die "Merge Gate does not require skipped product jobs for proven replacement reuse"
grep -Fq 'product_expected=success' <<<"$merge_gate_job" || die "Merge Gate does not require successful product jobs without replacement reuse"
grep -Fq 'if [ "$result" != "$product_expected" ]; then' <<<"$merge_gate_job" || die "Merge Gate does not enforce product result against replacement reuse state"
grep -Fq 'if [ "$PR_METADATA_SAFETY_RESULT" != "success" ]; then' <<<"$merge_gate_job" || die "Merge Gate no longer keeps PR Metadata Safety fail-closed"
grep -Fq 'if [ "$DEPENDENCY_SUBMISSION_VALIDATION_RESULT" != "success" ]; then' <<<"$merge_gate_job" || die "Merge Gate no longer keeps Dependency submission PR validation fail-closed"
grep -Fq '[[ "$PRIOR_HEAD_SHA" =~ ^[0-9a-f]{40}$ && "$PRIOR_RUN_ID" =~ ^[1-9][0-9]*$ ]]' <<<"$merge_gate_job" || die "Merge Gate does not require exact prior evidence identity"
grep -Fq '[ "$failed" -eq 0 ]' <<<"$merge_gate_job" || die "Merge Gate does not enforce aggregate failure state"
grep -Fq "github.event_name == 'workflow_dispatch' && inputs.target_sha" "$build_workflow" || die "required Build workflow does not checkout the requested recovery SHA"
assert_recovery_target_validation "$build_workflow" "required Build workflow"

hardening_workflow=".github/workflows/hardening-audit.yml"
grep -q '^  workflow_dispatch:$' "$hardening_workflow" || die "hardening audit has no manual recovery trigger"
grep -q '^      target_sha:$' "$hardening_workflow" || die "hardening recovery trigger has no target_sha input"
grep -q 'Verify squash message guard fixtures' "$hardening_workflow" || die "hardening audit does not execute squash guard fixtures"
grep -q 'check-squash-message-safety.py --self-test' "$hardening_workflow" || die "hardening audit does not enforce squash guard negative controls"
grep -Fq "github.event_name == 'workflow_dispatch' && inputs.target_sha" "$hardening_workflow" || die "hardening audit does not checkout the requested recovery SHA"
assert_recovery_target_validation "$hardening_workflow" "hardening audit"

for hardening_path in \
  ".github/**" \
  "gradle/**" \
  "gradle.properties" \
  "build.gradle.kts" \
  "settings.gradle.kts" \
  ".nvmrc" \
  "webview/package.json" \
  "webview/package-lock.json" \
  ".run/**" \
  "GOVERNANCE.md" \
  "docs/architecture/**" \
  "docs/release/**"; do
  grep -Fq -- "- '$hardening_path'" "$hardening_workflow" || die "hardening audit PR scope is missing $hardening_path"
done
if grep -Fq -- "- 'src/**'" "$hardening_workflow"; then
  die "hardening audit must not return to every product-source PR"
fi

test_job="$(awk '
  /^  test:$/ { on=1 }
  on && /^  inspectCode:$/ { exit }
  on { print }
' "$build_workflow")"
[ -n "$test_job" ] || die "Test component could not be located"
coverage_count="$(grep -c '^[[:space:]]*- name: Upload Kover Coverage Report$' <<<"$test_job" || true)"
[ "$coverage_count" = "1" ] || die "Test component must contain exactly one Kover coverage artifact step"
coverage_block="$(awk '
  /^[[:space:]]*- name: Upload Kover Coverage Report$/ { on=1; start=NR }
  on && NR > start && /^      - name:/ { exit }
  on { print }
' <<<"$test_job")"
grep -q 'uses: actions/upload-artifact@' <<<"$coverage_block" || die "Kover coverage evidence is not uploaded as a GitHub artifact"
grep -q 'name: kover-coverage' <<<"$coverage_block" || die "Kover coverage artifact name is missing"
grep -Fq 'path: ${{ github.workspace }}/build/reports/kover/report.xml' <<<"$coverage_block" || die "Kover coverage artifact path is not the verified XML report"
grep -q 'if-no-files-found: error' <<<"$coverage_block" || die "Kover coverage artifact does not fail closed when the report is missing"
coverage_if="$(grep -E '^[[:space:]]*if:' <<<"$coverage_block" | sed -E 's/^[[:space:]]+//' || true)"
expected_coverage_if='if: ${{ needs.headEvidence.outputs.metadata_replay != '"'"'true'"'"' && needs.headEvidence.outputs.docs_only != '"'"'true'"'"' && needs.headEvidence.outputs.dependency_fast_lane != '"'"'true'"'"' && (github.event_name != '"'"'pull_request'"'"' || github.event.action != '"'"'ready_for_review'"'"' || steps.fast-evidence.outputs.reuse != '"'"'true'"'"') }}'
[ "$coverage_if" = "$expected_coverage_if" ] || die "Kover coverage artifact may only be suppressed by trusted docs-only/dependency-fast-lane scope or exact-SHA ready-for-review evidence reuse"
if grep -q 'continue-on-error:[[:space:]]*true' <<<"$coverage_block"; then
  die "Kover coverage artifact upload must not continue on error"
fi

dependabot=".github/dependabot.yml"
gradle_block="$(awk '/package-ecosystem: "gradle"/{on=1} /package-ecosystem: "npm"/{on=0} on' "$dependabot")"
npm_block="$(awk '/package-ecosystem: "npm"/{on=1} /package-ecosystem: "github-actions"/{on=0} on' "$dependabot")"
actions_block="$(awk '/package-ecosystem: "github-actions"/{on=1} on' "$dependabot")"

if grep -q 'groups:' <<<"$gradle_block"; then
  die "Gradle updates must remain individually reviewable"
fi
grep -q 'npm-low-risk-dev-minor-and-patch:' <<<"$npm_block" || die "bounded npm routine-update group is missing"
grep -q 'applies-to: version-updates' <<<"$npm_block" || die "npm routine group is not limited to version updates"
grep -q 'dependency-type: development' <<<"$npm_block" || die "npm routine group is not limited to development dependencies"
grep -Fq -- '- "@types/*"' <<<"$npm_block" || die "npm routine group is missing @types/*"
if jq -e '.devDependencies | has("jsdom")' webview/package.json >/dev/null; then
  grep -Fq -- '- "jsdom"' <<<"$npm_block" || die "npm routine group is missing declared jsdom"
elif grep -Fq -- '- "jsdom"' <<<"$npm_block"; then
  die "npm routine group still targets removed jsdom"
fi
if grep -Fq -- '- "*"' <<<"$npm_block"; then
  die "npm routine group must not wildcard all editor/renderer/toolchain dependencies"
fi
for level in minor patch; do
  grep -Fq -- "- \"$level\"" <<<"$npm_block" || die "npm routine group is missing $level update type"
done

grep -q 'github-actions-minor-and-patch:' <<<"$actions_block" || die "GitHub Actions routine-update group is missing"
grep -q 'applies-to: version-updates' <<<"$actions_block" || die "GitHub Actions group is not limited to version updates"
for level in minor patch; do
  grep -Fq -- "- \"$level\"" <<<"$actions_block" || die "GitHub Actions group is missing $level update type"
done

jq -e '.advisory[] | select(.context == "Hardening audit") | (.workflow == ".github/workflows/hardening-audit.yml" and .job == "audit" and (.reason | contains("path-scoped")))' \
  .github/merge-gate-policy.json >/dev/null || die "Hardening audit advisory path-scope rationale is missing"

if grep -q 'MarkFlow-private' docs/release/recovery.md; then
  die "release recovery still references the retired private repository name"
fi
grep -q '#139 and #141 are completed' docs/architecture/README.md || die "architecture index does not record completed reset/reconciliation gates"
if grep -Eq '^\| .*`TEMPORARY`' docs/architecture/leap-migration-inventory.md; then
  die "#141 migration inventory still contains an unresolved TEMPORARY production row"
fi
grep -q '^## Dependency update governance$' GOVERNANCE.md || die "dependency update governance contract is missing"
grep -q 'squash commit title from the PR title and leave the squash commit body blank' GOVERNANCE.md || die "squash message safety governance is missing"
grep -q 'If a default-branch workflow is ever suppressed before a run exists' GOVERNANCE.md || die "missing default-branch suppression recovery governance"
grep -q 'treat the original missing run as an audit anomaly rather than as PASS' GOVERNANCE.md || die "missing fail-closed audit-anomaly governance"

echo "repository hardening contract checks passed"
