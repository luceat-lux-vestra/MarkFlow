#!/usr/bin/env python3
"""Exercise the exact workflow cadence shell with bounded, offline fixtures."""
import json
import os
import subprocess
import tempfile
from pathlib import Path


WORKFLOW = Path(__file__).resolve().parents[1] / "workflows/full-differential-acceptance.yml"
SOURCE = "a" * 40
PRIOR = "b" * 40


def decision_body():
    lines = WORKFLOW.read_text(encoding="utf-8").splitlines()
    step = lines.index("      - name: Decide whether scheduled corpus changed")
    start = lines.index("        run: |", step) + 1
    end = next(i for i in range(start, len(lines)) if lines[i] and not lines[i].startswith("          "))
    return "\n".join(line[10:] for line in lines[start:end]) + "\n"


MOCKS = r'''
gh() {
  [ "$#" -eq 4 ] && [ "$1" = api ] && [ "$3" = --jq ] || return 90
  [ "$2" = "repos/$GITHUB_REPOSITORY/actions/workflows/full-differential-acceptance.yml/runs?event=schedule&status=completed&per_page=20" ] || return 91
  [ "$API_FAIL" = 0 ] || return 92
  jq -r "$4" <<< "$RUNS"
}
git() {
  case "$*" in
    "fetch --no-tags origin main") return 0 ;;
    "merge-base --is-ancestor $PRIOR $SOURCE_SHA") return "$ANCESTOR_STATUS" ;;
    "diff --name-only $PRIOR $SOURCE_SHA --no-renames")
      [ "$DIFF_FAIL" = 0 ] || return 93
      printf '%s\n' "$CHANGED" ;;
    *) return 94 ;;
  esac
}
'''


def check(name, run, expected=None, *, event="schedule", changed="", ancestor=0, api_fail=0, diff_fail=0):
    with tempfile.TemporaryDirectory() as tmp:
        output = Path(tmp) / "output"
        env = dict(os.environ, GITHUB_EVENT_NAME=event, GITHUB_REPOSITORY="fixture/repo",
                   GITHUB_OUTPUT=str(output), GITHUB_STEP_SUMMARY=str(Path(tmp) / "summary"),
                   SOURCE_SHA=SOURCE, PRIOR=PRIOR, RUNS=json.dumps({"workflow_runs": [] if run is None else [run]}),
                   CHANGED=changed, ANCESTOR_STATUS=str(ancestor), API_FAIL=str(api_fail), DIFF_FAIL=str(diff_fail))
        result = subprocess.run(["bash", "-c", MOCKS + decision_body()], env=env, text=True,
                                capture_output=True, check=False, timeout=10)
        actual = output.read_text().splitlines() if output.exists() else []
        if expected is None:
            assert result.returncode != 0 and not actual, (name, result.returncode, actual, result.stderr)
        else:
            assert result.returncode == 0 and actual == list(expected), (name, result.returncode, actual, result.stderr)
        print(f"{name}: PASS")


def outcome(run_full, reason):
    return (f"run_full={str(run_full).lower()}", f"reason={reason}")


def main():
    def run(sha, conclusion):
        return {"head_sha": sha, "conclusion": conclusion}

    check("manual bypasses API", None, outcome(True, "manual-exact-sha"), event="workflow_dispatch", api_fail=1)
    check("first schedule", None, outcome(True, "first-scheduled-health-check"))
    for conclusion in ("failure", "cancelled", "timed_out", "skipped", None):
        check(f"same SHA after {conclusion}", run(SOURCE, conclusion), outcome(True, "previous-scheduled-not-successful"))
    check("docs-only after failure", run(PRIOR, "failure"), outcome(True, "previous-scheduled-not-successful"), changed="README.md")
    check("same SHA after success", run(SOURCE, "success"), outcome(False, "no-source-change"))
    check("docs-only after success", run(PRIOR, "success"), outcome(False, "no-relevant-change"), changed="README.md")
    check("production change", run(PRIOR, "success"), outcome(True, "relevant-change"), changed="src/main/X.kt")
    check("selection policy change", run(PRIOR, "success"), outcome(True, "relevant-change"), changed=".github/scripts/targeted-e2e-selection.py")
    check("workflow migration", run(PRIOR, "success"), outcome(True, "relevant-change"), changed=".github/workflows/full-differential-acceptance.yml")
    check("relevant deletion or rename", run(PRIOR, "success"), outcome(True, "relevant-change"), changed="src/main/old.kt\ndocs/old.kt")
    check("history discontinuity", run(PRIOR, "success"), outcome(True, "history-discontinuity"), ancestor=1)
    check("malformed prior SHA", run("invalid", "success"))
    check("API failure", None, api_fail=1)
    check("git diff failure", run(PRIOR, "success"), diff_fail=1)


if __name__ == "__main__":
    main()
