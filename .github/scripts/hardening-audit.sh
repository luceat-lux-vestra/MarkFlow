#!/usr/bin/env bash
# Read-only repository hardening and merge-gate drift audit.
# Live checks require an explicitly designated repository-administration credential;
# omitted privileged fields are unavailable state, never safe defaults.
set -euo pipefail

ROOT="."
POLICY=""
MODE="report"
ONLY=""
NETWORK=1
RULESET_FIXTURE=""

die() { echo "hardening-audit: $*" >&2; exit 2; }
while [ $# -gt 0 ]; do
  case "$1" in
    --root) ROOT="${2:-}"; shift 2 ;;
    --policy) POLICY="${2:-}"; shift 2 ;;
    --mode) MODE="${2:-}"; shift 2 ;;
    --only) ONLY="${2:-}"; shift 2 ;;
    --no-network) NETWORK=0; shift ;;
    --ruleset-fixture) RULESET_FIXTURE="${2:-}"; shift 2 ;;
    -h|--help) sed -n '2,8p' "$0"; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done
case "$MODE" in gate|report) ;; *) die "invalid --mode: $MODE" ;; esac
[ -d "$ROOT" ] || die "root directory not found: $ROOT"
[ -n "$POLICY" ] || POLICY="$ROOT/.github/merge-gate-policy.json"
[ -f "$POLICY" ] || die "merge gate policy not found: $POLICY"
[ -z "$RULESET_FIXTURE" ] || [ -f "$RULESET_FIXTURE" ] || die "ruleset fixture not found: $RULESET_FIXTURE"
command -v jq >/dev/null 2>&1 || die "jq is required"
jq -e . "$POLICY" >/dev/null 2>&1 || die "merge gate policy is not valid JSON: $POLICY"
WORKFLOW_DIR="$ROOT/.github/workflows"
[ -d "$WORKFLOW_DIR" ] || die "workflow directory not found: $WORKFLOW_DIR"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

FINDINGS=0
finding() { FINDINGS=$((FINDINGS + 1)); echo "FINDING [$1] $2"; }
info() { echo "  ok    [$1] $2"; }
workflow_files() { find "$WORKFLOW_DIR" -type f \( -name '*.yml' -o -name '*.yaml' \) -print | sort; }

# These probes cover the conventional workflow syntax used by this repository and fail closed.
job_block() {
  awk -v job="$2" '
    /^jobs:[[:space:]]*$/ { in_jobs=1; next }
    in_jobs && $0 ~ /^[^[:space:]#]/ { exit }
    in_jobs && $0 ~ ("^  " job ":[[:space:]]*$") { capture=1; print; next }
    capture && $0 ~ /^  [A-Za-z0-9_-]+:[[:space:]]*$/ { exit }
    capture { print }
  ' "$1"
}
job_exists() { [ -n "$(job_block "$1" "$2")" ]; }
job_field() {
  job_block "$1" "$2" | awk -v field="$3" '$0 ~ ("^    " field ":[[:space:]]*") { line=$0; sub("^    " field ":[[:space:]]*", "", line) } END { if (line != "") print line }'
}
unquote() {
  local value="$1"
  value="${value%\"}"; value="${value#\"}"; value="${value%\'}"; value="${value#\'}"
  printf '%s' "$value"
}
on_block() {
  awk '/^on:[[:space:]]*$/ { in_on=1; print; next } in_on && $0 ~ /^[^[:space:]#]/ { exit } in_on { print }' "$1"
}

policy_array_has_unique_contexts() {
  jq -e --arg path "$1" '((getpath(($path | split("."))) // []) | map(.context) | length) == ((getpath(($path | split("."))) // []) | map(.context) | unique | length)' "$POLICY" >/dev/null
}

check_policy_shape() {
  local clean=1 class other context workflow job wf jobname staged_count required_count component_count aggregate_workflow

  for class in required staged_required advisory release_only merge_gate_components conditional_evidence; do
    if ! jq -e --arg class "$class" '.[$class] | type == "array"' "$POLICY" >/dev/null; then
      finding policy_shape "policy field '$class' is not an array"; clean=0
    elif ! policy_array_has_unique_contexts "$class"; then
      finding policy_shape "policy field '$class' contains duplicate contexts"; clean=0
    fi
  done

  for class in required staged_required advisory release_only; do
    while IFS= read -r context; do
      [ -n "$context" ] || continue
      for other in required staged_required advisory release_only; do
        [ "$class" = "$other" ] && continue
        if jq -e --arg other "$other" --arg context "$context" '.[$other][]?.context == $context' "$POLICY" >/dev/null; then
          finding policy_shape "context '$context' appears in both '$class' and '$other' classifications"; clean=0
        fi
      done
      if jq -e --arg context "$context" '.merge_gate_components[]?.context == $context' "$POLICY" >/dev/null; then
        finding policy_shape "context '$context' appears both as a policy classification and as a merge-gate component"; clean=0
      fi
    done < <(jq -r --arg class "$class" '.[$class][]?.context // empty' "$POLICY")
  done

  required_count="$(jq '.required | length' "$POLICY")"
  [ "$required_count" -eq 1 ] || { finding policy_shape "policy must declare exactly one live required context"; clean=0; }
  jq -e '.required[0].context == "Merge Gate"' "$POLICY" >/dev/null || { finding policy_shape "the sole live required context must be 'Merge Gate'"; clean=0; }
  jq -e '.strict_required_status_checks_policy | type == "boolean"' "$POLICY" >/dev/null || { finding policy_shape "strict_required_status_checks_policy must be an explicit boolean"; clean=0; }

  if ! jq -e '
    (.conditional_evidence | length == 2)
    and (.conditional_evidence | map(.job) == ["nativeEvidence","starterEvidence"])
    and (.conditional_evidence | map(.route_output) == ["run_native","run_starter"])
    and (.conditional_evidence | map(.callee) == [".github/workflows/native-runtime-evidence.yml",".github/workflows/starter-driver-e2e.yml"])
  ' "$POLICY" >/dev/null; then
    finding policy_shape "conditional Native/Starter proof definitions drifted"; clean=0
  fi

  component_count="$(jq '.merge_gate_components | length' "$POLICY")"
  [ "$component_count" -eq 7 ] || { finding policy_shape "Merge Gate must declare exactly seven authoritative components"; clean=0; }
  if ! jq -e '
    (.merge_gate_components | map(.context) | sort) ==
    (["Build","Test","Inspect code","Verify plugin","PR Metadata Safety","Dependency submission PR validation","Dependency Review"] | sort)
  ' "$POLICY" >/dev/null; then
    finding policy_shape "Merge Gate authoritative component set drifted"; clean=0
  fi

  aggregate_workflow="$(jq -r '.required[0].workflow // empty' "$POLICY")"
  while IFS=$'\t' read -r context workflow job; do
    [ -n "$context" ] || continue
    [ "$workflow" = "$aggregate_workflow" ] || { finding policy_shape "Merge Gate component '$context' is not in the aggregate workflow"; clean=0; }
    wf="$ROOT/$workflow"
    if [ ! -f "$wf" ]; then finding policy_shape "Merge Gate component '$context' names missing workflow '$workflow'"; clean=0; continue; fi
    if ! job_exists "$wf" "$job"; then finding policy_shape "Merge Gate component '$context' names missing job '$job'"; clean=0; continue; fi
    jobname="$(unquote "$(job_field "$wf" "$job" name)")"
    [ "$jobname" = "$context" ] || { finding policy_shape "Merge Gate component '$context' does not match job '$job' name '$jobname'"; clean=0; }
  done < <(jq -r '.merge_gate_components[] | [.context, .workflow, .job] | @tsv' "$POLICY")

  hardening_advisory_count="$(jq '.advisory | map(select(.context == "Hardening audit" and .workflow == ".github/workflows/hardening-audit.yml" and .job == "audit")) | length' "$POLICY")"
  [ "$hardening_advisory_count" -eq 1 ] || { finding policy_shape "Hardening audit must remain exactly one advisory producer"; clean=0; }
  if jq -e '.staged_required[]? | select(.context == "Hardening audit")' "$POLICY" >/dev/null; then
    finding policy_shape "path-scoped Hardening audit must not remain staged_required"; clean=0
  fi
  hardening_workflow="$(jq -r '.advisory[] | select(.context == "Hardening audit") | .workflow' "$POLICY")"
  hardening_job="$(jq -r '.advisory[] | select(.context == "Hardening audit") | .job' "$POLICY")"
  wf="$ROOT/$hardening_workflow"
  if [ ! -f "$wf" ]; then
    finding policy_shape "Hardening audit advisory producer names missing workflow '$hardening_workflow'"; clean=0
  elif ! job_exists "$wf" "$hardening_job"; then
    finding policy_shape "Hardening audit advisory producer names missing job '$hardening_job'"; clean=0
  else
    jobname="$(unquote "$(job_field "$wf" "$hardening_job" name)")"
    [ "$jobname" = "Hardening audit" ] || { finding policy_shape "Hardening audit advisory producer does not emit the canonical context"; clean=0; }
  fi

  if ! jq -e '
    .repository_settings
    | type == "object"
      and (.allow_squash_merge == true)
      and (.allow_merge_commit == false)
      and (.allow_rebase_merge == false)
      and (.squash_merge_commit_title == "PR_TITLE")
      and (.squash_merge_commit_message == "BLANK")
  ' "$POLICY" >/dev/null; then
    finding policy_shape "repository squash metadata policy must be PR_TITLE with a blank commit body"; clean=0
  fi

  if ! jq -e '
    .security_settings
    | type == "object"
      and (.visibility == "public")
      and (.dependency_graph == "enabled")
      and (.dependabot_alerts == "enabled")
      and (.dependabot_security_updates == "enabled")
      and (.secret_scanning == "enabled")
      and (.secret_scanning_push_protection == "enabled")
      and (.private_vulnerability_reporting == "enabled")
      and (.actions_default_workflow_permissions == "read")
      and (.actions_can_approve_pull_request_reviews == false)
      and (.codeql.authority == "advanced_setup")
      and (.codeql.workflow | type == "string" and length > 0)
      and (.codeql.languages | type == "array" and length > 0)
      and (.codeql.default_setup_state == "not-configured")
  ' "$POLICY" >/dev/null; then
    finding policy_shape "security_settings declaration is incomplete or unsupported"; clean=0
  fi

  if ! jq -e '
    (.release_ruleset_name == "publication tags")
    and (.release_ruleset_ref_pattern == "refs/tags/v*")
    and (.release_ruleset_required_rule_types == ["deletion","update"])
  ' "$POLICY" >/dev/null; then
    finding policy_shape "publication-tag ruleset declaration is incomplete or unsupported"; clean=0
  fi

  if ! jq -e '
    (.actions_event_policies.expected_active_ids == [])
    and (.actions_event_policies.retired | type == "array")
    and (.actions_event_policies.retired | length == 1)
    and (.actions_event_policies.retired[0].id == 5152)
    and (.actions_event_policies.retired[0].former_workflow == ".github/workflows/failure-triage.yml")
  ' "$POLICY" >/dev/null; then
    finding policy_shape "Actions event-policy retirement declaration is incomplete or unsupported"; clean=0
  fi
  if [ -e "$ROOT/.github/workflows/failure-triage.yml" ]; then
    finding policy_shape "retired failure-triage.yml unexpectedly exists"; clean=0
  fi

  [ "$clean" -eq 1 ] && info policy_shape "single required Merge Gate and its seven authoritative components are internally consistent"
  return 0
}

job_is_substantive() {
  local block="$1"
  printf '%s\n' "$block" | grep -qE '^    steps:[[:space:]]*$' || return 1
  printf '%s\n' "$block" | grep -qE '^        uses:[[:space:]]*[^[:space:]#]+' && return 0
  printf '%s\n' "$block" | grep -E '^        run:[[:space:]]*' | sed -E 's/^        run:[[:space:]]*//' | grep -qvE '^(echo|printf)([[:space:]]|$)|^true$|^exit[[:space:]]+0$|^:$'
}

check_policy_producers() {
  local context workflow job trigger wf jobname block cond ontext clean needs actual_needs expected_needs
  local component_context component_workflow component_job component_block component_name component_cond expected_component_cond

  context="$(jq -r '.required[0].context // empty' "$POLICY")"
  workflow="$(jq -r '.required[0].workflow // empty' "$POLICY")"
  job="$(jq -r '.required[0].job // empty' "$POLICY")"
  trigger="$(jq -r '.required[0].trigger // "pull_request"' "$POLICY")"
  [ -n "$context" ] || { finding policy_producers "the policy declares no required context"; return 0; }

  wf="$ROOT/$workflow"
  clean=1
  if [ ! -f "$wf" ]; then
    finding policy_producers "required context '$context' names missing workflow '$workflow'"
    return 0
  fi
  if ! job_exists "$wf" "$job"; then
    finding policy_producers "required context '$context' names missing job '$job'"
    return 0
  fi

  block="$(job_block "$wf" "$job")"
  jobname="$(unquote "$(job_field "$wf" "$job" name)")"
  if [ -z "$jobname" ]; then
    finding policy_producers "job '$job' has no explicit name"; clean=0
  elif [ "$jobname" != "$context" ]; then
    finding policy_producers "required context '$context' does not match job '$job' name '$jobname'"; clean=0
  fi

  cond="$(printf '%s\n' "$block" | grep -m1 -E '^    if:' || true)"
  if [ "$cond" != '    if: ${{ always() }}' ]; then
    finding policy_producers "Merge Gate must use job-level always() condition"; clean=0
  fi
  if printf '%s\n' "$block" | grep -qE '^    continue-on-error:[[:space:]]*true[[:space:]]*$'; then
    finding policy_producers "Merge Gate must not continue on error"; clean=0
  fi
  if ! job_is_substantive "$block"; then
    finding policy_producers "required context '$context' is produced by a fake or no-op job"; clean=0
  fi

  case "$trigger" in
    pull_request) ;;
    pull_request_target)
      finding policy_producers "required context '$context' uses privileged pull_request_target; required PR gates must use pull_request"; clean=0
      ;;
    *) finding policy_producers "required context '$context' declares unsupported PR trigger '$trigger'"; clean=0 ;;
  esac

  ontext="$(on_block "$wf")"
  if ! printf '%s\n' "$ontext" | grep -qE "^[[:space:]]*$trigger:?[[:space:]]*($|#)"; then
    finding policy_producers "required context '$context' workflow is not triggered by $trigger"; clean=0
  fi
  if printf '%s\n' "$ontext" | grep -qE '^[[:space:]]+paths(-ignore)?:'; then
    finding policy_producers "required workflow '$workflow' filters $trigger by path"; clean=0
  fi

  needs="$(job_field "$wf" "$job" needs)"
  actual_needs="$(printf '%s' "$needs" | tr -d ' []')"
  expected_needs="$(jq -r '(["headEvidence"] + [.merge_gate_components[].job] + [.conditional_evidence[].job]) | join(",")' "$POLICY")"
  if [ "$actual_needs" != "$expected_needs" ]; then
    finding policy_producers "Merge Gate needs do not exactly match authoritative component jobs"; clean=0
  fi

  while IFS=$'\t' read -r component_context component_workflow component_job; do
    [ -n "$component_context" ] || continue
    if [ "$component_workflow" != "$workflow" ]; then
      finding policy_producers "Merge Gate component '$component_context' is outside aggregate workflow '$workflow'"; clean=0; continue
    fi
    if ! job_exists "$wf" "$component_job"; then
      finding policy_producers "Merge Gate component '$component_context' names missing job '$component_job'"; clean=0; continue
    fi

    component_block="$(job_block "$wf" "$component_job")"
    component_name="$(unquote "$(job_field "$wf" "$component_job" name)")"
    if [ "$component_name" != "$component_context" ]; then
      finding policy_producers "Merge Gate component '$component_context' does not match job '$component_job' name '$component_name'"; clean=0
    fi
    component_cond="$(printf '%s\n' "$component_block" | grep -m1 -E '^    if:' || true)"
    case "$component_job" in
      build)
        expected_component_cond='    if: ${{ !cancelled() && needs.headEvidence.result == '"'"'success'"'"' && needs.java-lts.result == '"'"'success'"'"' && needs.headEvidence.outputs.reuse_product_evidence != '"'"'true'"'"' }}'
        if [ "$component_cond" != "$expected_component_cond" ]; then
          finding policy_producers "Build lacks fail-closed shared-package/replacement execution guard"; clean=0
        fi
        ;;
      test|inspectCode|verify|dependencyReview)
        expected_component_cond='    if: ${{ needs.headEvidence.outputs.reuse_product_evidence != '"'"'true'"'"' }}'
        if [ "$component_cond" != "$expected_component_cond" ]; then
          finding policy_producers "Merge Gate component '$component_context' has unsupported replacement-evidence execution guard"; clean=0
        fi
        ;;
      metadataSafety)
        if [ -n "$component_cond" ]; then
          finding policy_producers "PR Metadata Safety must remain unconditional across replacement-evidence reuse"; clean=0
        fi
        ;;
      dependencySubmissionValidation)
        if [ -n "$component_cond" ]; then
          finding policy_producers "Dependency submission PR validation must remain unconditional across replacement-evidence reuse"; clean=0
        fi
        ;;
      *)
        finding policy_producers "Merge Gate component '$component_context' has unsupported policy job '$component_job'"; clean=0
        ;;
    esac
    if printf '%s\n' "$component_block" | grep -qE '^    continue-on-error:[[:space:]]*true[[:space:]]*$'; then
      finding policy_producers "Merge Gate component '$component_context' continues on error"; clean=0
    fi
    if ! job_is_substantive "$component_block"; then
      finding policy_producers "Merge Gate component '$component_context' is fake or no-op"; clean=0
    fi
    if ! printf '%s\n' "$block" | grep -Fq "needs.$component_job.result"; then
      finding policy_producers "Merge Gate does not inspect component '$component_context' result"; clean=0
    fi
  done < <(jq -r '.merge_gate_components[] | [.context, .workflow, .job] | @tsv' "$POLICY")

  for proof in nativeEvidence starterEvidence; do
    callee="$(jq -r --arg job "$proof" '.conditional_evidence[] | select(.job == $job) | .callee' "$POLICY")"
    route="$(jq -r --arg job "$proof" '.conditional_evidence[] | select(.job == $job) | .route_output' "$POLICY")"
    if [ -z "$callee" ] || [ -z "$route" ] || ! job_exists "$wf" "$proof"; then
      finding policy_producers "conditional evidence '$proof' is missing"; clean=0; continue
    fi
    proof_block="$(job_block "$wf" "$proof")"
    if ! printf '%s\n' "$proof_block" | grep -Fq "uses: ./$callee"; then
      finding policy_producers "conditional evidence '$proof' does not call its canonical workflow"; clean=0
    fi
    # actionlint v1.7.12 cannot parse GitHub's newer $/ path (upstream #711).
    # Keep its strong local workflow-call checks intact, and permit only the
    # two reviewed path-scoped zizmor self-repository compatibility exceptions.
    if ! printf '%s\n' "$proof_block" | grep -Fq "uses: ./$callee # zizmor: ignore[self-repository]"; then
      finding policy_producers "conditional evidence '$proof' lost reviewed self-repository compatibility annotation"; clean=0
    fi
    if ! printf '%s\n' "$proof_block" | grep -Fq "needs.headEvidence.outputs.$route == 'true'"; then
      finding policy_producers "conditional evidence '$proof' is not gated by trusted-base route"; clean=0
    fi
    if ! printf '%s\n' "$proof_block" | grep -Fq "needs.headEvidence.outputs.reuse_product_evidence != 'true'"; then
      finding policy_producers "conditional evidence '$proof' is not suppressed only by proven replacement evidence"; clean=0
    fi
    if ! printf '%s\n' "$block" | grep -Fq "needs.$proof.result"; then
      finding policy_producers "Merge Gate does not inspect conditional evidence '$proof' result"; clean=0
    fi
  done
  waiver_count="$(grep -Fc '# zizmor: ignore[self-repository]' "$wf" || true)"
  if [ "$waiver_count" -ne 2 ]; then
    finding policy_producers "exactly two reviewed self-repository compatibility annotations are required"; clean=0
  fi
  for proof in HEAD_RESULT ACTIVE_PR NATIVE_ROUTE STARTER_ROUTE NATIVE_RESULT STARTER_RESULT REUSE_PRODUCT_EVIDENCE PRIOR_HEAD_SHA PRIOR_RUN_ID; do
    if ! printf '%s\n' "$block" | grep -Fq "$proof:"; then
      finding policy_producers "Merge Gate lost routing environment '$proof'"; clean=0
    fi
  done
  if ! printf '%s\n' "$block" | grep -Fq 'if [ "$result" != "$expected" ]; then'; then
    finding policy_producers "Merge Gate no longer enforces conditional result and allowed skip"; clean=0
  fi

  if ! printf '%s\n' "$block" | grep -Fq 'if [ "$REUSE_PRODUCT_EVIDENCE" = "true" ]; then'; then
    finding policy_producers "Merge Gate does not branch on proven replacement-evidence reuse"; clean=0
  fi
  if ! printf '%s\n' "$block" | grep -Fq 'product_expected=skipped'; then
    finding policy_producers "Merge Gate does not require skipped product jobs for proven reuse"; clean=0
  fi
  if ! printf '%s\n' "$block" | grep -Fq 'product_expected=success'; then
    finding policy_producers "Merge Gate does not require successful product jobs without reuse"; clean=0
  fi
  if ! printf '%s\n' "$block" | grep -Fq 'if [ "$result" != "$product_expected" ]; then'; then
    finding policy_producers "Merge Gate does not enforce product result against reuse state"; clean=0
  fi
  if ! printf '%s\n' "$block" | grep -Fq 'if [ "$PR_METADATA_SAFETY_RESULT" != "success" ]; then'; then
    finding policy_producers "Merge Gate does not keep PR Metadata Safety fail-closed"; clean=0
  fi
  if ! printf '%s\n' "$block" | grep -Fq 'if [ "$DEPENDENCY_SUBMISSION_VALIDATION_RESULT" != "success" ]; then'; then
    finding policy_producers "Merge Gate does not keep Dependency submission PR validation fail-closed"; clean=0
  fi
  if ! printf '%s\n' "$block" | grep -Fq '[[ "$PRIOR_HEAD_SHA" =~ ^[0-9a-f]{40}$ && "$PRIOR_RUN_ID" =~ ^[1-9][0-9]*$ ]]'; then
    finding policy_producers "Merge Gate does not require exact prior evidence identity for reuse"; clean=0
  fi
  if ! printf '%s\n' "$block" | grep -Fq '[ "$failed" -eq 0 ]'; then
    finding policy_producers "Merge Gate does not enforce aggregate failure state"; clean=0
  fi

  [ "$clean" -eq 1 ] && info policy_producers "'Merge Gate' preserves Metadata Safety and fresh dependency-submission validation, and either executes or provenance-reuses five product jobs plus route-selected native/Starter evidence"
  return 0
}

check_action_pinning() {
  local clean=1 line file ref
  while IFS= read -r line; do
    file="${line%%:*}"; ref="$(printf '%s' "${line#*uses:}" | sed 's/#.*$//' | tr -d ' \t\r')"
    case "$ref" in ./*|'$/'*) continue ;; "") continue ;; esac
    if ! printf '%s' "$ref" | grep -qE '@[0-9a-f]{40}$'; then finding action_pinning "$(basename "$file") uses mutable action ref '$ref'"; clean=0; fi
  done < <(grep -R -nE '^[[:space:]]*(-[[:space:]]+)?uses:' "$WORKFLOW_DIR" 2>/dev/null || true)
  [ "$clean" -eq 1 ] && info action_pinning "every workflow action uses a full immutable commit SHA"; return 0
}

check_workflow_permissions() {
  local clean=1 wf top top_head
  while IFS= read -r wf; do
    if ! grep -qE '^permissions:' "$wf"; then
      finding workflow_permissions "$(basename "$wf") has no workflow-level permissions block"; clean=0
      continue
    fi
    if grep -qE '(^|[[:space:]])write-all([[:space:]]|$)' "$wf"; then
      finding workflow_permissions "$(basename "$wf") grants write-all"; clean=0
    fi
    top="$(awk '
      /^permissions:[[:space:]]*/ { capture=1; print; next }
      capture && /^[^[:space:]#]/ { exit }
      capture { print }
    ' "$wf")"
    top_head="$(printf '%s\n' "$top" | head -n 1)"
    case "$top_head" in
      "permissions:"|"permissions: {}"|"permissions: read-all") ;;
      *)
        finding workflow_permissions "$(basename "$wf") uses unsupported workflow-level permissions form; use a read-only block, read-all, or {}"; clean=0
        ;;
    esac
    if printf '%s\n' "$top" | grep -qE '^  [A-Za-z0-9_-]+:[[:space:]]*write([[:space:]]|$)'; then
      finding workflow_permissions "$(basename "$wf") grants workflow-level write permission; move mutation authority to the exact job"; clean=0
    fi
  done < <(workflow_files)
  [ "$clean" -eq 1 ] && info workflow_permissions "workflow defaults are read-only/empty and all writes are job-local"; return 0
}

# Collect only jobs defined under the workflow's top-level jobs mapping.
workflow_jobs() {
  awk '/^jobs:[[:space:]]*$/{in_jobs=1; next} in_jobs && /^[^[:space:]#]/{exit} in_jobs && /^  [A-Za-z0-9_-]+:[[:space:]]*$/{line=$0; sub(/^  /,"",line); sub(/:[[:space:]]*$/, "", line); print line}' "$1"
}

positive_job_timeout() {
  [[ "$1" =~ ^[0-9]+$ ]] && [ "$1" -gt 0 ]
}

check_workflow_security() {
  local clean=1 wf jobs job timeout checkout_count persist_count uses callee callee_jobs callee_job callee_timeout
  while IFS= read -r wf; do
    # The isolated EG resolver has no mutable work, checkout or concurrency
    # contract. Its exact reviewed bytes, rather than a general waiver, apply.
    if [ "$(basename "$wf")" = java-lts.yml ]; then
      if [ "$(git hash-object "$wf")" != 00f2397d37f525d56e73bf16a537f9b6df02af60 ]; then
        finding workflow_security "canonical Java LTS resolver changed"; clean=0
      fi
    elif ! grep -qE '^concurrency:' "$wf"; then
      finding workflow_security "$(basename "$wf") has no concurrency policy"; clean=0
    fi
    checkout_count="$(grep -cE '^[[:space:]]*(-[[:space:]]+)?uses:[[:space:]]*actions/checkout@' "$wf" || true)"; persist_count="$(grep -cE '^[[:space:]]*persist-credentials:[[:space:]]*false[[:space:]]*$' "$wf" || true)"
    if [ "$checkout_count" -ne "$persist_count" ]; then finding workflow_security "$(basename "$wf") does not set persist-credentials:false for every checkout"; clean=0; fi
    jobs="$(workflow_jobs "$wf")"
    while IFS= read -r job; do
      [ -n "$job" ] || continue
      timeout="$(job_field "$wf" "$job" timeout-minutes)"
      uses="$(job_field "$wf" "$job" uses)"
      if [ -z "$uses" ]; then
        if ! positive_job_timeout "$timeout"; then
          finding workflow_security "$(basename "$wf") job '$job' has no positive timeout-minutes"; clean=0
        fi
        continue
      fi

      # GitHub forbids timeout-minutes on a job-level reusable workflow call.
      # Only a reviewed same-repository callee is accepted. Its real jobs must
      # all carry bounded timeouts; unknown/external/nested calls fail closed.
      if [ -n "$timeout" ]; then
        finding workflow_security "$(basename "$wf") reusable call '$job' must not declare timeout-minutes"; clean=0
      fi
      uses="${uses%%#*}"
      uses="$(printf '%s' "$uses" | tr -d '[:space:]')"
      if [[ ! "$uses" =~ ^(\.|\$)/\.github/workflows/[A-Za-z0-9_-]+\.ya?ml$ ]]; then
        finding workflow_security "$(basename "$wf") reusable call '$job' has unverified workflow reference '$uses'"; clean=0
        continue
      fi
      callee="$ROOT/${uses:2}"
      if [ ! -f "$callee" ]; then
        finding workflow_security "$(basename "$wf") reusable call '$job' targets missing workflow '$uses'"; clean=0
        continue
      fi
      if ! grep -Eq '^  workflow_call:([[:space:]]|$)' "$callee"; then
        finding workflow_security "$(basename "$wf") reusable call '$job' targets workflow without workflow_call: '$uses'"; clean=0
        continue
      fi
      callee_jobs="$(workflow_jobs "$callee")"
      if [ -z "$callee_jobs" ]; then
        finding workflow_security "$(basename "$wf") reusable call '$job' targets workflow without executable jobs: '$uses'"; clean=0
        continue
      fi
      while IFS= read -r callee_job; do
        [ -n "$callee_job" ] || continue
        if [ -n "$(job_field "$callee" "$callee_job" uses)" ]; then
          finding workflow_security "$(basename "$wf") reusable call '$job' has unverified nested call '$callee_job'"; clean=0
          continue
        fi
        callee_timeout="$(job_field "$callee" "$callee_job" timeout-minutes)"
        if ! positive_job_timeout "$callee_timeout"; then
          finding workflow_security "$(basename "$wf") reusable call '$job' callee job '$callee_job' has no positive timeout-minutes"; clean=0
        fi
      done <<< "$callee_jobs"
    done <<< "$jobs"
  done < <(workflow_files)
  [ "$clean" -eq 1 ] && info workflow_security "normal jobs and all resolved local reusable callee jobs have bounded timeouts"; return 0
}

check_privileged_workflows() {
  local clean=1 wf ontext
  while IFS= read -r wf; do
    ontext="$(on_block "$wf")"; printf '%s\n' "$ontext" | grep -qE '^[[:space:]]*pull_request_target:?[[:space:]]*$' || continue
    if grep -qE '^[[:space:]]*(-[[:space:]]+)?uses:[[:space:]]*actions/checkout@' "$wf"; then finding privileged_workflows "$(basename "$wf") checks out code in pull_request_target"; clean=0; fi
    if grep -qE '\$\{\{[[:space:]]*secrets\.[A-Za-z0-9_]+' "$wf"; then finding privileged_workflows "$(basename "$wf") exposes secrets in pull_request_target"; clean=0; fi
    if grep -qE '^        run:.*\$\{\{[[:space:]]*github\.event\.pull_request\.' "$wf"; then finding privileged_workflows "$(basename "$wf") interpolates PR metadata into a privileged shell"; clean=0; fi
  done < <(workflow_files)
  [ "$clean" -eq 1 ] && info privileged_workflows "privileged workflows do not checkout PR code or expose secrets"; return 0
}

check_workflow_static_analysis() {
  local audit="$WORKFLOW_DIR/hardening-audit.yml" clean=1
  if [ ! -f "$audit" ]; then finding workflow_static_analysis "hardening-audit.yml is missing"; return 0; fi
  grep -qE '^require github\.com/rhysd/actionlint v[0-9]+\.[0-9]+\.[0-9]+$' "$ROOT/.github/tools/actionlint/go.mod" || { finding workflow_static_analysis "actionlint module release is not pinned"; clean=0; }
  grep -Fq 'working-directory: .github/tools/actionlint' "$audit" && grep -Fq 'go build -mod=mod -o "$RUNNER_TEMP/bin/actionlint" github.com/rhysd/actionlint/cmd/actionlint' "$audit" || { finding workflow_static_analysis "actionlint is not built from the managed Go module"; clean=0; }
  grep -Eq 'go-version: stable' "$audit" && grep -Eq 'check-latest: true' "$audit" || { finding workflow_static_analysis "Go stable channel resolution missing"; clean=0; }
  grep -qE 'Run actionlint across all workflows' "$audit" &&
    grep -Fq 'run: python3 .github/scripts/check-actions-semantics.py' "$audit" &&
    [ -f "$ROOT/.github/scripts/check-actions-semantics.py" ] ||
    { finding workflow_static_analysis "actionlint does not cover all workflows"; clean=0; }
  grep -qE 'zizmorcore/zizmor-action@[0-9a-f]{40}' "$audit" || { finding workflow_static_analysis "zizmor action is not pinned"; clean=0; }
  local zizmor_pins
  zizmor_pins="$(grep -E 'uses: zizmorcore/zizmor-action@[0-9a-f]{40}([[:space:]]+#.*)?$' "$audit" || true)"
  if [ "$(printf '%s\n' "$zizmor_pins" | grep -c 'uses:' || true)" != 2 ] || [ "$(printf '%s\n' "$zizmor_pins" | sed -E 's/.*@([0-9a-f]{40}).*/\1/' | sort -u | wc -l | tr -d '[:space:]')" != 1 ] || grep -Eq '^[[:space:]]+version:' "$audit"; then
    finding workflow_static_analysis "zizmor positive and negative scans must share one immutable action's bundled hash-locked default"; clean=0
  fi
  [ "$(grep -c 'strict-collection: true' "$audit" || true)" = 2 ] && [ "$(grep -c 'fail-on-no-inputs: true' "$audit" || true)" = 2 ] || { finding workflow_static_analysis "zizmor strict collection or nonempty input gate missing"; clean=0; }
  grep -qE 'inputs:[[:space:]]+\.github/workflows' "$audit" || { finding workflow_static_analysis "zizmor does not cover all workflows"; clean=0; }
  grep -qE 'advanced-security:[[:space:]]+false' "$audit" || { finding workflow_static_analysis "zizmor upload mode is not explicit"; clean=0; }
  for fixture in invalid-actionlint.yml unsafe-zizmor.yml; do
    [ -f "$ROOT/.github/fixtures/workflow-static-analysis/$fixture" ] || { finding workflow_static_analysis "static-analysis negative fixture is missing: $fixture"; clean=0; }
  done
  grep -qE 'Verify actionlint rejects invalid fixture' "$audit" || { finding workflow_static_analysis "actionlint negative control is not executed"; clean=0; }
  grep -qE 'Enforce actionlint negative control' "$audit" || { finding workflow_static_analysis "actionlint negative control is not enforced"; clean=0; }
  grep -qE 'Verify zizmor rejects unsafe fixture' "$audit" || { finding workflow_static_analysis "zizmor negative control is not executed"; clean=0; }
  grep -qE 'Enforce zizmor negative control' "$audit" || { finding workflow_static_analysis "zizmor negative control is not enforced"; clean=0; }
  local build="$WORKFLOW_DIR/build.yml" codeql_runtime="$ROOT/.github/scripts/trusted-codeql-runtime-validation.py"
  [ -f "$codeql_runtime" ] || { finding workflow_static_analysis "CodeQL PR runtime validator is missing"; clean=0; }
  grep -Fq 'Verify CodeQL PR runtime adapter policy' "$build" || { finding workflow_static_analysis "CodeQL PR runtime contract check is missing from Merge Gate authority"; clean=0; }
  grep -Fq 'Classify CodeQL runtime validation scope' "$build" || { finding workflow_static_analysis "CodeQL PR runtime classifier is missing from Merge Gate authority"; clean=0; }
  grep -Fq 'Initialize PR-only CodeQL runtime' "$build" || { finding workflow_static_analysis "CodeQL PR init runtime step is missing"; clean=0; }
  grep -Fq 'Analyze PR-only CodeQL runtime without upload' "$build" || { finding workflow_static_analysis "CodeQL PR analyze runtime step is missing"; clean=0; }
  grep -Fq 'Verify local PR-only CodeQL runtime SARIF and reject promotion' "$build" || { finding workflow_static_analysis "CodeQL PR SARIF verifier step is missing"; clean=0; }
  grep -Fq '          upload: never' "$build" || { finding workflow_static_analysis "CodeQL PR runtime is allowed to upload security evidence"; clean=0; }
  if [ -f "$codeql_runtime" ]; then
    python3 "$codeql_runtime" self-test >/dev/null || { finding workflow_static_analysis "CodeQL PR runtime validator self-tests failed"; clean=0; }
    python3 "$codeql_runtime" check-contract \
      --codeql "$WORKFLOW_DIR/codeql.yml" \
      --pr-workflow "$build" >/dev/null || { finding workflow_static_analysis "CodeQL PR runtime contract drifted"; clean=0; }
  fi
  [ "$clean" -eq 1 ] && info workflow_static_analysis "actionlint, pinned zizmor, and Merge-Gate-enforced read-only production-pinned CodeQL runtime validation cover trusted workflow changes"; return 0
}

check_release_preflight() {
  local audit="$WORKFLOW_DIR/hardening-audit.yml" release="$WORKFLOW_DIR/release.yml" recovery="$ROOT/docs/release/recovery.md" clean=1
  local sign_pos verify_pos capture_pos preflight_pos attest_pos lock_pos publish_pos upload_pos
  [ -f "$ROOT/.github/scripts/release-preflight-test.sh" ] || { finding release_preflight "release preflight fixture script is missing"; clean=0; }
  grep -qE 'Run release preflight fixtures' "$audit" || { finding release_preflight "release preflight fixtures are not named in the hardening workflow"; clean=0; }
  grep -qE 'bash \.github/scripts/release-preflight-test\.sh' "$audit" || { finding release_preflight "release preflight fixtures are not executed by the hardening workflow"; clean=0; }
  [ -f "$release" ] || { finding release_preflight "release.yml is missing"; return 0; }
  # Both independent exact-source scanners must succeed before the privileged
  # Marketplace job can acquire publishing environment/secrets. Match the
  # complete dependency list, not a substring that accepts a missing gate.
  local scan_block qodana_block publish_block
  scan_block="$(job_block "$release" codeql-preflight)"
  qodana_block="$(job_block "$release" qodana-preflight)"
  publish_block="$(job_block "$release" release)"
  if [ -z "$scan_block" ]; then
    finding release_preflight "exact-source CodeQL preflight job is missing"
    clean=0
  fi
  if [ -z "$qodana_block" ]; then
    finding release_preflight "exact-source Qodana preflight job is missing"
    clean=0
  fi
  if [ "$(job_field "$release" release needs)" != '[codeql-preflight, qodana-preflight, java-lts]' ]; then
    finding release_preflight "Marketplace publication must depend on BOTH exact-source CodeQL and Qodana preflights"
    clean=0
  fi
  if ! grep -qF 'actions: write' <<< "$scan_block" ||
     ! grep -qF 'contents: read' <<< "$scan_block" ||
     ! grep -qF 'path: .release-policy' <<< "$scan_block" ||
     ! grep -qF 'ref: main' <<< "$scan_block" ||
     ! grep -qF 'python3 .release-policy/.github/scripts/release-codeql-gate.py' <<< "$scan_block" ||
     ! grep -qF 'steps.recovery.outputs.skip' <<< "$scan_block"; then
    finding release_preflight "CodeQL preflight dispatch, source binding, or recovery guard missing"
    clean=0
  fi
  if grep -Eq 'contents: write|id-token: write|attestations: write|environment: jetbrains-marketplace|secrets\.|publishPlugin|gh release upload' <<< "$scan_block"; then
    finding release_preflight "CodeQL preflight must not hold publication authority"
    clean=0
  fi
  if ! grep -qF 'actions: write' <<< "$qodana_block" ||
     ! grep -qF 'contents: read' <<< "$qodana_block" ||
     ! grep -qF 'path: .release-policy' <<< "$qodana_block" ||
     ! grep -qF 'ref: main' <<< "$qodana_block" ||
     ! grep -qF 'python3 .release-policy/.github/scripts/release-qodana-gate.py' <<< "$qodana_block" ||
     ! grep -qF "steps.recovery.outputs.skip != 'true'" <<< "$qodana_block"; then
    finding release_preflight "Qodana preflight dispatch, source binding, or recovery guard missing"
    clean=0
  fi
  if grep -Eq 'contents: write|id-token: write|attestations: write|environment: jetbrains-marketplace|secrets\.|publishPlugin|gh release upload' <<< "$qodana_block"; then
    finding release_preflight "Qodana preflight must not hold publication authority"
    clean=0
  fi
  # The published SARIF and source artifact contracts must match the consumer
  # exactly; static checks catch name drift before release event execution.
  local codeql_workflow="$WORKFLOW_DIR/codeql.yml"
  local codeql_gate="$ROOT/.github/scripts/release-codeql-gate.py"
  if ! grep -qF 'name: release-codeql-${{ env.EXPECTED_SHA }}-${{ matrix.language }}' "$codeql_workflow" ||
     ! grep -qF 'name: codeql-source-${{ env.EXPECTED_SHA }}-${{ matrix.language }}' "$codeql_workflow" ||
     ! grep -qF 'f"release-codeql-{sha}-{language}"' "$codeql_gate" ||
     ! grep -qF 'f"codeql-source-{sha}-{language}"' "$codeql_gate"; then
    finding release_preflight "CodeQL raw SARIF/source artifact names disagree with release gate"
    clean=0
  fi
  # Both scanner producers and their release consumers must agree on
  # immutable evidence names; drift is a security failure, not a cache miss.
  local qodana_workflow="$WORKFLOW_DIR/qodana-full.yml"
  local qodana_gate="$ROOT/.github/scripts/release-qodana-gate.py"
  if ! grep -qF 'name: qodana-${{ env.EXPECTED_SHA }}-sarif' "$qodana_workflow" ||
     ! grep -qF 'name: qodana-source-${{ env.EXPECTED_SHA }}' "$qodana_workflow" ||
     ! grep -qF 'f"qodana-{sha}-sarif"' "$qodana_gate" ||
     ! grep -qF 'f"qodana-source-{sha}"' "$qodana_gate"; then
    finding release_preflight "Qodana raw SARIF/source artifact names disagree with release gate"
    clean=0
  fi
  if grep -qF 'actions: write' <<< "$publish_block"; then
    finding release_preflight "Marketplace publication job must not hold CodeQL dispatch authority"
    clean=0
  fi
  grep -qF 'types: [ released ]' "$release" || { finding release_preflight "release workflow must publish only from stable released events"; clean=0; }
  ! grep -qF 'prereleased' "$release" || { finding release_preflight "release workflow must not auto-publish GitHub prereleases to the default Marketplace channel"; clean=0; }
  grep -qE '^    environment:[[:space:]]+jetbrains-marketplace$' "$release" || { finding release_preflight "release job is not bound to jetbrains-marketplace environment"; clean=0; }
  grep -qE '^      id-token:[[:space:]]+write$' "$release" || { finding release_preflight "release job lacks id-token: write for attestation"; clean=0; }
  grep -qE '^      attestations:[[:space:]]+write$' "$release" || { finding release_preflight "release job lacks attestations: write"; clean=0; }
  grep -qE 'uses:[[:space:]]+actions/attest@[0-9a-f]{40}' "$release" || { finding release_preflight "attestation action is not full-SHA pinned"; clean=0; }
  grep -qF '[[ "$RELEASE_TAG" =~ ^v([1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]' "$release" || { finding release_preflight "stable v-prefixed SemVer tag validation is missing"; clean=0; }
  grep -qF 'release_version="${RELEASE_TAG#v}"' "$release" || { finding release_preflight "effective plugin version is not derived from the release tag"; clean=0; }
  [ -f "$recovery" ] || { finding release_preflight "release recovery runbook is missing"; clean=0; }
  if [ -f "$recovery" ]; then
    grep -qF '(.version == (.tag | ltrimstr("v")))' "$recovery" || { finding release_preflight "recovery runbook conflates release tag with effective plugin version"; clean=0; }
    ! grep -qF '(.version == .tag)' "$recovery" || { finding release_preflight "recovery runbook still equates v-prefixed tag with plugin version"; clean=0; }
  fi
  grep -qF './gradlew verifyPluginSignature -PbuildVersion="$RELEASE_VERSION"' "$release" || { finding release_preflight "signature verification is missing before publication"; clean=0; }
  grep -qE 'artifacts=\(\.\/build\/distributions\/\*-"\$RELEASE_VERSION"-signed\.zip\)' "$release" || { finding release_preflight "signed release artifact selection is missing or ambiguous"; clean=0; }
  grep -qF 'RELEASE_ARTIFACT_PATH: ${{ steps.signed_artifact.outputs.path }}' "$release" || { finding release_preflight "GitHub Release upload is not bound to the verified signed artifact"; clean=0; }
  grep -qF 'subject-path: ${{ steps.signed_artifact.outputs.path }}' "$release" || { finding release_preflight "attestation subject is not the verified signed artifact"; clean=0; }
  grep -qF 'Published identity requires its original pending identity.' "$release" || { finding release_preflight "published release state is not anchored to the original pending identity"; clean=0; }
  grep -qF '[ "$pending_canonical" = "$published_canonical" ]' "$release" || { finding release_preflight "pending/published release identity equality check is missing"; clean=0; }
  sign_pos="$(grep -nF './gradlew signPlugin -PbuildVersion="$RELEASE_VERSION"' "$release" | head -1 | cut -d: -f1 || true)"
  verify_pos="$(grep -nF './gradlew verifyPluginSignature -PbuildVersion="$RELEASE_VERSION"' "$release" | head -1 | cut -d: -f1 || true)"
  capture_pos="$(grep -nF 'id: signed_artifact' "$release" | head -1 | cut -d: -f1 || true)"
  preflight_pos="$(grep -nF 'id: preflight' "$release" | head -1 | cut -d: -f1 || true)"
  attest_pos="$(grep -nF 'uses: actions/attest@' "$release" | head -1 | cut -d: -f1 || true)"
  lock_pos="$(grep -nF 'Lock release identity before publication' "$release" | head -1 | cut -d: -f1 || true)"
  publish_pos="$(grep -nF './gradlew publishPlugin -x signPlugin -PbuildVersion="$RELEASE_VERSION"' "$release" | head -1 | cut -d: -f1 || true)"
  upload_pos="$(grep -nF 'gh release upload "$RELEASE_TAG" "$RELEASE_ARTIFACT_PATH"' "$release" | head -1 | cut -d: -f1 || true)"
  if [ -z "$sign_pos" ] || [ -z "$verify_pos" ] || [ -z "$capture_pos" ] || [ -z "$preflight_pos" ] || [ -z "$attest_pos" ] || [ -z "$lock_pos" ] || [ -z "$publish_pos" ] || [ -z "$upload_pos" ] ||
     ! [ "$sign_pos" -lt "$verify_pos" ] || ! [ "$verify_pos" -lt "$capture_pos" ] || ! [ "$capture_pos" -lt "$preflight_pos" ] ||
     ! [ "$preflight_pos" -lt "$attest_pos" ] || ! [ "$attest_pos" -lt "$lock_pos" ] || ! [ "$lock_pos" -lt "$publish_pos" ] || ! [ "$publish_pos" -lt "$upload_pos" ]; then
    finding release_preflight "release order must be sign -> signature verify -> signed identity -> attestation -> lock -> Marketplace publish -> signed GitHub upload"
    clean=0
  fi
  [ "$clean" -eq 1 ] && info release_preflight "release publication is bound to one verified signed attested artifact"; return 0
}

check_live_readback_boundary() {
  local audit="$WORKFLOW_DIR/hardening-audit.yml" audit_block live_block clean=1
  if [ ! -f "$audit" ]; then finding live_readback_boundary "hardening-audit.yml is missing"; return 0; fi
  if ! job_exists "$audit" live-readback; then
    finding live_readback_boundary "hardening-audit.yml has no live-readback job"; return 0
  fi
  audit_block="$(job_block "$audit" audit)"
  live_block="$(job_block "$audit" live-readback)"
  for expression in \
    "github.event_name == 'schedule'" \
    "github.event_name == 'workflow_dispatch'" \
    "github.ref_name == github.event.repository.default_branch"; do
    if ! grep -qF "$expression" <<< "$live_block"; then
      finding live_readback_boundary "live-readback is not restricted by '$expression'"
      clean=0
    fi
  done
  if ! grep -qF "ref: \${{ github.event.repository.default_branch }}" <<< "$live_block"; then
    finding live_readback_boundary "live-readback does not checkout the default branch"
    clean=0
  fi
  if grep -qE 'ref: \$\{\{ (github\.ref|github\.ref_name|github\.event\.pull_request\.head\.sha)' <<< "$live_block"; then
    finding live_readback_boundary "live-readback checks out a caller-selected or PR ref"
    clean=0
  fi
  if grep -qF 'HARDENING_AUDIT_TOKEN' <<< "$audit_block"; then
    finding live_readback_boundary "the PR-safe audit job can access HARDENING_AUDIT_TOKEN"
    clean=0
  fi
  if ! grep -qF 'HARDENING_AUDIT_TOKEN' <<< "$live_block"; then
    finding live_readback_boundary "live-readback does not receive HARDENING_AUDIT_TOKEN"
    clean=0
  fi
  [ "$clean" -eq 1 ] && info live_readback_boundary "privileged readback is restricted to trusted default-branch schedule/manual execution"; return 0
}

ruleset_readback_available() { [ -n "$RULESET_FIXTURE" ] || [ -n "${HARDENING_AUDIT_TOKEN:-}" ]; }
authoritative_gh() {
  [ -n "${HARDENING_AUDIT_TOKEN:-}" ] || return 1
  GH_TOKEN="$HARDENING_AUDIT_TOKEN" gh "$@"
}
read_ruleset_detail() {
  local kind="$1" live matching_rulesets match_count id name
  if [ -n "$RULESET_FIXTURE" ]; then jq -c --arg kind "$kind" '.[$kind] // empty' "$RULESET_FIXTURE"; return; fi
  if [ "$kind" = main ]; then name="$(jq -r '.ruleset_name' "$POLICY")"; else name="$(jq -r '.release_ruleset_name' "$POLICY")"; fi
  live="$(authoritative_gh api "repos/${GITHUB_REPOSITORY}/rulesets?includes_parents=false" 2>/dev/null)" || return 1
  printf '%s' "$live" | jq -e 'type == "array"' >/dev/null || return 2
  matching_rulesets="$(printf '%s' "$live" | jq -c --arg name "$name" '[.[] | select(.name == $name)]')"
  match_count="$(jq 'length' <<< "$matching_rulesets")"
  if [ "$match_count" -eq 0 ]; then
    echo "hardening-audit: no ruleset named '$name' was found" >&2
    return 3
  fi
  if [ "$match_count" -ne 1 ]; then
    echo "hardening-audit: ruleset name '$name' is ambiguous ($match_count matches)" >&2
    return 3
  fi
  id="$(jq -r '.[0].id // empty' <<< "$matching_rulesets")"
  if [ -z "$id" ]; then
    echo "hardening-audit: the unique '$name' ruleset has no id" >&2
    return 3
  fi
  authoritative_gh api "repos/${GITHUB_REPOSITORY}/rulesets/$id" 2>/dev/null
}
validate_ruleset_common() {
  local kind="$1" detail="$2" expected_name expected_target expected_include
  if [ "$kind" = main ]; then
    expected_name="$(jq -r '.ruleset_name' "$POLICY")"
    expected_target=branch
    expected_include='~DEFAULT_BRANCH'
  else
    expected_name="$(jq -r '.release_ruleset_name' "$POLICY")"
    expected_target=tag
    expected_include="$(jq -r '.release_ruleset_ref_pattern' "$POLICY")"
  fi
  if ! jq -e 'type == "object" and (.name | type == "string") and (.target | type == "string") and (.enforcement | type == "string") and (.bypass_actors | type == "array") and (.conditions.ref_name.include | type == "array") and (.conditions.ref_name.exclude | type == "array") and (.rules | type == "array")' <<< "$detail" >/dev/null; then
    finding "$kind" "live ruleset omitted an authoritative field; refusing to infer a safe default"; return 1
  fi
  [ "$(jq -r '.name' <<< "$detail")" = "$expected_name" ] || finding "$kind" "live ruleset name does not match policy"
  [ "$(jq -r '.target' <<< "$detail")" = "$expected_target" ] || finding "$kind" "live $kind ruleset target is not '$expected_target'"
  [ "$(jq -r '.enforcement' <<< "$detail")" = active ] || finding "$kind" "live ruleset is not active"
  [ "$(jq '.bypass_actors | length' <<< "$detail")" -eq 0 ] || finding "$kind" "live ruleset has bypass actors"
  jq -e --arg expected "$expected_include" '.conditions.ref_name.include == [$expected]' <<< "$detail" >/dev/null || finding "$kind" "live $kind ruleset include scope is not exactly '$expected_include'"
  jq -e '.conditions.ref_name.exclude == []' <<< "$detail" >/dev/null || finding "$kind" "live $kind ruleset exclude scope is not empty"
  return 0
}

check_ruleset_sync() {
  local detail want got ctx integration_id expected_strict clean=1
  if [ "$NETWORK" -eq 0 ]; then info ruleset_sync "skipped (--no-network)"; return 0; fi
  if ! command -v gh >/dev/null 2>&1 || [ -z "${GITHUB_REPOSITORY:-}" ]; then finding ruleset_sync "gh and GITHUB_REPOSITORY are required for live readback"; return 0; fi
  if ! ruleset_readback_available; then finding ruleset_sync "authoritative HARDENING_AUDIT_TOKEN is unavailable; ordinary token/auth cannot prove ruleset state"; return 0; fi
  if ! detail="$(read_ruleset_detail main)"; then finding ruleset_sync "could not read complete main ruleset"; return 0; fi
  if ! validate_ruleset_common main "$detail"; then return 0; fi
  jq -e '.rules | map(select(.type == "required_status_checks")) | length == 1' <<< "$detail" >/dev/null || { finding ruleset_sync "main ruleset lacks exactly one required_status_checks rule"; clean=0; }
  if ! jq -e '.strict_required_status_checks_policy | type == "boolean"' "$POLICY" >/dev/null; then finding ruleset_sync "policy strict_required_status_checks_policy must be an explicit boolean"; return 0; fi
  expected_strict="$(jq -r '.strict_required_status_checks_policy' "$POLICY")"
  jq -e --argjson expected_strict "$expected_strict" '.rules[] | select(.type == "required_status_checks") | (.parameters.strict_required_status_checks_policy == $expected_strict and (.parameters.required_status_checks | type == "array"))' <<< "$detail" >/dev/null || { finding ruleset_sync "main required-status-check strict policy drifted from declared policy"; clean=0; }
  for required_type in deletion non_fast_forward required_linear_history; do
    jq -e --arg type "$required_type" '.rules | any(.type == $type)' <<< "$detail" >/dev/null || { finding ruleset_sync "main ruleset lacks '$required_type' protection"; clean=0; }
  done
  jq -e '.rules | map(select(.type == "pull_request")) | length == 1' <<< "$detail" >/dev/null || { finding ruleset_sync "main ruleset lacks exactly one pull_request rule"; clean=0; }
  jq -e '.rules[] | select(.type == "pull_request") | (.parameters.required_approving_review_count == 0 and .parameters.dismiss_stale_reviews_on_push == true and .parameters.required_review_thread_resolution == true and .parameters.require_code_owner_review == false and .parameters.require_last_push_approval == false and .parameters.require_extra_approval_for_unattributed_changes == true and .parameters.allowed_merge_methods == ["squash"])' <<< "$detail" >/dev/null || { finding ruleset_sync "main pull-request review or squash-only parameters drifted"; clean=0; }
  integration_id="$(jq -r '.actions_integration_id' "$POLICY")"
  jq -e --argjson integration_id "$integration_id" '.rules[] | select(.type == "required_status_checks") | all(.parameters.required_status_checks[]; .integration_id == $integration_id)' <<< "$detail" >/dev/null || { finding ruleset_sync "main required-status-check integration drifted from policy"; clean=0; }
  want="$(jq -r '.required[].context' "$POLICY" | sort)"; got="$(jq -r '.rules[] | select(.type == "required_status_checks") | .parameters.required_status_checks[]?.context // empty' <<< "$detail" | sort)"
  while IFS= read -r ctx; do [ -n "$ctx" ] || continue; printf '%s\n' "$got" | grep -qxF "$ctx" || { finding ruleset_sync "policy requires context '$ctx' but live main does not"; clean=0; }; done <<< "$want"
  while IFS= read -r ctx; do [ -n "$ctx" ] || continue; printf '%s\n' "$want" | grep -qxF "$ctx" || { finding ruleset_sync "live main requires undeclared context '$ctx'"; clean=0; }; done <<< "$got"
  [ "$clean" -eq 1 ] && info ruleset_sync "authoritative live main ruleset matches canonical policy"; return 0
}

check_release_tag_ruleset() {
  local detail clean=1 required_type
  if [ "$NETWORK" -eq 0 ]; then info release_tag_ruleset "skipped (--no-network)"; return 0; fi
  if ! command -v gh >/dev/null 2>&1 || [ -z "${GITHUB_REPOSITORY:-}" ]; then finding release_tag_ruleset "gh and GITHUB_REPOSITORY are required for release-tag readback"; return 0; fi
  if ! ruleset_readback_available; then finding release_tag_ruleset "authoritative HARDENING_AUDIT_TOKEN is unavailable; release-tag safety is unverified"; return 0; fi
  if ! detail="$(read_ruleset_detail release_tag)"; then finding release_tag_ruleset "could not read complete release-tag ruleset"; return 0; fi
  if ! validate_ruleset_common release_tag "$detail"; then return 0; fi
  while IFS= read -r required_type; do
    [ -n "$required_type" ] || continue
    jq -e --arg type "$required_type" '.rules | any(.type == $type)' <<< "$detail" >/dev/null ||
      { finding release_tag_ruleset "release-tag ruleset lacks '$required_type' protection"; clean=0; }
  done < <(jq -r '.release_ruleset_required_rule_types[]' "$POLICY")
  [ "$clean" -eq 1 ] && info release_tag_ruleset "authoritative publication-tag ruleset is active, immutable, scoped to v*, and bypass-free"; return 0
}

check_actions_event_policies() {
  local detail expected_count live_count retired_id policy_id clean=1
  if [ "$NETWORK" -eq 0 ]; then info actions_event_policies "skipped (--no-network)"; return 0; fi
  if ! command -v gh >/dev/null 2>&1 || [ -z "${GITHUB_REPOSITORY:-}" ]; then finding actions_event_policies "gh and GITHUB_REPOSITORY are required for Actions event-policy readback"; return 0; fi
  if [ -z "${HARDENING_AUDIT_TOKEN:-}" ]; then finding actions_event_policies "authoritative HARDENING_AUDIT_TOKEN is unavailable; Actions event-policy state is unverified"; return 0; fi
  if ! detail="$(authoritative_gh api "repos/${GITHUB_REPOSITORY}/actions/policies" 2>/dev/null)"; then
    finding actions_event_policies "could not read authoritative repository Actions event policies"; return 0
  fi
  if ! jq -e 'type == "object" and (.total_count | type == "number") and (.policies | type == "array")' <<< "$detail" >/dev/null; then
    finding actions_event_policies "Actions event-policy response omitted authoritative fields"; return 0
  fi

  expected_count="$(jq '.actions_event_policies.expected_active_ids | length' "$POLICY")"
  live_count="$(jq '.policies | length' <<< "$detail")"
  if [ "$live_count" -ne "$expected_count" ]; then
    finding actions_event_policies "live Actions event-policy count $live_count does not match canonical expected active count $expected_count"; clean=0
  fi

  while IFS= read -r retired_id; do
    [ -n "$retired_id" ] || continue
    if jq -e --argjson id "$retired_id" '.policies | any(.id == $id)' <<< "$detail" >/dev/null; then
      finding actions_event_policies "retired Actions event policy $retired_id still exists"; clean=0
    fi
  done < <(jq -r '.actions_event_policies.retired[].id' "$POLICY")

  while IFS= read -r policy_id; do
    [ -n "$policy_id" ] || continue
    if ! jq -e --argjson id "$policy_id" '.policies | any(.id == $id)' <<< "$detail" >/dev/null; then
      finding actions_event_policies "expected active Actions event policy $policy_id is missing"; clean=0
    fi
  done < <(jq -r '.actions_event_policies.expected_active_ids[]' "$POLICY")

  [ "$clean" -eq 1 ] && info actions_event_policies "authoritative repository Actions event-policy state matches canonical policy"; return 0
}

check_label_references() {
  local refs="" existing clean=1 label
  if [ "$NETWORK" -eq 0 ]; then info label_references "skipped (--no-network)"; return 0; fi
  if ! command -v gh >/dev/null 2>&1 || [ -z "${GITHUB_REPOSITORY:-}" ] || [ -z "${HARDENING_AUDIT_TOKEN:-}" ]; then finding label_references "authoritative HARDENING_AUDIT_TOKEN is required to verify live automation labels"; return 0; fi
  if [ -f "$ROOT/.github/labeler.yml" ]; then refs="$refs\n$(grep -E '^[A-Za-z][A-Za-z0-9:_-]*:[[:space:]]*$' "$ROOT/.github/labeler.yml" | sed 's/:[[:space:]]*$//' | grep -vE '^(changed-files-labels-limit|max-files-changed|version)$' || true)"; fi
  if [ -f "$ROOT/.github/dependabot.yml" ]; then refs="$refs\n$(awk '/^[[:space:]]*labels:[[:space:]]*$/ { in_labels=1; next } in_labels && $0 ~ /^[[:space:]]*-[[:space:]]*/ { line=$0; sub(/^[[:space:]]*-[[:space:]]*/, "", line); print line; next } { in_labels=0 }' "$ROOT/.github/dependabot.yml" | tr -d "\"'" || true)"; fi
  if [ -d "$ROOT/.github/ISSUE_TEMPLATE" ]; then refs="$refs\n$(grep -hE '^labels:' "$ROOT"/.github/ISSUE_TEMPLATE/* 2>/dev/null | sed 's/^labels:[[:space:]]*//; s/[][]//g' | tr ',' '\n' | tr -d "\"'" || true)"; fi
  refs="$(printf '%b\n' "$refs" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//' | grep -v '^$' | sort -u || true)"
  if ! existing="$(authoritative_gh label list --repo "$GITHUB_REPOSITORY" --limit 200 --json name --jq '.[].name' 2>/dev/null)"; then finding label_references "could not read complete live label set"; return 0; fi
  while IFS= read -r label; do [ -n "$label" ] || continue; printf '%s\n' "$existing" | grep -qxF "$label" || { finding label_references "automation references missing label '$label'"; clean=0; }; done <<< "$refs"
  [ "$clean" -eq 1 ] && info label_references "all automation-referenced labels exist in the live repository"; return 0
}

check_repository_settings() {
  local detail field expected clean=1
  if [ "$NETWORK" -eq 0 ]; then info repository_settings "skipped (--no-network)"; return 0; fi
  if ! command -v gh >/dev/null 2>&1 || [ -z "${GITHUB_REPOSITORY:-}" ]; then finding repository_settings "gh and GITHUB_REPOSITORY are required for live settings readback"; return 0; fi
  if [ -z "${HARDENING_AUDIT_TOKEN:-}" ]; then finding repository_settings "authoritative HARDENING_AUDIT_TOKEN is unavailable; repository merge settings are unverified"; return 0; fi
  if ! detail="$(authoritative_gh api "repos/${GITHUB_REPOSITORY}" 2>/dev/null)"; then finding repository_settings "could not read complete live repository settings"; return 0; fi
  if ! jq -e 'type == "object"' <<< "$detail" >/dev/null; then finding repository_settings "live repository settings response was not an object"; return 0; fi
  while IFS= read -r field; do
    [ -n "$field" ] || continue
    expected="$(jq -c --arg field "$field" '.repository_settings[$field]' "$POLICY")"
    if ! jq -e --arg field "$field" --argjson expected "$expected" '.[$field] == $expected' <<< "$detail" >/dev/null; then
      finding repository_settings "live repository setting '$field' does not match canonical policy"
      clean=0
    fi
  done < <(jq -r '.repository_settings | keys[]' "$POLICY")
  [ "$clean" -eq 1 ] && info repository_settings "authoritative live repository merge settings match canonical policy"; return 0
}

check_security_settings() {
  local repository fixes pvr workflow_permissions default_setup codeql_workflow expected observed_languages expected_languages field clean=1
  if [ "$NETWORK" -eq 0 ]; then info security_settings "skipped (--no-network)"; return 0; fi
  if ! command -v gh >/dev/null 2>&1 || [ -z "${GITHUB_REPOSITORY:-}" ]; then finding security_settings "gh and GITHUB_REPOSITORY are required for live security readback"; return 0; fi
  if [ -z "${HARDENING_AUDIT_TOKEN:-}" ]; then finding security_settings "authoritative HARDENING_AUDIT_TOKEN is unavailable; public-repository security controls are unverified"; return 0; fi

  if ! repository="$(authoritative_gh api "repos/${GITHUB_REPOSITORY}" 2>/dev/null)"; then
    finding security_settings "could not read authoritative repository security state"; return 0
  fi
  expected="$(jq -r '.security_settings.visibility' "$POLICY")"
  jq -e --arg expected "$expected" '.visibility == $expected' <<< "$repository" >/dev/null ||
    { finding security_settings "repository visibility does not match canonical security policy"; clean=0; }

  for field in secret_scanning secret_scanning_push_protection; do
    expected="$(jq -r --arg field "$field" '.security_settings[$field]' "$POLICY")"
    jq -e --arg field "$field" --arg expected "$expected" '.security_and_analysis[$field].status == $expected' <<< "$repository" >/dev/null ||
      { finding security_settings "live $field does not match canonical security policy"; clean=0; }
  done

  authoritative_gh api "repos/${GITHUB_REPOSITORY}/dependency-graph/sbom" >/dev/null 2>&1 ||
    { finding security_settings "Dependency Graph/SBOM is unavailable"; clean=0; }
  authoritative_gh api "repos/${GITHUB_REPOSITORY}/dependabot/alerts?per_page=1" >/dev/null 2>&1 ||
    { finding security_settings "Dependabot alerts are unavailable or unreadable"; clean=0; }

  if fixes="$(authoritative_gh api "repos/${GITHUB_REPOSITORY}/automated-security-fixes" 2>/dev/null)"; then
    jq -e '.enabled == true' <<< "$fixes" >/dev/null ||
      { finding security_settings "Dependabot security updates / automated security fixes are not enabled"; clean=0; }
  else
    finding security_settings "could not read Dependabot security-update state"; clean=0
  fi

  if pvr="$(authoritative_gh api "repos/${GITHUB_REPOSITORY}/private-vulnerability-reporting" 2>/dev/null)"; then
    jq -e '.enabled == true' <<< "$pvr" >/dev/null ||
      { finding security_settings "private vulnerability reporting is not enabled"; clean=0; }
  else
    finding security_settings "could not read private vulnerability reporting state"; clean=0
  fi

  if workflow_permissions="$(authoritative_gh api "repos/${GITHUB_REPOSITORY}/actions/permissions/workflow" 2>/dev/null)"; then
    expected="$(jq -r '.security_settings.actions_default_workflow_permissions' "$POLICY")"
    jq -e --arg expected "$expected" '.default_workflow_permissions == $expected' <<< "$workflow_permissions" >/dev/null ||
      { finding security_settings "Actions default workflow permissions drifted"; clean=0; }
    expected="$(jq -r '.security_settings.actions_can_approve_pull_request_reviews' "$POLICY")"
    jq -e --argjson expected "$expected" '.can_approve_pull_request_reviews == $expected' <<< "$workflow_permissions" >/dev/null ||
      { finding security_settings "Actions PR-review approval permission drifted"; clean=0; }
  else
    finding security_settings "could not read Actions workflow permission defaults"; clean=0
  fi

  if default_setup="$(authoritative_gh api "repos/${GITHUB_REPOSITORY}/code-scanning/default-setup" 2>/dev/null)"; then
    expected="$(jq -r '.security_settings.codeql.default_setup_state' "$POLICY")"
    jq -e --arg expected "$expected" '.state == $expected' <<< "$default_setup" >/dev/null ||
      { finding security_settings "CodeQL default-setup state conflicts with the declared advanced-setup authority"; clean=0; }
  else
    finding security_settings "could not read CodeQL default-setup state"; clean=0
  fi

  if [ "$(jq -r '.security_settings.codeql.authority' "$POLICY")" != "advanced_setup" ]; then
    finding security_settings "unsupported CodeQL authority declaration"; clean=0
  fi
  codeql_workflow="$ROOT/$(jq -r '.security_settings.codeql.workflow' "$POLICY")"
  if [ ! -f "$codeql_workflow" ]; then
    finding security_settings "declared CodeQL advanced-setup workflow is missing"; clean=0
  else
    observed_languages="$(sed -nE 's/^[[:space:]]*-[[:space:]]+language:[[:space:]]+([^[:space:]#]+).*$/\1/p' "$codeql_workflow" | sort -u)"
    expected_languages="$(jq -r '.security_settings.codeql.languages[]' "$POLICY" | sort -u)"
    if [ "$observed_languages" != "$expected_languages" ]; then
      finding security_settings "CodeQL advanced-setup language set drifted"; clean=0
    fi
  fi

  [ "$clean" -eq 1 ] && info security_settings "authoritative public-repository security controls match canonical policy"; return 0
}

check_negative_tests() {
  if bash "$SCRIPT_DIR/hardening-audit-test.sh"; then info negative_tests "all negative fixtures fail closed"; else finding negative_tests "at least one negative fixture did not fail closed"; fi
  return 0
}

ALL_CHECKS="policy_shape policy_producers negative_tests action_pinning workflow_permissions workflow_security privileged_workflows live_readback_boundary workflow_static_analysis release_preflight ruleset_sync release_tag_ruleset actions_event_policies label_references repository_settings security_settings"
should_run() {
  local name="$1" configured
  if [ -n "$ONLY" ]; then [ "$ONLY" = "$name" ]; return; fi
  configured="$(jq -r --arg name "$name" '.checks[$name] // "report"' "$POLICY")"
  [ "$MODE" = report ] || [ "$configured" = gate ]
}
if [ -n "$ONLY" ]; then case " $ALL_CHECKS " in *" $ONLY "*) ;; *) die "unknown check: $ONLY" ;; esac; fi
echo "hardening-audit: root=$ROOT mode=$MODE${ONLY:+ only=$ONLY}"
if [ "$MODE" = report ] && [ -z "$RULESET_FIXTURE" ]; then
  if [ -n "${HARDENING_AUDIT_TOKEN:-}" ]; then
    echo "hardening-audit: authority=repository-administration credential_source=HARDENING_AUDIT_TOKEN"
  else
    echo "hardening-audit: authority=unavailable credential_source=HARDENING_AUDIT_TOKEN"
  fi
fi
RAN=0
for check in $ALL_CHECKS; do
  should_run "$check" || continue
  RAN=$((RAN + 1))
  case "$check" in
    policy_shape) check_policy_shape ;;
    policy_producers) check_policy_producers ;;
    negative_tests) check_negative_tests ;;
    action_pinning) check_action_pinning ;;
    workflow_permissions) check_workflow_permissions ;;
    workflow_security) check_workflow_security ;;
    privileged_workflows) check_privileged_workflows ;;
    live_readback_boundary) check_live_readback_boundary ;;
    workflow_static_analysis) check_workflow_static_analysis ;;
    release_preflight) check_release_preflight ;;
    ruleset_sync) check_ruleset_sync ;;
    release_tag_ruleset) check_release_tag_ruleset ;;
    actions_event_policies) check_actions_event_policies ;;
    label_references) check_label_references ;;
    repository_settings) check_repository_settings ;;
    security_settings) check_security_settings ;;
    *) die "internal error: unsupported check '$check'" ;;
  esac
done
[ "$RAN" -gt 0 ] || die "no checks selected; refusing to report a pass"
echo
if [ "$FINDINGS" -eq 0 ]; then echo "hardening-audit: $RAN check(s) ran, no findings."; exit 0; fi
echo "hardening-audit: $RAN check(s) ran, $FINDINGS finding(s)."
exit 1
