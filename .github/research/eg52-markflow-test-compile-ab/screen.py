#!/usr/bin/env python3
"""One experimental MarkFlow test-compiler pair. All raw receipts remain runner-local."""
import argparse
import collections
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

BASE = "38afe402c78690a4d4d940263f9b02410d7188c4"
TREE = "5371e03d07a51186b8562d81fbf7e8ddc736590a"
FLAG = "-Xno-optimize"
TARGET = ":compileTestKotlin"
FIX_PATH = Path("src/test/kotlin/eg52experiment/CompilerDiagnosticsControlTest.kt")
FIX_CLASS = "eg52experiment.CompilerDiagnosticsControlTest"
FIX_NAME = "sourceLocationRetained"
PATCH = """
// Scratch-only EG#52 measurement; never a product build edit.
val eg52NoOptimize = providers.gradleProperty("eg52NoOptimize").get()
check(eg52NoOptimize == "false" || eg52NoOptimize == "true")
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>("compileTestKotlin").configure {
    if (eg52NoOptimize == "true") compilerOptions.freeCompilerArgs.add("-Xno-optimize")
}
"""
FIXTURE = """package eg52experiment

import org.junit.Assert.assertEquals
import org.junit.Test

class CompilerDiagnosticsControlTest {
    @Test fun sourceLocationRetained() {
        val error = runCatching { failAtSource() }.exceptionOrNull()
        val frame = requireNotNull(error).stackTrace.first()
        assertEquals("CompilerDiagnosticsControlTest.kt", frame.fileName)
        assertEquals("failAtSource", frame.methodName)
        assertEquals(16, frame.lineNumber)
    }

    private fun failAtSource(): Nothing {
        throw IllegalStateException("EG52 diagnostic control")
    }
}
"""
# Named task graph and outcomes, not log timestamps. Configuration cache is already off.
INIT = r"""
gradle.taskGraph.whenReady { graph ->
    def receipt = new File(System.getenv('EG52_TASK_GRAPH'))
    receipt.text = graph.allTasks.collect { it.path }.join('\n') + '\n'
}
def starts = new java.util.concurrent.ConcurrentHashMap<String,Long>()
def receiptLock = new Object()
gradle.taskGraph.beforeTask { task ->
    if (starts.putIfAbsent(task.path, System.nanoTime()) != null) throw new IllegalStateException('duplicate research task start')
}
gradle.taskGraph.afterTask { task, state ->
    def began = starts.remove(task.path)
    if (began == null) throw new IllegalStateException('missing research task start')
    long elapsed = System.nanoTime() - began
    synchronized (receiptLock) {
        new File(System.getenv('EG52_TASK_STATES')).append([task.path, state.didWork, state.skipped, state.skipMessage ?: '', state.failure != null, elapsed].join('\t') + '\n')
    }
}
"""
SHA = re.compile(r"[0-9a-f]{40}")
STAGE = "INIT"
class Hold(Exception):
    pass

def require(value, reason):
    if not value:
        raise Hold(reason)

def command(args, **kwargs):
    return subprocess.check_output(args, text=True, stderr=subprocess.DEVNULL, **kwargs).strip()

def digest(path, algorithm="sha256"):
    d = hashlib.new(algorithm)
    with path.open("rb") as f:
        for part in iter(lambda: f.read(1024 * 1024), b""):
            d.update(part)
    return d.hexdigest()

def inventory(paths, root):
    return {p.relative_to(root).as_posix(): digest(p) for p in sorted(paths) if p.is_file()}

def check_jdk():
    p = subprocess.run(["java", "-XshowSettings:properties", "-version"], capture_output=True, text=True)
    props = dict(re.findall(r"(?m)^\s*([\w.]+) = (.*)$", p.stderr))
    require(p.returncode == 0 and all(props.get(k)==v for k,v in {
        "java.version": "25.0.5.1", "java.runtime.version": "25.0.5.1+2-LTS",
        "java.vendor": "Azul Systems, Inc.", "os.arch": "aarch64",
    }.items()) and command(["javac","-version"]) == "javac 25.0.5.1", "JDK_EXACT_MISMATCH")

def remaining():
    return int(os.environ["EG52_DEADLINE_EPOCH"]) - int(time.time())

def invoke(args, project, env, receipt, stage, minimum=25):
    global STAGE
    STAGE = stage
    require(remaining() >= minimum, "INSUFFICIENT_JOB_BUDGET")
    receipt.mkdir(parents=True, exist_ok=False)
    out = receipt / "route.log"
    start = time.monotonic_ns()
    with out.open("wb") as f:
        p = subprocess.run(["/usr/bin/time", "-f", "%U %S %M", "-o", str(receipt/"time.txt"),
                            "timeout", "--kill-after=8s", f"{remaining()-8}s", *args],
                           cwd=project, env=env, stdout=f, stderr=subprocess.STDOUT)
    wall = (time.monotonic_ns()-start)/1e9
    if p.returncode != 0:
        # Bounded typed failure; existing native diagnostic wrapper remains active.
        text = out.read_text(errors="replace")
        if "Could not resolve" in text or "No cached version" in text:
            why = "DEPENDENCY_RESOLUTION"
        elif p.returncode == 124:
            why = "TIME_BUDGET"
        else:
            why = "NATIVE_COMMAND_FAILED"
        raise Hold(why)
    m = (receipt/"time.txt").read_text().split()
    require(len(m)==3 and all(re.fullmatch(r"\d+(?:\.\d+)?",x) for x in m), "RESOURCE_RECEIPT")
    return {"wrapper_wall_s":wall,"cpu_s":float(m[0])+float(m[1]),"max_rss_kib":int(m[2])}

def junit(project):
    counts = collections.Counter()
    for path in (project/"build/test-results/test").glob("TEST-*.xml"):
        root=ET.parse(path).getroot()
        for case in root.iter("testcase"):
            name=(case.get("classname"),case.get("name"))
            require(all(name),"JUNIT_IDENTITY")
            status=[k for k in ("error","failure","skipped") if case.find(k) is not None]
            require(not status, "JUNIT_FAILURE_OR_SKIP")
            counts[name+("pass",)]+=1
    require(counts,"JUNIT_EMPTY")
    return counts

def native_test_census(log, expected):
    starts=collections.Counter(tuple(x.rsplit("#",1))+("pass",) for x in re.findall(r"(?m)^MARKFLOW_TEST_START ([^\n]+)$",log))
    ends=collections.Counter(tuple(x.rsplit("#",1))+("pass" if status=="SUCCESS" else status.lower(),)
                             for x,status in re.findall(r"(?m)^MARKFLOW_TEST_END (.+) (SUCCESS|FAILURE|SKIPPED)$",log))
    require(starts==ends==expected,"NATIVE_NAMED_TEST_CENSUS")

def report(rec, project, home, log, userhome=None):
    paths=list((rec/"report").glob("*.json"))
    require(len(paths)==1,"KGP_REPORT_COUNT")
    obj=json.loads(paths[0].read_text())
    require(obj.get("failureMessages")==[],"KGP_REPORT_FAILURE")
    rows=obj.get("buildOperationRecord")
    require(isinstance(rows,list),"KGP_REPORT_SCHEMA")
    entries={}
    for row in rows:
        path=row.get("path")
        if not isinstance(path,str) or not re.search(r":compile[^:]*Kotlin$",path): continue
        require(path not in entries and type(row.get("didWork")) is bool,"KGP_TASK_SCHEMA")
        args=row.get("compilerArguments")
        if args is not None:
            require(isinstance(args,list) and all(isinstance(a,str) for a in args),"KGP_ARGS_SCHEMA")
            args=[a.replace(str(project),"<PROJECT>").replace(str(home),"<GRADLE_HOME>") for a in args]
            if userhome is not None:
                args=[a.replace(str(userhome),"<USER_HOME>") for a in args]
        entries[path]={"args":args,"did_work":row["didWork"],"skip":row.get("skipMessage")}
        if path!=TARGET: continue
        require(row["didWork"] and not row.get("skipMessage") and row.get("isFromKotlinPlugin") is True and args,"TARGET_NOT_EXECUTED")
        t=row.get("totalTimeMs")
        require(type(t) is int and t>0,"TARGET_WALL_INVALID")
        pairs=row["buildMetrics"]["buildTimes"]["buildTimesNs"]
        require(isinstance(pairs,list),"KGP_PHASE_SCHEMA")
        metrics={}
        for x in pairs:
            require(isinstance(x,list) and len(x)==2 and isinstance(x[0],dict),"KGP_PHASE_PAIR")
            key=x[0].get("name"); value=x[1]
            require(isinstance(key,str) and key not in metrics and type(value) is int and value>=0,"KGP_PHASE_VALUE")
            metrics[key]=value
        phase=metrics.get("RUN_COMPILATION")
        require(type(phase) is int and 0<phase<=t*1000000+10000000,"KGP_COMPILER_PHASE_MISSING")
        entries[path].update(task_s=t/1000,phase_s=phase/1e9)
    require(TARGET in entries,"TARGET_REPORT_MISSING")
    require(not re.search(r"(?im)(unsupported|unknown|ignored|not supported)[^\n]*-Xno-optimize|-Xno-optimize[^\n]*(unsupported|unknown|ignored|not supported)",log),"UNSUPPORTED_FLAG")
    return entries

def compare_args(a,b):
    require(a.keys()==b.keys(),"KOTLIN_TASK_INVENTORY_MISMATCH")
    for k in a:
        x,y=a[k],b[k]
        require(x["did_work"]==y["did_work"] and x["skip"]==y["skip"],"KOTLIN_EXECUTION_MISMATCH")
        aa,ba=x["args"],y["args"]
        if aa is None:
            require(ba is None and k!=TARGET,"KOTLIN_ARGUMENT_ABSENT")
        else:
            require(isinstance(ba,list) and FLAG not in aa and ba.count(FLAG)==int(k==TARGET)
                    and [v for v in ba if v!=FLAG]==aa,"COMPILER_ARG_PARITY")

def task_receipt(rec):
    graph=(rec/"graph.txt").read_text().splitlines()
    lines=[x.split("\t") for x in (rec/"states.txt").read_text().splitlines()]
    require(bool(graph) and len(set(graph))==len(graph) and set(graph)=={x[0] for x in lines}
            and len(lines)==len(graph) and all(len(x)==6 and x[4]=="false" and x[5].isdecimal() and int(x[5])>=0 for x in lines),"TASK_GRAPH_SCHEMA")
    states={x[0]:tuple(x[1:5]) for x in lines}
    timings={x[0]:int(x[5])/1e9 for x in lines}
    for k in (TARGET,":test"):
        require(k in states and states[k][:2]==("true","false") and states[k][2]=="","TARGET_OR_TEST_NOT_EXECUTED")
    return graph,states,timings

def gradle_time(log):
    matches=re.findall(r"(?m)^BUILD SUCCESSFUL in (?:(\d+)h\s*)?(?:(\d+)m\s*)?(?:(\d+)s)?\s*$",log)
    require(len(matches)==1 and any(matches[0]),"GRADLE_COMPLETION")
    h,m,s=(int(x or 0) for x in matches[0]); result=3600*h+60*m+s
    require(result>0,"GRADLE_TIME_ZERO")
    return result

def debug_signature(path):
    # Class-file parser: compare source name, method descriptors, source-line sets
    # and local-variable names/signatures (not bytecode PC ranges, which may change).
    stream=io.BytesIO(path.read_bytes())
    def read(n):
        v=stream.read(n); require(len(v)==n,"CLASS_TRUNCATED"); return v
    def u1(): return read(1)[0]
    def u2(): return struct.unpack(">H",read(2))[0]
    def u4(): return struct.unpack(">I",read(4))[0]
    require(read(4)==b"\xca\xfe\xba\xbe","CLASS_HEADER")
    read(4); count=u2(); cp={}; i=1
    while i<count:
        k=u1()
        if k==1: cp[i]=read(u2())
        elif k in (3,4): read(4)
        elif k in (5,6): read(8); i+=1
        elif k in (7,8,16,19,20): read(2)
        elif k in (9,10,11,12,17,18): read(4)
        elif k==15: read(3)
        else: raise Hold("CLASS_CONSTANT_POOL")
        i+=1
    read(6); read(2*u2())
    def attrs():
        return [(cp[u2()],read(u4())) for _ in range(u2())]
    for _ in range(u2()):
        read(6); attrs()
    methods={}
    for _ in range(u2()):
        read(2); name=cp[u2()]; desc=cp[u2()]
        for key,value in attrs():
            if key!=b"Code": continue
            tmp=stream; stream=io.BytesIO(value)
            read(4); read(u4()); read(8*u2())
            m={}
            for attr,data in attrs():
                hold=stream; stream=io.BytesIO(data)
                if attr==b"LineNumberTable":
                    lines=[]
                    for _ in range(u2()): read(2); lines.append(u2())
                    m["lines"]=sorted(set(lines))
                elif attr in (b"LocalVariableTable",b"LocalVariableTypeTable"):
                    local=[]
                    for _ in range(u2()):
                        read(4); local.append((cp[u2()],cp[u2()])); read(2)
                    m[attr]=sorted(set(local))
                stream=hold
            methods[(name,desc)]=m
            stream=tmp
    source=[v for k,v in attrs() if k==b"SourceFile"]
    require(len(source)<=1,"CLASS_SOURCE_ATTRIBUTE")
    return (cp[struct.unpack(">H",source[0])[0]] if source else None,methods)

def production_inventory(project):
    root=project/"build/classes"
    return inventory(list((root/"kotlin/main").rglob("*.class"))+list((root/"java/main").rglob("*.class")),root)

def class_receipts(project):
    root=project/"build/classes"
    production=production_inventory(project)
    test={p.relative_to(root).as_posix():debug_signature(p) for p in (root/"kotlin/test").rglob("*.class")}
    require(production and test and any(source and any(v.get("lines") for v in methods.values()) for source,methods in test.values()),"CLASS_DEBUG_EVIDENCE")
    return production,test

def coverage(project):
    path=project/"build/reports/kover/report.xml"
    require(path.is_file(),"COVERAGE_REPORT_MISSING")
    def norm(e):
        return (e.tag,tuple(sorted(e.attrib.items())),tuple(sorted((norm(x) for x in e),key=repr)))
    root=ET.parse(path).getroot(); require(list(root.iter("counter")),"COVERAGE_EMPTY")
    return norm(root)

def scratch(project):
    with (project/"build.gradle.kts").open("a") as f:f.write(PATCH)
    control=project/FIX_PATH
    require(not control.exists(),"FIXTURE_PATH_EXISTS")
    control.parent.mkdir(parents=True,exist_ok=True);control.write_text(FIXTURE)

def clone(source,dest):
    subprocess.run(["git","clone","--local","--no-hardlinks","--quiet",str(source),str(dest)],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    subprocess.run(["git","-C",str(dest),"checkout","--detach","--quiet",BASE],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    require(command(["git","-C",str(dest),"rev-parse","HEAD"])==BASE and command(["git","-C",str(dest),"rev-parse","HEAD^{tree}"])==TREE,"SOURCE_IDENTITY")

def check_scope(project, frozen, patched=True):
    require(command(["git","-C",str(project),"rev-parse","HEAD"])==BASE,"SOURCE_DRIFT")
    changed=command(["git","-C",str(project),"diff","HEAD","--name-only"])
    require(changed==("build.gradle.kts" if patched else ""),"TRACKED_SOURCE_DRIFT")
    if patched:
        require((project/"build.gradle.kts").read_bytes()==(frozen/"build.gradle.kts").read_bytes()+PATCH.encode()
                and (project/FIX_PATH).read_text()==FIXTURE,"SCRATCH_SOURCE_DRIFT")
    require(command(["git","-C",str(project),"ls-files","--others","--exclude-standard","--","src"])==(FIX_PATH.as_posix() if patched else ""),"UNTRACKED_SOURCE_DRIFT")

def deps(home):
    modules=home/"caches/modules-2/files-2.1"
    pins={
      "idea/idea/2026.3/c834deaf984862ce2981b00fd17d93ac597ef19b/idea-2026.3-aarch64.tar.gz":"c834deaf984862ce2981b00fd17d93ac597ef19b",
      "org.nodejs/node/26.15.1/86283e3359d968c45f36236adb47d0e3aa74b803/node-26.15.1-linux-arm64.tar.gz":"86283e3359d968c45f36236adb47d0e3aa74b803",
      "org.jetbrains.kotlin/kotlin-gradle-plugin/2.4.21/d2b2862980453fbeb168a03dddd488d6191924df/kotlin-gradle-plugin-2.4.21-gradle96.jar":"d2b2862980453fbeb168a03dddd488d6191924df",
      "org.jetbrains.kotlin/kotlin-compiler-embeddable/2.4.21/3cd9c37c505fb9879e03ebeaf91d9c9500ab6eca/kotlin-compiler-embeddable-2.4.21.jar":"3cd9c37c505fb9879e03ebeaf91d9c9500ab6eca",
    }
    for name,expected in pins.items():
        require((modules/name).is_file() and digest(modules/name,"sha1")==expected,"DEPENDENCY_ARTIFACT_MISMATCH")
    infos=list((home/"caches/9.9.4/transforms").glob("*/transformed/extracted/product-info.json"))
    require(any(str(x.get("buildNumber","")).removeprefix("IU-")=="263.7307.200" and x.get("version")=="2026.3"
                for x in (json.loads(p.read_text()) for p in infos)),"IDE_BUILD_MISMATCH")
    return inventory(modules.rglob("*"),modules)

def env_for(home, userhome, npm, tmp, rec):
    env=dict(os.environ)
    env.update(GRADLE_USER_HOME=str(home),HOME=str(userhome),npm_config_cache=str(npm),
               RUNNER_TEMP=str(tmp),CI="true",JAVA_LTS_MAJOR="25",
               EG52_TASK_GRAPH=str(rec/"graph.txt"),EG52_TASK_STATES=str(rec/"states.txt"),
               JAVA_TOOL_OPTIONS="-Duser.home="+str(userhome))
    tmp.mkdir(parents=True,exist_ok=True)
    return env

def options(rec, mode, init, offline=True):
    return ["--no-daemon","-Pkotlin.compiler.execution.strategy=in-process",
            "-Pkotlin.build.report.output=json","-Pkotlin.build.report.include_compiler_arguments=true",
            f"-Pkotlin.build.report.json.directory={rec/'report'}","--init-script",str(init),
            f"-Peg52NoOptimize={str(mode).lower()}",*(["--offline"] if offline else [])]

def native(project,home,userhome,npm,rec,mode,init,offline=True):
    env=env_for(home,userhome,npm,rec.parent/"runtime",rec)
    if offline: env["npm_config_offline"]="true"
    # The exact ordinary full-qualification check wrapper is retained. Both arms
    # use equal explicit cold in-process Kotlin compilation; not a native daemon-speed claim.
    cmd=["xvfb-run","-a","-s","-screen 0 1920x1080x24","bash",
         ".github/scripts/run-test-with-diagnostics.sh",*options(rec,mode,init,offline),
         "-PrendererNodeVersion=26.15.1","compileTestKotlin","--rerun","test","--rerun"]
    res=invoke(cmd,project,env,rec,"ARM_"+("B" if mode else "A"))
    log=(rec.parent/"runtime/markflow-test-hang/check.log").read_text(errors="replace")
    require("Renderer Node resolved: 26.15.1" in log,"NODE_RECEIPT")
    return res|{"log":log}

def remove_target_only(project):
    for rel in ("build/classes/kotlin/test","build/kotlin/compileTestKotlin",
                "build/test-results/test","build/reports/tests/test","build/reports/kover"):
        p=project/rel
        if p.exists(): shutil.rmtree(p)

def allocated_size(root):
    return sum(p.lstat().st_blocks*512 for p in root.rglob("*") if p.is_file() and not p.is_symlink())

def copy_tree(source,dest):
    require(shutil.disk_usage(dest.parent).free > allocated_size(source)+1024**3,"INSUFFICIENT_SNAPSHOT_DISK")
    # A symlink into the writable baseline would violate arm independence.
    for link in source.rglob("*"):
        if link.is_symlink():
            target=Path(os.readlink(link))
            require(not target.is_absolute() and link.resolve(strict=False).is_relative_to(source.resolve()),"EXTERNAL_SNAPSHOT_LINK")
    require(remaining()>15,"INSUFFICIENT_COPY_BUDGET")
    p=subprocess.run(["timeout","--kill-after=3s",f"{remaining()-8}s","cp","-a","--reflink=auto",str(source),str(dest)],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    require(p.returncode==0,"SNAPSHOT_COPY_FAILED")


def run(work,source,census_path):
    global STAGE
    frozen=work/"frozen"
    clone(source,frozen)
    check_jdk()
    require(FIXTURE.splitlines()[15].strip().startswith("throw "),"CONTROL_LINE")
    require("kotlin = \"2.4.21\"" in (frozen/"gradle/libs.versions.toml").read_text(),"KGP_VERSION")
    require("distributionSha256Sum=b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b" in (frozen/"gradle/wrapper/gradle-wrapper.properties").read_text(),"GRADLE_WRAPPER_PIN")
    census=json.loads(census_path.read_text())
    require(census["source"]==BASE and census["run"]==51823359671 and len(census["tests"])==328,"CENSUS_SOURCE")
    expected=collections.Counter(map(tuple,census["tests"]))
    require(len(expected)==328 and all(x[2]=="pass" for x in expected),"CENSUS_INVALID")
    expected[(FIX_CLASS,FIX_NAME,"pass")]+=1
    init=work/"research.init.gradle";init.write_text(INIT)
    # Retain standard restored dependency/build cache, but write only to job-local
    # cache copies on the research runner. Preflight and hydration are not product measurements.
    baseline=Path(os.environ.get("GRADLE_USER_HOME",str(Path.home()/".gradle"))).resolve()
    userhome=work/"home";userhome.mkdir(); npm=work/"npm"; npm.mkdir()
    STAGE="KGP_PREFLIGHT"
    pre=[]
    for mode in (False,True):
        p=work/("pre-b" if mode else "pre-a");p.mkdir()
        for f in ("gradlew","gradle/wrapper/gradle-wrapper.jar","gradle/wrapper/gradle-wrapper.properties"):
            q=p/f;q.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(frozen/f,q)
        (p/"settings.gradle.kts").write_text('pluginManagement { repositories { mavenCentral(); gradlePluginPortal() } }\nrootProject.name="eg52-preflight"\n')
        (p/"build.gradle.kts").write_text('plugins { id("org.jetbrains.kotlin.jvm") version "2.4.21" }\nrepositories { mavenCentral() }\nkotlin { jvmToolchain(25) }\ndependencies { testImplementation("junit:junit:4.13.2") }\n')
        (p/"src/main/kotlin").mkdir(parents=True);(p/"src/main/kotlin/Main.kt").write_text("fun sample(i: Int)=i+1\n")
        scratch(p);rec=p/"receipt"
        env=env_for(baseline,userhome,npm,p/"tmp",rec)
        args=["./gradlew","--console=plain","--no-build-cache",*options(rec,mode,init,False),"check"]
        invoke(args,p,env,rec,"KGP_PREFLIGHT_"+("B" if mode else "A"))
        log=(rec/"route.log").read_text(errors="replace")
        require(junit(p)==collections.Counter({(FIX_CLASS,FIX_NAME,"pass"):1}),"PREFLIGHT_DIAGNOSTIC_CONTROL")
        pre.append(report(rec,p,baseline,log,userhome))
    compare_args(*pre)
    print("KGP_2_4_21_ACTUAL_FLAG_SCHEMA_CONTROL_PASS")
    # Warm a single native check baseline with the existing read-only-restored cache.
    # This is setup, not an additional measured comparison. No retry.
    STAGE="HYDRATION"
    hydrated=work/"hydrated"; clone(source,hydrated)
    rec=work/"hydration";env=env_for(baseline,userhome,npm,work/"hydration-runtime",rec)
    # Online hydration uses the native dynamic LTS resolver: this project allows
    # rendererNodeVersion override ONLY when Gradle is offline. Verify observed
    # exact version before cloning the cache and using the offline pin.
    args=["xvfb-run","-a","-s","-screen 0 1920x1080x24","bash",".github/scripts/run-test-with-diagnostics.sh",
          "--no-daemon","-Pkotlin.compiler.execution.strategy=in-process"]
    invoke(args,hydrated,env,rec,"HYDRATION",minimum=300)
    hydration_log=(work/"hydration-runtime/markflow-test-hang/check.log").read_text(errors="replace")
    require("Renderer Node resolved: 26.15.1 (lts/*)" in hydration_log,"HYDRATION_NODE_VERSION")
    require(junit(hydrated)==collections.Counter({k:v for k,v in expected.items() if k[0]!=FIX_CLASS}),"HYDRATION_CENSUS")
    verify=deps(baseline)
    frozen_production=production_inventory(hydrated)
    require(frozen_production,"HYDRATION_MAIN_CLASSES_MISSING")
    check_scope(hydrated,frozen,False)
    # Copy an identical immutable prehydrated baseline for each arm. Never hard-link
    # writable Gradle/project state. Fail closed for insufficient disk/time instead.
    results=[]
    for mode in (False,True):
        arm=work/("b" if mode else "a");arm.mkdir()
        STAGE="SNAPSHOT_"+("B" if mode else "A")
        require(remaining()>=120,"INSUFFICIENT_ARM_BUDGET")
        project=arm/"checkout";home=arm/"gradle";armnpm=arm/"npm";armuser=arm/"home"
        
        required=(allocated_size(hydrated)+allocated_size(baseline)+allocated_size(npm)+allocated_size(userhome))
        require(shutil.disk_usage(arm).free>required+2*1024**3,"INSUFFICIENT_TOTAL_SNAPSHOT_DISK")
        copy_tree(hydrated,project); copy_tree(baseline,home); copy_tree(npm,armnpm); copy_tree(userhome,armuser)
        require(deps(home)==verify,"CACHED_DEPENDENCY_INVENTORY")
        scratch(project);remove_target_only(project)
        check_scope(project,frozen)
        rec=arm/"receipt"
        data=native(project,home,armuser,armnpm,rec,mode,init)
        log=data.pop("log")
        data["gradle_s"]=gradle_time(log)
        require(junit(project)==expected,"PRODUCT_JUNIT_CENSUS")
        native_test_census(log,expected)
        data["compiler"]=report(rec,project,home,log,armuser)
        data["graph"],data["states"],data["timings"]=task_receipt(rec)
        t=data["timings"][TARGET]; kgp=data["compiler"][TARGET]["task_s"];require(t>0 and abs(t-kgp)<=max(2,t*0.10),"TARGET_TIMING_PARITY")
        data["production"],data["debug"]=class_receipts(project)
        require(data["production"]==frozen_production,"MAIN_CLASSES_DIFFER_FROM_HYDRATION")
        data["coverage"]=coverage(project)
        require(deps(home)==verify,"DEPENDENCY_INVENTORY_DRIFT")
        check_scope(project,frozen)
        results.append(data)
        # Release disposable copies only. Keep raw receipts in runner-local temp;
        # no uploaded artifacts. Removal makes room for the equal B snapshot.
        shutil.rmtree(project);shutil.rmtree(home);shutil.rmtree(armnpm);shutil.rmtree(armuser)
    result=compare(*results)
    print(json.dumps(result,sort_keys=True))

def compare(a,b):
    compare_args(a["compiler"],b["compiler"])
    for k in ("graph","states","production","debug","coverage"):
        require(a[k]==b[k],"PARITY_"+k.upper())
    for task in (":compileKotlin",):
        require(task in a["states"] and a["states"][task][2] in ("UP-TO-DATE","FROM-CACHE"),"PRODUCTION_COMPILE_NOT_REUSED")
    at,bt=a["timings"][TARGET],b["timings"][TARGET]
    ac,bc=a["compiler"][TARGET]["phase_s"],b["compiler"][TARGET]["phase_s"]
    gain=at-bt
    gain_pct=100*gain/at
    material=(gain>=5 and gain_pct>=15 and bc<=ac and b["gradle_s"]<=a["gradle_s"]
              and b["wrapper_wall_s"]<=a["wrapper_wall_s"] and b["cpu_s"]<=a["cpu_s"])
    return {"verdict":"SCREEN_PROMISING" if material else "KEEP","pair_qualified":True,
            "arm_order":"A_then_B","test_names_per_arm":329,"test_product_count":328,
            "target_task_s":[round(at,6),round(bt,6)],"kgp_task_s":[a["compiler"][TARGET]["task_s"],b["compiler"][TARGET]["task_s"]],"target_improvement_pct":round(gain_pct,3),
            "run_compilation_s":[ac,bc],"gradle_check_s":[a["gradle_s"],b["gradle_s"]],
            "outer_wrapper_s":[round(a["wrapper_wall_s"],3),round(b["wrapper_wall_s"],3)],
            "route_cpu_s":[a["cpu_s"],b["cpu_s"]],"route_max_rss_kib":[a["max_rss_kib"],b["max_rss_kib"]],
            "same_named_tests_and_debug":True,"production_output_unchanged":True,
            "scope":"Gradle check only; full native Build and separate Chrome/webview jobs excluded; cold in-process matched arms; exploratory one pair; no adoption"}

def selftest():
    import copy
    base={"compiler":{TARGET:{"args":["-Xjdk-release=25"],"did_work":True,"skip":None,"task_s":30,"phase_s":25}},
          "graph":[":compileKotlin",TARGET,":test"],"timings":{TARGET:30},"states":{":compileKotlin":("false","true","FROM-CACHE","false"),TARGET:("true","false","","false"),":test":("true","false","","false")},
          "production":{"main":"hash"},"debug":{"test":("source",{("method","desc"):{"lines":[16]}})},"coverage":("counter",),
          "gradle_s":130,"wrapper_wall_s":140.0,"cpu_s":90,"max_rss_kib":12345}
    b=copy.deepcopy(base);b["compiler"][TARGET]["args"].append(FLAG);b["compiler"][TARGET]["task_s"]=23;b["timings"][TARGET]=23;b["compiler"][TARGET]["phase_s"]=18
    b["gradle_s"]=123;b["wrapper_wall_s"]=134;b["cpu_s"]=85
    require(compare(base,b)["verdict"]=="SCREEN_PROMISING","SELFTEST_POSITIVE")
    for key in ("graph","states","production","debug","coverage"):
        bad=copy.deepcopy(b);bad[key]={}
        try: compare(base,bad)
        except Hold: pass
        else: raise AssertionError("expected parity fail")
    for change in ("missing","extra"):
        bad=copy.deepcopy(b);bad["compiler"][TARGET]["args"]=[] if change=="missing" else ["-Xjdk-release=25",FLAG,"-other"]
        try: compare(base,bad)
        except Hold: pass
        else: raise AssertionError("expected flag fail")
    bad=copy.deepcopy(b);bad["compiler"][TARGET]["task_s"]=25.1;bad["timings"][TARGET]=25.1
    require(compare(base,bad)["verdict"]=="KEEP","SELFTEST_ABSOLUTE")
    bad=copy.deepcopy(b);bad["wrapper_wall_s"]=141
    require(compare(base,bad)["verdict"]=="KEEP","SELFTEST_ROUTE_REGRESSION")
    require(FIXTURE.splitlines()[15].strip().startswith("throw "),"SELFTEST_CONTROL_LINE")
    print("SELFTEST PASS: seven parity negatives, two KEEP screens, one positive")

if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("--selftest",action="store_true");p.add_argument("--work",type=Path);p.add_argument("--source",type=Path);p.add_argument("--census",type=Path);args=p.parse_args()
    try:
        if args.selftest:selftest()
        else:run(args.work,args.source,args.census)
    except Hold as e:
        # Fixed typed identifiers only. Never emit paths, raw reports or compiler logs.
        print("EG52 HOLD stage="+STAGE+" reason="+str(e),file=sys.stderr);sys.exit(2)
    except Exception:
        print("EG52 HOLD stage="+STAGE+" reason=RECEIPT_OR_COMMAND_ERROR",file=sys.stderr);sys.exit(2)
