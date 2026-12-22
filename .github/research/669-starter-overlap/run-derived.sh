#!/usr/bin/env bash
# Exact stable Starter Driver shard step at main a92022c.
# SHA256 of original step body: dd4a3b269f7173cb5999dcbbee59f6f512f3b0c06389ecd5a784bb0fbdf61511
set -euo pipefail
python3 .github/scripts/check-starter-driver-diagnostics.py --self-test

pass_dir="build/e2e-evidence/$STARTER_SHARD"
marker="$RUNNER_TEMP/markflow-starter-$STARTER_SHARD-start"
rm -rf "$pass_dir" build/test-results/integrationTest build/reports/tests/integrationTest
mkdir -p "$pass_dir"
# Retain existing per-case phase heartbeats in normal PR artifacts as
# well as diagnostic runs; no polling or additional IDE work.
if [ "$STARTER_SHARD" = derived-content ]; then
  export MARKFLOW_DIFFERENTIAL_PROGRESS_FILE="$pass_dir/manifest-progress.tsv"
fi
touch "$marker"

IFS='|' read -r -a suites <<< "$STARTER_SUITES"
diagnostic_count=0
[[ "$SOURCE_ANCHOR_FOUR_CASE_CAPTURE" == "true" ]] && diagnostic_count=$((diagnostic_count + 1))
[[ "$SOURCE_OWNERSHIP_DIAGNOSTIC" == "true" ]] && diagnostic_count=$((diagnostic_count + 1))
[[ "$SOURCE_RANGE_CAPTURE_DIAGNOSTIC" == "true" ]] && diagnostic_count=$((diagnostic_count + 1))
if (( diagnostic_count > 1 )); then
  echo "::error::#353/#497/#498 targeted diagnostic modes are mutually exclusive"
  exit 1
fi
gradle_args=(
  integrationTest
  -x buildPlugin
  -PplatformVersion="$STARTER_PLATFORM_VERSION"
  -PstarterPackagedPlugin=true
  --stacktrace
)
if [[ "$SOURCE_ANCHOR_FOUR_CASE_CAPTURE" == "true" && "$STARTER_SHARD" == "derived-content" ]]; then
  # Diagnostic only: the default PR/CI suite and full 89-case
  # acceptance contract are unchanged. Select only the four reviewed
  # source-anchor gaps, using the already-supported Gradle property.
  suites=(com.algorist.markflow.e2e.MarkFlowStarterDifferentialManifestTest)
  STARTER_SUITES="${suites[0]}"
  gradle_args+=(
    -PdifferentialContract=capture
    "-PdifferentialCaseIds=md-blockquote,md-task-list,md-table-basic,md-autolink"
  )
  printf '%s\n' \
    'schema=markflow-353-source-anchor-four-case-capture/v1' \
    "source_head=$STARTER_SOURCE_SHA" \
    'case_ids=md-blockquote,md-task-list,md-table-basic,md-autolink' \
    'mode=CAPTURED_UNVERIFIED_NOT_89_CASE_ACCEPTANCE' \
    > "$pass_dir/source-anchor-capture.txt"
  echo "::notice::#353 targeted four-case capture; independent paired review still required"
fi
if [[ "$SOURCE_OWNERSHIP_DIAGNOSTIC" == "true" && "$STARTER_SHARD" == "derived-content" ]]; then
  # #497 evidence-only probe for the exact pinned IDEA 2026.3 runtime.
  # This does not apply #353 source-anchor acceptance assertions and
  # must never substitute for the 89-case acceptance workflow.
  suites=(com.algorist.markflow.e2e.MarkFlowStarterDifferentialManifestTest)
  STARTER_SUITES="${suites[0]}"
  ownership_case_ids='md-atx-headings-h1-h6,md-paragraph,md-unordered-list,md-ordered-list,md-nested-list,md-task-list,md-blockquote,md-table-basic,md-autolink,md-fenced-backtick'
  gradle_args+=(
    -PdifferentialContract=capture
    -PdifferentialSourceOwnershipDiagnostic=true
    "-PdifferentialCaseIds=$ownership_case_ids"
  )
  printf '%s\n' \
    'schema=markflow-497-source-ownership-diagnostic/v1' \
    "source_head=$STARTER_SOURCE_SHA" \
    'platform_release=2026.3' \
    'platform_build=263.7307.200' \
    'intellij_source_tag=idea/263.7307.200' \
    'intellij_source_commit=c91871ae2864649d952825cff72569e3db0e7ac6' \
    "case_ids=$ownership_case_ids" \
    'mode=EVIDENCE_ONLY_NOT_ACCEPTANCE' \
    > "$pass_dir/source-ownership-diagnostic.txt"
  echo "::notice::#497 pinned-runtime source-ownership diagnostic; no acceptance verdict"
fi
if [[ "$SOURCE_RANGE_CAPTURE_DIAGNOSTIC" == "true" && "$STARTER_SHARD" == "derived-content" ]]; then
  # #498 bounded candidate: source identity is an exact logical source range.
  # This bypasses Preview scrollToLine's visual-line coordinate contract and
  # validates source-equivalent md-src-pos ownership cohorts only.
  suites=(com.algorist.markflow.e2e.MarkFlowStarterDifferentialManifestTest)
  STARTER_SUITES="${suites[0]}"
  source_range_case_ids='md-atx-headings-h1-h6,md-paragraph,md-unordered-list,md-ordered-list,md-nested-list,md-task-list,md-blockquote,md-table-basic,md-autolink,md-fenced-backtick'
  gradle_args+=(
    -PdifferentialContract=capture
    -PdifferentialSourceRangeCaptureDiagnostic=true
    "-PdifferentialCaseIds=$source_range_case_ids"
  )
  printf '%s\n' \
    'schema=markflow-498-source-range-capture-diagnostic/v1' \
    "source_head=$STARTER_SOURCE_SHA" \
    "case_ids=$source_range_case_ids" \
    'ownership=EXACT_LOGICAL_RANGE_SOURCE_EQUIVALENT_COHORT' \
    'whole_document_scroll_proof=OUT_OF_SCOPE' \
    'mode=EVIDENCE_ONLY_NOT_ACCEPTANCE' \
    > "$pass_dir/source-range-capture-diagnostic.txt"
  echo "::notice::#498 exact logical source-range capture diagnostic; no acceptance verdict"
fi
diagnostics_args=()
for suite in "${suites[@]}"; do
  gradle_args+=(--tests "$suite")
  diagnostics_args+=(--required-suite "$suite")
done

if [ -n "$TARGETED_CASE_IDS" ]; then
  gradle_args+=("-PdifferentialContract=capture" "-PdifferentialCaseIds=$TARGETED_CASE_IDS")
fi

test_status=0
set +e
timeout --signal=TERM --kill-after=30s 24m ./gradlew "${gradle_args[@]}"
test_status=$?
set -e

if [ -d build/test-results/integrationTest ]; then
  cp -R build/test-results/integrationTest "$pass_dir/test-results"
fi
if [ -d build/reports/tests/integrationTest ]; then
  cp -R build/reports/tests/integrationTest "$pass_dir/test-report"
fi

while IFS= read -r -d '' log; do
  log_dir="$(dirname "$log")"
  relative="${log_dir#./}"
  destination="$pass_dir/logs/$relative"
  mkdir -p "$(dirname "$destination")"
  rm -rf "$destination"
  cp -R "$log_dir" "$destination"
done < <(
  find out/ide-tests build/idea-sandbox .intellijPlatform/sandbox \
    -type f -name idea.log -newer "$marker" -print0 2>/dev/null || true
)

diagnostics_status=0
set +e
python3 .github/scripts/check-starter-driver-diagnostics.py \
  --root "$pass_dir" \
  --output "$pass_dir/diagnostics.json" \
  "${diagnostics_args[@]}"
diagnostics_status=$?
set -e

actual_digest="$(sha256sum "$E2E_PLUGIN_PATH" | awk '{print $1}')"
[ "$actual_digest" = "$E2E_PLUGIN_SHA256" ] || {
  echo "::error::Starter shard mutated the packaged plugin artifact"
  exit 1
}
cp build/e2e-package/manifest.txt "$pass_dir/package-manifest.txt"
printf 'shard=%s\nsuites=%s\n' "$STARTER_SHARD" "$STARTER_SUITES" > "$pass_dir/shard.txt"

if [ "$test_status" -ne 0 ]; then
  echo "Starter/Driver shard $STARTER_SHARD failed with status $test_status" >&2
  exit "$test_status"
fi
if [ "$diagnostics_status" -ne 0 ]; then
  echo "Starter/Driver shard $STARTER_SHARD diagnostics failed" >&2
  exit "$diagnostics_status"
fi

if [ -n "$TARGETED_CASE_IDS" ]; then
  jq -e --arg sha "$STARTER_SOURCE_SHA" --argjson count "$TARGETED_CASE_COUNT" '
    .schema == "markflow-stage-d-capture/v1" and
    .source_head == $sha and
    .expanded_cases == 89 and
    .selected_cases == $count and
    .captured_unverified == $count and
    .capture_failed == 0 and
    .not_executed == (89 - $count) and
    .candidate_structural_failure_count == 0 and
    .capture_contract == "capture" and
    .full_differential_acceptance == false and
    .release_eligible == false
  ' "$pass_dir/differential-manifest/summary.json" >/dev/null || {
    echo "::error::Targeted Starter differential selection was not completely executed"
    exit 1
  }
fi
if [ "$TARGETED_MODE" = "targeted" ]; then
  printf 'status=TARGETED_E2E_PASS\nsource_sha=%s\nrun_id=%s\nrun_attempt=%s\nshard=%s\nsuites=%s\ncase_ids=%s\ncase_count=%s\nplugin_sha256=%s\n'               "$STARTER_SOURCE_SHA" "$GITHUB_RUN_ID" "$GITHUB_RUN_ATTEMPT"               "$STARTER_SHARD" "$STARTER_SUITES" "$TARGETED_CASE_IDS"               "$TARGETED_CASE_COUNT" "$E2E_PLUGIN_SHA256" > "$pass_dir/targeted-result.txt"
fi
