#!/usr/bin/env bash
# Canonical CI package validation, shared by both exclusive producers.
# Fail closed on the original renderer budget and packaged-content checks.
set -euo pipefail

python3 - <<'PY'
import json
from pathlib import Path

root = Path('build/webview/derived-renderer-assets')
scripts = sorted(root.rglob('*.js'))
if not scripts:
    raise SystemExit('renderer build produced no JavaScript assets')

# Mermaid 12 emitted ELK as elk-*.js; mermaid 13 + @mermaid-js/layout-elk emits it as adapter-*.js.
# Keep the pre-v12 core tripwires unchanged and budget that upstream
# optional payload independently rather than weakening core limits.
elk_scripts = [path for path in scripts if path.name.startswith(( 'elk-', 'adapter-') )]
if len(elk_scripts) != 1:
    raise SystemExit(
        f'expected exactly one Mermaid ELK lazy chunk, found {[path.name for path in elk_scripts]}'
    )
elk_asset = elk_scripts[0]
core_scripts = [path for path in scripts if path != elk_asset]
if not core_scripts:
    raise SystemExit('renderer build produced no non-ELK JavaScript assets')

core_max_asset = max(core_scripts, key=lambda path: path.stat().st_size)
core_max_bytes = core_max_asset.stat().st_size
core_total_bytes = sum(path.stat().st_size for path in core_scripts)
elk_bytes = elk_asset.stat().st_size
total_bytes = core_total_bytes + elk_bytes

core_max_budget = 700 * 1024
core_total_budget = 4000 * 1024
elk_budget = 1536 * 1024

report = {
    'schemaVersion': 2,
    'scriptCount': len(scripts),
    'coreScriptCount': len(core_scripts),
    'coreMaxSingleJsBytes': core_max_bytes,
    'coreMaxSingleJsPath': core_max_asset.relative_to(root).as_posix(),
    'coreTotalJsBytes': core_total_bytes,
    'elkJsBytes': elk_bytes,
    'elkJsPath': elk_asset.relative_to(root).as_posix(),
    'totalJsBytes': total_bytes,
    'budgets': {
        'coreMaxSingleJsBytes': core_max_budget,
        'coreTotalJsBytes': core_total_budget,
        'elkJsBytes': elk_budget,
    },
}
report_path = Path('build/reports/renderer-bundle-budget.json')
report_path.parent.mkdir(parents=True, exist_ok=True)
report_path.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
print(json.dumps(report, sort_keys=True))

if core_max_bytes > core_max_budget:
    raise SystemExit(
        f'largest non-ELK renderer JS asset {core_max_asset.name} is {core_max_bytes} bytes; '
        f'budget is {core_max_budget}'
    )
if core_total_bytes > core_total_budget:
    raise SystemExit(
        f'non-ELK renderer JS total is {core_total_bytes} bytes; budget is {core_total_budget}'
    )
if elk_bytes > elk_budget:
    raise SystemExit(
        f'Mermaid ELK lazy chunk {elk_asset.name} is {elk_bytes} bytes; budget is {elk_budget}'
    )
PY

(
cd build/distributions
shopt -s nullglob
artifacts=(./*.zip)
if [ "${#artifacts[@]}" -ne 1 ]; then
  echo "::error::Expected exactly one plugin distribution, found ${#artifacts[@]}."
  exit 1
fi
filename="${artifacts[0]#./}"
unzip "$filename" -d content
printf 'filename=%s\n' "${filename%.zip}" >> "$GITHUB_OUTPUT"
)

python3 - <<'PY'
from pathlib import Path
from zipfile import ZipFile

root = Path("build/distributions/content")
jars = sorted(root.rglob("*.jar"))
if not jars:
    raise SystemExit("packaged plugin contains no JARs to inspect")

plugin_jars = []
for jar in jars:
    with ZipFile(jar) as archive:
        if "META-INF/plugin.xml" not in archive.namelist():
            continue
        descriptor = archive.read("META-INF/plugin.xml").decode("utf-8", errors="replace")
        if "<id>com.algorist.markflow</id>" in descriptor:
            plugin_jars.append(jar)

if len(plugin_jars) != 1:
    raise SystemExit(f"expected one MarkFlow plugin JAR, found {plugin_jars}")

with ZipFile(plugin_jars[0]) as archive:
    web_entries = [name for name in archive.namelist() if name.startswith("webview/")]

if "webview/derived-renderer.html" not in web_entries:
    raise SystemExit("packaged plugin is missing webview/derived-renderer.html")

forbidden = sorted(
    name for name in web_entries
    if name not in {"webview/", "webview/derived-renderer.html"}
    and not name.startswith("webview/derived-renderer-assets/")
)
if forbidden:
    raise SystemExit(f"obsolete/non-renderer webview assets were packaged: {forbidden}")

assets = [
    name for name in web_entries
    if name.startswith("webview/derived-renderer-assets/")
    and name != "webview/derived-renderer-assets/"
]
if not assets:
    raise SystemExit("packaged plugin contains no derived-renderer asset files")

print(f"renderer-only packaged webview entries: {len(web_entries)}")
PY
