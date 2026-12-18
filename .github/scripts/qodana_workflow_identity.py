"""Derive scanner identity from the exact trusted workflow source, not a copied pin."""
import re


def workflow_identity(source: str) -> tuple[str, str]:
    steps = re.findall(r"(?m)^      - name: Qodana - Full Code Inspection\n([\s\S]*?)(?=^      - name: |\Z)", source)
    if len(steps) != 1:
        raise ValueError("exact Qodana scan step missing or ambiguous")
    step = steps[0]
    actions = re.findall(r"(?m)^        uses: (JetBrains/qodana-action@[0-9a-f]{40})(?:[ \t]+#[^\n]*)?$", step)
    images = re.findall(
        r"(?m)^          args: --project-dir [.]qodana-source --repository-root [.]qodana-source --image (jetbrains/qodana-jvm-community:[0-9]{4}\.[0-9]+) --clear-cache$",
        step,
    )
    if len(actions) != 1 or len(images) != 1 or source.count("uses: JetBrains/qodana-action@") != 1:
        raise ValueError("Qodana action/image is not uniquely bound to the immutable workflow")
    return actions[0], images[0]
