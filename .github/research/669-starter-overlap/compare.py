#!/usr/bin/env python3
"""Independent research pair receipt, proof parity and timing; never a release gate."""
import argparse
from collections import Counter
from datetime import datetime
import json
import os
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET

BASE = Path("build/e2e-evidence/derived-content")
SUITES = {"MarkFlowStarterSharedJcefDerivedContentTest", "MarkFlowStarterDifferentialManifestTest"}
SCHEMA = "markflow-starter-overlap/v1"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def fields(path):
    result = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        key, value = line.split("=", 1)
        require(key not in result, "duplicate proof field")
        result[key] = value
    return result


def identity(arm, root):
    require(arm in ("serial", "overlap"), "unknown arm")
    receipt = json.loads((root / "research-rendezvous.json").read_text())
    require(receipt["schema"] == SCHEMA and receipt["run_id"] == os.environ["GITHUB_RUN_ID"]
            and receipt["run_attempt"] == os.environ["GITHUB_RUN_ATTEMPT"]
            and receipt["source_sha"] == os.environ["GITHUB_SHA"]
            and receipt["platform_version"] == os.environ["STARTER_PLATFORM_VERSION"],
            "rendezvous identity mismatch")
    require(re.fullmatch(r"[0-9a-f]{64}", receipt["plugin_sha256"])
            and type(receipt["artifact_id"]) is int and receipt["artifact_id"] > 0
            and type(receipt["producer_job_id"]) is int and receipt["producer_job_id"] > 0
            and type(receipt["elapsed_ms"]) is int and receipt["elapsed_ms"] >= 0,
            "malformed receipt")
    base = root / BASE
    staged = fields(base / "package-manifest.txt")
    require(staged["source_sha"] == receipt["source_sha"]
            and staged["platform_version"] == receipt["platform_version"]
            and staged["plugin_sha256"] == receipt["plugin_sha256"],
            "actual runtime package manifest differs from Build rendezvous")
    summary = json.loads((base / "differential-manifest/summary.json").read_text())
    require(summary["schema"] == "markflow-stage-d-capture/v1"
            and summary["source_head"] == receipt["source_sha"]
            and summary["expanded_cases"] == 89 and summary["selected_cases"] == 13
            and summary["review_only_cases"] == 3 and summary["capture_failed"] == 0
            and summary["captured_unverified"] == 13 and summary["not_executed"] == 79
            and summary["candidate_structural_failure_count"] == 0
            and summary["capture_contract"] == "capture"
            and summary["full_differential_acceptance"] is False
            and summary["release_eligible"] is False,
            "bounded baseline capture has changed or failed")
    records = sorted((c["case_id"], c["manifest_case_id"], c["classification"], c["capture_status"])
                     for c in summary["cases"])
    require(len(records) == 89 and len({item[0] for item in records}) == 89
            and Counter(item[3] for item in records) == {"CAPTURED_UNVERIFIED":10,"NOT_EXECUTED":79},
            "expected complete manifest case status inventory")
    shared = fields(base / "shared-jcef/shared-result.txt")
    expected_shared = {
        "schema":"markflow-starter-shared-jcef-derived-content/v1",
        "source_head":receipt["source_sha"], "authoritative":"true",
        "baseline_fixture_project_copies":"2", "active_ide_projects":"2",
        "separate_active_projects":"true", "project_switches":"1",
        "same_ide_process":"true", "ide_launch_requests":"1", "shared_ui_scale":"1.0",
        "last_phase":"completed", "production_wiring_passed":"true",
        "differential_preview_passed":"true",
    }
    require(all(shared[key] == value for key,value in expected_shared.items()), "shared JCEF proof mismatch")
    diagnostics = json.loads((base / "diagnostics.json").read_text())
    require(diagnostics["verdict"] == "PASS", "canonical Starter diagnostic gate failed")
    tests = []
    for file in sorted((base / "test-results").glob("*.xml")):
        for tc in ET.parse(file).getroot().iter("testcase"):
            require(not any(tc.find(tag) is not None for tag in ("skipped","error","failure")),
                    "test did not execute successfully")
            tests.append((tc.attrib["classname"], tc.attrib["name"]))
    require(tests and {name.rsplit(".", 1)[-1] for name,_ in tests} == SUITES,
            "unexpected or missing exact derived test classes")
    return {
        "arm":arm, "rendezvous":receipt, "cases":records, "shared":expected_shared,
        "tests":sorted(tests), "diagnostics":"PASS", "manifest_sha256":summary["manifest_sha256"],
    }


def payload(p):
    return {key:value for key,value in p.items() if key not in {"arm","rendezvous"}}


def check_pair(serial, overlap, expected_digest, expected_artifact):
    require(serial["arm"]=="serial" and overlap["arm"]=="overlap", "wrong arm identities")
    require(payload(serial) == payload(overlap), "bounded proof inventories differ")
    for receipt in (serial["rendezvous"],overlap["rendezvous"]):
        require(receipt["plugin_sha256"] == expected_digest and
                str(receipt["artifact_id"]) == expected_artifact,
                "arm did not use independent Build upload")
    a,b=serial["rendezvous"],overlap["rendezvous"]
    require({k:v for k,v in a.items() if k!="elapsed_ms"} ==
            {k:v for k,v in b.items() if k!="elapsed_ms"}, "receipt identity mismatch")


def timings(serial, overlap):
    repo=os.environ["GITHUB_REPOSITORY"]
    run=os.environ["GITHUB_RUN_ID"]
    attempt=os.environ["GITHUB_RUN_ATTEMPT"]
    response=subprocess.run(
        ["gh","api",f"repos/{repo}/actions/runs/{run}/attempts/{attempt}/jobs?per_page=100"],
        capture_output=True, text=True, check=True, timeout=30,
    )
    data=json.loads(response.stdout)
    require(data["total_count"] == len(data["jobs"]), "incomplete timing sample")
    names=["Research exact candidate Build","Research serial derived proof","Research overlap derived proof"]
    chosen={}
    for name in names:
        rows=[item for item in data["jobs"] if item["name"]==name]
        require(len(rows)==1, "ambiguous timing job")
        item=rows[0]
        require(item["status"]=="completed" and item["conclusion"]=="success"
                and str(item["run_attempt"])==attempt and item["head_sha"]==os.environ["GITHUB_SHA"],
                "invalid timing job identity")
        def stamp(text): return datetime.fromisoformat(text.replace("Z","+00:00"))
        chosen[name]={
            "id":item["id"],"start":stamp(item["started_at"]), "end":stamp(item["completed_at"])
        }
    producer,base,candidate=(chosen[name] for name in names)
    require(producer["id"] == serial["rendezvous"]["producer_job_id"], "unexpected Build timing producer")
    origin=min(producer["start"],base["start"],candidate["start"])
    def seconds(delta): return round(delta.total_seconds(),3)
    def arm(row, receipt):
        return {"from_earliest_pair_start_to_proof_completion":seconds(row["end"]-origin),
                "consumer_job_elapsed":seconds(row["end"]-row["start"]),
                "producer_plus_consumer_job_elapsed":seconds(producer["end"]-producer["start"]+row["end"]-row["start"]),
                "rendezvous_ms":receipt["elapsed_ms"]}
    return {"serial":arm(base,serial["rendezvous"]),"overlap":arm(candidate,overlap["rendezvous"]),
            "note":"one prospective pair, different runners/cache conditions, not causal or billed savings"}


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("mode",choices=["capture","compare","self-test"])
    parser.add_argument("--root",type=Path,default=Path("."))
    parser.add_argument("--arm")
    parser.add_argument("--expected-digest")
    parser.add_argument("--expected-artifact")
    args=parser.parse_args()
    if args.mode=="capture":
        result=identity(args.arm,args.root)
        with (args.root / "research-proof.json").open("x") as f:
            json.dump(result,f)
        print(f"RESEARCH_PROOF_PASS arm={args.arm} named_tests={len(result['tests'])}")
    elif args.mode=="compare":
        serial=identity("serial",args.root/"research-669-serial")
        overlap=identity("overlap",args.root/"research-669-overlap")
        check_pair(serial,overlap,args.expected_digest,args.expected_artifact)
        print("RESEARCH_PROOF_PAIR_PASS (not full acceptance or release authority)")
        print(json.dumps(timings(serial,overlap),sort_keys=True))
    else:
        receipt=dict(plugin_sha256="a"*64,artifact_id=7,elapsed_ms=20,producer_job_id=5,source_sha="b"*40)
        a=dict(arm="serial",rendezvous=receipt,cases=["x"])
        b=dict(arm="overlap",rendezvous=dict(receipt,elapsed_ms=40),cases=["x"])
        check_pair(a,b,"a"*64,"7")
        for invalid in (dict(b,cases=[]),dict(b,rendezvous=dict(receipt,artifact_id=8)),
                        dict(b,rendezvous=dict(receipt,source_sha="c"*40))):
            try:
                check_pair(a,invalid,"a"*64,"7")
            except ValueError:
                continue
            raise AssertionError("accepted wrong paired proof")
        print("RESEARCH_COMPARE_NEGATIVE_PASS")


if __name__=="__main__":
    main()
