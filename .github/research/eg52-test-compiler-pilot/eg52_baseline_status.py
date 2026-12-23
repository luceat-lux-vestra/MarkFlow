#!/usr/bin/env python3
"""Bounded diagnostic receipt for one MarkFlow baseline attempt, not an A/B claim.
No log excerpts, paths, environment values, exception text or test names are emitted.
Stage/failure markers are observations, never attributed root causes.
"""
import json
from pathlib import Path
import re
import sys
import tempfile
from eg52_hydration_status import bounded_log, STAGE, FAILURE, MAX_LOG_BYTES

PHASES=("prepare","run","verify")
LOGS={
    "prepare":("baseline-prepare.log",),
    "outer":("baseline-public.log",),
    "wrapper":("pilot","a","check.log"),
    "gradle":("pilot","a","runner-temp","markflow-test-hang","check.log"),
    "verify":("baseline-verify.log",),
}
STAGES=("script_entered","budget_checked","environment_prepared","jdk_checked",
        "fresh_receipt_checked","offline_wrapper_invocation","wrapper_returned_zero","receipt_written")
stage_pattern=re.compile(rb"(?m)^EG52_BASELINE_STAGE=("+
    b"|".join(s.encode("ascii") for s in STAGES)+rb")\r?$")
observed_patterns={
    **STAGE,
    "renderer_task_marker":rb"(?m)^> Task :(?:provisionRendererNode|verifyRendererNode)(?:[ \t]|\r?$)",
    "npm_task_marker":rb"(?m)^> Task :npmInstallWebview(?:[ \t]|\r?$)",
    "compiler_task_marker":rb"(?m)^> Task :(?:compileKotlin|compileTestKotlin|compileJava|compileTestJava|compileIntegrationTestKotlin|compileIntegrationTestJava)(?:[ \t]|\r?$)",
    "test_task_marker":rb"(?m)^> Task :(?:test|integrationTest)(?:[ \t]|\r?$)",
    "report_task_marker":rb"(?m)^> Task :(?:koverXmlReport|koverVerify)(?:[ \t]|\r?$)",
}
failure_patterns={
    **FAILURE,
    "gradle_offline_resolution_marker":rb"(?im)^[ \t>]*No cached version of [^\r\n]{1,600} available for offline mode",
    "npm_offline_cache_marker":rb"(?im)^npm (?:error|ERR!) code ENOTCACHED\r?$",
    "kotlin_compilation_error_marker":rb"(?im)^e: [^\r\n]{1,600}",
    "report_task_failed":rb"(?m)^> Task :(?:koverXmlReport|koverVerify) FAILED[ \t]*\r?$",
}
def safe_observations(patterns,segments):
    return [name for name,pattern in patterns.items() if any(re.search(pattern,data) for data in segments)]

def collect(root,phase,exit_code,elapsed_seconds):
    if phase not in PHASES or type(exit_code) is not int or not 1<=exit_code<=255:
        raise ValueError("invalid phase/status")
    if type(elapsed_seconds) is not int or not 0<=elapsed_seconds<=1230:
        raise ValueError("invalid elapsed")
    applicable=("prepare",) if phase=="prepare" else ("prepare","outer","wrapper","gradle")
    if phase=="verify": applicable+=("verify",)
    receipts={name:bounded_log(root,LOGS[name]) for name in applicable}
    statuses={name:receipt[0] for name,receipt in receipts.items()}
    outer=receipts.get("outer",("missing",()))
    stages=tuple(m.group(1).decode("ascii") for segment in outer[1]
                 for m in stage_pattern.finditer(segment))
    # The controlled shell's full ordered prefix is the only credited chronology.
    ordered=(outer[0]=="complete" and bool(stages) and stages==STAGES[:len(stages)]
             and sum(len(re.findall(rb"(?m)^EG52_BASELINE_STAGE=",segment))
                     for segment in outer[1])==len(stages))
    last=stages[-1] if ordered and stages else "unverified"
    marker_lanes=[receipts[name][1] for name in ("wrapper","gradle") if name in receipts]
    segments=tuple(segment for lane in marker_lanes for segment in lane)
    failures=safe_observations(failure_patterns,segments)
    exit_class=("timeout_or_signal_status_not_attributed" if exit_code in (124,137,143)
                else "command_execution_status_not_attributed" if exit_code in (126,127)
                else "other_nonzero_status")
    return {
        "receipt":"eg52_baseline_failure_v1","phase":phase,"exit_code":exit_code,
        "elapsed_seconds":elapsed_seconds,"exit_class":exit_class,
        "log_status":statuses,"log_evidence_complete":all(s=="complete" for s in statuses.values()),
        "controlled_stage_order_verified":ordered,"last_confirmed_stage":last,
        "observed_stage_markers":safe_observations(observed_patterns,segments),
        "observed_failure_markers":failures,"unclassified_failure":not bool(failures),
        "root_cause":"unverified","pair_executed":False,"performance_adoption_claim":False,"verdict":"HOLD",
    }

def selftest():
    checks=0
    def check(cond,label):
        nonlocal checks
        if not cond: raise AssertionError(label)
        checks+=1
    with tempfile.TemporaryDirectory(prefix="eg52-baseline-status-test.") as tmp:
        root=Path(tmp)
        def put(key,data):
            p=root.joinpath(*LOGS[key]);p.parent.mkdir(parents=True,exist_ok=True);p.write_bytes(data);return p
        def marks(stages):
            return b"".join(b"EG52_BASELINE_STAGE="+s.encode()+b"\n" for s in stages)
        r=collect(root,"prepare",1,1);check(r["phase"]=="prepare" and r["log_status"]=={"prepare":"missing"} and r["verdict"]=="HOLD","missing")
        put("prepare",b"prepared private/path")
        outer=put("outer",marks(STAGES[:3])+b"unexpected private-message\n")
        r=collect(root,"run",1,2);check(r["last_confirmed_stage"]=="environment_prepared" and not r["log_evidence_complete"],"early stage")
        check(r["unclassified_failure"] and r["root_cause"]=="unverified","unknown")
        outer.write_bytes(marks(STAGES[:6]))
        wrapper=put("wrapper",b"npm error code ENOTCACHED\nEG52_BASELINE_STAGE=receipt_written\n")
        inner=put("gradle",b"> Task :npmInstallWebview FAILED\n> Task :compileTestKotlin\nNo cached version of PRIVATE-DEPENDENCY available for offline mode.\n")
        r=collect(root,"run",1,10)
        check(r["last_confirmed_stage"]=="offline_wrapper_invocation" and r["log_evidence_complete"],"complete run failure snapshot")
        check(set(r["observed_failure_markers"])=={"npm_offline_cache_marker","npm_error_marker","npm_install_task_failed","gradle_offline_resolution_marker"},"observed failures")
        check(set(r["observed_stage_markers"])=={"npm_task_marker","compiler_task_marker"},"observed stages")
        check(not any(secret in json.dumps(r) for secret in ("PRIVATE-DEPENDENCY","private/path","private-message","ENOTCACHED")),"no dynamic text")
        outer.write_bytes(marks([STAGES[1],STAGES[0]]))
        r=collect(root,"run",1,10);check(not r["controlled_stage_order_verified"] and r["last_confirmed_stage"]=="unverified","out of order")
        outer.write_bytes(marks(STAGES[:2])+b"EG52_BASELINE_STAGE=unknown\n")
        check(not collect(root,"run",1,10)["controlled_stage_order_verified"],"unknown stage invalidates chronology")
        outer.write_bytes(marks(STAGES[:2])+marks(STAGES[:1]))
        check(not collect(root,"run",1,10)["controlled_stage_order_verified"],"duplicate stage")
        outer.write_bytes(marks(STAGES)+b"x"*(MAX_LOG_BYTES+100))
        r=collect(root,"run",1,10);check(r["log_status"]["outer"]=="truncated" and r["last_confirmed_stage"]=="unverified","truncated stage chain")
        outer.write_bytes(marks(STAGES))
        put("verify",b"failure with private/path")
        r=collect(root,"verify",2,15);check(r["phase"]=="verify" and r["last_confirmed_stage"]=="receipt_written" and r["log_evidence_complete"] and r["verdict"]=="HOLD","verify failure")
        wrapper.unlink();wrapper.symlink_to(inner)
        check(collect(root,"run",1,10)["log_status"]["wrapper"]=="unreadable_or_unsafe","no follow")
        inner.write_bytes(b"quoted > Task :test FAILED\nprefix npm error code ENOTCACHED")
        check(collect(root,"run",1,10)["unclassified_failure"],"no false prefixed markers")
        for phase,code,elapsed in (("invalid",1,1),("run",0,1),("run",256,1),("run",1,-1),("run",1,1231)):
            try:collect(root,phase,code,elapsed)
            except ValueError:checks+=1
            else:raise AssertionError("invalid input accepted")
        r=collect(root,"run",124,1200);check(r["exit_class"]=="timeout_or_signal_status_not_attributed" and r["root_cause"]=="unverified","timeout not attributed")
        r=collect(root,"run",127,1);check(r["exit_class"]=="command_execution_status_not_attributed","execution status not attributed")
        check(not r["pair_executed"] and not r["performance_adoption_claim"],"no pair/adoption claim")
    print(f"BASELINE_DIAGNOSTIC_SELFTEST_PASS={checks}")

def main():
    try:
        if sys.argv[1:]==["--self-test"]:
            selftest(); return 0
        if len(sys.argv)!=5: raise ValueError("invalid arguments")
        print(json.dumps(collect(sys.argv[1],sys.argv[2],int(sys.argv[3]),int(sys.argv[4])),sort_keys=True))
        return 0
    except Exception:
        print('{"receipt":"eg52_baseline_failure_v1","diagnostic":"unavailable","verdict":"HOLD"}')
        return 2

if __name__=="__main__":
    sys.exit(main())
