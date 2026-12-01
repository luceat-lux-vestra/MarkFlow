#!/usr/bin/env python3
"""Lint every workflow with full local-call semantics on the managed actionlint.
Until actionlint supports GitHub's same-commit $/ syntax, normalize that spelling
in an isolated temporary mirror. Do not suppress diagnostics or change sources.
Zizmor still scans the actual checked-out workflows.
"""
import re
import shutil
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
CALL = re.compile(r"(?m)^(    uses: )\$/([.]github/workflows/[A-Za-z0-9_-]+[.]ya?ml)([ \t]*(?:#.*)?)$")


def normalize(source):
    return CALL.sub(lambda match: match[1] + "./" + match[2] + match[3], source)


def main():
    original = ROOT / ".github"
    with tempfile.TemporaryDirectory(prefix="markflow-actionlint-") as name:
        root = Path(name)
        mirror = root / ".github"
        shutil.copytree(original, mirror, symlinks=True)
        workflows = sorted((mirror / "workflows").glob("*.y*ml"))
        if not workflows or any(path.is_symlink() or not path.is_file() for path in workflows):
            raise SystemExit("missing or unsafe workflow inventory")
        for path in workflows:
            source = path.read_text(encoding="utf-8")
            normalized = normalize(source)
            if normalized != source:
                path.write_text(normalized, encoding="utf-8")
        subprocess.run(["git", "init", "-q", str(root)], check=True)
        subprocess.run(["actionlint", "-color"], cwd=root, check=True)
        # A missing local output must still fail the real linter after the
        # same-repository spelling normalization; no suppression is permitted.
        probe = mirror / "workflows/invalid-lts-caller.yml"
        probe.write_text(
            'name: Negative local-call control\non: workflow_dispatch\npermissions: {}\njobs:\n'
            '  resolve:\n    uses: $/.github/workflows/java-lts.yml\n    permissions: {}\n'
            '  consume:\n    needs: resolve\n    runs-on: ubuntu-latest\n'
            '    steps:\n      - env:\n          VALUE: $' + '{{ needs.resolve.outputs.missing }}\n'
            '        run: echo "$VALUE"\n', encoding="utf-8")
        probe.write_text(normalize(probe.read_text(encoding="utf-8")), encoding="utf-8")
        invalid = subprocess.run(["actionlint", str(probe)], cwd=root, text=True, capture_output=True)
        if invalid.returncode == 0 or "missing" not in (invalid.stdout + invalid.stderr):
            raise SystemExit("actionlint accepted an invalid same-repository output")
    print("Full workflow semantics and same-repository negative control passed")


if __name__ == "__main__":
    main()
