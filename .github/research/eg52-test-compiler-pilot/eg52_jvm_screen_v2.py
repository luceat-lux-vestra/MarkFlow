#!/usr/bin/env python3
"""EG52 read-only/public research A/B preparation and local evidence validation.
Never dispatch, publish, merge, modify source checkout, or run Gradle itself.
Run generated scripts only in an independently approved single standard runner
job with timeout-minutes=20 and no secrets/private caches/artifact uploads.
"""
import argparse
import collections
import hashlib
import json
import pathlib
import re
import shlex
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent
CENSUS_SHA = 'bba2902db6b7808c921ca740a430ee64a07d70808ba791e5adc92643e6f491ef'
REPOS = {
 'MarkFlow': ('d9c387dd6e6e486536b5149967002de0ff92a1d3','3e37a9f28ac4473d87ca584806932492a9adc1e2'),
 'zMyBatis': ('47aec95236165c72beec59033cabf61ef11a3781','b3084609eca61913c36291545dc96b603e0ea640'),
}
ARMS = (('a',False),('b',True))
FLAG='-Xno-optimize'
TARGET=':compileTestKotlin'
FIXTURE_CLASS='eg52experiment.CompilerDiagnosticsControlTest'
FIXTURE_NAME='sourceLocationRetained'
FIXTURE_PATH=pathlib.Path('src/test/kotlin/eg52experiment/CompilerDiagnosticsControlTest.kt')
PATCH='''
// EG #52 scratch-only, never part of ordinary CI or a release.
val eg52NoOptimize = providers.gradleProperty("eg52NoOptimize").get()
check(eg52NoOptimize == "true" || eg52NoOptimize == "false")
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>("compileTestKotlin").configure {
    if (eg52NoOptimize == "true") {
        compilerOptions.freeCompilerArgs.add("-Xno-optimize")
    }
}
'''
FIXTURE='''package eg52experiment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class CompilerDiagnosticsControlTest {
    @Test fun sourceLocationRetained() {
        val error = runCatching { failAtSource() }.exceptionOrNull()
        assertNotNull(error)
        val frame = requireNotNull(error).stackTrace.first()
        assertEquals("CompilerDiagnosticsControlTest.kt", frame.fileName)
        assertEquals("failAtSource", frame.methodName)
        assertEquals(18, frame.lineNumber)
    }

    private fun failAtSource(): Nothing {
        throw IllegalStateException("EG52 diagnostic control")
    }
}
'''
PRE_SETTINGS='''pluginManagement { repositories { mavenCentral(); gradlePluginPortal() } }
rootProject.name = "eg52-schema-preflight"
'''
PRE_BUILD='''plugins { id("org.jetbrains.kotlin.jvm") version "2.5.0" }
repositories { mavenCentral() }
kotlin { jvmToolchain(25) }
dependencies { testImplementation("junit:junit:4.13.2") }
'''+PATCH
PRE_MAIN='package eg52experiment\nfun checksum(value: Int): Int = value + 1\n'


def require(c,msg):
    if not c: raise ValueError(msg)

def sha(p): return hashlib.sha256(p.read_bytes()).hexdigest()
def blob(data): return hashlib.sha1(b'blob %d\0'%len(data)+data).hexdigest()
def git(p,*a):return subprocess.check_output(['git','-C',str(p),*a],text=True).strip()
def write(p,s):p.parent.mkdir(parents=True,exist_ok=True);p.write_text(s,encoding='utf-8')

def census():
    p=ROOT/'expected_root_census.json'
    require(sha(p)==CENSUS_SHA,'pinned expected test census digest drift')
    c=json.loads(p.read_text())
    for repo,n in [('MarkFlow',307),('zMyBatis',285)]:
        require(c[repo]['source']==REPOS[repo][0] and len(c[repo]['tests'])==n and len(set(map(tuple,c[repo]['tests'])))==n,'pinned test census invalid')
    return c

def freeze(repo,source,out,cache):
    require(repo in REPOS,'HOLD unsupported or unrequalified repo/compiler')
    source,out,cache=[pathlib.Path(x).resolve() for x in (source,out,cache)]
    ref,expected=REPOS[repo]
    require(source.is_dir() and cache.is_dir(),'source or public-only local dependency home missing')
    require(not out.exists() and source not in out.parents and out not in source.parents and cache not in out.parents and out not in cache.parents,'fresh separate output required')
    require(cache!=pathlib.Path.home()/'.gradle','explicit isolated runner-local Gradle home required')
    require(git(source,'rev-parse','HEAD')==ref and not git(source,'status','--porcelain'),'exact clean frozen source required')
    require(blob((source/'build.gradle.kts').read_bytes())==expected,'frozen build script differs')
    return source,out,cache

def generate_run(repo,mode,project,receipt,cache,preflight=False,node='',diagnostic_baseline=False):
    require(not diagnostic_baseline or (repo=='MarkFlow' and mode is False and not preflight),
            'diagnostic stages permitted only for MarkFlow baseline product arm')
    def mark(stage):
        return 'printf "%s\\n" "EG52_BASELINE_STAGE='+stage+'"\n' if diagnostic_baseline else ''
    q=shlex.quote
    props=['--no-build-cache','--console=plain','-Pkotlin.build.report.output=json','-Pkotlin.build.report.include_compiler_arguments=true',f'-Pkotlin.build.report.json.directory={receipt/"report"}','-Peg52NoOptimize='+str(mode).lower()]
    if preflight:
        cmd=['./gradlew','--no-daemon',*props,'check']
    else:
        props.append('--offline')
        if repo=='MarkFlow':
            # The frozen diagnostics wrapper supplies its own --console=plain.
            # Keep direct-Gradle preflight flags unchanged.
            props.remove('--console=plain')
            props.append('-PrendererNodeVersion='+node)
            cmd=['xvfb-run','-a','-s','-screen 0 1920x1080x24','bash','.github/scripts/run-test-with-diagnostics.sh',*props]
        else:
            cmd=['./gradlew','--max-workers=1','-Pkotlin.daemon.jvmargs=-Xmx2g','-PzmybatisE2eTaskTiming=true',*props,'check',':core:check',':mybatis-engine:check']
    initial=f'''#!/usr/bin/env bash
set -euo pipefail
{mark('script_entered')}# Outer approved standard runner must have timeout-minutes: 20. This check is not a substitute.
[[ "${{EG52_PUBLIC_RESEARCH_JOB:-}}" = "1" ]]
[[ "${{EG52_JOB_DEADLINE_EPOCH:-}}" =~ ^[0-9]+$ ]]
remaining=$(( EG52_JOB_DEADLINE_EPOCH - $(date +%s) ))
(( remaining > 0 && remaining <= 1200 ))
{mark('budget_checked')}cd {q(str(project))}
export GRADLE_USER_HOME={q(str(cache))}
export RUNNER_TEMP={q(str(receipt/'runner-temp'))}
export CI=true JAVA_LTS_MAJOR=25
unset GH_TOKEN GITHUB_TOKEN
mkdir -p "$RUNNER_TEMP"
{mark('environment_prepared')}: "${{JAVA_HOME:?Set exact public JDK25 JAVA_HOME}}"
"$JAVA_HOME/bin/java" -version > {q(str(receipt/'java-version.txt'))} 2>&1
"$JAVA_HOME/bin/javac" -version >> {q(str(receipt/'java-version.txt'))} 2>&1
grep -Eq 'version "25[.]|version "25"' {q(str(receipt/'java-version.txt'))}
{mark('jdk_checked')}test ! -e {q(str(receipt/'elapsed-ns.txt'))}
test ! -e {q(str(receipt/'check.log'))}
test ! -e {q(str(receipt/'report'))}
{mark('fresh_receipt_checked')}start=$(date +%s%N)
'''
    if not preflight: initial+='export npm_config_offline=true\n'
    initial+=mark('offline_wrapper_invocation')
    # No stdout from raw compiler/test report; local scratch only.
    body='timeout --kill-after=15s "${remaining}s" '+shlex.join(cmd)+f' > {q(str(receipt/"check.log"))} 2>&1\n'
    if repo=='zMyBatis' and not preflight:
        body+=f'''if grep -Eq 'AsyncLog\\.log|Worker exited due to exception|TestLoggerAssertionError|IllegalStateException: Check failed' {q(str(receipt/'check.log'))}; then
 echo 'Hidden IntelliJ test-harness failure' >&2; exit 1
fi
'''
    return initial+body+mark('wrapper_returned_zero')+f'end=$(date +%s%N)\nprintf "%s\\n" "$((end-start))" > {q(str(receipt/"elapsed-ns.txt"))}\n{mark("receipt_written")}echo "EG52 arm finished; raw reports stay local"\n'

def prepare_preflight(args):
    source,out,cache=freeze(args.repo,args.source,args.out,args.gradle_home)
    out.mkdir(parents=True,exist_ok=False)
    for arm,mode in ARMS:
        rec=out/arm; project=rec/'checkout';project.mkdir(parents=True)
        for file in ('gradlew','gradle/wrapper/gradle-wrapper.jar','gradle/wrapper/gradle-wrapper.properties'):
            dest=project/file;dest.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(source/file,dest)
            require(sha(dest)==sha(source/file),'wrapper copy mismatch')
        write(project/'settings.gradle.kts',PRE_SETTINGS);write(project/'build.gradle.kts',PRE_BUILD)
        write(project/'src/main/kotlin/eg52experiment/Main.kt',PRE_MAIN);write(project/FIXTURE_PATH,FIXTURE)
        write(rec/'run.sh',generate_run(args.repo,mode,project,rec,cache,preflight=True));(rec/'run.sh').chmod(0o700)
    write(out/'preflight-manifest.json',json.dumps({'repo':args.repo,'source':REPOS[args.repo][0],'cache':str(cache),'wrapper_sha':{f:sha(source/f) for f in ('gradlew','gradle/wrapper/gradle-wrapper.jar','gradle/wrapper/gradle-wrapper.properties')}},sort_keys=True))
    print('Prepared two disposable KGP 2.5.0 schema/flag preflight copies; nothing executed')

def scope(project,expected):
    require(git(project,'rev-parse','HEAD')==expected[0],'arm source HEAD drift')
    require(git(project,'diff','HEAD','--name-only')=='build.gradle.kts','tracked source scope drift (includes staged/unstaged)')
    require(not git(project,'diff','--cached','--name-only'),'unexpected staged changes')
    require(git(project,'ls-files','--others','--exclude-standard')==str(FIXTURE_PATH),'unexpected untracked files')
    require(not git(project,'ls-files','--others','--ignored','--exclude-standard','--','src'),'unexpected ignored source files')
    original=subprocess.check_output(['git','-C',str(project),'show','HEAD:build.gradle.kts'])
    require(blob(original)==expected[1] and (project/'build.gradle.kts').read_bytes()==original+PATCH.encode() and (project/FIXTURE_PATH).read_text()==FIXTURE,'exact scratch source bytes drift')

def gradle_time(log):
    matches=re.findall(r'(?m)^BUILD SUCCESSFUL in (?:(\d+)h\s*)?(?:(\d+)m\s*)?(?:(\d+)s)?\s*$',log)
    require(len(matches)==1 and any(matches[0]),'missing/ambiguous actual Gradle completion')
    h,m,s=(int(x or '0') for x in matches[0]);v=3600*h+60*m+s
    require(v>0,'nonpositive Gradle completion duration');return v

def worked_log(log,task):
    require(bool(re.search(r'(?m)^> Task '+re.escape(task)+r'\s*$',log)),f'{task} no executed log marker')
    require(not re.search(r'(?m)^> Task '+re.escape(task)+r' (?:SKIPPED|NO-SOURCE|UP-TO-DATE|FROM-CACHE)\b',log),f'{task} marked non-executed')

def times_ns(record):
    items=record['buildMetrics']['buildTimes']['buildTimesNs']
    require(isinstance(items,list),'Gson complex-map timing schema (pairs) required')
    result={}
    for item in items:
        require(isinstance(item,list) and len(item)==2 and isinstance(item[0],dict),'invalid metric pair')
        name,val=item[0].get('name'),item[1]
        require(isinstance(name,str) and name not in result and type(val) is int and val>=0,'invalid or duplicate metric')
        result[name]=val
    return result

def read_report(receipt,project,log,preflight,repo):
    paths=list((receipt/'report').glob('*.json'));require(len(paths)==1,'expected exactly one local v2.5.0 JSON report')
    obj=json.loads(paths[0].read_text());require(obj.get('failureMessages')==[],'missing/failed build report')
    rows=obj.get('buildOperationRecord');require(isinstance(rows,list) and rows,'missing v2.5.0 buildOperationRecord')
    entries={}
    required={':compileKotlin',TARGET,':test'}
    if not preflight: required.add(':compileIntegrationTestKotlin')
    if repo=='zMyBatis' and not preflight: required.update({':core:compileTestKotlin',':mybatis-engine:compileTestKotlin',':core:test',':mybatis-engine:test',':javaParserIndexTest',':kotlinBoundaryTest'})
    for rec in rows:
        path=rec.get('path','')
        if not (path in required or re.search(r':compile[^:]*Kotlin$',path)): continue
        require(path not in entries,'duplicate task record '+path)
        require(type(rec.get('didWork')) is bool and type(rec.get('totalTimeMs')) is int and rec['totalTimeMs']>=0,'invalid task result '+path)
        done=rec['didWork'] and not rec.get('skipMessage') and rec['totalTimeMs']>0
        data={'done':bool(done),'total_ms':rec['totalTimeMs']}
        if 'compile' in path and path.endswith('Kotlin'):
            args=rec.get('compilerArguments')
            require(isinstance(args,list) and all(isinstance(a,str) for a in args),'missing actual compiler arg array '+path)
            data['args']=[a.replace(str(project),'<CHECKOUT>') for a in args]
            if path in required:
                require(done and rec.get('isFromKotlinPlugin') is True and bool(args),'required Kotlin compilation not measured '+path)
            if path==TARGET:
                metrics=times_ns(rec)
                require(metrics.get('GRADLE_TASK')==rec['totalTimeMs']*1000000,'task metric mismatch')
                phase=metrics.get('RUN_COMPILATION');require(type(phase) is int and phase>0,'missing positive compiler run metric')
                require(phase<=rec['totalTimeMs']*1000000+10000000,'compiler phase exceeds task window')
                data['compiler_phase_ns']=phase
                for optional in ('COMPILER_PERFORMANCE','CODE_GENERATION'):
                    if optional in metrics: data[optional]=metrics[optional]
        entries[path]=data
    require(required<=entries.keys(),'missing required measured tasks')
    for tr in required:
        require(entries[tr]['done'],'required task did not work '+tr)
        # KGP logs may emit duplicate exact markers while interleaving tasks, but not skip/cache suffixes.
        worked_log(log,tr)
    return entries

def junit(project):
    ret=collections.Counter()
    for p in sorted(project.glob('**/build/test-results/*/TEST-*.xml')):
        task=p.parent.relative_to(project).as_posix()
        tree=ET.parse(p).getroot()
        for case in tree.iter('testcase'):
            cls,name=case.get('classname'),case.get('name');require(bool(cls and name),'invalid junit testcase')
            kinds=[k for k in ('failure','error','skipped') if case.find(k) is not None]
            require(len(kinds)<=1,'ambiguous test outcome')
            status=kinds[0] if kinds else 'pass';require(status not in ('failure','error'),'failed junit')
            ret[(task,cls,name,status)]+=1
    require(bool(ret),'no junit')
    return ret

def control_and_root(inv,repo,preflight=False):
    actual=collections.Counter()
    ctl=[(k,v) for k,v in inv.items() if k[1]==FIXTURE_CLASS]
    require(ctl==[(('build/test-results/test',FIXTURE_CLASS,FIXTURE_NAME,'pass'),1)],'root diagnostic control absent/failed/relocated/duplicated')
    for (t,c,n,s),count in inv.items():
        if t!='build/test-results/test' or c==FIXTURE_CLASS: continue
        actual[(c.split('.')[-1] if repo=='zMyBatis' else c,n,s)]+=count
    if preflight: require(not actual,'unexpected preflight tests')
    else:
        expected=collections.Counter(map(tuple,census()[repo]['tests']))
        require(actual==expected,'exact prior root test names/status census differs')
        if repo=='zMyBatis':
            for p in ('core/build/test-results/test','mybatis-engine/build/test-results/test','build/test-results/javaParserIndexTest','build/test-results/kotlinBoundaryTest'):
                require(any(k[0]==p for k in inv),'missing required named non-root test suite '+p)
    return sum(actual.values())

def root_log_census(log,repo):
    expected=collections.Counter(map(tuple,census()[repo]['tests']))
    if repo=='MarkFlow':
        starts=collections.Counter(tuple(x.rsplit('#',1))+('pass',) for x in re.findall(r'(?m)^MARKFLOW_TEST_START ([^\n]+)$',log))
        ends=collections.Counter(tuple(x.rsplit('#',1))+('pass' if status=='SUCCESS' else status.lower(),) for x,status in re.findall(r'(?m)^MARKFLOW_TEST_END (.+) (SUCCESS|FAILURE|SKIPPED)$',log))
        expected[(FIXTURE_CLASS,FIXTURE_NAME,'pass')]+=1
        require(starts==ends==expected,'MarkFlow actual named start/end census differs')
    else:
        # At most one root test task section; zMyBatis serializes workers in this route.
        lines=log.splitlines(); starts=[i for i,x in enumerate(lines) if x=='> Task :test'];require(len(starts)==1,'zMyBatis root test boundary not unique')
        start=starts[0]+1;end=next((i for i in range(start,len(lines)) if lines[i].startswith('> Task :')),len(lines))
        records=collections.Counter((m.group(1),m.group(2),'pass' if m.group(3)=='PASSED' else m.group(3).lower()) for l in lines[start:end] if (m:=re.fullmatch(r'(.+) > (.+) (PASSED|SKIPPED|FAILED)',l)))
        expected[(FIXTURE_CLASS.split('.')[-1],FIXTURE_NAME,'pass')]+=1
        require(records==expected,'zMyBatis actual named root test census differs')

def coverage(project):
    p=project/'build/reports/kover/report.xml';require(p.is_file(),'missing required root Kover XML')
    def norm(e):return [e.tag,sorted(e.attrib.items()),sorted((norm(c) for c in e),key=lambda a:json.dumps(a,sort_keys=True))]
    tree=ET.parse(p).getroot();require(bool(list(tree.iter('counter'))),'empty coverage counters');return norm(tree)

def classes(project):
    ret={}
    for p in sorted(project.glob('**/build/classes/**/*.class')):
        rel=p.relative_to(project).as_posix()
        if re.search(r'/build/classes/(?:kotlin|java)/(?:main|integrationTest)/','/'+rel) or re.search(r'/build/classes/java/test/','/'+rel):
            require(p.read_bytes()[:4]==b'\xca\xfe\xba\xbe','invalid class header');ret[rel]=sha(p)
    require(any('/main/' in k for k in ret),'missing main compiled classes');return ret

def check_preflight_source(out,source,repo,cache):
    p=json.loads((out/'preflight-manifest.json').read_text());require(set(p.get('wrapper_sha',{}))=={'gradlew','gradle/wrapper/gradle-wrapper.jar','gradle/wrapper/gradle-wrapper.properties'},'preflight wrapper inventory differs');require(p['repo']==repo and p['source']==REPOS[repo][0] and p['cache']==str(cache),'preflight provenance drift')
    for arm,_ in ARMS:
        project=out/arm/'checkout'
        require((project/'settings.gradle.kts').read_text()==PRE_SETTINGS and (project/'build.gradle.kts').read_text()==PRE_BUILD and (project/'src/main/kotlin/eg52experiment/Main.kt').read_text()==PRE_MAIN and (project/FIXTURE_PATH).read_text()==FIXTURE,'preflight source drift')
        for f,expected in p['wrapper_sha'].items():require(sha(source/f)==expected==sha(project/f),'preflight wrapper drift')

def collect_arm(out,arm,repo,preflight=False):
    receipt=out/arm;project=receipt/'checkout'
    if not preflight:scope(project,REPOS[repo])
    logpath=receipt/'runner-temp/markflow-test-hang/check.log' if repo=='MarkFlow' and not preflight else receipt/'check.log'
    log=logpath.read_text(errors='replace')
    require(not re.search(r'(?im)(?:unsupported|unknown|ignored|not supported)[^\n]*-Xno-optimize|-Xno-optimize[^\n]*(?:unsupported|unknown|ignored|not supported)',log),'optimizer argument rejected')
    duration=gradle_time(log);wall=int((receipt/'elapsed-ns.txt').read_text())/1e9
    require(wall>0 and wall+1>=duration,'reported completion inconsistent with outer wall')
    inv=junit(project);count=control_and_root(inv,repo,preflight)
    if not preflight:root_log_census(log,repo)
    return {'jdk':(receipt/'java-version.txt').read_text(),'gradle_s':duration,'wrapper_s':wall,'root_count':count,'inventory':sorted((list(k),v) for k,v in inv.items()),'tasks':read_report(receipt,project,log,preflight,repo),'coverage':None if preflight else coverage(project),'classes':classes(project)}

def compare(a,b,preflight=False):
    for k in ('jdk','inventory','classes','coverage','root_count'):require(a[k]==b[k],f'{k} parity failed')
    require(a['tasks'].keys()==b['tasks'].keys(),'Kotlin/task inventory differs')
    for task,ta in a['tasks'].items():
        tb=b['tasks'][task];require(ta['done']==tb['done'],'task execution state mismatch '+task)
        if 'args' not in ta:require('args' not in tb,'unexpected compiler argument receipt');continue
        aa,ba=ta['args'],tb['args'];require(FLAG not in aa,'candidate argument in baseline '+task)
        require(ba.count(FLAG)==(1 if task==TARGET else 0),'candidate flag scope mismatch '+task)
        require([x for x in ba if x!=FLAG]==aa,'noncandidate compiler args differ '+task)
    a_t,b_t=a['tasks'][TARGET],b['tasks'][TARGET]
    at,bt=a_t['total_ms']/1000,b_t['total_ms']/1000;ac,bc=a_t['compiler_phase_ns']/1e9,b_t['compiler_phase_ns']/1e9
    dw=a['gradle_s']-b['gradle_s'];dt=at-bt;dc=ac-bc
    # Internal Gradle duration is second resolution. Strictly >10-second wrapper-poll quantum.
    material=dw>=12 and dw/a['gradle_s']>=0.05 and dt>=1 and dt/at>=0.10 and dc>=1 and dc/ac>=0.10
    return {'pair_parity':True,'preflight':preflight,'root_prior_tests':a['root_count'],'target_task_s':[at,bt],'run_compilation_s':[ac,bc],'actual_gradle_completion_s':[a['gradle_s'],b['gradle_s']],'outer_wrapper_s_diagnostic_only':[a['wrapper_s'],b['wrapper_s']],'material_screen':not preflight and material,'note':'First screen only, no automatic reverse pair, adoption or whole-gate claim.'}

def verify_preflight(out,source,repo,cache):
    check_preflight_source(out,source,repo,cache)
    result=compare(*[collect_arm(out,arm,repo,True) for arm,_ in ARMS],preflight=True)
    require(result['pair_parity'] and result['root_prior_tests']==0,'preflight invalid')
    return result

def prepare(args,baseline_only=False):
    require(not baseline_only or args.repo=='MarkFlow','baseline diagnostic is MarkFlow-only')
    source,out,cache=freeze(args.repo,args.source,args.out,args.gradle_home)
    pre=pathlib.Path(args.preflight).resolve();require(verify_preflight(pre,source,args.repo,cache)['pair_parity'],'actual schema preflight required')
    require(args.repo!='MarkFlow' or args.node=='26.15.1','exact offline Node from frozen source evidence required')
    out.mkdir(parents=True,exist_ok=False)
    for arm,mode in (ARMS[:1] if baseline_only else ARMS):
        rec=out/arm;rec.mkdir();project=rec/'checkout'
        subprocess.run(['git','clone','--local','--no-hardlinks','--quiet',str(source),str(project)],check=True)
        subprocess.run(['git','-C',str(project),'checkout','--detach','--quiet',REPOS[args.repo][0]],check=True)
        p=project/'build.gradle.kts';original=p.read_bytes();require(blob(original)==REPOS[args.repo][1] and not (project/FIXTURE_PATH).exists(),'frozen source mismatch')
        p.write_bytes(original+PATCH.encode());write(project/FIXTURE_PATH,FIXTURE);scope(project,REPOS[args.repo])
        write(rec/'run.sh',generate_run(args.repo,mode,project,rec,cache,node=args.node,diagnostic_baseline=baseline_only));(rec/'run.sh').chmod(0o700)
    write(out/'manifest.json',json.dumps({'repo':args.repo,'source':REPOS[args.repo][0],'expected_census_sha':CENSUS_SHA,'preflight_report_sha256':{a:sha(next((pre/a/'report').glob('*.json'))) for a,_ in ARMS}},sort_keys=True))
    if baseline_only:
        meta=json.loads((out/'manifest.json').read_text());meta['baseline_diagnostic_only']=True
        write(out/'manifest.json',json.dumps(meta,sort_keys=True))
        print('Prepared only one frozen baseline diagnostic arm; no action executed')
    else:
        print('Prepared only two frozen product arms; no action executed')

def verify_baseline(out):
    meta=json.loads((out/'manifest.json').read_text())
    require(meta.get('baseline_diagnostic_only') is True and meta.get('repo')=='MarkFlow'
            and meta.get('source')==REPOS['MarkFlow'][0] and meta.get('expected_census_sha')==CENSUS_SHA
            and not (out/'b').exists() and not (out/'b').is_symlink(),
            'baseline diagnostic manifest/scope differs')
    a=collect_arm(out,'a','MarkFlow')
    require(all(FLAG not in t.get('args',[]) for t in a['tasks'].values()),
            'candidate optimization flag unexpectedly present in baseline')
    require(a['root_count']==307,'baseline root census differs')
    return {'receipt':'eg52_baseline_verification_v1','baseline_verified':True,
            'root_prior_tests':a['root_count'],'pair_executed':False,
            'performance_adoption_claim':False,'verdict':'DIAGNOSTIC_ONLY'}

def selftest():
    require(FIXTURE.splitlines()[17].strip().startswith('throw '),'diagnostic marker drift');census()
    import copy
    def receipt(mode):
        return {'jdk':'25','inventory':[1],'classes':{'main.class':'identical'},'coverage':{'counter':1},'root_count':307,'gradle_s':114 if mode else 130,'wrapper_s':115 if mode else 139,'tasks':{':compileKotlin':{'done':True,'args':['-x'],'total_ms':40000},TARGET:{'done':True,'args':['-y']+([FLAG] if mode else []),'total_ms':10000 if mode else 14000,'compiler_phase_ns':7000000000 if mode else 11000000000},':test':{'done':True,'total_ms':40000}}}
    a,b=receipt(False),receipt(True);require(compare(a,b)['material_screen'],'positive synthetic screen rejected')
    misses=0
    for label,change in [('root inventory',lambda r:r.update(root_count=306)),('test result',lambda r:r.update(inventory=[])),('coverage',lambda r:r.update(coverage={})),('product class',lambda r:r.update(classes={})),('skip',lambda r:r['tasks'][':test'].update(done=False)),('flag leak',lambda r:r['tasks'][':compileKotlin']['args'].append(FLAG)),('missing flag',lambda r:r['tasks'][TARGET]['args'].remove(FLAG)),('unintended compiler arg',lambda r:r['tasks'][TARGET]['args'].append('-other'))]:
        t=copy.deepcopy(b);change(t)
        try:compare(a,t)
        except ValueError:misses+=1
        else:raise AssertionError(label)
    for k,v in [('gradle_s',122),('target_task',13900),('compiler_phase',10900000000)]:
        t=copy.deepcopy(b)
        if k=='gradle_s':t[k]=v;t['wrapper_s']=100 # wrapper apparent gain not authoritative
        elif k=='target_task':t['tasks'][TARGET]['total_ms']=v
        else:t['tasks'][TARGET]['compiler_phase_ns']=v
        require(not compare(a,t)['material_screen'],'nonmaterial dimension accepted '+k)
    require(gradle_time('BUILD SUCCESSFUL in 2m 6s\n')==126,'Gradle duration parse')
    try:gradle_time('BUILD SUCCESSFUL in 2m 6s\nBUILD SUCCESSFUL in 1s\n')
    except ValueError:misses+=1
    else:raise AssertionError('duplicate completion')
    assert times_ns({'buildMetrics':{'buildTimes':{'buildTimesNs':[[{'name':'GRADLE_TASK'},13000000000],[{'name':'RUN_COMPILATION'},10000000000]]}}})['RUN_COMPILATION']==10000000000
    try:times_ns({'buildMetrics':{'buildTimes':{'buildTimesNs':{'RUN_COMPILATION':1}}}})
    except ValueError:misses+=1
    else:raise AssertionError('incorrect Gson schema accepted')
    print(f'SELFTEST PASS {misses} fail-closed comparator/schema negatives, positive + three independent nonmaterial dimension controls')

def main():
    p=argparse.ArgumentParser(description=__doc__);subs=p.add_subparsers(dest='action',required=True)
    for key in ('prepare-preflight','prepare','prepare-baseline'):
        x=subs.add_parser(key);x.add_argument('--repo',choices=REPOS,required=True);x.add_argument('--source',required=True);x.add_argument('--out',required=True);x.add_argument('--gradle-home',required=True)
        if key!='prepare-preflight':x.add_argument('--preflight',required=True);x.add_argument('--node',default='')
    v=subs.add_parser('verify-preflight');v.add_argument('--repo',choices=REPOS,required=True);v.add_argument('--source',required=True);v.add_argument('--preflight',required=True);v.add_argument('--gradle-home',required=True)
    c=subs.add_parser('compare');c.add_argument('--out',required=True)
    v=subs.add_parser('verify-baseline');v.add_argument('--out',required=True)
    subs.add_parser('selftest');args=p.parse_args()
    if args.action=='prepare-preflight':prepare_preflight(args)
    elif args.action=='prepare':prepare(args)
    elif args.action=='prepare-baseline':prepare(args,baseline_only=True)
    elif args.action=='verify-baseline':print(json.dumps(verify_baseline(pathlib.Path(args.out).resolve()),sort_keys=True))
    elif args.action=='selftest':selftest()
    elif args.action=='verify-preflight':
        print(json.dumps(verify_preflight(pathlib.Path(args.preflight).resolve(),pathlib.Path(args.source).resolve(),args.repo,pathlib.Path(args.gradle_home).resolve()),indent=2))
    else:
        out=pathlib.Path(args.out).resolve();meta=json.loads((out/'manifest.json').read_text());require(not meta.get('baseline_diagnostic_only'),'baseline diagnostic cannot be compared');require(meta['source']==REPOS[meta['repo']][0] and meta['expected_census_sha']==CENSUS_SHA,'manifest/source mismatch')
        print(json.dumps(compare(*[collect_arm(out,a,meta['repo']) for a,_ in ARMS]),indent=2))
if __name__=='__main__':
    try:main()
    except (ValueError,KeyError,TypeError,FileNotFoundError,ET.ParseError) as e:
        # Fail closed with bounded generic reason; no raw reports/arguments or source paths.
        msg=str(e) if isinstance(e,ValueError) else type(e).__name__
        print(f'EG52 HOLD: {msg}',file=sys.stderr);sys.exit(2)
