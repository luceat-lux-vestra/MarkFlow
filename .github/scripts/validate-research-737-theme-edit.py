"""Validate only the separate #737 actual editor-theme/document-edit research artifacts."""
import hashlib
import json
import math
import os
import struct
from pathlib import Path

root = Path(os.environ["RUNNER_TEMP"]) / "markflow-owned-native" / os.environ["MODE"]
manifest = json.loads((root / "build/runtime-package/manifest.json").read_text())
native = json.loads((root / "build/owned-native-file-editor-runtime" / os.environ["EVIDENCE_FILE"]).read_text())
folder = root / "build/owned-native-file-editor-runtime/research737-theme-edit"
observed = json.loads((folder / "observation.json").read_text())
print(json.dumps(observed, indent=2))
assert manifest["source_sha"] == os.environ["SOURCE_SHA"]
assert manifest["run_id"] == os.environ["GITHUB_RUN_ID"] and manifest["run_attempt"] == os.environ["GITHUB_RUN_ATTEMPT"]
assert manifest["platform_version"] == "2026.3"
assert native["ideBuild"] == observed["ideBuild"] == "IU-263.7307.200"
assert native["expectJcef"] is observed["expectJcef"] is (os.environ["EXPECT_JCEF"] == "true")
assert native["selectedShell"] == "MARKFLOW_OWNED_NATIVE_FILE_EDITOR_PRODUCTION"
# A focused research-only terminal ledger, never a substituted canonical native PASS.
assert native["verdict"] == "RESEARCH_ONLY_PASS"
assert [case["id"] for case in native["cases"]] == ["runtime-boundary", "research-737-theme-edit"]
assert all(case["outcome"] == "PASS" for case in native["cases"])
assert observed["schema"] == "markflow-research-737/theme-edit-v1"
assert observed["terminal"] == "OBSERVED" and observed["stage"] == "complete"
assert "currentRow" not in observed
assert all(observed[k] is True for k in (
    "actualThemeEvent", "initialOverlaysRetiredOnTheme", "actualDocumentWriteCommand",
    "themedOverlaysRetiredOnEdit", "savedSyntheticSourceExact", "globalSchemeRestored", "cleanup"
))
assert observed["ownersBefore"] == observed["ownersAfter"]
assert len(observed["ownersBefore"]) == len(observed["ownersOpened"]) == 2
assert all(type(a) is type(b) is int and a >= 0 and b == a+1 for a,b in zip(observed["ownersBefore"], observed["ownersOpened"]))
plain = ("plain", "Plain WavyGlyph end", "PLAIN", [])
triple = ("triple", "Combined ***WavyGlyph*** end", "BOTH", ["EMPHASIS","STRONG"])
link = ("link", "Link [***WavyGlyph***](https://example.invalid/737) end", "BOTH", ["EMPHASIS","LINK","STRONG"])
orig_gain = ("gain", "Outer **outer  WavyGlyph  outer** end", "BOLD", ["STRONG"])
orig_loss = ("loss", "Outer *outer **WavyGlyph** outer* end", "BOTH", ["EMPHASIS","STRONG"])
edit_gain = ("gain", "Outer **outer *WavyGlyph* outer** end", "BOTH", ["EMPHASIS","STRONG"])
edit_loss = ("loss", "Outer *outer   WavyGlyph   outer* end", "ITALIC", ["EMPHASIS"])
original_rows = [plain,triple,orig_gain,orig_loss,link]
edited_rows = [plain,triple,edit_gain,edit_loss,link]
def source_for(rows):
    return "\n\n".join([row[1] for row in rows] + ["Tail caret here."]) + "\n"

initial_source = source_for(original_rows)
edited_source = source_for(edited_rows)
before_span = orig_gain[1] + "\n\n" + orig_loss[1]
after_span = edit_gain[1] + "\n\n" + edit_loss[1]
edit_start = initial_source.index(before_span)
assert observed["editStart"] == edit_start and observed["editEnd"] == edit_start+len(before_span)
assert len(before_span) == len(after_span) and before_span != after_span
assert initial_source[:edit_start]+after_span+initial_source[edit_start+len(before_span):] == edited_source
assert observed["sourceLength"] == len(initial_source) == len(edited_source)
assert observed["caret"] == initial_source.index("Tail caret here.")+2 == edited_source.index("Tail caret here.")+2
assert observed["originalSourceSha256"] == hashlib.sha256(initial_source.encode()).hexdigest()
assert observed["editedSourceSha256"] == hashlib.sha256(edited_source.encode()).hexdigest()
stages = observed["stages"]
assert [stage["id"] for stage in stages] == ["initial", "theme", "edit"]
assert stages[0]["editorBackground"] != stages[1]["editorBackground"] == stages[2]["editorBackground"]
assert stages[0]["scheme"] != stages[1]["scheme"] == stages[2]["scheme"]
assert stages[0]["dark"] is not stages[1]["dark"] and stages[1]["dark"] is stages[2]["dark"]
assert stages[0]["themeEvents"] < stages[1]["themeEvents"] == stages[2]["themeEvents"]
assert stages[0]["configGeneration"] < stages[1]["configGeneration"] == stages[2]["configGeneration"]
assert stages[0]["sourceStamp"] == stages[1]["sourceStamp"] != stages[2]["sourceStamp"]
assert stages[0]["sourceSha256"] == stages[1]["sourceSha256"] == observed["originalSourceSha256"]
assert stages[2]["sourceSha256"] == observed["editedSourceSha256"]
filenames = set()
styles = {"PLAIN","BOLD","ITALIC","BOTH"}
forced_styles = {"BOLD","ITALIC","BOTH"}

def verify_png(name, sha, bounds):
    assert len(bounds) == 4 and all(type(v) is int and v >= 0 for v in bounds)
    assert 1 <= bounds[2] <= 1200 and 1 <= bounds[3] <= 96
    path = folder/(name+'.png')
    assert path.is_file() and not path.is_symlink()
    data = path.read_bytes()
    assert 24 < len(data) <= 1024*1024 and data.startswith(b'\x89PNG\r\n\x1a\n')
    assert data[12:16] == b'IHDR' and struct.unpack('>II',data[16:24]) == tuple(bounds[2:])
    assert hashlib.sha256(data).hexdigest() == sha
    assert path.name not in filenames
    filenames.add(path.name)

def effective(item):
    assert type(item) is dict and set(item)=={'font','segments'}
    cursor=0; fonts=set(); colors=set()
    assert type(item['segments']) is list and item['segments']
    for segment in item['segments']:
        assert set(segment)=={'start','end','font','foreground','effectType','effectColor'}
        assert type(segment['effectType']) is str and segment['effectType']
        assert segment['effectColor']=='NONE' or type(segment['effectColor']) is int and -2**31<=segment['effectColor']<2**31
        assert type(segment['start']) is type(segment['end']) is int and segment['start']==cursor < segment['end']<=len('WavyGlyph')
        assert segment['font'] in styles and type(segment['foreground']) is int and -2**31<=segment['foreground']<2**31
        cursor=segment['end']; fonts.add(segment['font']); colors.add(segment['foreground'])
    assert cursor==len('WavyGlyph')
    style=next(iter(fonts)) if len(fonts)==1 else 'MIXED'
    assert item['font']==style
    return style,colors



actual_by_stage = {}
natural_by_stage = {}
for stage, rows, source in zip(stages, [original_rows,original_rows,edited_rows], [initial_source,initial_source,edited_source]):
    stage_id=stage["id"]
    assert stage["sourceIdentity"] is True and stage["ownerIsolation"] is True and stage["caret"] == observed["caret"]
    assert type(stage["sourceStamp"]) is int and type(stage["themeEvents"]) is int and stage["themeEvents"] >= 0
    assert type(stage["configGeneration"]) is int and stage["configGeneration"] >= 0
    assert type(stage["dark"]) is bool and type(stage["editorBackground"]) is int and -2**31 <= stage["editorBackground"] < 2**31
    assert stage["themeServiceBackground"] == "#{:06x}".format(stage["editorBackground"] & 0xffffff)
    assert isinstance(stage["scheme"],str) and stage["scheme"]
    assert len(stage["viewport"]) == 4 and all(type(v) is int and v >= 0 for v in stage["viewport"])
    assert stage["viewport"][2] > 0 and stage["viewport"][3] > 0
    awt=stage["schemeFontControls"]
    assert set(awt)==styles
    for style,item in awt.items():
        assert item["fontName"] and item["family"] and type(item["javaStyle"]) is int and type(item["canDisplay"]) is bool
        assert type(item["size"]) in (int,float) and math.isfinite(item["size"]) and item["size"] > 0
        verify_png(stage_id+"-awt-"+style,item["sha256"],[0,0,320,80])
    actual={}
    natural={}
    observations=stage["observations"]
    assert [row["id"] for row in observations] == [stage_id+"-"+row[0] for row in rows]
    for (case_id,_,expected,semantics),row in zip(rows,observations):
        case=stage_id+"-"+case_id
        assert row["classifier"] == "EXACT_DISPLAYED_NATIVE_PAINT_AND_LAYOUT"
        assert row["expected"] == expected and row["semantic"] == semantics
        assert type(row["composedOverlayCount"]) is int and row["composedOverlayCount"] == (1 if expected == "BOTH" else 0)
        assert len(row["screenBounds"])==4 and all(type(x) is int for x in row["screenBounds"]) and row["screenBounds"][2:]==row["bounds"][2:]
        assert row["natural"] == row["restored"]
        natural_font,natural_colors=effective(row["naturalEffective"])
        assert row["naturalEffective"] == row["restoredEffective"]
        controls=row["controls"]; offscreen=row["controlsOffscreen"]; layout=row["controlsEffective"]
        assert set(controls)==set(offscreen)==set(layout)==forced_styles and len(set(controls.values()))==3
        assert row["controlsHighlighter"]=={"BOLD":1,"ITALIC":2,"BOTH":3}
        assert all(effective(layout[style])[0]==style for style in forced_styles)
        matches=[style for style,sha in controls.items() if sha==row["natural"]]
        classification=matches[0] if len(matches)==1 else ("PLAIN" if case_id=="plain" and not matches else "UNCLASSIFIED")
        assert row["actual"]==classification==natural_font==expected
        if "LINK" in semantics:
            authority=row["linkAuthority"]
            assert set(authority)=={"referenceHyperlinkKey","layer","exactRange","range","foreground","effectType","effectColor"}
            assert authority["referenceHyperlinkKey"] is True and authority["exactRange"] is True and authority["layer"]==3001
            opening=source.index("[***WavyGlyph***]")
            assert authority["range"]==[opening+1,source.index("]",opening)]
            assert natural_colors=={authority["foreground"]}
            assert type(authority["effectType"]) is str
            if authority["effectColor"]!="NONE":
                assert all(segment["effectType"]==authority["effectType"] and segment["effectColor"]==authority["effectColor"]
                           for segment in row["naturalEffective"]["segments"])
        else:
            assert "linkAuthority" not in row
        for name,sha in [("natural",row["natural"]),("restored",row["restored"]),("natural-offscreen",row["naturalOffscreen"]),("restored-offscreen",row["restoredOffscreen"])]:
            verify_png(case+"-"+name,sha,row["bounds"])
        for style,sha in controls.items():
            verify_png(case+"-"+style,sha,row["bounds"])
            verify_png(case+"-"+style+"-offscreen",offscreen[style],row["bounds"])
        if case_id=="plain":
            color=row["colorControl"]; color_restored=row["colorRestored"]
            assert effective(row["colorEffective"])[1]=={color["rgb"]} and color["rgb"] not in natural_colors
            assert color["screen"]!=row["natural"] and color_restored["screen"]==row["natural"]
            verify_png(case+"-color-control",color["screen"],row["bounds"])
            verify_png(case+"-color-control-offscreen",color["offscreen"],row["bounds"])
            verify_png(case+"-color-restored",color_restored["screen"],row["bounds"])
            verify_png(case+"-color-restored-offscreen",color_restored["offscreen"],row["bounds"])
        actual[case_id]=classification
        natural[case_id]=row["natural"]
    actual_by_stage[stage_id]=actual
    natural_by_stage[stage_id]=natural
# The global color-scheme event must visibly change the actual same-source crop, not just a reported name.
assert all(natural_by_stage["initial"][name] != natural_by_stage["theme"][name] for name in natural_by_stage["initial"])
# Real parser+layout change must add and remove composition in opposite directions, not retain stale identical rows.
assert actual_by_stage["theme"]["gain"]=="BOLD" and actual_by_stage["edit"]["gain"]=="BOTH"
assert actual_by_stage["theme"]["loss"]=="BOTH" and actual_by_stage["edit"]["loss"]=="ITALIC"
assert all(natural_by_stage["theme"][name]!=natural_by_stage["edit"][name] for name in ("gain","loss"))
assert filenames == {p.name for p in folder.glob("*.png")}
print("RESEARCH737_ACTUAL_THEME_EDIT_COMPOSITION_PASS", os.environ["MODE"], json.dumps(actual_by_stage))
